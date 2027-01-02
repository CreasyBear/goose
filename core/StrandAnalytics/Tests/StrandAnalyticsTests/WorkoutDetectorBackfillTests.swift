import XCTest
@testable import StrandAnalytics
import WhoopStore

/// #510: a detected bout's own computed avgHR/calories/maxHR/strain must fill ONLY the fields a
/// colliding real (manual/imported) workout is missing — never override anything already present.
/// Regression for the report where manually-entered workouts silently showed no HR/calories even
/// though the detector had already computed a valid average for that exact window.
final class WorkoutDetectorBackfillTests: XCTestCase {

    private func manualRow(avgHr: Int? = nil, maxHr: Int? = nil, energyKcal: Double? = nil,
                           strain: Double? = nil, steps: Int? = 4_200) -> WorkoutRow {
        WorkoutRow(startTs: 1_000, endTs: 1_600, sport: "Running", source: "manual",
                   durationS: 600, energyKcal: energyKcal, avgHr: avgHr, maxHr: maxHr,
                   strain: strain, distanceM: nil, zonesJSON: nil, notes: nil, steps: steps)
    }

    private func bout(_ start: Int = 1_000, _ end: Int = 1_600, coverage: Double = 100) -> ExerciseSession {
        ExerciseSession(start: start, end: end, avgHR: 150, peakHR: 170, strain: 9.5, durationS: Double(end - start), zoneTimePct: [:],
                        avgHRRPct: nil, hrmax: 190, hrmaxSource: "caller", caloriesKcal: 80, caloriesKJ: nil, hrCoveragePct: coverage)
    }

    func testFillsAllMissingFieldsAndPreservesSteps() {
        let real = manualRow()
        let filled = WorkoutDetector.backfillWorkout(real, from: bout())
        XCTAssertEqual(filled.avgHr, 150)
        XCTAssertEqual(filled.maxHr, 170)
        XCTAssertEqual(filled.energyKcal, 80.0)
        XCTAssertEqual(filled.strain, 9.5)
        XCTAssertEqual(filled.steps, 4_200, "stored per-session steps must survive backfill")
        // The rest of the row is carried over untouched.
        XCTAssertEqual(filled.startTs, real.startTs)
        XCTAssertEqual(filled.sport, real.sport)
        XCTAssertEqual(filled.source, real.source)
    }

    func testNeverOverridesFieldsAlreadyPresent() {
        // The user typed an Avg HR and calories by hand; only maxHr/strain are missing.
        let real = manualRow(avgHr: 140, maxHr: nil, energyKcal: 50.0, strain: nil)
        let filled = WorkoutDetector.backfillWorkout(real, from: bout())
        XCTAssertEqual(filled.avgHr, 140, "a user-typed value must never be overwritten")
        XCTAssertEqual(filled.energyKcal, 50.0, "a user-typed value must never be overwritten")
        XCTAssertNil(filled.maxHr, "a measured peak beside a typed average would make the average look measured, and it could go")
        XCTAssertEqual(filled.strain, 9.5, "a missing field must still be filled")
    }

    /// The figures are the bout's own. They are the workout's when the bout's readings cover enough of the workout, not of the bout.
    func testAShortBoutIsNoAverageOfALongWorkout() {
        let long = WorkoutRow(startTs: 1_000, endTs: 4_600, sport: "Running", source: "manual", durationS: 3_600, energyKcal: nil,
                              avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
        let part = WorkoutDetector.backfillWorkout(long, from: bout(1_000, 1_900))
        XCTAssertNil(part.avgHr)
        XCTAssertNil(part.maxHr)
        XCTAssertNil(part.energyKcal)
        XCTAssertEqual(part.strain, 9.5, "the load of a part is a part of the load")
        XCTAssertEqual(WorkoutDetector.backfillWorkout(long, from: bout(1_000, 3_700)).avgHr, 150, "three quarters of it")
        XCTAssertNil(WorkoutDetector.backfillWorkout(long, from: bout(1_000, 3_700, coverage: 80)).avgHr, "and with readings in them")
        XCTAssertEqual(WorkoutDetector.backfillWorkout(long, from: bout(4_599, 8_000)), long, "one second in common is another activity")
    }

    func testRowWithStepsAndEverythingAlreadyPresentIsUnchanged() {
        let real = manualRow(avgHr: 140, maxHr: 160, energyKcal: 50.0, strain: 8.0)
        let filled = WorkoutDetector.backfillWorkout(real, from: bout())
        XCTAssertEqual(filled, real, "nothing to fill -> byte-identical row, so the caller can skip the write")
    }
}
