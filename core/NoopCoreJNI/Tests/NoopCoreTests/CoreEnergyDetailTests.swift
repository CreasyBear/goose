import XCTest
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
@testable import NoopCore

/// The Energy detail screen on Android (parity plan 2.3): a day without a minute-by-minute record says so, and the
/// comparison falls back to what the store can honestly show.
@MainActor
final class CoreEnergyDetailTests: XCTestCase {
    func testHistoricalBurnRepairUsesTheAdmittedStoreDeviceAndHalfOpenDay() async throws {
        let day = try XCTUnwrap(GooseDay(iso: "2026-10-02"))
        let span = try XCTUnwrap(day.span)
        let next = try XCTUnwrap(day.adding(1))
        let now = Date(timeIntervalSince1970: Double(span.upperBound + 45 * 86_400))
        let settings = CoreEnergyPlan.settings(["sex": "male", "energyProfile":
            ["weightKg": 80.0, "heightCm": 180.0, "age": 40.0, "maxHR": 185.0]])
        let device = "strap-active"
        let owner = "strap-earlier"
        // Same dates and device ids on two stores. Each store needs its own first read.
        for _ in 0..<2 {
            let store = try await WhoopStore.inMemory()
            let reader = StoreReader(store: store, activeDeviceId: device, registeredWhoopIds: [device, owner])
            let hr = stride(from: span.upperBound - 3_600, through: span.upperBound, by: 30)
                .map { HRSample(ts: $0, bpm: 65) }
            _ = try await store.insert(Streams(hr: hr), deviceId: owner, clock: .imported)
            let burns = await CoreEnergyDetail.burns(reader: reader, settings: settings,
                                                     from: day.iso, to: day.iso, now: now)
            XCTAssertNotNil(burns.first?.total)
            let rows = try await store.whoopEnergyBuckets(deviceId: device, day: day.iso)
            XCTAssertEqual(rows.count, 12)
            let outside = try await store.whoopEnergyBuckets(deviceId: device, day: next.iso)
            let other = try await store.whoopEnergyBuckets(deviceId: owner, day: day.iso)
            XCTAssertTrue(outside.isEmpty)
            XCTAssertTrue(other.isEmpty)
            let detail = await CoreEnergyDetail.read(reader: reader, settings: settings, day: day.iso,
                                                     comparison: "previousDay", now: now)
            XCTAssertEqual(detail.selected?.total, burns.first?.total)
            XCTAssertEqual(detail.elapsed?.cutoffSec, span.upperBound)
        }
    }

    func testBurnWindowMatchesTheFinishedDayAndSkipsAMissingDay() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let settings = CoreEnergyPlan.settings(["sex": "male", "energyProfile":
            ["weightKg": 80.0, "heightCm": 180.0, "age": 40.0, "maxHR": 185.0]])
        _ = try await store.upsertAppleDaily([
            AppleDaily(day: "2026-10-02", steps: nil, activeKcal: 430, basalKcal: 1670, vo2max: nil,
                       avgHr: nil, maxHr: nil, walkingHr: nil, weightKg: nil)
        ], deviceId: MetricResolver.appleHealthSource)
        let now = try XCTUnwrap(WeightSeries.date(forDay: "2026-10-12"))
        let detail = await CoreEnergyDetail.read(reader: reader, settings: settings, day: "2026-10-02",
                                                 comparison: "previousDay", now: now)
        let burns = await CoreEnergyDetail.burns(reader: reader, settings: settings,
                                                from: "2026-10-01", to: "2026-10-02", now: now)
        XCTAssertEqual(burns.map(\.day), ["2026-10-02"])
        XCTAssertEqual(burns.first?.total, 2100)
        XCTAssertEqual(burns.first?.active, 430)
        XCTAssertEqual(burns.first?.total, detail.selected?.total)
        XCTAssertEqual(burns.first?.active, detail.selected?.active)
        // One measured day is not the usual one.
        XCTAssertEqual(detail.usual?.measuredDays, 1)
        XCTAssertEqual(detail.usual?.basis, .formula)
        XCTAssertNil(detail.usualTotal)
    }

    func testADayWithoutBucketsHasNoCurveAndSaysWhyTheComparisonIsMissing() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let settings = CoreEnergyPlan.settings(["sex": "male", "energyProfile":
            ["weightKg": 90.0, "heightCm": 180.0, "age": 40.0, "maxHR": 185.0]])
        let noProfile = await CoreEnergyDetail.read(reader: reader, settings: CoreEnergyPlan.settings([:]), day: nil,
                                                    comparison: "")
        XCTAssertTrue(noProfile.summaries.isEmpty)
        XCTAssertNil(noProfile.usual)
        XCTAssertEqual(noProfile.comparison, "sevenDay")

        let week = await CoreEnergyDetail.read(reader: reader, settings: settings, day: nil, comparison: "sevenDay")
        XCTAssertEqual(week.day, week.today)
        // The usual day is the figure that the calorie goal takes, with what the wearer says of how active they are.
        let active = CoreEnergyPlan.settings(["sex": "male", "activity": "high", "energyProfile":
            ["weightKg": 90.0, "heightCm": 180.0, "age": 40.0, "maxHR": 185.0]])
        let light = await CoreEnergyPlan.plan(reader: reader, settings: settings, activity: .light, targetKgPerWeek: 0)
        let high = await CoreEnergyPlan.plan(reader: reader, settings: active, activity: .high, targetKgPerWeek: 0)
        let highWeek = await CoreEnergyDetail.read(reader: reader, settings: active, day: nil, comparison: "sevenDay")
        XCTAssertNotNil(light.formulaTdeeKcal)
        XCTAssertEqual([week.usual?.kcal, highWeek.usual?.kcal], [light.formulaTdeeKcal, high.formulaTdeeKcal])
        XCTAssertTrue(week.points.isEmpty)
        XCTAssertTrue(week.comparisonPoints.isEmpty)
        XCTAssertEqual(week.comparisonUnavailable, "Not enough fully measured days yet to show a 7-day average.")

        let previous = await CoreEnergyDetail.read(reader: reader, settings: settings, day: "2026-10-20",
                                                   comparison: "previousDay")
        XCTAssertEqual(previous.day, "2026-10-20")
        XCTAssertEqual(previous.comparisonUnavailable, "The day before has no minute-by-minute record.")
        XCTAssertEqual(CoreEnergyDetail.previousDay("2026-03-01"), "2026-02-28")
    }

    func testBurnWindowSeparatesElapsedAndOpenDaysAtTimezoneBoundaryWithSharedExclusionReasons() async throws {
        HostTimeZone.configure(tzId: "Australia/Perth", tzOffsetSec: 28_800)
        defer { HostTimeZone.reset() }

        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let settings = CoreEnergyPlan.settings(["sex": "male", "energyProfile":
            ["weightKg": 80.0, "heightCm": 180.0, "age": 40.0, "maxHR": 185.0]])
        // Oct 2 is missing. Oct 3 and Oct 4 become eligible at successive 04:00 rollovers.
        _ = try await store.upsertAppleDaily([
            AppleDaily(day: "2026-10-01", steps: nil, activeKcal: 400, basalKcal: 1650, vo2max: nil,
                       avgHr: nil, maxHr: nil, walkingHr: nil, weightKg: nil),
            AppleDaily(day: "2026-10-03", steps: nil, activeKcal: 460, basalKcal: 1650, vo2max: nil,
                       avgHr: nil, maxHr: nil, walkingHr: nil, weightKg: nil),
            AppleDaily(day: "2026-10-04", steps: nil, activeKcal: 110, basalKcal: 620, vo2max: nil,
                       avgHr: nil, maxHr: nil, walkingHr: nil, weightKg: nil),
        ], deviceId: MetricResolver.appleHealthSource)

        // 2026-10-03T16:30:00Z is 2026-10-04 00:30 AWST across the UTC/Perth calendar boundary.
        var utc = Calendar(identifier: .gregorian)
        utc.timeZone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
        let boundaryNow = try XCTUnwrap(utc.date(from: DateComponents(year: 2026, month: 10, day: 3, hour: 16, minute: 30)))

        // Selection follows the calendar. GooseDay keeps the open burn window on Oct 3 until 04:00.
        let calendarDay = StoreReader.localDayKey(boundaryNow)
        XCTAssertEqual(calendarDay, "2026-10-04")
        let rollover = try XCTUnwrap(utc.date(from: DateComponents(year: 2026, month: 10, day: 3, hour: 20)))
        let requested = ["2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04"]
        for now in [boundaryNow, rollover.addingTimeInterval(-1)] {
            let detail = await CoreEnergyDetail.read(reader: reader, settings: settings, day: calendarDay,
                                                     comparison: "sevenDay", now: now)
            XCTAssertEqual(detail.day, calendarDay)
            XCTAssertEqual(detail.dayStartTs, Int(rollover.timeIntervalSince1970))
            XCTAssertEqual(detail.today, "2026-10-03")
            let early = CoreEnergyDetail.evaluateWindow(requestedDays: requested, summaries: detail.summaries, today: detail.today)
            XCTAssertEqual(early.includedDays, ["2026-10-01"])
            XCTAssertEqual(early.exclusionReasons["2026-10-02"], "missing_day")
            XCTAssertEqual(early.exclusionReasons["2026-10-03"], "day_in_progress")
            XCTAssertEqual(early.exclusionReasons["2026-10-04"], "day_in_progress")
        }

        let detail = await CoreEnergyDetail.read(reader: reader, settings: settings, day: nil,
                                                 comparison: "sevenDay", now: rollover)
        XCTAssertEqual(detail.today, "2026-10-04")
        XCTAssertEqual(detail.day, detail.today)
        let openEval = CoreEnergyDetail.evaluateWindow(requestedDays: requested, summaries: detail.summaries, today: detail.today)
        XCTAssertEqual(openEval.includedDays, ["2026-10-01", "2026-10-03"])
        XCTAssertEqual(openEval.exclusionReasons["2026-10-02"], "missing_day")
        XCTAssertEqual(openEval.exclusionReasons["2026-10-04"], "day_in_progress")

        let elapsedDetail = await CoreEnergyDetail.read(reader: reader, settings: settings, day: calendarDay,
                                                        comparison: "sevenDay", now: rollover.addingTimeInterval(86_400))
        XCTAssertEqual(elapsedDetail.today, "2026-10-05")
        XCTAssertEqual(elapsedDetail.day, calendarDay)
        let elapsedEval = CoreEnergyDetail.evaluateWindow(requestedDays: requested, summaries: elapsedDetail.summaries,
                                                          today: elapsedDetail.today)
        XCTAssertEqual(elapsedEval.includedDays, ["2026-10-01", "2026-10-03", "2026-10-04"])
        XCTAssertEqual(elapsedEval.exclusionReasons["2026-10-02"], "missing_day")
        XCTAssertNil(elapsedEval.exclusionReasons["2026-10-04"])
    }
}

private extension Array where Element == CoreEnergyDetail.WindowDayEvaluation {
    var includedDays: [String] { filter { $0.exclusionReason == nil }.map(\.day) }
    var exclusionReasons: [String: String] {
        Dictionary(uniqueKeysWithValues: compactMap { row in
            row.exclusionReason.map { (row.day, $0) }
        })
    }
}
