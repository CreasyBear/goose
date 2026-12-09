import XCTest
import StrandAnalytics
import StrandCore
import WhoopStore
@testable import NoopCore

/// R4 lane 8: the per-day sleep-debt series is the ledger run with each day's own need (NUMBERS-AGREE item 5).
/// The same-instant burn test was removed: two calls at one `now` agree by construction, so it could not fail.
@MainActor
final class CoreNumbersAgreeTests: XCTestCase {
    // Item 5 (lane 0 review): each day's balance uses that day's own need, so a past day keeps what the ledger said then.
    func testDayBalancesUseEachDaysOwnNeedAndEndOnTheHeadline() {
        let series: [(day: String, totalSleepMin: Double?)] = (1...5).map { (day: "2026-12-0\($0)", totalSleepMin: 420.0) }
        let need: (String) -> Double = { $0 == "2026-12-05" ? 9.0 : 8.0 } // the need rose on the last day only
        let byDay = CoreSleepDebt.balancesByDay(series: series, needHoursForDay: need)
        XCTAssertEqual(byDay.map(\.day), series.map(\.day))
        // Days before the change equal a ledger that always used 8 h.
        let flat = CoreSleepDebt.balancesByDay(series: series, needHoursForDay: { _ in 8.0 })
        for i in 0..<4 { XCTAssertEqual(byDay[i].balanceMin, flat[i].balanceMin, accuracy: 1e-9, byDay[i].day) }
        // The last day is the headline ledger run with the newest need.
        let headline = SleepDebt.ledger(series: series, needHours: 9.0)
        XCTAssertEqual(byDay.last?.balanceMin ?? .nan, headline.balanceMin, accuracy: 1e-9)
        XCTAssertNotEqual(byDay[4].balanceMin, flat[4].balanceMin, "the changed need must show on the day it changed")
    }
}
