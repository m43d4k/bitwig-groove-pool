import Foundation
import zlib

enum AGRTemplate {
    static func read(at url: URL) throws -> GrooveTemplate {
        let parser = XMLParser(data: try readXML(at: url))
        let reader = Reader()
        parser.delegate = reader
        guard parser.parse(), let start = reader.loopStart, let end = reader.loopEnd,
              start < end, (end - start).isFinite else {
            throw AGRReadError.invalidXML
        }
        return GrooveTemplate(notes: reader.notes, loopStart: start, loopEnd: end)
    }

    private static func readXML(at url: URL) throws -> Data {
        let file = try url.withUnsafeFileSystemRepresentation { path in
            guard let path else { throw CocoaError(.fileReadInvalidFileName) }
            guard let file = gzopen(path, "rb") else {
                throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSFilePathErrorKey: url.path])
            }
            return file
        }
        defer { gzclose(file) }

        // gzread decompresses gzip streams and passes plain XML through unchanged.
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 32 * 1024)
        let capacity = UInt32(buffer.count)
        while true {
            let count = gzread(file, &buffer, capacity)
            var status = Z_OK
            let message = gzerror(file, &status)
            guard count >= 0, status == Z_OK else {
                throw AGRReadError.readFailed(message.map { String(cString: $0) })
            }
            if count == 0 { return data }
            data.append(contentsOf: buffer.prefix(Int(count)))
        }
    }

    private final class Reader: NSObject, XMLParserDelegate {
        private static let clipPath = ["Ableton", "Groove", "Clip", "Value", "MidiClip"]
        private static let loopPath = clipPath + ["Loop"]
        private static let notesPath = clipPath + ["Notes", "KeyTracks", "KeyTrack", "Notes"]

        private var path: [String] = []
        private var foundClip = false
        private(set) var loopStart: Double?
        private(set) var loopEnd: Double?
        private(set) var notes: [GrooveNote] = []

        func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
                    qualifiedName: String?, attributes: [String: String]) {
            defer { path.append(name) }
            switch name {
            case "MidiClip" where path == Self.clipPath.dropLast():
                guard !foundClip else { return parser.abortParsing() }
                foundClip = true
            case "LoopStart" where path == Self.loopPath:
                guard loopStart == nil, let value = attributes["Value"].flatMap(Double.init), value.isFinite else {
                    return parser.abortParsing()
                }
                loopStart = value
            case "LoopEnd" where path == Self.loopPath:
                guard loopEnd == nil, let value = attributes["Value"].flatMap(Double.init), value.isFinite else {
                    return parser.abortParsing()
                }
                loopEnd = value
            case "MidiNoteEvent" where path == Self.notesPath:
                if attributes["IsEnabled"] == "false" { return }
                guard attributes["IsEnabled"] == "true",
                      let start = attributes["Time"].flatMap(Double.init), start.isFinite,
                      let velocity = attributes["Velocity"].flatMap(Double.init), (1...127).contains(velocity) else {
                    return parser.abortParsing()
                }
                notes.append(GrooveNote(start: start, velocity: velocity))
            default:
                break
            }
        }

        func parser(_ parser: XMLParser, didEndElement name: String, namespaceURI: String?, qualifiedName: String?) {
            path.removeLast()
        }
    }
}

private enum AGRReadError: LocalizedError {
    case invalidXML
    case readFailed(String?)

    var errorDescription: String? {
        switch self {
        case .invalidXML:
            "The AGR template must contain a valid XML MIDI clip, either plain or gzip-compressed."
        case .readFailed(let detail):
            detail.map { "Could not read the AGR file: \($0)" } ?? "Could not read the AGR file."
        }
    }
}
