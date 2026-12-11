import Foundation

public enum TemplateLibrary {
    private enum Format: String {
        case mid, midi, agr

        init?(_ url: URL) {
            self.init(rawValue: url.pathExtension.lowercased())
        }
    }

    public struct Entry: Identifiable, Sendable {
        public let url: URL
        public let children: [Entry]?

        public var id: URL { url }
        public var name: String {
            children == nil ? url.deletingPathExtension().lastPathComponent : url.lastPathComponent
        }

        public func matching(_ query: String) -> Entry? {
            guard !query.isEmpty else { return self }
            guard let children else {
                return name.localizedStandardContains(query) ? self : nil
            }
            let matches = children.compactMap { $0.matching(query) }
            return matches.isEmpty ? nil : Entry(url: url, children: matches)
        }
    }

    public static func entries(in directory: URL) throws -> [Entry] {
        let keys: Set<URLResourceKey> = [.isDirectoryKey, .isRegularFileKey, .isSymbolicLinkKey]
        let urls = try FileManager.default.contentsOfDirectory(
            at: directory, includingPropertiesForKeys: Array(keys), options: .skipsHiddenFiles
        )
        let entries = try urls.compactMap { url -> Entry? in
            let values = try url.resourceValues(forKeys: keys)
            if values.isDirectory == true && values.isSymbolicLink != true {
                return Entry(url: url, children: try self.entries(in: url))
            }
            guard values.isRegularFile == true, Format(url) != nil else {
                return nil
            }
            return Entry(url: url, children: nil)
        }
        return entries.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
    }

    public static func read(at url: URL) throws -> GrooveTemplate {
        switch Format(url) {
        case .mid, .midi:
            try MIDITemplate.read(Data(contentsOf: url))
        case .agr:
            try AGRTemplate.read(at: url)
        case nil:
            throw CocoaError(.fileReadUnknown)
        }
    }
}
