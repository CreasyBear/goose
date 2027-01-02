import XCTest
import StrandAnalytics

/// The rule for a start and an end that the user gave. What the store holds is tried in `CoreRecordOpsTests`.
final class SleepEditGuardTests: XCTestCase {
    private func time(_ text: String) -> Int {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.timeZone = TimeZone(identifier: "UTC")
        format.dateFormat = "yyyy-MM-dd HH:mm"
        return Int(format.date(from: text)!.timeIntervalSince1970)
    }

    private func check(_ kind: TimeWindowKind, _ start: String, _ end: String, now: String = "2026-07-18 20:00",
                       stored: [StoredWindow] = []) -> TimeWindowAnswer {
        SleepEditGuard.check(kind, start: time(start), end: time(end), now: time(now), stored: stored)
    }

    private func stored(_ kind: TimeWindowKind, _ start: String, _ end: String) -> StoredWindow {
        StoredWindow(kind: kind, id: "strap:\(time(start))", start: time(start), end: time(end))
    }

    func testAnImpossibleWindowIsRefusedAndNeverCut() {
        for kind in [TimeWindowKind.night, .nap, .workout] {
            XCTAssertEqual(check(kind, "2026-07-18 14:00", "2026-07-18 14:00"), .endNotAfterStart)
            XCTAssertEqual(check(kind, "2026-07-18 15:00", "2026-07-18 14:00"), .endNotAfterStart)
            XCTAssertEqual(check(kind, "2026-07-18 19:00", "2026-07-18 20:01"), .endsInFuture)
            XCTAssertEqual(check(kind, "2026-07-18 19:00", "2026-07-18 20:00"), .ok)
            guard case .tooLong = check(kind, "2026-07-16 23:00", "2026-07-18 07:00") else {
                return XCTFail("a night with a wrong date is refused")
            }
        }
    }

    func testASleepIsRefusedOverAnotherSleepAndTheAnswerNamesIt() {
        let night = stored(.night, "2026-07-17 23:00", "2026-07-18 07:00")
        let nap = stored(.nap, "2026-07-18 14:00", "2026-07-18 14:30")
        let run = stored(.workout, "2026-07-18 14:00", "2026-07-18 15:00")
        XCTAssertEqual(check(.nap, "2026-07-18 06:30", "2026-07-18 14:10", stored: [nap, night]), .overlapsSleep(night))
        XCTAssertEqual(check(.night, "2026-07-18 14:15", "2026-07-18 15:00", stored: [nap, night]), .overlapsSleep(nap))
        XCTAssertEqual(check(.nap, "2026-07-18 07:00", "2026-07-18 14:00", stored: [nap, night, run]), .ok,
                       "touching is not overlapping")
        XCTAssertEqual(check(.nap, "2026-07-18 14:30", "2026-07-18 15:00", stored: [nap, run]), .ok)
    }

    func testAWorkoutOverAnotherWorkoutIsAQuestion() {
        let night = stored(.night, "2026-07-17 23:00", "2026-07-18 07:00")
        let run = stored(.workout, "2026-07-18 06:00", "2026-07-18 07:30")
        XCTAssertEqual(check(.workout, "2026-07-18 07:00", "2026-07-18 08:00", stored: [night, run]), .askOverlap(run))
        XCTAssertEqual(check(.workout, "2026-07-18 07:30", "2026-07-18 08:00", stored: [night, run]), .ok)
    }
}
