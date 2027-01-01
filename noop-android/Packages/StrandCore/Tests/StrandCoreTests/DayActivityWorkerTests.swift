import XCTest
import WhoopStore
import WhoopProtocol
import StrandAnalytics
@testable import StrandCore

/// What was done on a day, from 04:00 to 04:00.
final class DayActivityWorkerTests: XCTestCase {
    override func tearDown() {
        HostTimeZone.reset()
        super.tearDown()
    }

    // MARK: - A workout after midnight

    /// A workout at 00:30 and sleep at 01:45: it is on the evening before and on no other day.
    func testAWorkoutAfterMidnightCountsOnTheEveningBeforeAlone() async throws {
        HostTimeZone.configure(tzId: "Australia/Perth")
        let day = try XCTUnwrap(GooseDay(iso: "2026-12-23")), next = try XCTUnwrap(GooseDay(iso: "2026-12-24"))
        let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: "2026-12-24"))
        let workout = midnight + 30 * 60 ..< midnight + 60 * 60
        let now = midnight + 20 * 3_600
        let samples = stride(from: midnight - 16 * 3_600, to: now, by: 60).map { HRSample(ts: $0, bpm: workout.contains($0) ? 160 : 60) }
        let store = try await store(samples)

        let measured = try await measure([scanned("2026-12-23"), scanned("2026-12-24")], store, now: now, workouts: [workout])

        XCTAssertEqual(measured["2026-12-23"]?.strain, strain(samples, on: day, until: now, workouts: [workout]))
        XCTAssertEqual(measured["2026-12-24"]?.strain, strain(samples, on: next, until: now, workouts: [workout]))
        XCTAssertGreaterThan(try XCTUnwrap(measured["2026-12-23"]?.strain), try XCTUnwrap(measured["2026-12-24"]?.strain))
        XCTAssertEqual(measured["2026-12-23"]?.sessions, 1)
        XCTAssertEqual(measured["2026-12-24"]?.sessions, 0)
    }

    /// From 00:00 to 04:00 the calendar has a day that has not begun.
    func testADayThatHasNotBegunHasNoFigures() async throws {
        HostTimeZone.configure(tzId: "Australia/Perth")
        let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: "2026-12-24"))
        let now = midnight + 2 * 3_600
        let store = try await store(stride(from: midnight - 10 * 3_600, to: now, by: 60).map { HRSample(ts: $0, bpm: 90) })
        let measured = try await measure([scanned("2026-12-24")], store, now: now)
        let row = try XCTUnwrap(measured["2026-12-24"]).applied(to: scanned("2026-12-24").row)
        XCTAssertNil(row.strain)
        XCTAssertNil(row.activeKcalEst)
        XCTAssertNil(row.exerciseCount)
        XCTAssertNil(row.energyCoverageSeconds)
    }

    /// Every reading is on one day, also on the day that has 23 hours and on the one that has 25.
    func testEveryReadingIsOnOneDayWhenTheClocksChange() async throws {
        HostTimeZone.configure(tzId: "Australia/Sydney")
        for (dates, hours) in [(["2026-10-03", "2026-10-04"], [23, 24]), (["2027-04-03", "2027-04-04"], [25, 24])] {
            let days = dates.compactMap { GooseDay(iso: $0) }
            let from = try XCTUnwrap(days.first?.span?.lowerBound), to = try XCTUnwrap(days.last?.span?.upperBound)
            let store = try await store(stride(from: from, to: to, by: 60).map { HRSample(ts: $0, bpm: 70) })
            let measured = try await measure(dates.map { scanned($0) }, store, now: to + 3_600)
            XCTAssertEqual(dates.map { measured[$0]?.coverageSeconds }, hours.map { $0 * 60 }, "\(dates)")
        }
    }

    // MARK: - A day that was not read again

    func testAnUnchangedDayKeepsWhatIsStoredWithoutARead() async throws {
        let store = try await store([])
        let measured = try await measure([.init(row: stored("2026-12-23"), sleeps: nil, owner: "strap", isRead: false)], store,
                                         now: 1_798_300_000)
        XCTAssertEqual(measured["2026-12-23"]?.applied(to: stored("2026-12-23")), stored("2026-12-23"))
    }

    /// What the strap brings at 05:00 for 02:00 is in the night of the 24th, and it is on the day of the 23rd.
    func testWhatCameInForTheHoursAfterMidnightReachesTheDayBefore() async throws {
        HostTimeZone.configure(tzId: "Australia/Perth")
        let day = try XCTUnwrap(GooseDay(iso: "2026-12-23")), span = try XCTUnwrap(day.span)
        let samples = stride(from: span.lowerBound, to: span.upperBound, by: 1).map { HRSample(ts: $0, bpm: 95) }
        let store = try await store(samples)
        let days: [DayActivityWorker.Day] = [.init(row: stored("2026-12-23"), sleeps: nil, owner: "strap", isRead: false),
                                             scanned("2026-12-24")]
        let measured = try await measure(days, store, now: span.upperBound + 3_600)
        XCTAssertEqual(measured["2026-12-23"]?.coverageSeconds, samples.count)
        XCTAssertEqual(measured["2026-12-23"]?.strain, strain(samples, on: day, until: span.upperBound + 3_600))
    }

    /// Of a day whose readings are gone but for an hour, the hour does not take the place of the day.
    func testADayWhoseReadingsArePartlyGoneKeepsItsFigures() async throws {
        HostTimeZone.configure(tzId: "Australia/Perth")
        let end = try XCTUnwrap(GooseDay(iso: "2026-12-23")?.span?.upperBound)
        let store = try await store(stride(from: end - 3_600, to: end, by: 1).map { HRSample(ts: $0, bpm: 60) })
        let days: [DayActivityWorker.Day] = [.init(row: stored("2026-12-23"), sleeps: nil, owner: "strap", isRead: true, stays: true),
                                             scanned("2026-12-24")]
        let measured = try await measure(days, store, now: end + 3_600)
        XCTAssertEqual(measured["2026-12-23"]?.applied(to: stored("2026-12-23")), stored("2026-12-23"))
    }

    // MARK: - The pass that ends early

    func testACancelledRequestDoesNotBlockTheNext() async throws {
        let store = try await store([]), worker = DayActivityWorker()
        let inputs = inputs(now: 1_798_300_000), day = scanned("2026-12-23")
        let cancelled = Task {
            while !Task.isCancelled { await Task.yield() }
            return try await worker.measure([day], with: inputs, store: store).count
        }
        cancelled.cancel()
        do { _ = try await cancelled.value; XCTFail("expected cancellation") } catch is CancellationError {}
        let measured = try await worker.measure([day], with: inputs, store: store)
        XCTAssertEqual(measured.count, 1)
    }

    // MARK: -

    private func store(_ samples: [HRSample]) async throws -> WhoopStore {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "strap", mac: nil, name: "WHOOP")
        if !samples.isEmpty { try await store.insert(Streams(hr: samples), deviceId: "strap") }
        return store
    }

    private func scanned(_ day: String) -> DayActivityWorker.Day {
        .init(row: DailyMetric(day: day, totalSleepMin: 400, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                               restingHr: 52, avgHrv: 60, recovery: 70, strain: nil, exerciseCount: nil),
              sleeps: [], owner: "strap", isRead: true)
    }

    private func stored(_ day: String) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: 400, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                    restingHr: 52, avgHrv: 60, recovery: 70, strain: 12.5, exerciseCount: 4, steps: 8_000, activeKcalEst: 1_845,
                    energyCoverageSeconds: 80_000)
    }

    private func inputs(now: Int, workouts: [Range<Int>] = []) -> DayActivityWorker.Inputs {
        .init(straps: [(owner: "strap", priority: 0)], heartRateOwners: ["strap"],
              workouts: workouts.map {
                  WorkoutRow(startTs: $0.lowerBound, endTs: $0.upperBound, sport: "Running", source: "manual",
                             durationS: Double($0.count), energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil,
                             zonesJSON: nil, notes: nil, steps: nil)
              },
              effortWorkoutSpans: workouts, profile: UserProfile(),
              maxHRByDay: Dictionary(uniqueKeysWithValues: ["2026-12-23", "2026-12-24", "2026-10-03", "2026-10-04", "2027-04-03", "2027-04-04"]
                  .map { ($0, MaxHeartRate.resolve(overrideBpm: 190, age: 40, measured: nil)) }),
              now: now)
    }

    private func measure(_ days: [DayActivityWorker.Day], _ store: WhoopStore, now: Int,
                         workouts: [Range<Int>] = []) async throws -> [String: DayActivityWorker.Activity] {
        try await DayActivityWorker().measure(days, with: inputs(now: now, workouts: workouts), store: store)
    }

    private func strain(_ samples: [HRSample], on day: GooseDay, until now: Int, workouts: [Range<Int>] = []) -> Double? {
        let ranges = day.ranges(until: now)
        return StrainScorer.strain(samples.filter { sample in ranges.contains { $0.contains(sample.ts) } }, maxHR: 190, restingHR: 52,
                                   lowIntensity: .countedIn(workouts.filter { span in ranges.contains { $0.overlaps(span) } }))
    }
}
