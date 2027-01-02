import StrandAnalytics
import XCTest

/// A usual day's burn on both phones (`EnergyUsualDay`): the median of 14 measured days, else the formula, never one day.
final class EnergyUsualDayTests: XCTestCase {
    private func usual(measured: Int, guessed: Int = 0, formula: Double? = 2_250) -> EnergyUsualDay {
        let days = (0..<measured + guessed).map { i in
            BurnDay(day: String(format: "2026-11-%02d", i + 1), totalKcal: i < measured ? 2_000 + Double(i) * 10 : 5_000,
                    source: i < measured ? .strapWornTime : .stepsEstimate, coverage: 0.9)
        }
        return EnergyUsualDay(days: days, windowDays: 30, formulaKcal: formula)
    }

    func testFourteenMeasuredDaysGiveTheirMedian() {
        let enough = usual(measured: 14, guessed: 10)
        XCTAssertEqual(enough.kcal, 2_065, "between the seventh and the eighth; the guessed days are not in it")
        XCTAssertEqual(enough.basis, .measured)
        XCTAssertEqual([enough.measuredDays, enough.neededDays], [14, 14])
    }

    func testFewerDaysGiveTheFormulaAndNeverOneDay() {
        for few in [usual(measured: 13, guessed: 10), usual(measured: 1), usual(measured: 0)] {
            XCTAssertEqual(few.kcal, 2_250)
            XCTAssertEqual(few.basis, .formula)
        }
        let nothing = usual(measured: 13, formula: nil)
        XCTAssertNil(nothing.kcal)
        XCTAssertNil(nothing.basis)
        XCTAssertEqual(nothing.measuredDays, 13)
    }
}
