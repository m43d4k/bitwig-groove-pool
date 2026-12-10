import Foundation

public struct GrooveNote: Equatable, Sendable {
    public let start: Double
    public let velocity: Double

    public init(start: Double, velocity: Double) {
        self.start = start
        self.velocity = velocity
    }
}

public struct GrooveTemplate: Sendable {
    public let notes: [GrooveNote]
    public let loopStart: Double
    public let loopEnd: Double

    public init(notes: [GrooveNote], loopStart: Double = 0, loopEnd: Double) {
        self.notes = notes
        self.loopStart = loopStart
        self.loopEnd = loopEnd
    }
}

public enum Base: String, CaseIterable, Codable, Sendable {
    case quarter = "1/4"
    case eighth = "1/8"
    case eighthTriplet = "1/8T"
    case sixteenth = "1/16"
    case sixteenthTriplet = "1/16T"
    case thirtySecond = "1/32"

    var beats: Double {
        switch self {
        case .quarter: 1
        case .eighth: 0.5
        case .eighthTriplet: 1.0 / 3
        case .sixteenth: 0.25
        case .sixteenthTriplet: 1.0 / 6
        case .thirtySecond: 0.125
        }
    }
}

public struct GrooveParameters: Codable, Equatable, Sendable {
    public var base: Base = .sixteenth
    public var quantize = 0.0
    public var timing = 100.0
    public var random = 0.0
    public var velocity = 0.0
    public var amount = 100.0

    public init() {}
}
