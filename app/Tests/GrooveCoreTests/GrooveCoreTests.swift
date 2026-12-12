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

    func testLibraryListsAndReadsAGRTemplatesInSubfolders() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let folder = root.appendingPathComponent("Swing")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let xml = """
        <Ableton><Groove><Clip><Value><MidiClip>
          <Loop><LoopStart Value="2"/><LoopEnd Value="6"/></Loop>
          <Notes><KeyTracks><KeyTrack><Notes>
            <MidiNoteEvent Time="2.375" Velocity="96.5" IsEnabled="true"/>
            <MidiNoteEvent Time="3" Velocity="127" IsEnabled="false"/>
          </Notes></KeyTrack></KeyTracks></Notes>
        </MidiClip></Value></Clip>
          <Grid Value="4"/><QuantizationAmount Value="100"/><TimingAmount Value="0"/>
          <RandomAmount Value="25"/><VelocityAmount Value="-60"/>
        </Groove></Ableton>
        """
        let compressed = try XCTUnwrap(Data(base64Encoded: """
        H4sIAAAAAAAAA21QywqDMBD8FckHuFSpUoiBUqSUPi4V76mmEJomJUbBv68x8VHoJezMZnaGwfuHYEZJgo9aqY4RfBD8Q3BJ\
        RTuAK6+5Iy5K+fduqDbB+CFDEQLH5rKeuMRy4AQ3ZVhD8Jn1habVazXOO+thx7xj0gQFf9uzYZxuUVAyoSpu+gztknDA\
        pyaXdAhcZ8jollmff+p4rdxE6Y/wSUUzKsH7w5IIVjnn9dIB+FbAw6kymEr8AgxeZE1OAQAA
        """))
        let plainFile = folder.appendingPathComponent("Plain.agr")
        let compressedFile = folder.appendingPathComponent("Compressed.AGR")
        try Data(xml.utf8).write(to: plainFile)
        try compressed.write(to: compressedFile)

        let entries = try TemplateLibrary.entries(in: root)
        XCTAssertEqual(entries.map(\.name), ["Swing"])
        let files = try XCTUnwrap(entries.first?.children)
        XCTAssertEqual(files.map { $0.url.lastPathComponent }, ["Compressed.AGR", "Plain.agr"])
        var manual = GrooveParameters()
        manual.base = .quarter
        manual.timing = 80
        manual.amount = 80
        var imported = manual
        imported.base = .sixteenthTriplet
        imported.quantize = 100
        imported.timing = 0
        imported.random = 25
        imported.velocity = -60
        for (url, expected) in [(plainFile, imported), (compressedFile, manual)] {
            let template = try TemplateLibrary.read(at: url)
            XCTAssertEqual(template.loopStart, 2)
            XCTAssertEqual(template.loopEnd, 6)
            XCTAssertEqual(template.notes, [GrooveNote(start: 2.375, velocity: 96.5)])
            XCTAssertEqual(template.parameters(using: manual), expected)
        }

        let invalidGrid = xml.replacingOccurrences(of: #"<Grid Value="4"/>"#, with: #"<Grid Value="99"/>"#)
        try Data(invalidGrid.utf8).write(to: plainFile)
        XCTAssertThrowsError(try TemplateLibrary.read(at: plainFile)) { error in
            XCTAssertTrue(error.localizedDescription.contains("Grid"))
        }

        try compressed.dropLast(8).write(to: compressedFile)
        XCTAssertThrowsError(try TemplateLibrary.read(at: compressedFile))
    }
}
