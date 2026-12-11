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
    private var libraryError: String?
    private var editError: String?
    private let bridge = Bridge()
    private var status: Bridge.Status?
    private var snapshot: Bridge.Snapshot?
    private var template: GrooveTemplate?
    private var previewTemplate: (url: URL, template: GrooveTemplate)?
    private var random: [(Double, Double)] = []
    private var queuedPreview = false
    private var finishing = false
    private var discardToken: String?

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
    var message: String? { libraryError ?? editError }
    var clipLabel: String {
        if let snapshot { return Self.clipLabel(snapshot.name) }
        if let status, status.selected { return Self.clipLabel(status.name) }
        return "Select a Launcher MIDI clip"
    }

    var previewLabel: String? {
        guard snapshot != nil, let previewTemplate, previewTemplate.url != selection else { return nil }
        return "Previewing: \(previewTemplate.url.deletingPathExtension().lastPathComponent)"
    }

    var canPreview: Bool {
        guard !busy, template != nil, let status, status.selected else { return false }
        return status.token == nil || (canCommit && snapshot?.token == status.token)
    }

    var canCancel: Bool { !busy && status?.token != nil }
    var canCommit: Bool { canCancel && status?.targetSelected == true && discardToken == nil }

    func watchBitwig() {
        do {
            try bridge.start { [weak self] status in self?.receiveStatus(status) }
        } catch {
            editError = error.localizedDescription
        }
    }

    func disconnect() { bridge.stop() }

    func reconnect() {
        watchBitwig()
        bridge.reconnect()
    }

    private func receiveStatus(_ updated: Bridge.Status?) {
        let wasDisconnected = status == nil
        status = updated
        guard let updated else { return }
        if let snapshot, updated.token != snapshot.token {
            self.snapshot = nil
            previewTemplate = nil
            random = []
        }
        if updated.token != discardToken { discardToken = nil }
        if let token = updated.token, !updated.targetSelected, discardToken == nil {
            discardToken = token
            queuedPreview = false
            cancelAfterSwitch()
        } else if wasDisconnected {
            cancelAfterSwitch()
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
            libraryError = nil
        } catch {
            entries = []
            libraryError = error.localizedDescription
        }
    }

    func selectTemplate() {
        guard let selection else {
            template = nil
            return
        }
        do {
            template = try TemplateLibrary.read(at: selection)
            libraryError = nil
        } catch {
            template = nil
            libraryError = error.localizedDescription
        }
    }

    func parametersChanged() {
        if let encoded = try? JSONEncoder().encode(parameters) {
            UserDefaults.standard.set(encoded, forKey: "parameters")
        }
        guard !finishing, discardToken == nil, previewTemplate != nil,
              status?.targetSelected == true || (busy && snapshot == nil) else { return }
        queuePreview(immediate: false)
    }

    func preview() {
        guard canPreview, let selection, let template else { return }
        previewTemplate = (selection, template)
        queuePreview(immediate: true)
    }

    func cancel() {
        guard canCancel else { return }
        finish("cancel")
    }

    func commit() {
        guard canCommit else { return }
        finish("commit")
    }

    private func queuePreview(immediate: Bool) {
        queuedPreview = true
        guard !busy else { return }
        busy = true
        Task { await sendPreviews(immediate: immediate) }
    }

    private func sendPreviews(immediate: Bool) async {
        defer {
            busy = false
            cancelAfterSwitch()
        }
        var debounce = !immediate
        while queuedPreview {
            if debounce { try? await Task.sleep(for: .milliseconds(180)) }
            debounce = true
            guard queuedPreview else { return }
            queuedPreview = false
            guard let template = previewTemplate?.template else { return }
            do {
                if snapshot == nil {
                    _ = try GrooveModel(template: template, parameters: parameters, loopStart: 0)
                    let started: Bridge.Snapshot = try await bridge.request("begin")
                    snapshot = started
                    random = started.notes.map { _ in (Double.random(in: -1...1), Double.random(in: -1...1)) }
                }
                guard discardToken == nil, status?.targetSelected == true, let snapshot else { return }
                let model = try GrooveModel(template: template, parameters: parameters, loopStart: snapshot.loopStart)
                let result = zip(snapshot.notes, random).map { note, draws in
                    let edited = model.apply(to: GrooveNote(start: note.start, velocity: note.velocity), random: draws)
                    return Bridge.Edit(start: edited.start, velocity: edited.velocity)
                }
                let _: Bridge.Status = try await bridge.request("preview", token: snapshot.token, notes: result)
                editError = nil
            } catch {
                if snapshot == nil && status?.token == nil { previewTemplate = nil }
                editError = error.localizedDescription
            }
        }
    }

    private func cancelAfterSwitch() {
        guard let discardToken, status?.token == discardToken, !busy else { return }
        finish("cancel")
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
                if action == "commit" { cancelAfterSwitch() }
            }
            do {
                let _: Bridge.Status = try await bridge.request(action, token: token)
                snapshot = nil
                random = []
                previewTemplate = nil
                editError = nil
            } catch {
                editError = error.localizedDescription
            }
        }
    }

    private static func clipLabel(_ name: String) -> String {
        name.isEmpty ? "Selected Launcher clip" : "Clip: \(name)"
    }
}
