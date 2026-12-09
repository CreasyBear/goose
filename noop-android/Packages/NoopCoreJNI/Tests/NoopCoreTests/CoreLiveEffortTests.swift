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

    /// The window is the logical day's own, so an hour recorded yesterday evening is not today's Effort.
    func testTheWindowStartsAtTheLogicalDay() {
        let now = Date()
        let (from, to) = LiveEffortScore.window(now: now)
        XCTAssertLessThanOrEqual(from, to)
        XCTAssertEqual(to, Int(now.timeIntervalSince1970))
        let dayStart = Calendar.current.startOfDay(for: LogicalDay.date(now))
        XCTAssertEqual(from, Int(dayStart.timeIntervalSince1970))
        // Workout rows reach a day back, so a session begun before midnight still counts inside the window.
        XCTAssertEqual(LiveEffortScore.workoutWindow(now: now).from, from - 86_400)
    }

    /// Worn heart rate scores, and the answer never falls below what the stored row already earned.
    func testAWornDayScoresAndNeverFallsBelowTheStoredRow() async throws {
        let store = try await WhoopStore.inMemory()
        let (from, to) = LiveEffortScore.window(now: Date())
        guard to - from > 3_600 else {
            throw XCTSkip("run before 01:00 local: the logical day is too short to lay down an hour of heart rate")
        }
        let samples = (0..<3_600).map { HRSample(ts: from + $0, bpm: 150) }
        try await store.insert(Streams(hr: samples), deviceId: "my-whoop")
        let live = await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 190, age: 40,
                                             restingHr: 55, storedEffort: nil)
        let scored = try XCTUnwrap(live)
        XCTAssertGreaterThan(scored, 0)
        let floored = await CoreRead.liveEffort(reader: reader(store), hrMaxOverride: 190, age: 40,
                                                restingHr: 55, storedEffort: scored + 10)
        XCTAssertEqual(floored, scored + 10, "the stored row is a floor, never lowered by a live refinement")
    }

    /// One number for today's Effort: the day row, the Effort series and the live read agree, and a past
    /// day keeps its stored row. The row's stored value is below what the heart rate earns.
    func testDayAndSeriesReturnTheSameEffortForToday() async throws {
        let store = try await WhoopStore.inMemory()
        let now = Date()
        let (from, to) = LiveEffortScore.window(now: now)
        guard to - from > 3_600 else {
            throw XCTSkip("run before 01:00 local: the logical day is too short to lay down an hour of heart rate")
        }
        try await store.insert(Streams(hr: (0..<3_600).map { HRSample(ts: from + $0, bpm: 150) }), deviceId: "my-whoop")
        let today = LogicalDay.key(now)
        let past = LogicalDay.key(now.addingTimeInterval(-3 * 86_400))
        _ = try await store.upsertDailyMetrics([
            effortRow(today, 1.0),
            effortRow(past, 33.0)], deviceId: "my-whoop-noop")
        let r = reader(store)
        let live = try XCTUnwrap(await CoreRead.liveEffort(reader: r, hrMaxOverride: 0, age: StrainScorer.defaultAge,
                                                           restingHr: 55, storedEffort: 1.0, now: now))
        XCTAssertGreaterThan(live, 1.0)
        let day = await CoreRead.day(today, reader: r, now: now)
        let series = await CoreRead.series(.effort, from: past, to: today, reader: r, now: now)
        XCTAssertEqual(day?.effort, live)
        XCTAssertEqual(series.last?.value, live)
        XCTAssertEqual(series.first?.value, 33.0, "a past day is its stored row")
    }

    private func effortRow(_ day: String, _ strain: Double) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
            disturbances: nil, restingHr: 55, avgHrv: nil, recovery: nil, strain: strain, exerciseCount: nil)
    }
}
