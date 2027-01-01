import XCTest
@testable import StrandAnalytics
import WhoopProtocol

/// The Steps test mode's trace of the WHOOP-4 calibration, which reuses StepsEstimateEngine.calibrate verbatim.
/// Twin of the Android StepsEstimateEngineTraceTest. No em-dashes.
final class StepsEstimateEngineTraceTests: XCTestCase {

    // MARK: - WHOOP-4 calibration trace

    func testCalibrationTraceReusesCalibrateVerbatim() {
        let points = [
            StepsEstimateEngine.CalibrationPoint(motion: 100, steps: 1_000),
            StepsEstimateEngine.CalibrationPoint(motion: 200, steps: 2_000),
            StepsEstimateEngine.CalibrationPoint(motion: 300, steps: 3_000),
        ]
        let cal = StepsEstimateEngine.calibrate(points)!
        let lines = StepsEstimateEngine.calibrationTrace(points: points)
        let fitLine = lines.first { $0.hasPrefix("stepsCal fit ") }
        XCTAssertNotNil(fitLine)
        // The reported coefficient must equal calibrate(...)'s, rounded to 2dp.
        let k2 = (cal.coefficient * 100).rounded() / 100
        XCTAssertTrue(fitLine!.contains("k=\(k2)"), fitLine!)
        XCTAssertTrue(fitLine!.contains("sampleDays=\(cal.sampleDays)"))
        XCTAssertTrue(fitLine!.contains("manual=false"))
        // One point line per usable day.
        XCTAssertEqual(lines.filter { $0.hasPrefix("stepsCal point ") }.count, 3)
        XCTAssertFalse(lines.contains { $0.contains("\u{2014}") })
    }

    func testCalibrationTraceNamesWithheldReason() {
        // Two usable days < minCalibrationDays (3), no manual override: withheld with needsMoreDays.
        let points = [
            StepsEstimateEngine.CalibrationPoint(motion: 100, steps: 1_000),
            StepsEstimateEngine.CalibrationPoint(motion: 200, steps: 2_000),
        ]
        XCTAssertNil(StepsEstimateEngine.calibrate(points))
        let lines = StepsEstimateEngine.calibrationTrace(points: points)
        let withheld = lines.first { $0.contains("stepsCal withheld ") }
        XCTAssertNotNil(withheld)
        XCTAssertTrue(withheld!.contains("reason=needsMoreDays"))
        XCTAssertTrue(withheld!.contains("have=2"))
        XCTAssertTrue(withheld!.contains("need=3"))
    }

    func testManualOverrideTraceReportsManual() {
        let points = [StepsEstimateEngine.CalibrationPoint(motion: 100, steps: 1_000)]
        let lines = StepsEstimateEngine.calibrationTrace(points: points, manualOverride: 9.5)
        let fitLine = lines.first { $0.hasPrefix("stepsCal fit ") }
        XCTAssertNotNil(fitLine)
        XCTAssertTrue(fitLine!.contains("manual=true"))
        XCTAssertTrue(fitLine!.contains("k=9.5"))
        XCTAssertTrue(fitLine!.contains("sampleDays=1"))
        XCTAssertTrue(fitLine!.contains("(user-set k)"))
        XCTAssertFalse(fitLine!.contains("motion-weighted median"))
    }

    func testManualOverrideTraceUsesTheSingleUsablePointAndUserSetSource() {
        let points = [
            StepsEstimateEngine.CalibrationPoint(motion: 0.5, steps: 500),
            StepsEstimateEngine.CalibrationPoint(motion: 10, steps: 0),
            StepsEstimateEngine.CalibrationPoint(motion: 10, steps: 1_000),
        ]

        XCTAssertEqual(
            StepsEstimateEngine.calibrationTrace(points: points, manualOverride: 9.5),
            [
                "stepsCal point motion=10.0 phoneRef=1000 ratio=100.0 (steps/motion votes weighted by motion)",
                "stepsCal fit k=9.5 sampleDays=1 confidence=1.0 manual=true (user-set k)",
            ]
        )
    }

    // MARK: - Readout parsers

    func testStepsReadoutParsesScaledSteps() {
        let tail = ["[steps] stepsRaw total rawTicks=120 ticksPerStep=1.0 scaledSteps=120 (steps_est for the day)"]
        XCTAssertEqual(StepsReadout.stepsToday(taggedTail: tail), 120)
    }

    func testStepsReadoutParsesEstimateLine() {
        let tail = ["[steps] stepsEst day=2026-01-02 steps=8421 motion=4123.5 (motion-volume estimate)"]
        XCTAssertEqual(StepsReadout.stepsToday(taggedTail: tail), 8421)
    }

    func testCalibrationStateReadoutParsesFitAndWithheld() {
        let fit = ["[steps] stepsCal fit k=10.0 sampleDays=5 confidence=0.8 manual=false (k = motion-weighted median of steps/motion)"]
        XCTAssertEqual(StepsReadout.calibrationState(taggedTail: fit), "k=10.0 sampleDays=5 confidence=0.8 manual=false")
        let withheld = ["[steps] stepsCal withheld reason=needsMoreDays have=2 need=3 (no usable auto-fit and no manual k)"]
        XCTAssertEqual(StepsReadout.calibrationState(taggedTail: withheld), "not calibrated (needsMoreDays have=2 need=3)")
    }
}
