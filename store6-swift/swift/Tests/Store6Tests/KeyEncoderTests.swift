import Foundation
import XCTest

@testable import Store6

final class KeyEncoderTests: XCTestCase {
    func testSortsNamesByTheirBytes() throws {
        let note = NoteKey(notebookID: UUID(), noteID: UUID())
        XCTAssertEqual(
            try KeyEncoder.json(note),
            #"{"noteID":"\#(note.noteID)","notebookID":"\#(note.notebookID)"}"#
        )
    }

    func testWritesNumbersAndTexts() throws {
        XCTAssertEqual(try KeyEncoder.json(-5), "-5")
        XCTAssertEqual(try KeyEncoder.json(UInt64.max), "18446744073709551615")
        XCTAssertEqual(try KeyEncoder.json(0.1), "0.1")
        XCTAssertEqual(try KeyEncoder.json(Float(0.1)), "0.1")
        XCTAssertEqual(try KeyEncoder.json(1e300), "1e+300")
        XCTAssertEqual(try KeyEncoder.json(true), "true")
        XCTAssertEqual(try KeyEncoder.json("a\"b\\c\nd/é"), #""a\"b\\c\u000ad/é""#)
        XCTAssertEqual(try KeyEncoder.json(Optional<Int>.none), "null")
        XCTAssertThrowsError(try KeyEncoder.json([Double.nan]))
    }

    func testJSONDecoderReadsTheResult() throws {
        let key = Key()
        let json = try KeyEncoder.json(key)
        XCTAssertEqual(try JSONDecoder().decode(Key.self, from: Data(json.utf8)), key)
        // JSONEncoder writes the same names and values.
        let expected = try JSONSerialization.jsonObject(with: JSONEncoder().encode(key))
        let actual = try JSONSerialization.jsonObject(with: Data(json.utf8))
        XCTAssertEqual(actual as? NSDictionary, expected as? NSDictionary)
    }

    func testATypeThatEncodesNothing() throws {
        XCTAssertEqual(try KeyEncoder.json(CurrentUser()), "{}")
    }

    func testTheOrderOfADictionaryDoesntMatter() throws {
        var forward = [String: Int](minimumCapacity: 1)
        var backward = [String: Int](minimumCapacity: 4096)
        for number in 0..<100 { forward["\(number)"] = number }
        for number in (0..<100).reversed() { backward["\(number)"] = number }
        XCTAssertEqual(try KeyEncoder.json(forward), try KeyEncoder.json(backward))
    }
}

private struct CurrentUser: Codable, Hashable {}

private struct Key: Codable, Hashable {
    enum Kind: Codable, Hashable { case draft(UUID), server(id: Int, region: String?) }

    var amount = Decimal(string: "1234.56")!
    var website = URL(string: "https://example.com/a?b=c")!
    var token = Data([0, 1, 255])
    var date = Date(timeIntervalSinceReferenceDate: 123.5)
    var kinds = [Kind.draft(UUID()), .server(id: 7, region: nil)]
    var names = ["b": [1.5], "a": []]
    var texts = [10: "x", 9: "y"]
    var optional: Int?
}
