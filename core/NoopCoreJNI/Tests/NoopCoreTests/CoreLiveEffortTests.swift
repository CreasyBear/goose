import Foundation
import XCTest
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
@testable import NoopCore

/// Today's Effort as a Today screen shows it. The Apple screens have re-scored today's raw heart rate
/// since #402 because the stored row only moves when the nightly pass runs; the Android Forge screen read
/// the stored row raw, so the same wearer saw two different Efforts depending only on which Today was
/// open (#41). These hold the shared rules the two now share.
@MainActor
final class CoreLiveEffortTests: XCTestCase {

    private func reader(_ store: WhoopStore) -> StoreReader {
        StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
    }

    /// A day with no heart rate cannot be scored, so the stored row stands: the screens fall back to it
    /// rather than to a fabricated number.
    func testWithoutHeartRateTheStoredRowStands() async throws {
        let store = try await WhoopStore.inMemory()
        let effort = await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 0, age: 40,
                                               restingHr: 55, storedEffort: 31.0)
        XCTAssertEqual(effort, 31.0)
    }

    func testWithNeitherThereIsNothingToShow() async throws {
        let store = try await WhoopStore.inMemory()
        let effort = await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 0, age: 40,
                                               restingHr: nil, storedEffort: nil)
        XCTAssertNil(effort)
    }

    /// One yardstick for one day: the live read resolves HRmax through the pass's own resolver
    /// (`CoreAnalysis.passHRmax`), so an override reaches the live score and the fallback is the formula
    /// the stored day was scored with — not a second copy of it reading a store nothing writes.
    func testTheHRmaxYardstickIsThePassesOwn() {
        XCTAssertEqual(CoreAnalysis.passHRmax(overrideBpm: 193, age: 40).bpm, 193)
        XCTAssertEqual(CoreAnalysis.passHRmax(overrideBpm: 0, age: 40).bpm,
                       MaxHeartRate.resolve(overrideBpm: 0, age: 40, measured: nil).bpm)
    }

    /// The window is the day's own, from 04:00, so an hour recorded yesterday evening is not today's Effort.
    func testTheWindowBeginsAtFour() throws {
        let now = Date()
        let (from, to) = LiveEffortScore.window(now: now)
        XCTAssertLessThanOrEqual(from, to)
        XCTAssertEqual(to, Int(now.timeIntervalSince1970))
        XCTAssertEqual(from, GooseDay(of: now).span?.lowerBound)
        XCTAssertEqual(GooseDay.clockHour(of: from), 4)
    }

    /// A workout at 00:30, asleep from 01:45, and seven quiet hours. The workout is on the evening before, also while no pass has found
    /// the sleep, so today has the quiet hours and nothing else.
    func testAWorkoutAfterMidnightIsNotInTodaysStrain() async throws {
        let store = try await WhoopStore.inMemory()
        let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: "2026-12-17"))
        func hour(_ from: Int, _ bpm: Int) -> [HRSample] { stride(from: from, to: from + 3_600, by: 5).map { HRSample(ts: $0, bpm: bpm) } }
        let start = midnight + 1_800, quiet = (6...12).flatMap { hour(midnight + $0 * 3_600, 70) }
        try await store.insert(Streams(hr: hour(start, 160) + quiet), deviceId: "my-whoop", clock: .strapClockRaw)
        _ = try await store.upsertWorkouts([WorkoutRow(startTs: start, endTs: start + 3_600, sport: "Running", source: "manual",
            durationS: 3_600, energyKcal: nil, avgHr: 160, maxHr: 165, strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)],
            deviceId: "my-whoop")
        func strain(at now: Int) async -> Double? {
            await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 185, age: 40, restingHr: 55, storedEffort: nil,
                                      now: Date(timeIntervalSince1970: Double(now)))
        }
        // They have a strain of their own, 1.26: below half of the reserve a reading outside a workout weighs 0.3
        // (`effortOutsideWorkoutSubFloorWeight`), and not nothing.
        let morning = LiveEffortScore.score(hr: quiet, workoutRows: [], maxHR: 185, restingHr: 55)
        XCTAssertNotNil(morning)
        let today = await strain(at: midnight + 14 * 3_600), before = await strain(at: midnight + 3 * 3_600)
        XCTAssertEqual(today, morning)
        XCTAssertGreaterThan(before ?? 0, 10, "at 03:00 it is still the evening of the workout")
    }

    /// Worn heart rate scores, and the answer never falls below what the stored row already earned.
    func testAWornDayScoresAndNeverFallsBelowTheStoredRow() async throws {
        let store = try await WhoopStore.inMemory()
        let fixedNow = try XCTUnwrap(Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 17, hour: 14, minute: 0)))
        let (from, to) = LiveEffortScore.window(now: fixedNow)
        XCTAssertGreaterThan(to - from, 3_600)
        let samples = (0..<3_600).map { HRSample(ts: from + $0, bpm: 150) }
        try await store.insert(Streams(hr: samples), deviceId: "my-whoop")
        let live = await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 190, age: 40,
                                             restingHr: 55, storedEffort: nil, now: fixedNow)
        let scored = try XCTUnwrap(live)
        XCTAssertGreaterThan(scored, 0)
        let floored = await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 190, age: 40,
                                                restingHr: 55, storedEffort: scored + 10, now: fixedNow)
        XCTAssertEqual(floored, scored + 10, "the stored row is a floor, never lowered by a live refinement")
    }

    /// One number for today's Effort: the day row, the Effort series and the live read agree, and a past
    /// day keeps its stored row. The row's stored value is below what the heart rate earns.
    func testDayAndSeriesReturnTheSameEffortForToday() async throws {
        let store = try await WhoopStore.inMemory()
        let now = try XCTUnwrap(Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 17, hour: 14, minute: 0)))
        let (from, to) = LiveEffortScore.window(now: now)
        XCTAssertGreaterThan(to - from, 3_600)
        try await store.insert(Streams(hr: (0..<3_600).map { HRSample(ts: from + $0, bpm: 150) }), deviceId: "my-whoop")
        let today = LogicalDay.key(now)
        let past = LogicalDay.key(now.addingTimeInterval(-3 * 86_400))
        _ = try await store.upsertDailyMetrics([
            effortRow(today, 1.0),
            effortRow(past, 33.0)], deviceId: "my-whoop-noop")
        let r = reader(store)
        CoreAnalysis.saveBodyDetails(BodyDetails(ageYears: 40), to: store)
        let liveEffort = await CoreRead.liveEffort(reader: r, hrMaxOverride: 0, age: 40,
                                                  restingHr: 55, storedEffort: 1.0, now: now)
        let live = try XCTUnwrap(liveEffort)
        XCTAssertGreaterThan(live, 1.0)
        let day = await CoreRead.day(today, reader: r, now: now)
        let series = await CoreRead.series(.effort, from: past, to: today, reader: r, now: now)
        XCTAssertEqual(day?.effort, live)
        XCTAssertEqual(series.last?.value, live)
        XCTAssertEqual(series.first?.value, 33.0, "a past day is its stored row")
        XCTAssertEqual(series.map(\.isOpen), [false, true], "today's strain so far is not a finished day")
    }

    /// The same day for a wearer nobody has asked: no age and no maximum, so today's heart rate earns no strain and
    /// the stored row stands as it is.
    func testWithoutABodyTodayIsNotScoredLive() async throws {
        let store = try await WhoopStore.inMemory()
        let now = try XCTUnwrap(Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 17, hour: 14, minute: 0)))
        let (from, _) = LiveEffortScore.window(now: now)
        try await store.insert(Streams(hr: (0..<3_600).map { HRSample(ts: from + $0, bpm: 150) }), deviceId: "my-whoop")
        let live = await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 0, age: 0, restingHr: 55,
                                             storedEffort: nil, now: now)
        XCTAssertNil(live)
    }

    private func effortRow(_ day: String, _ strain: Double) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
            disturbances: nil, restingHr: 55, avgHrv: nil, recovery: nil, strain: strain, exerciseCount: nil)
    }
}
