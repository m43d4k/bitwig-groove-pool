import Foundation
import XCTest
@testable import GrooveCore

final class GrooveCoreTests: XCTestCase {
    func testReferenceWithFixedRandomInputsAndNonzeroLoopStart() throws {
        let template = GrooveTemplate(notes: [
            GrooveNote(start: 0.375, velocity: 102.62625885009766),
            GrooveNote(start: 1.09375, velocity: 127)
        ], loopEnd: 4)
        var parameters = GrooveParameters()
        parameters.base = .eighth
        parameters.quantize = 40
        parameters.timing = 70
        parameters.random = 60
        parameters.velocity = -80
        parameters.amount = 130
        let model = try GrooveModel(template: template, parameters: parameters, loopStart: 2)
        let cases = [
            (2.0, 60.0, 0.8, -0.6, 2.1158649521531085, 1.0),
            (2.625, 32.0, -0.5, 0.7, 2.4188036799612624, 4.069858261428635),
            (6.97, 125.0, 0.2, -0.9, 7.084501840943331, 1.0)
        ]
        for (start, velocity, first, second, expectedStart, expectedVelocity) in cases {
            let note = model.apply(to: GrooveNote(start: start, velocity: velocity), random: (first, second))
            XCTAssertEqual(note.start, expectedStart, accuracy: 1e-9)
            XCTAssertEqual(note.velocity, expectedVelocity, accuracy: 1e-8)
        }
    }

    func testMIDIEndOfTrackIncludesTrailingRestAndRunningStatus() throws {
        let midi = Data([
            0x4d, 0x54, 0x68, 0x64, 0, 0, 0, 6, 0, 0, 0, 1, 1, 0xe0,
            0x4d, 0x54, 0x72, 0x6b, 0, 0, 0, 13,
            0, 0x90, 60, 96, 0x83, 0x60, 60, 0, 0x8b, 0x20, 0xff, 0x2f, 0
        ])
        let template = try MIDITemplate.read(midi)
        XCTAssertEqual(template.notes, [GrooveNote(start: 0, velocity: 96)])
        XCTAssertEqual(template.loopEnd, 4)
    }
}
