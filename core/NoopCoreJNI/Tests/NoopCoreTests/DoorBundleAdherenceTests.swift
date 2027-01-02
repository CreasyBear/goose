import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

final class DoorBundleAdherenceTests: XCTestCase {
    private struct Slots: Decodable {
        let slots: [DaySlot]
        let unreadable: [String]
    }

    private struct Calendar: Decodable {
        let scope28d: AdherenceScopeWindow
        let days: [AdherenceDaySnapshot]
    }

    func testJournalAndCalendarKeepTheDaysBeforeAPauseWithoutReopeningTheGap() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("paused_program")
        let journal = dir.appendingPathComponent("goose_biohack.sqlite").path
        let strap = dir.appendingPathComponent("whoop.sqlite").path
        defer {
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: dir)
        }
        XCTAssertEqual(ShadowSession.start(path: strap, deviceId: "my-whoop"), 0)
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        let sample = try String(contentsOf: root.appendingPathComponent("spec/sample-person.json"), encoding: .utf8)
        let now: Int64 = 1_797_944_400 // 21:00 Perth, before the 21:30 dose
        let first = "2026-11-25", today = "2026-12-22", pause = "2026-12-14"
        let base: [String: Any] = ["dbPath": journal, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": now]
        let window: [String: Any] = ["fromDayIso": first, "toDayIso": today, "todayIso": today]
        func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
            let answer = try await CoreV3TestSupport.call(op, base.merging(args) { $1 })
            XCTAssertNil(answer["error"], "\(op): \(answer)")
            return answer
        }
        func decode<T: Decodable>(_ type: T.Type, _ object: Any) throws -> T {
            try JSONDecoder().decode(type, from: JSONSerialization.data(withJSONObject: object))
        }
        func calendar(_ filter: [String: Any]) async throws -> Calendar {
            let answer = try await call("biohack.adherenceCalendar", window.merging(filter) { $1 })
            return try decode(Calendar.self, answer)
        }
        func slots() async throws -> [DaySlot] {
            let answer = try await call("biohack.daySlots", window)
            let read = try decode(Slots.self, answer)
            XCTAssertEqual(read.unreadable, [])
            return read.slots
        }

        _ = try await call("core.seedSample", ["json": sample, "clock": "file"])
        let door = try await call("biohack.doorBundle", [
            "todayIso": today, "whoopDbPath": strap, "calendarBackDays": 83, "calendarAheadDays": 6,
        ])
        let programs = try XCTUnwrap(door["programs"] as? [[String: Any]])
        XCTAssertEqual(programs.first { $0["id"] as? String == "creatine" }?["active"] as? Bool, false)
        XCTAssertEqual(CoreV3TestSupport.shown(door).compactMap { $0["scheduleId"] as? String }, ["bpc_157"])

        // Journal counts only the taken doses of today until the day closes.
        let summary = try decode(AdherenceCalendarSnapshot.self, XCTUnwrap(door["adherenceSummary"]))
        XCTAssertEqual(summary.days.count, 90)
        let days = summary.days.filter { first <= $0.dayIso && $0.dayIso <= today }
        XCTAssertEqual(days.count, 28)
        XCTAssertEqual(days.last?.dueCount, 3)
        XCTAssertEqual(days.last?.takenCount, 2)
        XCTAssertEqual(days.reduce(0) { $0 + $1.takenCount }, 76)
        XCTAssertEqual(days.reduce(0) { $0 + ($1.dayIso == today ? $1.takenCount : $1.dueCount) }, 83)
        XCTAssertEqual(try XCTUnwrap(summary.adherence28dPct), 76.0 / 83.0 * 100, accuracy: 1e-9)
        XCTAssertEqual(summary.adherence7dPct, 100)

        let all = try await calendar([:])
        XCTAssertEqual(all.scope28d, AdherenceScopeWindow(taken: 76, due: 83, fromDay: first, toDay: today))
        XCTAssertEqual(all.days.map(\.dueCount), days.map(\.dueCount))
        XCTAssertEqual(all.days.map(\.takenCount), days.map(\.takenCount))
        let paused = try await calendar(["programId": "creatine"])
        XCTAssertEqual(paused.scope28d, AdherenceScopeWindow(taken: 15, due: 16, fromDay: first, toDay: today))
        XCTAssertTrue(paused.days.filter { $0.dayIso >= pause }.allSatisfy { $0.dueCount == 0 })
        let morning = try await calendar(["scheduleId": "morning_stack_rhodiola_rosea"])
        XCTAssertEqual(morning.scope28d, AdherenceScopeWindow(taken: 22, due: 24, fromDay: first, toDay: today))

        let current = try await slots()
        let before = current.filter { $0.scheduleId == "creatine" }
        XCTAssertEqual(before.count, 16)
        XCTAssertEqual(before.filter { $0.result == .taken }.count, 14)
        XCTAssertEqual(before.filter { $0.result == .takenLate }.map(\.dayIso), ["2026-12-03"])
        XCTAssertEqual(before.filter { $0.result == .missed }.map(\.dayIso), ["2026-12-09"])
        XCTAssertTrue(before.allSatisfy { $0.dayIso < pause })
        XCTAssertEqual(current.filter { $0.result == .comingUp }.map(\.scheduleId), ["bpc_157"])

        let changed = try await call("biohack.programWrite", ["op": "setProgramActive", "id": "creatine", "active": true])
        XCTAssertEqual(changed["changed"] as? Bool, true)
        let resumed = try await slots().filter { $0.scheduleId == "creatine" }
        XCTAssertEqual(resumed.filter { $0.dayIso < pause }, before)
        XCTAssertEqual(resumed.filter { $0.dayIso >= pause }.map(\.dayIso), [today])
        let after = try await calendar(["programId": "creatine"])
        XCTAssertEqual(after.days.filter { $0.dayIso >= pause && $0.dueCount > 0 }.map(\.dayIso), [today])
    }
}
