import XCTest
@testable import StrandAnalytics
import WhoopProtocol

/// A rescored workout is worked out against the wearer's MEASURED resting heart rate, as its day is (#950). No rate
/// stands in for a missing one: without a measured night the workout has its heart rate, and no strain and no energy.
final class ManualWorkoutRescoreRestingHrTests: XCTestCase {

    private let profile = UserProfile(weightKg: 70, heightCm: 175, age: 35, sex: "male")
    private let hrMax = 190.0

    /// An hour at 148 bpm, 30 s cadence.
    private func window() -> [HRSample] {
        (0..<120).map { HRSample(ts: $0 * 30, bpm: 148) }
    }

    /// 148 bpm is 71.0% of the reserve at a resting rate of 45 and 67.7% at 60, so the fitter wearer worked harder.
    func testALowerMeasuredRestingRateScoresTheSameBeatsHigher() throws {
        let strains = try [60.0, 45.0].map { resting in
            try XCTUnwrap(ManualWorkoutRescore.scored(windowSamples: window(), profile: profile, hrMax: hrMax,
                                                      restingHR: resting)?.strain)
        }
        XCTAssertGreaterThan(strains[1], strains[0])
    }

    func testAWorkoutWithoutAMeasuredRestingRateHasNoStrain() throws {
        let scored = try XCTUnwrap(ManualWorkoutRescore.scored(windowSamples: window(), profile: profile, hrMax: hrMax))
        XCTAssertNil(scored.strain)
        XCTAssertEqual(scored.avgHr, 148)
        XCTAssertEqual(scored.maxHr, 148)
        XCTAssertNil(scored.kcal, "heart rate alone cannot price it, and the table is no record of it")
    }

    /// The resting HR reaches the calories model too: with an aerobic ceiling the session is priced on
    /// the heart-rate reserve, so a lower measured resting rate reads the same beats as a larger share
    /// of it.
    func testCaloriesSeeTheMeasuredRestingThroughTheReserve() throws {
        let warmup = (0..<40).map { HRSample(ts: $0 * 30, bpm: 95) }
        let mixed = warmup + (40..<160).map { HRSample(ts: $0 * 30, bpm: 148) }
        func kcal(resting: Double) throws -> Double {
            try XCTUnwrap(ManualWorkoutRescore.scored(windowSamples: mixed, profile: profile, hrMax: hrMax,
                                                      restingHR: resting, peakMET: 10)?.kcal)
        }
        XCTAssertGreaterThan(try kcal(resting: 45), try kcal(resting: 60))
    }
}
