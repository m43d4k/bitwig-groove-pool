import Foundation

public enum MIDITemplate {
    public static func read(_ data: Data) throws -> GrooveTemplate {
        var reader = Reader(bytes: Array(data))
        guard try reader.take(4).elementsEqual([0x4d, 0x54, 0x68, 0x64]) else { throw MIDIError.malformed }
        let headerLength = try reader.integer(4)
        guard headerLength >= 6 else { throw MIDIError.malformed }
        let format = try reader.integer(2)
        let trackCount = try reader.integer(2)
        let ppq = try reader.integer(2)
        guard format <= 1, ppq > 0, ppq < 0x8000 else { throw MIDIError.unsupported }
        guard trackCount > 0, format != 0 || trackCount == 1 else { throw MIDIError.malformed }
        _ = try reader.take(headerLength - 6)

        var notes = [GrooveNote]()
        var end = 0
        for _ in 0..<trackCount {
            guard try reader.take(4).elementsEqual([0x4d, 0x54, 0x72, 0x6b]) else { throw MIDIError.malformed }
            let length = try reader.integer(4)
            var track = Reader(bytes: Array(try reader.take(length)))
            end = max(end, try readTrack(&track, ppq: ppq, notes: &notes))
        }
        guard end > 0 else { throw MIDIError.malformed }
        return GrooveTemplate(notes: notes, loopEnd: Double(end) / Double(ppq))
    }

    private static func readTrack(_ reader: inout Reader, ppq: Int, notes: inout [GrooveNote]) throws -> Int {
        var tick = 0
        var running: UInt8?
        while reader.remaining > 0 {
            tick += try reader.variableLength()
            let first = try reader.peek()
            let status: UInt8
            if first >= 0x80 {
                status = try reader.byte()
                running = status < 0xf0 ? status : nil
            } else if let running {
                status = running
            } else {
                throw MIDIError.malformed
            }
            switch status {
            case 0xff:
                let type = try reader.byte()
                let size = try reader.variableLength()
                _ = try reader.take(size)
                if type == 0x2f {
                    guard size == 0, reader.remaining == 0 else { throw MIDIError.malformed }
                    return tick
                }
            case 0xf0, 0xf7:
                let size = try reader.variableLength()
                _ = try reader.take(size)
            case 0x80...0xef:
                let kind = status & 0xf0
                let firstData = try reader.byte()
                let secondData = (kind == 0xc0 || kind == 0xd0) ? 0 : try reader.byte()
                guard firstData < 0x80, secondData < 0x80 else { throw MIDIError.malformed }
                if kind == 0x90, secondData > 0 {
                    notes.append(GrooveNote(start: Double(tick) / Double(ppq), velocity: Double(secondData)))
                }
            default:
                throw MIDIError.malformed
            }
        }
        throw MIDIError.malformed
    }

    private struct Reader {
        let bytes: [UInt8]
        private var index = 0
        var remaining: Int { bytes.count - index }

        init(bytes: [UInt8]) { self.bytes = bytes }

        func peek() throws -> UInt8 {
            guard remaining > 0 else { throw MIDIError.malformed }
            return bytes[index]
        }

        mutating func byte() throws -> UInt8 {
            let value = try peek()
            index += 1
            return value
        }

        mutating func take(_ count: Int) throws -> ArraySlice<UInt8> {
            guard count <= remaining else { throw MIDIError.malformed }
            let start = index
            index += count
            return bytes[start..<index]
        }

        mutating func integer(_ count: Int) throws -> Int {
            try take(count).reduce(0) { ($0 << 8) | Int($1) }
        }

        mutating func variableLength() throws -> Int {
            var value = 0
            for _ in 0..<4 {
                let next = try byte()
                value = (value << 7) | Int(next & 0x7f)
                if next < 0x80 { return value }
            }
            throw MIDIError.malformed
        }
    }
}

private enum MIDIError: LocalizedError {
    case malformed, unsupported

    var errorDescription: String? {
        switch self {
        case .malformed: "The MIDI file is incomplete or invalid."
        case .unsupported: "The template must be a format 0 or 1 MIDI file with PPQ timing."
        }
    }
}
