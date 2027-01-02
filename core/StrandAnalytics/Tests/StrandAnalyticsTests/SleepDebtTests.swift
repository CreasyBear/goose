import XCTest
@testable import StrandAnalytics

final class SleepDebtTests: XCTestCase {

    /// `slept` minutes on each day of June 2026 from the 1st on.
    private func june(_ slept: [Double?]) -> [(day: String, totalSleepMin: Double?)] {
        slept.enumerated().map { (day: String(format: "2026-06-%02d", $0.offset + 1), totalSleepMin: $0.element) }
    }

    /// Seven nights at need (8 h = 480 min) → zero balance, seven counted nights.
    func testOnTargetNetsToZero() {
        let l = SleepDebt.ledger(series: june(Array(repeating: 480, count: 7)), needHours: 8.0)
        XCTAssertEqual(l.balanceMin, 0.0)
        XCTAssertEqual(l.nightCount, 7)
        XCTAssertFalse(l.isDebt)
        XCTAssertEqual(l.needMin, 480.0, accuracy: 1e-9)
    }

    /// Debt carries forward as part of the following night's need; a night that meets
    /// that complete need clears it instead of producing a positive surplus.
    func testDebtRecursAndMeetingNeedClearsIt() {
        // −120, then base 480 + prior debt 66, then a raw bar of +60.
        let l = SleepDebt.ledger(series: june([480, 480, 480, 480, 360, 546, 540]), needHours: 8.0)
        XCTAssertEqual(l.balanceMin, 0.0)
        XCTAssertFalse(l.isDebt)
        XCTAssertEqual(l.nights.map(\.deltaMin).suffix(3), [-120, 66, 60])
    }

    /// A night with no data is not a night slept and pays nothing back: the debt stands as it was, and the next night
    /// goes on from it.
    func testANightWithoutDataChangesNothing() throws {
        let short = june(Array(repeating: 320, count: 10))
        let before = try XCTUnwrap(SleepDebt.ledger(series: short, needHours: 8).balanceMin)
        XCTAssertLessThan(before, -180)
        for day in ["2026-06-11", "2026-06-12"] {
            let gap = SleepDebt.ledger(series: short, needHours: 8, through: day)
            XCTAssertEqual(gap.balanceMin, before)
            XCTAssertEqual(gap.nightCount, 10)
            XCTAssertEqual(gap.nightsWithoutData, 4)
        }
        let after = SleepDebt.ledger(series: short + [("2026-06-11", nil), ("2026-06-12", 0), ("2026-06-13", 420)], needHours: 8)
        XCTAssertEqual(after.balanceMin, SleepDebt.round1(-0.55 * (60 - before)), "0.55 of what was missing, as after any night")
        XCTAssertEqual(after.nights.last?.day, "2026-06-13")
    }

    /// The window is 14 nights of the calendar. Older ones fall out of it, with data or without.
    func testTheWindowIsFourteenNightsOfTheCalendar() {
        let l = SleepDebt.ledger(series: june(Array(repeating: 420, count: 16)), needHours: 8.0)
        XCTAssertEqual(l.nightCount, 14)
        XCTAssertEqual(l.balanceMin, -73.3)
        XCTAssertEqual([l.firstDay, l.lastDay], ["2026-06-03", "2026-06-16"])
        let later = SleepDebt.ledger(series: june(Array(repeating: 420, count: 16)), needHours: 8.0, through: "2026-06-20")
        XCTAssertEqual(later.nights.first?.day, "2026-06-07")
        XCTAssertEqual([later.nightCount, later.nightsWithoutData], [10, 4])
    }

    /// Below seven nights there is no figure, and it says how many there are. Sixty days after the last night there is
    /// nothing left to count.
    func testTooFewNightsHaveNoBalance() {
        let ten = june(Array(repeating: 420, count: 10))
        for (nights, missing) in [(0, SleepDebtLedger.Missing.noNights), (1, .tooFewNights), (6, .tooFewNights)] {
            let l = SleepDebt.ledger(series: Array(ten.prefix(nights)), needHours: 8, through: "2026-06-10")
            XCTAssertNil(l.balanceMin)
            XCTAssertNil(l.magnitudeMin)
            XCTAssertFalse(l.isDebt)
            XCTAssertEqual(l.missing, missing)
            XCTAssertEqual([l.nightCount, l.nightsWithoutData], [nights, 14 - nights])
        }
        XCTAssertNotNil(SleepDebt.ledger(series: Array(ten.prefix(7)), needHours: 8, through: "2026-06-10").balanceMin)
        let late = SleepDebt.ledger(series: ten, needHours: 8, through: "2026-08-09")
        XCTAssertNil(late.balanceMin)
        XCTAssertEqual(late.missing, .noNights)
    }

    /// Main sleep remains the canonical nightly figure, while a separately-recorded nap
    /// contributes its asleep minutes when the caller prepares the debt series.
    func testNapMinutesAddDebtRepaymentCredit() throws {
        let credited = try XCTUnwrap(SleepDebt.creditedSleepMin(mainSleepMin: 392, napSleepMin: 48))
        XCTAssertEqual(credited, 440, accuracy: 1e-9)
        let l = SleepDebt.ledger(series: june([480, 480, 480, 480, 480, 480, credited]), needHours: 8.0)
        XCTAssertEqual(l.balanceMin, -22)
    }

    func testNapCreditRequiresMainSleepAndIgnoresNegativeNapMinutes() {
        XCTAssertNil(SleepDebt.creditedSleepMin(mainSleepMin: nil, napSleepMin: 48))
        XCTAssertNil(SleepDebt.creditedSleepMin(mainSleepMin: 0, napSleepMin: 48))
        XCTAssertEqual(SleepDebt.creditedSleepMin(mainSleepMin: 392, napSleepMin: -10), 392.0)
    }

    func testDebtBelowTenMinutesClearsButExactlyTenRemains() {
        let atNeed: [Double?] = Array(repeating: 480, count: 6)
        XCTAssertEqual(SleepDebt.onTargetBandMin, 10, accuracy: 1e-9)
        // 18 min shortfall × 0.55 = 9.9 min -> cleared.
        XCTAssertEqual(SleepDebt.ledger(series: june(atNeed + [462]), needHours: 8).balanceMin, 0)
        // A deliberately exact 10 min calculated debt remains debt.
        XCTAssertEqual(SleepDebt.ledger(series: june(atNeed + [480.0 - (10.0 / 0.55)]), needHours: 8).balanceMin, -10)
    }

    func testSurplusNeverCreatesPositiveBalanceAndRawBarsStayUnchanged() {
        let l = SleepDebt.ledger(series: june([480, 480, 480, 480, 480, 600, 420]), needHours: 8)
        XCTAssertEqual(l.balanceMin, -33)
        XCTAssertEqual(l.nights.map(\.deltaMin).suffix(2), [120, -60])
    }

    /// An imported debt stays as it came, also on a day without enough nights, and is no part of the app's own sum.
    func testAnImportedDebtIsVerbatimAndTooFewNightsHaveNoValue() throws {
        let nights = june(Array(repeating: 420, count: 9))
        let values = SleepDebt.debtSeries(series: nights + [("2026-06-10-imported-only", nil)], needHours: 8,
                                          importedDebtMin: ["2026-06-02": 61.25, "2026-06-10-imported-only": 91.25])
        XCTAssertEqual(values.map { $0.day }, ["2026-06-02", "2026-06-07", "2026-06-08", "2026-06-09", "2026-06-10-imported-only"])
        XCTAssertEqual(values.first?.value, 61.25)
        XCTAssertEqual(values.last?.value, 91.25)
        XCTAssertEqual(values[3].value, SleepDebt.ledger(series: nights, needHours: 8).magnitudeMin)
    }

    func testDebtSeriesKeepsFullHistoryWithPerDayTrailingLedgerParity() {
        let input = june((1...16).map { 390 + Double($0) })
        let values = SleepDebt.debtSeries(series: input, needHours: 8, window: 14)
        XCTAssertEqual(values.map { $0.day }, input.dropFirst(6).map { $0.day })
        for (index, value) in values.enumerated() {
            XCTAssertEqual(value.value, SleepDebt.ledger(series: Array(input.prefix(index + 7)), needHours: 8).magnitudeMin,
                           "per-day parity at \(value.day)")
        }
    }

    /// round1 is exercised on the directly-constructed value too, so the rounding mode is
    /// pinned independent of the (slept − need) arithmetic path, both signs + a non-tie.
    func testRound1HalfTiesAwayFromZero() {
        XCTAssertEqual(SleepDebt.round1(-0.05), -0.1, accuracy: 1e-9)
        XCTAssertEqual(SleepDebt.round1(0.05), 0.1, accuracy: 1e-9)
        XCTAssertEqual(SleepDebt.round1(-0.04), 0.0, accuracy: 1e-9)
        XCTAssertEqual(SleepDebt.round1(-0.25), -0.3, accuracy: 1e-9)
    }
}
