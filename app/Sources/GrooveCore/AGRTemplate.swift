import Foundation
import zlib

enum AGRTemplate {
    static func read(at url: URL) throws -> GrooveTemplate {
        let parser = XMLParser(data: try readXML(at: url))
        let reader = Reader()
        parser.delegate = reader
        guard parser.parse() else { throw reader.parameterError ?? AGRReadError.invalidXML }
        guard let start = reader.loopStart, let end = reader.loopEnd, start < end, (end - start).isFinite else {
            throw AGRReadError.invalidXML
        }
        return GrooveTemplate(notes: reader.notes, loopStart: start, loopEnd: end, overrides: reader.overrides)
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
        private static let groovePath = ["Ableton", "Groove"]
        private static let clipPath = groovePath + ["Clip", "Value", "MidiClip"]
        private static let loopPath = clipPath + ["Loop"]
        private static let notesPath = clipPath + ["Notes", "KeyTracks", "KeyTrack", "Notes"]
        private static let bases: [Int: Base] = [
            0: .quarter, 1: .eighth, 2: .eighthTriplet,
            3: .sixteenth, 4: .sixteenthTriplet, 5: .thirtySecond
        ]

        private var path: [String] = []
        private var foundClip = false
        private(set) var loopStart: Double?
        private(set) var loopEnd: Double?
        private(set) var notes: [GrooveNote] = []
        private(set) var overrides = GrooveTemplate.ParameterOverrides()
        private(set) var parameterError: AGRReadError?

        func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
                    qualifiedName: String?, attributes: [String: String]) {
            defer { path.append(name) }
            if path == Self.groovePath {
                do {
                    try readParameter(name, value: attributes["Value"])
                } catch {
                    parameterError = error
                    parser.abortParsing()
                }
                return
            }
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

        private func readParameter(_ name: String, value: String?) throws(AGRReadError) {
            let field: WritableKeyPath<GrooveTemplate.ParameterOverrides, Double?>
            switch name {
            case "Grid":
                guard overrides.base == nil, let grid = value.flatMap(Int.init), let base = Self.bases[grid] else {
                    throw .invalidParameter(name)
                }
                overrides.base = base
                return
            case "QuantizationAmount": field = \.quantize
            case "TimingAmount": field = \.timing
            case "RandomAmount": field = \.random
            case "VelocityAmount": field = \.velocity
            default: return
            }
            let minimum = name == "VelocityAmount" ? -100.0 : 0.0
            guard overrides[keyPath: field] == nil, let amount = value.flatMap(Double.init),
                  (minimum...100).contains(amount) else {
                throw .invalidParameter(name)
            }
            overrides[keyPath: field] = amount.rounded()
        }
    }
}

private enum AGRReadError: LocalizedError {
    case invalidXML
    case invalidParameter(String)
    case readFailed(String?)

    var errorDescription: String? {
        switch self {
        case .invalidXML:
            "The AGR template must contain a valid XML MIDI clip, either plain or gzip-compressed."
        case .invalidParameter(let name):
            "The AGR template has an invalid or unsupported \(name) value."
        case .readFailed(let detail):
            detail.map { "Could not read the AGR file: \($0)" } ?? "Could not read the AGR file."
        }
    }
}
