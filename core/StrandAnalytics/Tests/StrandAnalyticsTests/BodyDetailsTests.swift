import XCTest
import WhoopProtocol
@testable import StrandAnalytics

/// One body for the whole app (K069). A detail nobody entered is missing; only energy burned may stand on an assumed
/// one, and it names every detail it assumed.
final class BodyDetailsTests: XCTestCase {

    func testZeroAndEmptyMeanNotEntered() throws {
        let blank = BodyDetails(weightKg: 0, heightCm: -1, ageYears: 0, sex: "  ", maxHeartRate: 0)
        XCTAssertEqual(blank, BodyDetails())
        XCTAssertEqual(blank.missing, [.weight, .height, .birthDate, .sex])
        let stored = Data(#"{"weightKg":0,"heightCm":181,"ageYears":0,"sex":""}"#.utf8)
        XCTAssertEqual(try JSONDecoder().decode(BodyDetails.self, from: stored), BodyDetails(heightCm: 181))
        XCTAssertEqual(BodyDetails(weightKg: 82, ageYears: 41).missing, [.height, .sex])
    }

    /// The assumed body reaches energy and says so; the details themselves stay as they were.
    func testEnergyNamesWhatItAssumedAndKeepsWhatItWasGiven() {
        let nobody = BodyDetails().forEnergy(basalFormula: .mifflinStJeor, maxHR: nil)
        XCTAssertEqual(nobody.assumed, [.weight, .height, .birthDate])
        XCTAssertNil(nobody.profile.maxHR, "an assumed age is not a maximum heart rate")
        XCTAssertNotNil(Calories.bmrKcalPerDay(profile: nobody.profile))

        let known = BodyDetails(weightKg: 82, heightCm: 181, ageYears: 41, sex: "female", maxHeartRate: 183)
            .forEnergy(basalFormula: .mifflinStJeor, maxHR: nil)
        XCTAssertTrue(known.assumed.isEmpty)
        XCTAssertEqual(known.profile, UserProfile(weightKg: 82, heightCm: 181, age: 41, sex: "female", maxHR: 183,
                                                  basalFormula: .mifflinStJeor))
        // No sex is not a gap energy fills: the formulas have a neutral form.
        XCTAssertTrue(BodyDetails(weightKg: 82, heightCm: 181, ageYears: 41)
            .forEnergy(basalFormula: .mifflinStJeor, maxHR: nil).assumed.isEmpty)
    }

    /// A worn day of a person who entered nothing: energy is given, strain, bouts and the bout count are not. The
    /// age that energy assumed must not come back as a maximum heart rate.
    func testAWornDayWithoutABodyHasEnergyAndNoStrain() {
        let start = 1_790_294_400
        let hr = (0..<7_200).map { HRSample(ts: start + $0, bpm: $0 < 3_600 ? 70 : 150) }
        let gravity = (0..<7_200).map { GravitySample(ts: start + $0, x: $0 % 2 == 0 ? 0 : 0.6, y: 0, z: 1) }
        let day = AnalyticsEngine.dayString(start, offsetSec: 0)
        func analyse(_ body: BodyDetails) -> AnalyticsEngine.DayResult {
            AnalyticsEngine.analyzeDay(
                day: day, hr: hr, gravity: gravity, profile: body.forEnergy(basalFormula: .mifflinStJeor, maxHR: nil).profile,
                maxHR: MaxHeartRate.resolve(override: nil, age: Double(body.ageYears ?? 0)))
        }
        let nobody = analyse(BodyDetails())
        XCTAssertNil(nobody.daily.strain)
        XCTAssertTrue(nobody.workouts.isEmpty)
        XCTAssertNil(nobody.daily.exerciseCount, "no bout can be judged, which is not the same as none")
        XCTAssertGreaterThan(nobody.daily.activeKcalEst ?? 0, 0)
        // The same day with an age is detected, so the day above is empty for want of a maximum and nothing else.
        XCTAssertEqual(analyse(BodyDetails(ageYears: 30)).workouts.count, 1)
    }
}
