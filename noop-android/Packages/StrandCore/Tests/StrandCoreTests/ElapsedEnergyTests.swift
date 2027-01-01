import Foundation
import StrandAnalytics
import WhoopStore
import XCTest
@testable import StrandCore

final class ElapsedEnergyTests: XCTestCase {
    private let start = 1_797_883_200 // 2026-12-22 04:00 Perth
    private let profile = UserProfile(weightKg: 60, heightCm: 175, age: 30, sex: "female",
                                      maxHR: 190, basalFormula: .mifflinStJeor)

    func testPerthCutoffIncludesRestAfterTheFinalBucket() throws {
        let day = start..<(start + 86_400)
        let now = start + 17 * 3_600
        let context = EnergyEngine.DayContext(isToday: true, dayDurationSeconds: 86_400, elapsedSeconds: 61_200)
        let input = EnergyEngine.DayInputs(day: "2026-12-22", strapTotalKcal: 739.387, strapCoverageSeconds: 46_200, strapActiveKcal: 0)
        let summary = CoreEnergyDetail.summary(EnergyEngine.summarize(input, profile: profile, context: context))
        let result = try XCTUnwrap(CoreEnergyDetail.Elapsed(span: day, nowSec: now, selected: summary, slices: [
            .init(startSeconds: 11_400, durationSeconds: 46_200, basalKcal: 739.387, activeKcal: 0)
        ]))
        XCTAssertEqual(result.coveredSec, 46_200)
        XCTAssertEqual(try XCTUnwrap(result.coverage), 46_200.0 / 61_200.0, accuracy: 1e-9)
        XCTAssertEqual(try XCTUnwrap(result.coveredKcal), 739.387, accuracy: 0.001)
        XCTAssertEqual(try XCTUnwrap(result.uncoveredBasalKcal), 240.061, accuracy: 0.001)
        XCTAssertEqual(try XCTUnwrap(result.totalKcal), 979.448, accuracy: 0.001)
        XCTAssertEqual(try XCTUnwrap(result.rateKcalPerHour), 57.615, accuracy: 0.001)
        XCTAssertEqual(result.points.map(\.epochSec), [start, start + 11_400, start + 57_600, now])
        XCTAssertEqual(result.points.map(\.estimatedGap), [false, true, false, true])
        XCTAssertEqual(result.points.last?.kcal, summary.total)
        XCTAssertNil(summary.projected)
        let wire = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(result)) as? [String: Any])
        XCTAssertEqual(wire["cutoffSec"] as? Int, now)
        XCTAssertEqual((wire["points"] as? [[String: Any]])?.last?["estimatedGap"] as? Bool, true)
    }

    func testPartialBucketActiveEnergyAndDurationWeightedRate() throws {
        let context = EnergyEngine.DayContext(isToday: true, dayDurationSeconds: 86_400, elapsedSeconds: 750)
        let input = EnergyEngine.DayInputs(day: "2026-12-22", strapTotalKcal: 31, strapCoverageSeconds: 450, strapActiveKcal: 24)
        let summary = CoreEnergyDetail.summary(EnergyEngine.summarize(input, profile: profile, context: context))
        let result = try XCTUnwrap(CoreEnergyDetail.Elapsed(span: start..<(start + 86_400), nowSec: start + 750,
            selected: summary, slices: [
                .init(startSeconds: 0, durationSeconds: 300, basalKcal: 4.8, activeKcal: 9),
                .init(startSeconds: 600, durationSeconds: 300, basalKcal: 4.8, activeKcal: 30),
                .init(startSeconds: 900, durationSeconds: 300, basalKcal: 4.8, activeKcal: 99)
            ]))
        let basal = 1_382.75 / 86_400
        XCTAssertEqual(result.points.map(\.epochSec), [start, start + 300, start + 600, start + 750])
        XCTAssertEqual(result.points.map(\.estimatedGap), [false, false, true, false])
        let gap = try XCTUnwrap(result.point(at: start + 420))
        XCTAssertTrue(gap.estimatedGap)
        XCTAssertEqual(gap.kcal, 9 + basal * 420, accuracy: 1e-6)
        let insideSecond = try XCTUnwrap(result.point(at: start + 660))
        XCTAssertFalse(insideSecond.estimatedGap)
        XCTAssertEqual(insideSecond.kcal, 15 + basal * 660, accuracy: 1e-6)
        XCTAssertNil(result.point(at: start + 751))
        let beforeSecond = try XCTUnwrap(result.points.first { $0.epochSec == start + 600 })
        XCTAssertEqual(beforeSecond.kcal, 9 + basal * 600, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(result.uncoveredBasalKcal), basal * 300, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(result.rateKcalPerHour), (24 + basal * 450) * 8, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(result.points.last?.kcal), 24 + basal * 750, accuracy: 1e-6)
    }

    func testBucketWithoutDailyHeaderStillHasItsRateButCannotDrawAnElapsedCurve() throws {
        let span = start..<(start + 86_400)
        let isolated = try XCTUnwrap(CoreEnergyDetail.Elapsed(span: span, nowSec: span.upperBound, selected: nil,
            slices: [.init(startSeconds: 600, durationSeconds: 300, basalKcal: 5, activeKcal: 5)]))
        XCTAssertEqual(isolated.coveredSec, 300)
        XCTAssertEqual(isolated.coveredKcal, 10)
        XCTAssertEqual(isolated.rateKcalPerHour, 120)
        XCTAssertEqual(isolated.coverage, 300.0 / 86_400)
        XCTAssertNil(isolated.totalKcal)
        XCTAssertNil(isolated.uncoveredBasalKcal)
        XCTAssertTrue(isolated.points.isEmpty)
    }

    @MainActor
    func testReaderSelectsClosedDayRatherThanTodayAndNeedsAnAdmittedProfile() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "test", registeredWhoopIds: [])
        let now = Date(timeIntervalSince1970: Double(start + 61_200))
        let yesterday = try XCTUnwrap(GooseDay(of: now).adding(-1))
        let end = try XCTUnwrap(yesterday.span).upperBound
        _ = try await store.upsertAppleDaily([
            AppleDaily(day: yesterday.iso, steps: nil, activeKcal: 240, basalKcal: 1_350, vo2max: nil,
                       avgHr: nil, maxHr: nil, walkingHr: nil, weightKg: nil)
        ], deviceId: MetricResolver.appleHealthSource)
        let missing = await CoreEnergyDetail.read(reader: reader, settings: CoreEnergyPlan.settings([:]),
                                                  day: yesterday.iso, comparison: "sevenDay", now: now)
        XCTAssertNil(missing.elapsed)
        let settings = CoreEnergyPlan.Settings(profileSex: profile.sex, energyProfile: profile)
        let detail = await CoreEnergyDetail.read(reader: reader, settings: settings,
                                                 day: yesterday.iso, comparison: "sevenDay", now: now)
        XCTAssertEqual(detail.elapsed?.cutoffSec, end)
        XCTAssertEqual(detail.elapsed?.totalKcal, 1_590)
        XCTAssertEqual(detail.selected?.day, yesterday.iso)
    }

    func testClosedDayStopsAtItsOwnEndAndMissingInputsStayMissing() throws {
        let span = start..<(start + 86_400)
        let summary = CoreEnergyDetail.summary(EnergyEngine.summarize(.init(day: "2026-12-22",
            appleActiveKcal: 240, appleBasalKcal: 1_350), profile: profile))
        let closed = try XCTUnwrap(CoreEnergyDetail.Elapsed(span: span, nowSec: start + 100_000, selected: summary, slices: []))
        XCTAssertEqual(closed.cutoffSec, span.upperBound)
        XCTAssertEqual(closed.totalKcal, 1_590)
        XCTAssertTrue(closed.points.isEmpty)
        XCTAssertNil(closed.coverage)
        XCTAssertNil(closed.rateKcalPerHour)
        XCTAssertNil(closed.uncoveredBasalKcal)
        let empty = try XCTUnwrap(CoreEnergyDetail.Elapsed(span: span, nowSec: start + 1, selected: nil, slices: []))
        XCTAssertNil(empty.totalKcal)
        XCTAssertNil(empty.coveredKcal)
        XCTAssertTrue(empty.points.isEmpty)
        XCTAssertNil(CoreEnergyDetail.Elapsed(span: span, nowSec: start - 1, selected: nil, slices: []))
    }
}
