@testable import NoopCore
import XCTest

final class JNITextTests: XCTestCase {
    func testOptionalDecodeFailureStopsBeforeNextAcquisition() {
        var calls = 0
        func decode(_ value: Int) -> String? { calls += 1; return value == 0 ? nil : "ok" }
        func enter(_ a: Int?, _ b: Int?) -> Bool {
            guard case .decoded(nil) = JNIText.optional(a, decode: decode),
                  case .decoded("ok") = JNIText.optional(b, decode: decode) else { return false }
            return true
        }
        XCTAssertTrue(enter(nil, 1))
        XCTAssertEqual(calls, 1)
        XCTAssertFalse(enter(0, 1))
        XCTAssertEqual(calls, 2)
    }

    func testUTF16Boundary() {
        let cases: [(String, [UInt16])] = [("", []), ("A\0", [65, 0]), ("水", [0x6c34]),
            ("\u{10000}🏃\u{10FFFF}", [0xd800, 0xdc00, 0xd83c, 0xdfc3, 0xdbff, 0xdfff])]
        for (string, units) in cases {
            XCTAssertEqual(units.withUnsafeBufferPointer(JNIText.decode), string)
            XCTAssertEqual(JNIText.encode(string) { Array(UnsafeBufferPointer(start: $0, count: Int($1))) }, units)
        }
        XCTAssertEqual([0xd800, 65, 0xdc00].withUnsafeBufferPointer(JNIText.decode), "�A�")
    }
}
