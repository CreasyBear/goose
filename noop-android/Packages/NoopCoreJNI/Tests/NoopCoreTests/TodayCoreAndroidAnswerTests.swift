import Foundation
import XCTest
@testable import NoopCore

/// The answers Android's `TodayCoreStreamParityTest` replays are this engine's answers today, not a recording of an
/// older one. They were a recording once: Swift moved Today to the `04:00` day, Android's replay stayed green on the
/// midnight answers, and the live app threw every Swift Today away (Gate 1 P0-5).
///
/// `NOOP_UPDATE_TODAY_CORE_ANSWERS=1` rewrites the answers after a deliberate change; a plain run compares them.
final class TodayCoreAndroidAnswerTests: XCTestCase {
    private static var directory: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }   // .../Tests/NoopCoreTests/<file> -> noop-android
        return root.appendingPathComponent("android/app/src/test/resources/goose_core")
    }

    /// Dispatches exactly what the app sends: the op name and the JSON bytes, through the same entry point.
    private func answer(_ input: URL) throws -> NSDictionary {
        let raw = try XCTUnwrap(CoreGoose.run("goose.todayCore", String(contentsOf: input, encoding: .utf8)))
        let envelope = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? NSDictionary)
        XCTAssertNil(envelope["error"], "\(input.lastPathComponent): \(envelope)")
        return envelope
    }

    /// The answer as the pinned file spells it: sorted keys, two-space indent, one trailing newline.
    private func pinnable(_ answer: NSDictionary) throws -> String {
        let data = try JSONSerialization.data(withJSONObject: answer,
                                              options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes])
        return String(decoding: data, as: UTF8.self) + "\n"
    }

    func testEveryPinnedAndroidAnswerIsThisEnginesAnswer() throws {
        let inputs = try FileManager.default.contentsOfDirectory(at: Self.directory, includingPropertiesForKeys: nil)
            .filter { $0.lastPathComponent.hasPrefix("today_core_") && $0.lastPathComponent.hasSuffix("_input.json") }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
        XCTAssertGreaterThanOrEqual(inputs.count, 7)
        for input in inputs {
            let got = try answer(input)
            let file = Self.directory.appendingPathComponent(
                input.lastPathComponent.replacingOccurrences(of: "_input", with: "_output"))
            if ProcessInfo.processInfo.environment["NOOP_UPDATE_TODAY_CORE_ANSWERS"] == "1" {
                try pinnable(got).write(to: file, atomically: true, encoding: .utf8)
            }
            XCTAssertEqual(try String(contentsOf: file, encoding: .utf8), try pinnable(got),
                           "\(file.lastPathComponent) is not what the engine answers now")
            // The answer is for the day that was asked for, over that day's own 04:00 window.
            let asked = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: input)) as? NSDictionary)
            XCTAssertEqual(got["dayIso"] as? String, asked["dayIso"] as? String)
            XCTAssertNil(asked["windowStartEpochSec"], "Android sends a day, never a window")
            let start = try XCTUnwrap(got["windowStartEpochSec"] as? Int64)
            let end = try XCTUnwrap(got["windowEndEpochSec"] as? Int64)
            XCTAssertTrue((23...25).contains((end - start) / 3_600), "\(file.lastPathComponent) spans \(end - start) s")
        }
    }
}
