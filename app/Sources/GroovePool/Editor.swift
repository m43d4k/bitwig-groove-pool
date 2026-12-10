import AppKit
import Foundation
import GrooveCore
import Observation

@MainActor @Observable
final class Editor {
    var selection: URL?
    var parameters = GrooveParameters()
    var alwaysOnTop = false {
        didSet { UserDefaults.standard.set(alwaysOnTop, forKey: "alwaysOnTop") }
    }
    private(set) var libraryDirectory = ""
    private(set) var entries: [TemplateLibrary.Entry] = []
    private(set) var busy = false
    private(set) var message: String?
    private let bridge = Bridge()
    private var status: Bridge.Status?
    private var snapshot: Bridge.Snapshot?
    private var template: GrooveTemplate?
    private var random: [(Double, Double)] = []
    private var queuedPreview = false
    private var finishing = false

    init() {
        let defaults = UserDefaults.standard
        alwaysOnTop = defaults.bool(forKey: "alwaysOnTop")
        libraryDirectory = defaults.string(forKey: "libraryDirectory") ?? ""
        if let data = defaults.data(forKey: "parameters"),
           let saved = try? JSONDecoder().decode(GrooveParameters.self, from: data) {
            parameters = saved
        }
        reloadLibrary()
    }

    var connected: Bool { status != nil }
    var connectionLabel: String { connected ? "Bitwig connected" : "Bitwig disconnected" }
    var clipLabel: String {
        if let snapshot { return Self.clipLabel(snapshot.name) }
        if let status, status.selected { return Self.clipLabel(status.name) }
        return "Select a Launcher MIDI clip"
    }

    var canCommit: Bool { status?.token != nil && !busy }
    var canCancel: Bool { canCommit && status?.targetSelected == true }

    func watchBitwig() {
        do {
            try bridge.start { [weak self] status in self?.receiveStatus(status) }
        } catch {
            message = error.localizedDescription
        }
    }

    func disconnect() { bridge.stop() }

    func reconnect() {
        watchBitwig()
        bridge.reconnect()
    }

    private func receiveStatus(_ updated: Bridge.Status?) {
        status = updated
        if let updated, updated.token != snapshot?.token {
            snapshot = nil
            random = []
        }
    }

    func chooseFolder() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        guard panel.runModal() == .OK, let url = panel.url else { return }
        libraryDirectory = url.path
        UserDefaults.standard.set(libraryDirectory, forKey: "libraryDirectory")
        selection = nil
        template = nil
        reloadLibrary()
    }

    func reloadLibrary() {
        guard !libraryDirectory.isEmpty else { return }
        do {
            entries = try TemplateLibrary.entries(in: URL(fileURLWithPath: libraryDirectory, isDirectory: true))
            message = nil
        } catch {
            entries = []
            message = error.localizedDescription
        }
    }

    func selectTemplate() {
        guard let selection else {
            template = nil
            return
        }
        do {
            template = try MIDITemplate.read(Data(contentsOf: selection))
            queuePreview()
        } catch {
            template = nil
            message = error.localizedDescription
        }
    }

    func parametersChanged() {
        if let encoded = try? JSONEncoder().encode(parameters) {
            UserDefaults.standard.set(encoded, forKey: "parameters")
        }
        queuePreview()
    }

    func cancel() { finish("cancel") }
    func commit() { finish("commit") }

    private func queuePreview() {
        guard !finishing, template != nil, let status, status.selected else { return }
        if status.token != nil && snapshot == nil && !busy {
            message = "Commit or cancel the previous edit before starting a new preview."
            return
        }
        if status.token != nil && !status.targetSelected {
            message = "Select the original Launcher clip to continue editing."
            return
        }
        queuedPreview = true
        guard !busy else { return }
        busy = true
        Task { await sendPreviews() }
    }

    private func sendPreviews() async {
        defer { busy = false }
        while queuedPreview {
            try? await Task.sleep(for: .milliseconds(180))
            queuedPreview = false
            guard let template else { return }
            let parameters = parameters
            do {
                _ = try GrooveModel(template: template, parameters: parameters, loopStart: 0)
                if snapshot == nil {
                    let started: Bridge.Snapshot = try await bridge.request("begin")
                    snapshot = started
                    random = started.notes.map { _ in (Double.random(in: -1...1), Double.random(in: -1...1)) }
                }
                guard let snapshot else { return }
                let model = try GrooveModel(template: template, parameters: parameters, loopStart: snapshot.loopStart)
                let result = zip(snapshot.notes, random).map { note, draws in
                    let edited = model.apply(to: GrooveNote(start: note.start, velocity: note.velocity), random: draws)
                    return Bridge.Edit(start: edited.start, velocity: edited.velocity)
                }
                let _: Bridge.Status = try await bridge.request("preview", token: snapshot.token, notes: result)
                message = nil
            } catch {
                message = error.localizedDescription
            }
        }
    }

    private func finish(_ action: String) {
        guard !busy, let token = status?.token else { return }
        queuedPreview = false
        busy = true
        finishing = true
        Task {
            defer {
                busy = false
                finishing = false
            }
            do {
                let _: Bridge.Status = try await bridge.request(action, token: token)
                snapshot = nil
                random = []
                selection = nil
                template = nil
                message = nil
            } catch {
                message = error.localizedDescription
            }
        }
    }

    private static func clipLabel(_ name: String) -> String {
        name.isEmpty ? "Selected Launcher clip" : "Clip: \(name)"
    }
}
