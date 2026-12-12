import Darwin
import Foundation
import Network

@MainActor
final class Bridge {
    struct Status: Decodable {
        let selected: Bool
        let name: String
    }

    struct Snapshot: Decodable {
        let token: String
        let name: String
        let loopStart: Double
        let notes: [Edit]
    }

    struct Edit: Codable {
        let start: Double
        let velocity: Double
    }

    private struct Request: Encodable {
        let id: UInt64
        let action: String
        let token: String?
        let groove: String?
        let notes: [Edit]?
    }

    private struct Message: Decodable {
        let id: UInt64?
        let status: Status?
        let error: String?
    }

    private struct Reply<Value: Decodable>: Decodable {
        let result: Value
    }

    private struct Failure: LocalizedError {
        let errorDescription: String?
    }

    private struct Pending {
        let continuation: CheckedContinuation<Data, any Error>
        let timeout: Task<Void, Never>

        func finish(_ result: Result<Data, any Error>) {
            timeout.cancel()
            continuation.resume(with: result)
        }
    }

    private static let maxFrame = 8 * 1024 * 1024
    private static let directory = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
        .appendingPathComponent("Library/Caches/local.bitwig.groovepool", isDirectory: true)
    private static let marker = directory.appendingPathComponent("bridge-v2")

    private var watcher: DispatchSourceFileSystemObject?
    private var generation: String?
    private var connection: NWConnection?
    private var status: Status?
    private var onStatus: ((Status?) -> Void)?
    private var pending: [UInt64: Pending] = [:]
    private var nextID: UInt64 = 0

    func start(onStatus: @escaping (Status?) -> Void) throws {
        self.onStatus = onStatus
        guard watcher == nil else { return }
        try FileManager.default.createDirectory(at: Self.directory, withIntermediateDirectories: true)
        let descriptor = open(Self.directory.path, O_EVTONLY | O_CLOEXEC)
        guard descriptor >= 0 else {
            throw Failure(errorDescription: "Could not watch for the Bitwig extension to become available.")
        }
        let source = DispatchSource.makeFileSystemObjectSource(fileDescriptor: descriptor, eventMask: .write, queue: .main)
        source.setEventHandler { [weak self] in
            MainActor.assumeIsolated { self?.refreshConnection() }
        }
        source.setCancelHandler { _ = Darwin.close(descriptor) }
        watcher = source
        source.resume()
        refreshConnection()
    }

    func reconnect() {
        refreshConnection(force: true)
    }

    func stop() {
        watcher?.cancel()
        watcher = nil
        generation = nil
        closeConnection()
        onStatus = nil
    }

    private func refreshConnection(force: Bool = false) {
        let ready = try? String(contentsOf: Self.marker, encoding: .utf8)
        guard ready != generation || (force && status == nil) else { return }
        generation = ready
        closeConnection()
        guard let ready, UUID(uuidString: ready) != nil else { return }
        let options = NWProtocolTCP.Options()
        options.noDelay = true
        let link = NWConnection(host: "127.0.0.1", port: 49742, using: NWParameters(tls: nil, tcp: options))
        connection = link
        link.stateUpdateHandler = { [weak self, weak link] state in
            MainActor.assumeIsolated {
                guard let self, let link, self.connection === link else { return }
                switch state {
                case .ready: self.receiveHeader(from: link)
                case .waiting, .failed, .cancelled: self.closeConnection()
                default: break
                }
            }
        }
        link.start(queue: .main)
    }

    func request<Value: Decodable>(_ action: String, token: String? = nil, groove: String? = nil,
                                   notes: [Edit]? = nil) async throws -> Value {
        guard let connection, status != nil else {
            throw Failure(errorDescription: "Bitwig is disconnected.")
        }
        nextID += 1
        let id = nextID
        let payload = try JSONEncoder().encode(Request(id: id, action: action, token: token, groove: groove, notes: notes))
        guard payload.count <= Self.maxFrame else {
            throw Failure(errorDescription: "The edit request is too large.")
        }
        var length = UInt32(payload.count).bigEndian
        var frame = withUnsafeBytes(of: &length) { Data($0) }
        frame.append(payload)

        let data: Data = try await withCheckedThrowingContinuation { continuation in
            let timeout = Task { [weak self] in
                do {
                    try await Task.sleep(for: .seconds(180))
                    self?.complete(id, .failure(Failure(errorDescription: "Bitwig did not finish the request in time.")))
                } catch is CancellationError {
                } catch {
                    self?.complete(id, .failure(error))
                }
            }
            pending[id] = Pending(continuation: continuation, timeout: timeout)
            connection.send(content: frame, completion: .contentProcessed { [weak self] error in
                MainActor.assumeIsolated {
                    if let error { self?.complete(id, .failure(error)) }
                }
            })
        }
        return try JSONDecoder().decode(Reply<Value>.self, from: data).result
    }

    private func receiveHeader(from link: NWConnection) {
        link.receive(minimumIncompleteLength: 4, maximumLength: 4) { [weak self, weak link] data, _, _, error in
            MainActor.assumeIsolated {
                guard let self, let link, self.connection === link else { return }
                guard error == nil, let data, data.count == 4 else {
                    self.closeConnection()
                    return
                }
                let length = data.reduce(0) { ($0 << 8) | Int($1) }
                guard length > 0, length <= Self.maxFrame else {
                    self.closeConnection()
                    return
                }
                self.receiveBody(length, from: link)
            }
        }
    }

    private func receiveBody(_ length: Int, from link: NWConnection) {
        link.receive(minimumIncompleteLength: length, maximumLength: length) { [weak self, weak link] data, _, _, error in
            MainActor.assumeIsolated {
                guard let self, let link, self.connection === link else { return }
                guard error == nil, let data, data.count == length,
                      let message = try? JSONDecoder().decode(Message.self, from: data) else {
                    self.closeConnection()
                    return
                }
                if let updated = message.status {
                    self.status = updated
                    self.onStatus?(updated)
                } else if let id = message.id {
                    if let error = message.error {
                        self.complete(id, .failure(Failure(errorDescription: error)))
                    } else {
                        self.complete(id, .success(data))
                    }
                }
                self.receiveHeader(from: link)
            }
        }
    }

    private func complete(_ id: UInt64, _ result: Result<Data, any Error>) {
        pending.removeValue(forKey: id)?.finish(result)
    }

    private func closeConnection() {
        let previous = connection
        connection = nil
        previous?.cancel()
        status = nil
        onStatus?(nil)
        let requests = pending.values
        pending.removeAll()
        for request in requests {
            request.finish(.failure(Failure(errorDescription: "The connection to Bitwig closed.")))
        }
    }
}
