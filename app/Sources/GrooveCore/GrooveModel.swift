import Foundation

public struct GrooveModel: Sendable {
    private let grid: Double
    private let period: Int
    private let loopStart: Double
    private let quantize: Double
    private let timing: Double
    private let velocity: Double
    private let randomWidth: Double
    private let timingOffsets: [Int: Double]
    private let velocityOffsets: [(step: Int, offset: Double)]

    public init(template: GrooveTemplate, parameters: GrooveParameters, loopStart: Double) throws {
        guard loopStart.isFinite else { throw GrooveError.invalidClip }
        let grid = parameters.base.beats
        let length = template.loopEnd - template.loopStart
        let steps = (length / grid).rounded(.toNearestOrEven)
        guard steps.isFinite, steps >= 1, steps < Double(Int.max), abs(steps * grid - length) <= 1e-6 else {
            throw GrooveError.incompatibleBase
        }
        let period = Int(steps)
        let amount = try Self.percentage(parameters.amount, allowed: 0...130)
        self.grid = grid
        self.period = period
        self.loopStart = loopStart
        quantize = try Self.percentage(parameters.quantize)
        timing = try Self.percentage(parameters.timing) * amount
        velocity = try Self.percentage(parameters.velocity, allowed: -100...100) * amount

        let effectiveRandom = min(try Self.percentage(parameters.random) * amount, 1)
        let halfP95 = 0.12680106351981024
        let fullP95 = 0.27836408383283207
        let p95 = effectiveRandom <= 0.5
            ? 2 * effectiveRandom * halfP95
            : halfP95 + (2 * effectiveRandom - 1) * (fullP95 - halfP95)
        randomWidth = grid * amount * p95 / 0.95

        var byStep: [Int: (timing: Double, velocity: Double)] = [:]
        for note in template.notes.enumerated().sorted(by: {
            $0.element.start == $1.element.start ? $0.offset < $1.offset : $0.element.start < $1.element.start
        }).map(\.element) {
            let start = note.start - template.loopStart
            guard 0 <= start, start < length else { continue }
            let step = Int(ceil(start / grid - 0.5))
            let offset = start - Double(step) * grid
            let phase = step % period
            if byStep[phase].map({ abs(offset) < abs($0.timing) }) ?? true {
                byStep[phase] = (offset, note.velocity / 127 - 1)
            }
        }
        timingOffsets = byStep.mapValues(\.timing)
        velocityOffsets = byStep.map { ($0.key, $0.value.velocity) }.sorted { $0.step < $1.step }
    }

    public func apply(to note: GrooveNote, random: (Double, Double)) -> GrooveNote {
        let relative = note.start - loopStart
        let nearest = ceil(relative / grid - 0.5) * grid
        let quantized = relative + (nearest - relative) * quantize
        var start = loopStart + quantized + timing * interpolate(quantized) { timingOffsets[$0, default: 0] }
        if randomWidth != 0 {
            let units = (start - loopStart) / grid
            let phase = units - floor(units)
            let distance = min(phase, 1 - phase)
            let weight = 2 * distance * distance
            start += (1 - weight) * (random.0 * randomWidth) + weight * (random.1 * randomWidth)
        }
        guard velocity != 0 else { return GrooveNote(start: start, velocity: note.velocity) }
        let gain = 1 + interpolate(start - loopStart, offset: velocityOffset)
        let fullGain = velocity >= 0 ? gain : 1 - gain
        let multiplier = 1 + abs(velocity) * (fullGain - 1)
        return GrooveNote(start: start, velocity: min(127, max(1, note.velocity * multiplier)))
    }

    private func interpolate(_ start: Double, offset: (Int) -> Double) -> Double {
        let units = start / grid
        let left = floor(units)
        let fraction = units - left
        let remainder = Int(left.truncatingRemainder(dividingBy: Double(period)))
        let phase = remainder < 0 ? remainder + period : remainder
        return (1 - fraction) * offset(phase) + fraction * offset((phase + 1) % period)
    }

    private func velocityOffset(_ phase: Int) -> Double {
        var lower = 0
        var upper = velocityOffsets.count
        while lower < upper {
            let middle = (lower + upper) / 2
            if velocityOffsets[middle].step <= phase {
                lower = middle + 1
            } else {
                upper = middle
            }
        }
        return lower == 0 ? 0 : velocityOffsets[lower - 1].offset
    }

    private static func percentage(_ value: Double, allowed: ClosedRange<Double> = 0...100) throws -> Double {
        guard allowed.contains(value) else { throw GrooveError.invalidParameter }
        return value / 100
    }
}

enum GrooveError: LocalizedError {
    case invalidClip, incompatibleBase, invalidParameter

    var errorDescription: String? {
        switch self {
        case .invalidClip: "The clip loop start is invalid."
        case .incompatibleBase: "The template length is not a whole number of Base steps."
        case .invalidParameter: "A parameter is outside its allowed range."
        }
    }
}
