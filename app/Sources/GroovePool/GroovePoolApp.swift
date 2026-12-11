import AppKit
import GrooveCore
import SwiftUI

@main
struct GroovePoolApp: App {
    @State private var editor = Editor()

    var body: some Scene {
        Window("Groove Pool", id: "editor") {
            EditorView(editor: editor)
                .frame(minWidth: 360, minHeight: 470)
        }
        .defaultSize(width: 480, height: 650)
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
                    Label(entry.name, systemImage: isFolder ? "folder" : "music.note")
                        .selectionDisabled(isFolder)
                }
                .listStyle(.bordered)
                .frame(minHeight: 115, maxHeight: .infinity)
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
                Button("Cancel", action: editor.cancel).disabled(!editor.canCancel)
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
        .onChange(of: editor.selection) { editor.selectTemplate() }
        .onChange(of: editor.parameters) { editor.parametersChanged() }
        .onAppear(perform: editor.watchBitwig)
        .onDisappear(perform: editor.disconnect)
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
