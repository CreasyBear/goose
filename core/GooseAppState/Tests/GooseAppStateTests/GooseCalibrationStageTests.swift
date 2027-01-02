import Foundation
import XCTest
import GooseAppState
import GooseBiohack
@testable import StrandAnalytics

/// The Swift half of the calibration contract; `GooseCalibrationStageTest.kt` asserts the same ladder and words.
final class GooseCalibrationStageTests: XCTestCase {
    private typealias Stage = GooseCalibrationStage
    private typealias Status = GooseCalibrationStatus

    func testThresholdsMatchBaselines() {
        XCTAssertEqual(Stage.seedNights, Baselines.minNightsSeed)
        XCTAssertEqual(Stage.refineNights, Baselines.earlyAdaptNights)
        XCTAssertEqual(Stage.trustNights, Baselines.minNightsTrust)
        XCTAssertEqual(Stage.vitalCarryDays, Baselines.vitalCarryDays)
        XCTAssertEqual(Stage.staleNights, Baselines.staleDays)
        XCTAssertEqual([Stage.seedNights, Stage.refineNights, Stage.trustNights, Stage.vitalCarryDays, Stage.staleNights],
                       [4, 8, 14, 7, 14])
    }

    /// The same in-range outlier moves a young baseline, then stops moving it at the refining boundary.
    func testRefiningStartsWhenHardOutlierRejectionBegins() {
        func updated(after nights: Int) -> BaselineState {
            let state = BaselineState(baseline: 4, spread: 0.08, nValid: nights, nightsSinceUpdate: 0, status: .provisional)
            return Baselines.update(state, value: 3, cfg: Baselines.hrvLnCfg)
        }
        XCTAssertEqual(Stage.resolve(validNights: 7), .provisional)
        XCTAssertLessThan(updated(after: 7).baseline, 4)
        XCTAssertEqual(Stage.resolve(validNights: 8), .refining)
        XCTAssertEqual(updated(after: 8).baseline, 4)
    }

    func testTheLadder() {
        let ladder: [(Int, Stage)] = [(-2, .day0Empty), (0, .day0Empty), (1, .seeding), (3, .seeding), (4, .provisional),
                                      (7, .provisional), (8, .refining), (13, .refining), (14, .calibrated), (400, .calibrated)]
        for (nights, stage) in ladder {
            XCTAssertEqual(Stage.resolve(validNights: nights), stage, "\(nights) nights")
            XCTAssertEqual(Stage.resolve(validNights: nights, nightsSinceUpdate: 14), stage, "14 nights without one is not yet stale")
        }
        for nights in [4, 7, 8, 13, 14, 400] {
            XCTAssertEqual(Stage.resolve(validNights: nights, nightsSinceUpdate: 15), .stale, "\(nights) nights")
        }
        for nights in [0, 1, 3] {
            XCTAssertNotEqual(Stage.resolve(validNights: nights, nightsSinceUpdate: 400), .stale, "an unusable baseline cannot go stale")
        }
    }

    /// The stage splits the provisional band and names zero nights separately.
    func testEveryStageRefinesTheBaselineStatus() {
        for nights in 0...40 {
            for since in 0...40 {
                let status = Baselines.computeStatus(nValid: nights, nightsSinceUpdate: since)
                let stage = Stage.resolve(validNights: nights, nightsSinceUpdate: since)
                let expected: BaselineStatus = switch stage {
                case .day0Empty, .seeding: .calibrating
                case .provisional, .refining: .provisional
                case .calibrated: .trusted
                case .stale: .stale
                }
                XCTAssertEqual(expected, status, "\(nights) nights, \(since) since")
                let usable = status == .provisional || status == .trusted
                XCTAssertEqual(stage.canShowRecoveryPct, usable, "\(nights) nights, \(since) since")
            }
        }
    }

    /// Negative control: three valid nights never show a Recovery, whatever the scorer returned; the fourth does.
    func testThreeNightsSuppressRecovery() {
        let three = Status(validNights: 3)
        XCTAssertEqual(three.stage, .seeding)
        XCTAssertFalse(three.canShowRecoveryPct)
        XCTAssertNil(three.displayedRecoveryPct(64))
        XCTAssertEqual(three.nightsUntilRecovery, 1)
        for nights in 0..<4 {
            XCTAssertFalse(Status(validNights: nights).canShowRecoveryPct, "\(nights) nights")
            XCTAssertNil(Status(validNights: nights).displayedRecoveryPct(99), "\(nights) nights")
        }
        let four = Status(validNights: 4)
        XCTAssertTrue(four.canShowRecoveryPct)
        XCTAssertEqual(four.displayedRecoveryPct(64), 64)
        XCTAssertNil(four.displayedRecoveryPct(.nan))
        XCTAssertNil(four.displayedRecoveryPct(nil))
        let stale = Status(validNights: 30, nightsSinceUpdate: 15)
        XCTAssertFalse(stale.canShowRecoveryPct)
        XCTAssertNil(stale.displayedRecoveryPct(64))
    }

    func testProgressWordsAreFactual() {
        let lines: [(Status, String)] = [
            (Status(validNights: 0), "No nights yet · Recovery needs 4 nights"),
            (Status(validNights: 2), "Night 2 of 4 · Calibrating HRV & RHR"),
            (Status(validNights: 5), "Night 5 of 14 · Provisional baseline"),
            (Status(validNights: 9), "Night 9 of 14 · Refining baseline"),
            (Status(validNights: 37), "Baseline calibrated · 37 nights"),
            (Status(validNights: 37, nightsSinceUpdate: 16), "Baseline stale · No valid night in 16 nights"),
        ]
        XCTAssertEqual(Set(lines.map(\.0.stage)), Set(Stage.allCases))
        for (status, line) in lines {
            XCTAssertEqual(status.progressDescriptor, line)
            XCTAssertEqual(TwinStateReadout.violations(in: line), [], line)
        }
        XCTAssertEqual(TwinStateReadout.violations(in: "Night 2 of 4 · Great start!"), [.cheerleading], "the word check is live")
    }

    func testVitalsCarrySevenDays() {
        let points = [(day: "2026-11-01", value: 52)]
        XCTAssertEqual(Baselines.freshestCarried(points, todayKey: "2026-11-08")?.value, 52)
        XCTAssertNil(Baselines.freshestCarried(points, todayKey: "2026-11-09"))
        XCTAssertTrue(Status(validNights: 5, nightsSinceUpdate: 7).canCarryVitals)
        XCTAssertFalse(Status(validNights: 5, nightsSinceUpdate: 8).canCarryVitals)
        XCTAssertFalse(Status(validNights: 0).canCarryVitals)
    }

    func testCountsAreReadAsNonNegativeAndRoundTrip() throws {
        let status = Status(validNights: -4, nightsSinceUpdate: -1)
        XCTAssertEqual(status, Status(validNights: 0))
        XCTAssertEqual(status.stage, .day0Empty)
        let data = try JSONEncoder().encode(Status(validNights: 9, nightsSinceUpdate: 2))
        XCTAssertEqual(try JSONDecoder().decode(Status.self, from: data), Status(validNights: 9, nightsSinceUpdate: 2))
        XCTAssertEqual(Stage.allCases.map(\.rawValue), ["DAY0_EMPTY", "SEEDING", "PROVISIONAL", "REFINING", "CALIBRATED", "STALE"])
    }

    func testTwinReadout() {
        let signals = TwinStateReadout.Signals(heartRateBpm: 58, restingHrBpm: 52, sleepMinutes: 462, caffeineActiveMg: 142)
        func text(_ status: Status, past: Bool = false, _ state: TwinStateId = .idlePerch) -> String {
            status.twinReadout(isPastDay: past, liveState: state, signals: signals).text
        }
        XCTAssertEqual(text(Status(validNights: 9), past: true, .caffeinePeak), "Past day · Resting HR 52 · Sleep 7h 42m")
        XCTAssertEqual(text(Status(validNights: 0)), "No data yet · Connect a source")
        XCTAssertEqual(text(Status(validNights: 2), .caffeinePeak), "Calibrating · Night 2 of 4")
        XCTAssertEqual(text(Status(validNights: 3)), "Calibrating · Night 3 of 4")
        XCTAssertEqual(text(Status(validNights: 20, nightsSinceUpdate: 16)), "Baseline stale · No valid night in 16 nights")
        XCTAssertEqual(text(Status(validNights: 4)), "Calm baseline · HR 58 · Sleep 7h 42m")
        XCTAssertEqual(text(Status(validNights: 4), .caffeinePeak), "Caffeine peak · 142 mg active · HR 58")
        XCTAssertEqual(Status(validNights: 4).twinReadout(isPastDay: false, liveState: .idlePerch), .live(.idlePerch))
    }
}
