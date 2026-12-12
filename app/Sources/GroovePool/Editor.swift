import AppKit
import Foundation
import GrooveCore
import Observation

@MainActor @Observable
final class Editor {
    var selection: URL? {
        didSet {
            if selection != oldValue { selectTemplate() }
        }
    }
    private(set) var parameters = GrooveParameters()
    var alwaysOnTop = false {
        didSet { UserDefaults.standard.set(alwaysOnTop, forKey: "alwaysOnTop") }
    }
    private(set) var libraryDirectory = ""
    private(set) var entries: [TemplateLibrary.Entry] = []
    private(set) var favorites: [TemplateLibrary.Entry] = []
    private(set) var busy = false
    private(set) var appliedClipName: String?
    private var favoritePaths: Set<String> = []
    private var libraryError: String?
    private var editError: String?
    private let bridge = Bridge()
    private var status: Bridge.Status?
    private var manualParameters = GrooveParameters()
    private var template: GrooveTemplate?

    init() {
        let defaults = UserDefaults.standard
        alwaysOnTop = defaults.bool(forKey: "alwaysOnTop")
        libraryDirectory = defaults.string(forKey: "libraryDirectory") ?? ""
        favoritePaths = Set(defaults.stringArray(forKey: "favoritePaths") ?? [])
        if let data = defaults.data(forKey: "parameters"),
           let saved = try? JSONDecoder().decode(GrooveParameters.self, from: data) {
            parameters = saved
            manualParameters = saved
        }
        reloadLibrary()
    }

    var connected: Bool { status != nil }
    var connectionLabel: String { connected ? "Bitwig connected" : "Bitwig disconnected" }
    var message: String? { libraryError ?? editError }
    var clipLabel: String {
        if let status, status.selected {
            return status.name.isEmpty ? "Selected Launcher clip" : "Clip: \(status.name)"
        }
        return "Select a Launcher MIDI clip"
    }

    var canApply: Bool { canApplyToClip && template != nil }
    var canApplyToClip: Bool { !busy && status?.selected == true }

    func watchBitwig() {
        do {
            try bridge.start { [weak self] status in self?.status = status }
        } catch {
            editError = error.localizedDescription
        }
    }

    func disconnect() { bridge.stop() }

    func reconnect() {
        watchBitwig()
        bridge.reconnect()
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
        reloadLibrary()
    }

    func reloadLibrary() {
        guard !libraryDirectory.isEmpty else { return }
        do {
            entries = try TemplateLibrary.entries(in: URL(fileURLWithPath: libraryDirectory, isDirectory: true))
            libraryError = nil
            if let selection {
                if containsTemplate(selection, in: entries) {
                    selectTemplate()
                } else {
                    self.selection = nil
                }
            }
        } catch {
            entries = []
            selection = nil
            libraryError = error.localizedDescription
        }
        refreshFavorites()
    }

    private func containsTemplate(_ url: URL, in entries: [TemplateLibrary.Entry]) -> Bool {
        entries.contains { entry in
            if let children = entry.children {
                return containsTemplate(url, in: children)
            }
            return entry.url == url
        }
    }

    func isFavorite(_ entry: TemplateLibrary.Entry) -> Bool {
        favoritePaths.contains(entry.url.path)
    }

    func toggleFavorite(_ entry: TemplateLibrary.Entry) {
        let path = entry.url.path
        if !favoritePaths.insert(path).inserted { favoritePaths.remove(path) }
        UserDefaults.standard.set(favoritePaths.sorted(), forKey: "favoritePaths")
        refreshFavorites()
    }

    private func refreshFavorites() {
        func collect(from entries: [TemplateLibrary.Entry]) -> [TemplateLibrary.Entry] {
            entries.flatMap { entry in
                if let children = entry.children { return collect(from: children) }
                return isFavorite(entry) ? [entry] : []
            }
        }

        favorites = favoritePaths.isEmpty ? [] : collect(from: entries)
    }

    private func selectTemplate() {
        guard let selection else {
            template = nil
            parameters = manualParameters
            return
        }
        do {
            let loaded = try TemplateLibrary.read(at: selection)
            template = loaded
            parameters = loaded.parameters(using: manualParameters)
            libraryError = nil
        } catch {
            template = nil
            parameters = manualParameters
            libraryError = error.localizedDescription
        }
    }

    func setParameter<Value: Equatable>(_ field: WritableKeyPath<GrooveParameters, Value>, to value: Value) {
        guard parameters[keyPath: field] != value else { return }
        parameters[keyPath: field] = value
        manualParameters[keyPath: field] = value
        if let encoded = try? JSONEncoder().encode(manualParameters) {
            UserDefaults.standard.set(encoded, forKey: "parameters")
        }
    }

    func apply(_ url: URL) {
        guard canApplyToClip else { return }
        selection = url
        apply()
    }

    func apply() {
        guard canApply, let selection, let template else { return }
        let parameters = self.parameters
        let groove = selection.deletingPathExtension().lastPathComponent
        appliedClipName = nil
        editError = nil
        busy = true
        Task {
            defer { busy = false }
            do {
                _ = try GrooveModel(template: template, parameters: parameters, loopStart: 0)
                let snapshot: Bridge.Snapshot = try await bridge.request("prepare")
                let model = try GrooveModel(template: template, parameters: parameters, loopStart: snapshot.loopStart)
                let result = snapshot.notes.map { note in
                    let draws = (Double.random(in: -1...1), Double.random(in: -1...1))
                    let edited = model.apply(to: GrooveNote(start: note.start, velocity: note.velocity), random: draws)
                    return Bridge.Edit(start: edited.start, velocity: edited.velocity)
                }
                appliedClipName = try await bridge.request("apply", token: snapshot.token, groove: groove, notes: result)
            } catch {
                editError = error.localizedDescription
            }
        }
    }
}
