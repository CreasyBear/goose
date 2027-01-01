import Foundation
import XCTest
@testable import GooseAppState

final class RecordRefsTests: XCTestCase {
    func testNightRefCanonicalWireAndIdentity() throws {
        let ref = NightRef(ownerId: "active-noop", startTs: 1704092400, endTs: 1704097800,
                           originKind: "computedFromStrap", logicalDay: "2024-01-01",
                           groupStartTs: 1704090600, groupEndTs: 1704097800)
        try assertWire(ref, #"{"endTs":1704097800,"groupEndTs":1704097800,"groupStartTs":1704090600,"logicalDay":"2024-01-01","originKind":"computedFromStrap","ownerId":"active-noop","startTs":1704092400}"#)
        let sibling = NightRef(ownerId: "my-whoop", startTs: ref.startTs, endTs: ref.endTs,
                               originKind: ref.originKind, logicalDay: ref.logicalDay,
                               groupStartTs: ref.groupStartTs, groupEndTs: ref.groupEndTs)
        XCTAssertNotEqual(ref, sibling)
    }

    func testRecordRefCanonicalWireAndIdentity() throws {
        let ref = RecordRef(kind: "dose", ownerId: "active", recordId: "d1", timestamp: 1704092400)
        try assertWire(ref, #"{"kind":"dose","ownerId":"active","recordId":"d1","timestamp":1704092400}"#)
        XCTAssertNotEqual(ref, RecordRef(kind: "dose", ownerId: "active", recordId: "d2", timestamp: ref.timestamp))
    }

    private func assertWire<T: Codable & Hashable>(_ ref: T, _ expected: String,
                                                   file: StaticString = #filePath, line: UInt = #line) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let data = try encoder.encode(ref)
        let decoded = try JSONDecoder().decode(T.self, from: Data(expected.utf8))
        XCTAssertEqual(String(decoding: data, as: UTF8.self), expected, file: file, line: line)
        XCTAssertEqual(Set([ref, decoded]).count, 1, file: file, line: line)
    }
}
