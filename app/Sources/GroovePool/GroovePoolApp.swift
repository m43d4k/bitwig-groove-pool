import AppKit
import GrooveCore
import SwiftUI

@main
struct GroovePoolApp: App {
    @State private var editor = Editor()

    var body: some Scene {
        Window("Groove Pool", id: "editor") {
            EditorView(editor: editor)
                .frame(minWidth: 360, minHeight: 650)
        }
        .defaultSize(width: 480, height: 750)
        .windowResizability(.contentMinSize)
        Settings {
            EditorSettings(editor: editor)
        }
    }
}

private struct EditorView: View {
    @Bindable var editor: Editor
    @State private var query = ""
    @State private var libraryExpanded = false
    @State private var window: NSWindow?
    @State private var endEditToken: String?

    private var entries: [TemplateLibrary.Entry] {
        editor.entries.compactMap { $0.matching(query.trimmingCharacters(in: .whitespaces)) }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(editor.connectionLabel)
                    .font(.callout)
                Spacer()
                if !editor.connected {
                    Button("Reconnect", action: editor.reconnect)
                        .controlSize(.small)
                }
                SettingsLink { Image(systemName: "gearshape").accessibilityLabel("Settings") }
            }
            Text(editor.clipLabel).font(.headline).lineLimit(1)
            Text("Use independent Launcher clips. Unlink aliases in Bitwig before editing.")
                .font(.caption).foregroundStyle(.secondary)
            HStack {
                TextField("Search templates", text: $query)
                Button("Reload", action: editor.reloadLibrary)
                if !editor.libraryDirectory.isEmpty {
                    Button(libraryExpanded ? "Collapse Library" : "Expand Library") {
                        libraryExpanded.toggle()
                    }
                }
            }
            if editor.libraryDirectory.isEmpty {
                ContentUnavailableView("Choose a groove folder", systemImage: "folder", description: Text("Open Settings to choose a folder of MIDI templates."))
                    .frame(minHeight: 115, maxHeight: .infinity)
            } else {
                List(entries, children: \.children, selection: $editor.selection) { entry in
                    let isFolder = entry.children != nil
                    HStack {
                        Label(entry.name, systemImage: isFolder ? "folder" : "music.note")
                            .lineLimit(1)
                        if !isFolder {
                            Spacer(minLength: 4)
                            favoriteButton(for: entry)
                        }
                    }
                    .selectionDisabled(isFolder)
                }
                .listStyle(.bordered)
                .frame(minHeight: 115, maxHeight: .infinity)
                favoritesSection
            }
            Divider()
            if !libraryExpanded {
                parameterControls
            }
            if let previewLabel = editor.previewLabel {
                Text(previewLabel).font(.caption).foregroundStyle(.secondary)
            }
            if let message = editor.message {
                Text(message).font(.callout).foregroundStyle(.red).fixedSize(horizontal: false, vertical: true)
            }
            HStack {
                if let token = editor.unpinnedEditToken {
                    Button("End Without Restoring…", role: .destructive) {
                        endEditToken = token
                    }
                    .disabled(editor.busy)
                } else {
                    Button("Cancel", action: editor.cancel).disabled(!editor.canCancel)
                }
                Spacer()
                if editor.busy { ProgressView().controlSize(.small) }
                Button("Preview", action: editor.preview).disabled(!editor.canPreview)
                Button("Commit", action: editor.commit).disabled(!editor.canCommit)
                    .buttonStyle(.borderedProminent)
            }
        }
        .padding()
        .background(WindowAccessor { window = $0; updateWindow() })
        .onChange(of: editor.alwaysOnTop) { updateWindow() }
        .onChange(of: editor.parameters) { editor.parametersChanged() }
        .onAppear(perform: editor.watchBitwig)
        .onDisappear(perform: editor.disconnect)
        .alert("End Edit Without Restoring?", isPresented: Binding(
            get: { endEditToken != nil },
            set: { if !$0 { endEditToken = nil } }
        ), presenting: endEditToken) { token in
            Button("End Without Restoring", role: .destructive) {
                editor.endWithoutRestoring(token: token)
            }
            Button("Keep Editing", role: .cancel) {}
        } message: { _ in
            Text("This discards the saved original notes. Changes already written to Bitwig will remain.")
        }
    }

    private var favoritesSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("Favorites").font(.headline)
            if editor.favorites.isEmpty {
                Text("Star a groove in the library to add it here.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                List(editor.favorites, selection: $editor.selection) { entry in
                    HStack {
                        Label(entry.name, systemImage: "music.note")
                            .lineLimit(1)
                            .help(entry.url.path)
                        Spacer(minLength: 4)
                        Button {
                            editor.preview(entry.url)
                        } label: {
                            Image(systemName: "play.fill")
                        }
                        .buttonStyle(.borderless)
                        .disabled(!editor.canPreviewClip)
                        .help("Preview \(entry.name)")
                        .accessibilityLabel("Preview \(entry.name)")
                        favoriteButton(for: entry)
                    }
                }
                .listStyle(.bordered)
                .frame(minHeight: 176, maxHeight: .infinity)
            }
        }
    }

    private func favoriteButton(for entry: TemplateLibrary.Entry) -> some View {
        let isFavorite = editor.isFavorite(entry)
        let action = isFavorite ? "Remove from Favorites" : "Add to Favorites"
        return Button {
            editor.toggleFavorite(entry)
        } label: {
            Image(systemName: isFavorite ? "star.fill" : "star")
        }
        .buttonStyle(.borderless)
        .help(action)
        .accessibilityLabel("\(action): \(entry.name)")
    }

    private var parameterControls: some View {
        Grid(alignment: .leading, horizontalSpacing: 12, verticalSpacing: 5) {
            GridRow {
                Text("Base")
                Picker("Base", selection: $editor.parameters.base) {
                    ForEach(Base.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                }
                .labelsHidden()
                .gridCellColumns(2)
                .gridCellAnchor(.leading)
            }
            parameter("Quantize", $editor.parameters.quantize)
            parameter("Timing", $editor.parameters.timing)
            parameter("Random", $editor.parameters.random)
            parameter("Velocity", $editor.parameters.velocity, range: -100...100)
            parameter("Amount", $editor.parameters.amount, range: 0...130)
        }
    }

    private func parameter(_ title: String, _ value: Binding<Double>, range: ClosedRange<Double> = 0...100) -> some View {
        GridRow {
            Text(title)
            Slider(value: value, in: range, step: 1) { Text(title) }
                .labelsHidden()
            TextField(title, value: Binding(get: { value.wrappedValue }, set: {
                value.wrappedValue = min(range.upperBound, max(range.lowerBound, $0.rounded()))
            }), format: .number.precision(.fractionLength(0)))
            .labelsHidden().multilineTextAlignment(.trailing).frame(width: 48)
            .accessibilityLabel("\(title) percent")
        }
    }

    private func updateWindow() {
        window?.level = editor.alwaysOnTop ? .floating : .normal
    }
}

private struct EditorSettings: View {
    @Bindable var editor: Editor

    var body: some View {
        Form {
            LabeledContent("Groove folder") {
                HStack {
                    Text(editor.libraryDirectory.isEmpty ? "No folder selected" : editor.libraryDirectory)
                        .lineLimit(1).truncationMode(.middle)
                    Button("Choose…", action: editor.chooseFolder)
                }
            }
            Toggle("Keep editor window in front", isOn: $editor.alwaysOnTop)
        }
        .padding().frame(width: 465)
    }
}

private struct WindowAccessor: NSViewRepresentable {
    let onWindow: (NSWindow) -> Void

    func makeNSView(context: Context) -> WindowView {
        let view = WindowView()
        view.onWindow = onWindow
        return view
    }

    func updateNSView(_ nsView: WindowView, context: Context) {}

    final class WindowView: NSView {
        var onWindow: ((NSWindow) -> Void)?

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let window, let onWindow {
                DispatchQueue.main.async { onWindow(window) }
            }
        }
    }
}
