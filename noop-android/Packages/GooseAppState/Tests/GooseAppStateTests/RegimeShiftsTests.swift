import GooseAppState
import XCTest

final class RegimeShiftsTests: XCTestCase {
    func testStepReportsExactDayAndSegmentStatisticsAcrossMissingDays() throws {
        let values: [Float] = (0..<40).map { day in
            (day < 20 ? 58 : 70) + (day.isMultiple(of: 2) ? -1 : 1)
        }
        var withGaps = values
        withGaps.insert(.nan, at: 6)
        withGaps.insert(.infinity, at: 21)

        let shifts = RegimeShifts.detect(values: withGaps, metric: .hrv)
        XCTAssertEqual(shifts.map(\.dayIndex), [22])
        let shift = try XCTUnwrap(shifts.first)
        XCTAssertEqual(shift.metric, .hrv)
        XCTAssertEqual(shift.preMean, 58, accuracy: 1e-9)
        XCTAssertEqual(shift.postMean, 70, accuracy: 1e-9)
        XCTAssertEqual(shift.pooledSD, 1, accuracy: 1e-9)
        XCTAssertEqual(shift.snr, 12, accuracy: 1e-9)
    }

    func testStationaryAndMalformedInputsProduceNoShifts() {
        let noise: [Float] = [-0.125, 0.125, -0.25, 0.25, 0]
        let inputs: [[Float]] = [
            [],
            Array(repeating: 58, count: 90),
            (0..<90).map { 58 + noise[$0 % noise.count] },
            Array(repeating: [.nan, .infinity, -.infinity], count: 30).flatMap { $0 },
            Array(repeating: 58, count: 6) + [.nan] + Array(repeating: 70, count: 7),
            Array(repeating: 0, count: 15) + Array(repeating: 0.0000005, count: 15),
        ]
        for values in inputs {
            XCTAssertTrue(RegimeShifts.detect(values: values, metric: .hrv).isEmpty)
        }
    }

    func testNoiselessStepsHaveFiniteScoresAndRespectShiftLimit() throws {
        let values: [Float] = [58, 70, 46].flatMap { Array(repeating: $0, count: 15) }
        let shifts = RegimeShifts.detect(values: values, metric: .restingHr)
        XCTAssertEqual(shifts.map(\.dayIndex), [15, 30])
        XCTAssertEqual(shifts.map(\.metric), [.restingHr, .restingHr])
        for shift in shifts {
            XCTAssertEqual(shift.pooledSD, 0, accuracy: 1e-9)
            XCTAssertEqual(shift.snr, .greatestFiniteMagnitude)
        }
        XCTAssertEqual(RegimeShifts.detect(values: values, metric: .restingHr, maxShifts: 1), Array(shifts.prefix(1)))
        XCTAssertTrue(RegimeShifts.detect(values: values, metric: .restingHr, maxShifts: -1).isEmpty)
    }
}
