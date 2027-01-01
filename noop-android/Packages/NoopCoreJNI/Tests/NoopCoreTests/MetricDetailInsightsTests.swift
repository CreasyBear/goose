import Foundation
import StrandAnalytics
import StrandCore
import WhoopStore
import XCTest
@testable import NoopCore

final class MetricDetailInsightsTests: XCTestCase {
    private func days(_ values: [Double], from start: Int = 1) -> [(day: String, value: Double)] {
        values.enumerated().map { i, v in (String(format: "2026-10-%02d", start + i), v) }
    }

    func testPreviousWindowIsAsLongAsTheVisibleOne() {
        let series = days([1, 2, 3, 4, 5, 6, 7])
        let windowed = Array(series.suffix(3))
        XCTAssertEqual(MetricDetailInsights.previousWindow(series: series, windowed: windowed, isAll: false).map(\.value),
                       [2, 3, 4])
        XCTAssertTrue(MetricDetailInsights.previousWindow(series: series, windowed: windowed, isAll: true).isEmpty)
        XCTAssertTrue(MetricDetailInsights.previousWindow(series: series, windowed: series, isAll: false).isEmpty)
    }

    /// Two weeks without the strap lie before this one. What is older is not the week before, and a day too many is not in it.
    func testTheWindowBeforeIsTheDaysBeforeAndNotOlderOnes() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let old = days([40, 40, 40, 40, 40, 40, 40]), now = days([60, 60, 60, 60, 60, 60, 60, 60], from: 21)
        func read(_ series: [(day: String, value: Double)]) async -> CoreMetricDetail.Insights {
            await CoreMetricDetail.insights(reader: reader, catalogKey: "hrv", catalogSource: "my-whoop", series: series,
                                            windowed: now, isAll: false, windowDays: 7, revision: nil)
        }
        let gap = await read(old + now)
        XCTAssertEqual([gap.n, gap.previousN], [7, 1], "the first of the eight is the week before")
        XCTAssertNil(gap.delta)
        let whole = await read(days([50, 50, 50, 50, 50, 50], from: 15) + now)
        XCTAssertEqual(whole.previousN, 7)
        XCTAssertNotNil(whole.delta)
    }

    /// The window against the one before it, without the sick days: they are in neither mean and in neither count. The
    /// lowest and the highest are of every day on the chart. Three days that count have no mean. When the days cannot be read
    /// there is no change.
    func testAWindowIsComparedWithoutTheRestAndSickDays() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        _ = try await store.upsertJournal(["2026-10-03", "2026-10-09"].map {
            JournalEntry(day: $0, question: "Feeling sick?", answeredYes: true, notes: nil)
        }, deviceId: JournalRead.nativeSource)
        let series = days([50, 50, 90, 50, 50, 50, 60, 60, 20, 60, 60, 60])
        func read(_ revision: Int, last: Int = 6) async -> CoreMetricDetail.Insights {
            await CoreMetricDetail.insights(reader: reader, catalogKey: "hrv", catalogSource: "my-whoop", series: series,
                                            windowed: Array(series.suffix(last)), isAll: false, revision: revision)
        }
        let found = await read(770_001)
        XCTAssertEqual([found.n, found.previousN], [5, 5])
        XCTAssertEqual([found.mean, found.delta, found.min, found.max], [60, 10, 20, 60])
        XCTAssertFalse(found.notLoaded)
        let few = await read(770_003, last: 4)
        XCTAssertEqual([few.n, few.previousN], [3, 4])
        XCTAssertEqual([few.mean, few.delta, few.min, few.max], [nil, nil, 20, 60])
        let owner = try XCTUnwrap(SleepOverrideDevice("my-whoop"))
        try store.setThrowing(owner.prefix(.restMode) + "2026-10-02", value: "{")
        let unread = await read(770_002)
        XCTAssertTrue(unread.notLoaded)
        XCTAssertEqual([unread.mean, unread.delta, unread.min, unread.max], [nil, nil, 20, 60])
    }

    /// Ten readings have a mean in a window of 14 days, and none in one of three weeks or of 30 days. A caller that does not say
    /// how long its window is gets the rule for the days that its readings span.
    func testAWindowNeedsHalfOfItsDays() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let ten = days([Double](repeating: 60, count: 10)), spread = Array(ten.dropLast()) + [(day: "2026-10-30", value: 60.0)]
        let snapshot = GooseClock.fixed(instant: Date(timeIntervalSince1970: 1_792_065_600), zone: .gmt).snapshot()
        func read(_ points: [(day: String, value: Double)], _ windowDays: Int?) async throws -> [Double?] {
            var args: [String: Any] = ["key": "hrv", "source": "my-whoop", "isAll": false, "revision": 770_010,
                                       "series": points.map { [$0.day, $0.value] as [Any] }, "windowed": points.map { [$0.day, $0.value] as [Any] }]
            args["windowDays"] = windowDays
            let text = await CoreScoreOps.run("metric.detailInsights", args: args, reader: reader, store: store, snapshot: snapshot)
            let answer = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(try XCTUnwrap(text).utf8)) as? [String: Any])
            return [answer["mean"] as? Double, answer["n"] as? Double, answer["needed"] as? Double]
        }
        let two = try await read(ten, 14), three = try await read(ten, 21), month = try await read(ten, 30)
        let close = try await read(ten, nil), wide = try await read(spread, nil)
        XCTAssertEqual([two, three, month], [[60, 10, 7], [nil, 10, 11], [nil, 10, 14]])
        XCTAssertEqual([close, wide], [[60, 10, 5], [nil, 10, 14]])
    }

    /// The app's store and the sample person's are read in one process, for one device and under one revision. What moved with
    /// a measure in one of them must not show in the other. Without a revision nothing is remembered.
    func testWhatMovedWithAMeasureComesFromTheStoreThatIsAsked() async throws {
        let stores = [try await WhoopStore.inMemory(), try await WhoopStore.inMemory()]
        let hrv = days((0..<14).map { 50 + Double($0) })
        let now = try XCTUnwrap(WeightSeries.date(forDay: "2026-10-15"))
        func weigh(_ store: WhoopStore) async throws {
            _ = try await store.upsertMetricSeries(hrv.map { MetricPoint(day: $0.day, key: "weight", value: 80 - $0.value / 100) },
                                                   deviceId: WhoopStore.noopWeightSourceId)
        }
        func moved(_ store: WhoopStore, _ revision: Int?) async -> [String] {
            let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
            return await CoreMetricDetail.insights(reader: reader, catalogKey: "hrv", catalogSource: "my-whoop", series: hrv, windowed: hrv,
                                                   isAll: false, revision: revision, now: now).correlations.map(\.key)
        }
        try await weigh(stores[0])
        let first = await moved(stores[0], 770_020), other = await moved(stores[1], 770_020), again = await moved(stores[0], 770_020)
        XCTAssertEqual([first, other, again], [["weight"], [], ["weight"]])
        let before = await moved(stores[1], nil)
        try await weigh(stores[1])
        let after = await moved(stores[1], nil)
        XCTAssertEqual([before, after], [[], ["weight"]])
    }

    func testCorrelationsKeepStrongPairsAndDropAScoreBesideItsInput() {
        let base = (0..<14).map { Double($0) }
        let windowed = days(base)
        let rising = MetricDescriptor(key: "steps", title: "Steps", category: "Effort", unit: "", source: "my-whoop",
                                      icon: "", decimals: 0, higherIsBetter: true)
        let charge = MetricDescriptor(key: "recovery", title: "Charge", category: "Charge", unit: "%", source: "my-whoop",
                                      icon: "", decimals: 0, higherIsBetter: true)
        let noise = MetricDescriptor(key: "avg_hr", title: "Average Heart Rate", category: "Heart", unit: "bpm",
                                     source: "my-whoop", icon: "", decimals: 0, higherIsBetter: nil)
        let rows = MetricDetailInsights.correlations(metricKey: "hrv", windowed: windowed, others: [
            (rising, days(base.map { $0 * 2 + 1 })),
            (charge, days(base.map { 100 - $0 })),
            (noise, days([5, 1, 5, 1, 5, 1, 5, 1, 5, 1, 5, 1, 5, 1])),
        ])
        XCTAssertEqual(rows.map(\.key), ["steps"])
        XCTAssertEqual(rows.first?.n, 14)
        XCTAssertEqual(rows.first?.r ?? 0, 1, accuracy: 1e-9)
    }

    func testTooFewSharedDaysGiveNoCorrelation() {
        let other = MetricDescriptor(key: "steps", title: "Steps", category: "Effort", unit: "", source: "my-whoop",
                                     icon: "", decimals: 0, higherIsBetter: true)
        let rows = MetricDetailInsights.correlations(metricKey: "hrv", windowed: days([1, 2, 3, 4, 5]),
                                                     others: [(other, days([2, 4, 6, 8, 10]))])
        XCTAssertTrue(rows.isEmpty)
    }
}
