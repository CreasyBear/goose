import Foundation
import GRDB
import StrandAnalytics
import XCTest
@testable import NoopCore
import StrandCore
import WhoopProtocol
import WhoopStore

/// What the Android screens get back from the core's store.
final class CoreReadTests: XCTestCase {
    private static func dropOfflineTables(at path: String, tables: [String]) throws {
        let queue = try DatabaseQueue(path: path)
        defer { try? queue.close() }
        try queue.write { db in
            for table in tables {
                try db.execute(sql: "DROP TABLE \(table)")
            }
        }
        try queue.close()
    }

    private func reader() async throws -> StoreReader {
        let store = try await WhoopStore.inMemory()
        let rows = (1...3).map { d in
            DailyMetric(day: "2026-10-0\(d)", totalSleepMin: 400 + Double(d), efficiency: 0.9, deepMin: 80,
                        remMin: 90, lightMin: 230, disturbances: 3, restingHr: 50 + d, avgHrv: 60 + Double(d),
                        recovery: 70 + Double(d), strain: 40 + Double(d), exerciseCount: 0)
        }
        _ = try await store.upsertDailyMetrics(rows, deviceId: "my-whoop-noop")
        _ = try await store.upsertMetricSeries([MetricPoint(day: "2026-10-02", key: "sleep_performance", value: 88)],
                                               deviceId: "my-whoop-noop")
        return StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
    }

    func testADayCarriesItsScoresAndRest() async throws {
        let day = await CoreRead.day("2026-10-02", reader: try await reader())
        XCTAssertEqual(day?.charge, 72)
        XCTAssertEqual(day?.effort, 42)
        XCTAssertEqual(day?.rest, 88)
        XCTAssertEqual(day?.restingHr, 52)
        let missing = await CoreRead.day("2026-09-30", reader: try await reader())
        XCTAssertNil(missing)
    }

    #if !os(Android)
    func testAndroidDayBridgeDistinguishesAbsentDayFromDetachedReader() async throws {
        let fixture = try await reader()
        defer { try? fixture.store.close() }
        guard ShadowSession.storePort == nil else { return XCTFail("Another writer is running") }
        let absent = "2026-10-04"
        do {
            ShadowSession.attachReader(store: fixture.store, path: ":memory:", deviceId: fixture.activeDeviceId)
            defer {
                if ShadowSession.storeAndPath?.store === fixture.store { ShadowSession.detachReader() }
            }
            let recorded = try XCTUnwrap(Bridge.readDay("2026-10-03"))
            let row = try JSONDecoder().decode(CoreRead.Day.self, from: Data(recorded.utf8))
            XCTAssertEqual(row.sleepMinutes, 403)
            XCTAssertEqual(Bridge.readDay(absent), "null")
        }
        XCTAssertNil(Bridge.readDay(absent))
    }

    func testAndroidDayBridgeReportsEncodingFailureForAStoredDay() async throws {
        let fixture = try await reader()
        defer { try? fixture.store.close() }
        guard ShadowSession.storePort == nil else { return XCTFail("Another writer is running") }
        ShadowSession.attachReader(store: fixture.store, path: ":memory:", deviceId: fixture.activeDeviceId)
        defer {
            if ShadowSession.storeAndPath?.store === fixture.store { ShadowSession.detachReader() }
        }

        let day = "2026-10-04"
        func storeAndRead(_ deviation: Double) async throws -> CoreRead.Day {
            let metric = DailyMetric(day: day, totalSleepMin: 404, efficiency: nil, deepMin: nil,
                                     remMin: nil, lightMin: nil, disturbances: nil, restingHr: nil,
                                     avgHrv: nil, recovery: nil, strain: nil, exerciseCount: nil,
                                     skinTempDevC: deviation)
            try await fixture.store.upsertDailyMetrics([metric], deviceId: "my-whoop-noop")
            let stored = try await CoreRead.dayChecked(day, reader: fixture)
            return try XCTUnwrap(stored)
        }

        XCTAssertEqual(Bridge.readDay(day), "null")
        let invalid = try await storeAndRead(.infinity)
        XCTAssertEqual(invalid.skinTempDev, Double.infinity)
        XCTAssertThrowsError(try JSONEncoder().encode(invalid))
        XCTAssertEqual(Bridge.readDay(day), #"{"error":"encodeFailed"}"#)

        let corrected = try await storeAndRead(0.25)
        XCTAssertEqual(corrected.skinTempDev, 0.25)
        let reply = try XCTUnwrap(Bridge.readDay(day))
        XCTAssertEqual(Data(reply.utf8), Data(CoreRead.json(corrected).utf8))
    }
    #endif

    func testASeriesIsInDayOrderAndSkipsDaysWithoutTheMetric() async throws {
        let r = try await reader()
        let hrv = await CoreRead.series(.hrv, from: "2026-10-01", to: "2026-10-03", reader: r)
        XCTAssertEqual(hrv.map(\.day), ["2026-10-01", "2026-10-02", "2026-10-03"])
        XCTAssertEqual(hrv.map(\.value), [61, 62, 63])
        let rest = await CoreRead.series(.rest, from: "2026-10-01", to: "2026-10-03", reader: r)
        XCTAssertEqual(rest, [CoreRead.Point(day: "2026-10-02", value: 88, source: .strap)])
    }

    /// The document the Android parser reads: a missing value is left out, not written as null.
    func testADayDocumentIsTheOneAndroidParses() async throws {
        let json = await CoreRead.day("2026-10-02", reader: try await reader()).map(CoreRead.json)
        func object(_ text: String) throws -> NSDictionary? {
            try JSONSerialization.jsonObject(with: Data(text.utf8)) as? NSDictionary
        }
        XCTAssertEqual(try object(try XCTUnwrap(json)), try object(#"{"charge":72,"chargeBaselineNights":1,"chargeConfidence":"calibrating","chargeSource":"strap","day":"2026-10-02","deepMinutes":80,"editedSleep":false,"efficiency":0.9,"effort":42,"effortSource":"strap","feverFlagged":false,"heroSource":[],"hrv":62,"hrvReading":{"minutesNeeded":25,"source":"strap"},"lightMinutes":230,"recoveryBand":"green","remMinutes":90,"rest":88,"restSource":"strap","restingHr":52,"restingHrReading":{"minutesNeeded":25,"source":"strap"},"sleepMinutes":402,"sleepSettled":true}"#))
    }

    /// A day with a score from the strap and one from an import shows the strap's, says so, and says that there is another.
    /// A day with the strap's alone says that, and so does one with the import's alone. Every door gives the same answer.
    /// The measurements of a day with both stay the import's.
    func testTheStrapsScoreWinsADayAndNamesItsSource() async throws {
        let r = try await reader()
        func imported(_ day: String) -> DailyMetric {
            DailyMetric(day: day, totalSleepMin: 420, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: nil,
                        disturbances: nil, restingHr: 48, avgHrv: 80, recovery: 33, strain: 15, exerciseCount: nil)
        }
        _ = try await r.store.upsertDailyMetrics([imported("2026-10-02"), imported("2026-10-04")], deviceId: "my-whoop")
        _ = try await r.store.upsertMetricSeries(["2026-10-02", "2026-10-04"].map {
            MetricPoint(day: $0, key: "sleep_performance", value: 61)
        }, deviceId: "my-whoop")
        let read = await CoreRead.day("2026-10-02", reader: r)
        let both = try XCTUnwrap(read)
        XCTAssertEqual([both.charge, both.effort, both.rest, both.hrv], [72, 42, 88, 80])
        XCTAssertEqual([both.chargeSource, both.effortSource, both.restSource], [.strap, .strap, .strap])
        XCTAssertEqual([both.chargeAlsoFrom, both.effortAlsoFrom, both.restAlsoFrom], [.imported, .imported, .imported])

        _ = try await r.store.upsertMetricSeries([MetricPoint(day: "2026-10-03", key: "sleep_performance", value: 89)],
                                                 deviceId: "my-whoop-noop")
        typealias Score = CoreRead.DayScore
        func strap(_ value: Double, also: CoreRead.ScoreSource? = nil) -> Score { Score(value: value, source: .strap, alsoFrom: also) }
        func whoop(_ value: Double) -> Score { Score(value: value, source: .imported) }
        let expected = [
            CoreRead.DayScores(day: "2026-10-02", charge: strap(72, also: .imported), effort: strap(42, also: .imported),
                               rest: strap(88, also: .imported)),
            CoreRead.DayScores(day: "2026-10-03", charge: strap(73), effort: strap(43), rest: strap(89)),
            CoreRead.DayScores(day: "2026-10-04", charge: whoop(33), effort: whoop(15), rest: whoop(61)),
        ]
        let scores = try await CoreRead.scores(from: "2026-10-02", to: "2026-10-04", reader: r)
        XCTAssertEqual(scores, expected)
        let kinds: [(CoreRead.Metric, String, KeyPath<CoreRead.DayScores, Score?>)] = [
            (.charge, "recovery", \.charge), (.effort, "strain", \.effort), (.rest, "sleep_performance", \.rest)]
        for (metric, key, kind) in kinds {
            let points = await CoreRead.series(metric, from: "2026-10-02", to: "2026-10-04", reader: r)
            let drawn = points.map { point in
                point.source.map { Score(value: point.value, source: $0, alsoFrom: point.alsoFrom) }
            }
            XCTAssertEqual(drawn, expected.map { $0[keyPath: kind] })
            let explored = await r.exploreSeries(key: key, source: "my-whoop", from: "2026-10-02", to: "2026-10-04",
                                                 dailyRows: [], suppressedSleepWakeDays: [])
            XCTAssertEqual(explored.map(\.value), points.map(\.value), key)
            let resolved = await MetricResolver.resolve(store: r.store, key: key, preferredSource: "my-whoop",
                                                        actualWhoopSource: "my-whoop", from: "2026-10-02", to: "2026-10-04",
                                                        suppressedSleepWakeDays: [])
            XCTAssertEqual(resolved.values.map(\.value), points.map(\.value), key)
        }
        for (day, scores) in zip(["2026-10-02", "2026-10-03", "2026-10-04"], expected) {
            let shown = await CoreRead.day(day, reader: r)
            XCTAssertEqual([shown?.charge, shown?.effort, shown?.rest], [scores.charge?.value, scores.effort?.value, scores.rest?.value])
            XCTAssertEqual([shown?.chargeSource, shown?.effortSource, shown?.restSource],
                           [scores.charge?.source, scores.effort?.source, scores.rest?.source])
            let reasons = try await CoreRead.chargeProvenanceChecked(day, reader: r)
            XCTAssertEqual(reasons.scoreRaw, scores.charge?.value)
            XCTAssertEqual(reasons.state, scores.charge?.source == .strap ? "legacy" : "imported")
        }
    }

    /// Goose also works a Recovery out from a ring. That is not "from your strap". From a watch it makes none, and one that an
    /// older build had stored is gone.
    func testARecoveryFromAnotherDeviceNamesThatDevice() async throws {
        let r = try await reader()
        func row(_ day: String, _ recovery: Double) -> DailyMetric {
            DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
                        disturbances: nil, restingHr: 50, avgHrv: 60, recovery: recovery, strain: nil, exerciseCount: nil)
        }
        _ = try await r.store.upsertDailyMetrics([row("2026-10-03", 50), row("2026-10-05", 51)], deviceId: "apple-health")
        try await r.store.persistComputedScores(
            dailyMetrics: [row("2026-10-06", 52)], metricPoints: [],
            provenance: [ScoreInputProvenanceRow(day: "2026-10-06", key: "recovery", sourceId: "oura-import")],
            deviceId: "my-whoop-noop", from: "2026-10-06", to: "2026-10-06")
        let scores = try await CoreRead.scores(from: "2026-10-03", to: "2026-10-06", reader: r)
        XCTAssertEqual(scores.map(\.charge), [
            CoreRead.DayScore(value: 73, source: .strap),
            CoreRead.DayScore(value: 52, source: .otherDevice, device: "Oura")])
        let ring = await CoreRead.day("2026-10-06", reader: r)
        XCTAssertEqual(ring?.charge, 52)
        XCTAssertEqual(ring?.chargeSource, .otherDevice)
        XCTAssertEqual(ring?.heroSource, ["Oura"])
        let watch = try await CoreRead.chargeProvenanceChecked("2026-10-05", reader: r)
        XCTAssertNil(watch.scoreRaw)
        XCTAssertEqual(watch.reason, "watch_only")
    }

    /// The average of a day needs four hours with readings in twenty of their minutes, and says how many it has.
    func testTheAverageHeartRateOfADayNeedsFourHours() async throws {
        let store = try await WhoopStore.inMemory()
        let r = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let day = "2026-10-05", start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day))
        func wear(_ hour: Int, minutes: Int) async throws {
            let hr = stride(from: 0, to: minutes * 60, by: 30).map { HRSample(ts: start + hour * 3_600 + $0, bpm: 60 + hour) }
            _ = try await store.insert(Streams(hr: hr), deviceId: "my-whoop", clock: .strapClockRaw)
        }
        let none = try await CoreRead.dayHeartRate(day, reader: r)
        XCTAssertEqual([none?.hours, none?.hoursNeeded], [0, 4])
        XCTAssertEqual(none?.missing, .noReadings)
        for hour in 8...10 { try await wear(hour, minutes: 60) }
        try await wear(12, minutes: 19)
        let three = try await CoreRead.dayHeartRate(day, reader: r)
        XCTAssertNil(three?.averageBpm)
        XCTAssertEqual(three?.hours, 3)
        XCTAssertEqual(three?.missing, .tooFewHours)
        try await wear(13, minutes: 20)
        let four = try await CoreRead.dayHeartRate(day, reader: r)
        XCTAssertEqual(four?.hours, 4)
        XCTAssertNil(four?.missing)
        XCTAssertEqual(four?.averageBpm ?? 0, 69.4, accuracy: 1)
        XCTAssertEqual(four?.isToday, false)
    }

    /// A night whose sync has not finished has no Recovery in the history yet, and its heart rate is marked open.
    /// Once the rest has arrived both are an ordinary day.
    func testASettlingNightIsLeftOutOfTheRecoveryHistory() async throws {
        let store = try await WhoopStore.inMemory()
        let r = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let day = "2026-10-05", wake = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 7 * 3_600
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: wake - 6 * 3_600, endTs: wake, efficiency: 0.9, restingHr: 52, avgHrv: 60,
                               stagesJSON: AnalyticsEngine.encodeStages([
                                   .init(start: wake - 6 * 3_600, end: wake, stage: "light")]),
                               deviceId: "my-whoop-noop")], deviceId: "my-whoop-noop")
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: day, totalSleepMin: 360, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: 360,
                        disturbances: 0, restingHr: 52, avgHrv: 60, recovery: 72, strain: nil, exerciseCount: 0)],
            deviceId: "my-whoop-noop")
        let now = Date(timeIntervalSince1970: Double(wake + 2 * 3_600))
        for settled in [false, true] {
            // The strap's last reading is the wake itself, then half an hour after it.
            let last = settled ? wake + 1_800 : wake
            _ = try await store.insert(Streams(hr: [HRSample(ts: last, bpm: 60)]), deviceId: "my-whoop",
                                       clock: .strapClockRaw)
            let recovery = await CoreRead.series(.charge, from: day, to: day, reader: r, now: now)
            XCTAssertEqual(recovery.map(\.value), settled ? [72] : [])
            let resting = await CoreRead.series(.restingHr, from: day, to: day, reader: r, now: now)
            XCTAssertEqual(resting, [CoreRead.Point(day: day, value: 52, isOpen: !settled, source: .strap)])
            // For a page with values of its own: strain is open all day, the night until it has settled.
            let open = try await CoreRead.openDays(reader: r, now: now)
            XCTAssertEqual(open, CoreRead.OpenDays(strainDay: day, nightDay: settled ? nil : day))
        }
    }

    func testTheDemoHistoryReadsBackAsDaysNightsAndRestOnce() async throws {
        let store = try await WhoopStore.inMemory()
        // Noon keeps the seven-night window clear of the demo night's bedtime boundary, on every test run.
        let now = try XCTUnwrap(Calendar.current.date(from: DateComponents(year: 2026, month: 10, day: 20, hour: 12)))
        let written = try await CoreDemo.seedIfEmpty(store: store, deviceId: "my-whoop", now: now)
        XCTAssertEqual(written, CoreDemo.days)
        let again = try await CoreDemo.seedIfEmpty(store: store, deviceId: "my-whoop", now: now)
        XCTAssertEqual(again, 0, "a store with scored days is left alone")
        let r = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let today = await CoreRead.day(StoreReader.localDayKey(now), reader: r)
        XCTAssertNotNil(today?.charge)
        XCTAssertNotNil(today?.rest)
        XCTAssertEqual(today?.heroSource, ["WHOOP"], "the demo names its source like the daily analysis would")
        let nowTs = Int(now.timeIntervalSince1970)
        let nights = await CoreRead.nights(from: nowTs - 7 * 86_400, to: nowTs, reader: r)
        XCTAssertEqual(nights.count, 7, "one night per day, today's included")
        XCTAssertTrue(nights.allSatisfy { $0.stages.contains { $0.stage == "deep" } })
        let trace = await CoreRead.heartRate(from: nowTs - 86_400, to: nowTs, reader: r)
        XCTAssertGreaterThan(trace.count, 280, "a day of five-minute means")
        XCTAssertEqual(trace.map(\.ts), trace.map(\.ts).sorted())
        XCTAssertTrue(trace.allSatisfy { $0.ts % 300 == 0 && $0.bpm > 40 && $0.bpm < 160 })
    }

    /// The night of a day, and the night before it: never an older one. And its minutes add up to the time in bed,
    /// with what the strap did not read as a figure of its own and not as time awake.
    func testTheNightBeforeIsYesterdaysOrNoneAndTheMinutesAddUp() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-read-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let path = dir.appendingPathComponent("night-before.sqlite").path
        var store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
        defer {
            try? store.close()
            try? FileManager.default.removeItem(at: dir)
        }
        var reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        func noon(_ day: String) throws -> Int { try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 12 * 3_600 }
        for day in ["2026-10-02", "2026-10-05"] {
            let wake = try noon(day) - 5 * 3_600, onset = wake - 8 * 3_600
            let stages = AnalyticsEngine.encodeStages([
                .init(start: onset, end: onset + 3_600, stage: "deep"),
                .init(start: onset + 3_600, end: onset + 18_000, stage: "light"),
                .init(start: onset + 18_000, end: onset + 19_200, stage: "wake"),
                // Twenty minutes the strap marked as not read, then forty with no segment at all.
                .init(start: onset + 19_200, end: onset + 20_400, stage: "unscored"),
                .init(start: onset + 22_800, end: wake, stage: "rem"),
            ])
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(startTs: onset, endTs: wake, efficiency: 0.9, restingHr: 52, avgHrv: 60,
                                   stagesJSON: stages, deviceId: "my-whoop-noop")], deviceId: "my-whoop-noop")
        }
        let found = try await CoreRead.night(of: "2026-10-05", reader: reader)
        let night = try XCTUnwrap(found)
        XCTAssertEqual(night.dayIso, "2026-10-05")
        XCTAssertEqual(night.source, "computedFromStrap")
        XCTAssertTrue(night.settled)
        let m = try XCTUnwrap(night.minutes)
        XCTAssertEqual(m.wake, 20)
        XCTAssertEqual(night.unstagedMinutes, 60)
        XCTAssertEqual(m.deep + m.rem + m.light + m.wake + night.unstagedMinutes, 8 * 60)
        let before = try await CoreRead.nightBefore("2026-10-05", reader: reader)
        XCTAssertNil(before, "the night of 2 October is not the night before")
        // "None" and "could not read it" are two answers.
        try store.close()
        try Self.dropOfflineTables(at: path, tables: ["sleepSession"])
        store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
        reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        do { _ = try await CoreRead.nightBefore("2026-10-05", reader: reader); XCTFail("a failed read is not a missing night") }
        catch {}
    }

    /// An import can store what a night came to and not its hours. That night is there to compare with, with the minutes the
    /// day page shows. Only a day without any sleep has no night before it.
    func testANightStoredAsTotalsIsTheNightBefore() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        func row(_ day: String, asleep: Double?) -> DailyMetric {
            DailyMetric(day: day, totalSleepMin: asleep, efficiency: 0.9, deepMin: 80, remMin: 90, lightMin: 250, disturbances: nil,
                        restingHr: 51, avgHrv: 64, recovery: 60, strain: 40, exerciseCount: nil)
        }
        _ = try await store.upsertDailyMetrics([row("2026-10-03", asleep: nil), row("2026-10-04", asleep: 420)], deviceId: "my-whoop")
        let hours = try await CoreRead.nightBefore("2026-10-05", reader: reader)
        XCTAssertNil(hours, "no hours are made up for it")
        let before = try await CoreRead.nightFiguresBefore("2026-10-05", reader: reader)
        let day = await CoreRead.day("2026-10-04", reader: reader)
        XCTAssertEqual(before?.asleepMinutes, day?.sleepMinutes)
        XCTAssertEqual([before?.deepMinutes, before?.remMinutes, before?.lightMinutes, before?.awakeMinutes], [80, 90, 250, nil])
        XCTAssertEqual(before?.restingHr, 51)
        XCTAssertEqual(before?.hasHours, false)
        XCTAssertEqual(before?.source, "healthImport")
        XCTAssertNil(before?.lowestHeartRate)
        let none = try await CoreRead.nightFiguresBefore("2026-10-04", reader: reader)
        XCTAssertNil(none, "a day without sleep has no night")
        let snapshot = GooseClock.fixed(
            instant: Date(timeIntervalSince1970: 1_791_460_800),
            zone: GooseClock.defaultHostZone(at: Date(timeIntervalSince1970: 1_791_460_800))
        ).snapshot()
        let text = await CoreScoreOps.run("read.nightOfDay", args: ["day": "2026-10-05"], reader: reader, store: store, snapshot: snapshot)
        let wire = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(try XCTUnwrap(text).utf8)) as? [String: Any])
        XCTAssertTrue(wire["nightBefore"] is NSNull)
        XCTAssertEqual((wire["figuresBefore"] as? [String: Any])?["asleepMinutes"] as? Double, 420)

        // Both kinds count, once a day each: totals on the 4th, hours on the 5th that no pass has been over, and a nap.
        let wake = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: "2026-10-05")) + 7 * 3_600
        func block(_ start: Int, _ end: Int) -> CachedSleepSession {
            CachedSleepSession(startTs: start, endTs: end, efficiency: 0.9, restingHr: 52, avgHrv: 60,
                               stagesJSON: AnalyticsEngine.encodeStages([.init(start: start, end: end, stage: "light")]),
                               deviceId: "my-whoop-noop")
        }
        _ = try await store.upsertSleepSessions([block(wake - 7 * 3_600, wake), block(wake + 7 * 3_600, wake + 8 * 3_600)],
                                                deviceId: "my-whoop-noop")
        var counts: [Int] = []
        for day in ["2026-10-03", "2026-10-04", "2026-10-05", "2026-10-06"] {
            counts.append(try await CoreRead.nightsRecorded(through: day, reader: reader))
        }
        XCTAssertEqual(counts, [0, 1, 2, 2])
    }

    /// The lowest heart rate of a night is a point of its chart, asleep: 51 in deep sleep, not the 48 lying awake.
    func testTheLowestHeartRateOfANightIsAPointOfItsChartAsleep() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let day = "2026-10-05"
        let onset = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)), wake = onset + 7 * 3_600
        let stages = AnalyticsEngine.encodeStages([
            .init(start: onset, end: onset + 7_200, stage: "deep"),
            .init(start: onset + 7_200, end: onset + 8_400, stage: "wake"),
            .init(start: onset + 8_400, end: wake, stage: "light"),
        ])
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: onset, endTs: wake, efficiency: 0.95, restingHr: 52, avgHrv: 60, stagesJSON: stages,
                               deviceId: "my-whoop-noop")], deviceId: "my-whoop-noop")
        let hr = stride(from: onset - 3_600, to: wake + 3_600, by: 10).map { ts -> HRSample in
            let into = ts - onset
            return HRSample(ts: ts, bpm: (3_600..<3_900).contains(into) ? 51 : (7_200..<8_400).contains(into) ? 48 : 56)
        }
        try await store.insert(Streams(hr: hr), deviceId: "my-whoop", clock: .strapClockRaw)
        let found = try await CoreRead.night(of: day, reader: reader)
        let night = try XCTUnwrap(found)
        let lowest = try await CoreRead.lowestHeartRate(of: night, reader: reader)
        XCTAssertEqual(lowest, CoreRead.LowestHeartRate(bpm: 51, at: onset + 3_600))
        let figures = try await CoreRead.nightFigures(of: day, reader: reader)
        XCTAssertEqual(figures?.lowestHeartRate, lowest)
        XCTAssertEqual(figures?.asleepMinutes, 400)
        XCTAssertEqual(figures?.hasHours, true)
        let chart = await CoreRead.heartRate(from: onset - 3_600, to: wake + 3_600, reader: reader)
        XCTAssertEqual(CoreRead.lowestHeartRate(of: night, in: chart), lowest)
        XCTAssertTrue(chart.contains { $0.ts == lowest?.at && $0.bpm == lowest?.bpm })
    }

    /// A store that cannot be read answers an error on every door a page asks, and nothing stored is still an empty
    /// answer. Before, both were empty.
    func testAFailedReadIsNeverAnEmptyAnswer() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-read-broken-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let path = dir.appendingPathComponent("broken.sqlite").path
        var store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
        defer {
            try? store.close()
            try? FileManager.default.removeItem(at: dir)
        }
        var r = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let from = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: "2026-10-01"))
        func throwing(_ read: () async throws -> Void) async -> Bool {
            do { try await read(); return false } catch { return true }
        }
        for broken in [false, true] {
            if broken {
                try store.close()
                try Self.dropOfflineTables(at: path, tables: ["dailyMetric", "metricSeries", "hrSample"])
                store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
                r = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
            }
            let day = await throwing { _ = try await CoreRead.dayChecked("2026-10-02", reader: r) }
            let rows = await throwing { _ = try await CoreRead.dailyRowsChecked(from: "2026-10-01", to: "2026-10-03", reader: r) }
            let reason = await throwing { _ = try await CoreRead.chargeProvenanceChecked("2026-10-02", reader: r) }
            let heart = await throwing { _ = try await CoreRead.heartRateChecked(from: from, to: from + 3_600, reader: r) }
            XCTAssertEqual([day, rows, reason, heart], [broken, broken, broken, broken])
            for metric in [CoreRead.Metric.charge, .effort, .rest, .restingHr, .steps, .weight, .spo2] {
                let series = await throwing {
                    _ = try await CoreRead.seriesChecked(metric, from: "2026-10-01", to: "2026-10-03", reader: r)
                }
                XCTAssertEqual(series, broken, metric.rawValue)
            }
            let snapshot = GooseClock.fixed(
                instant: Date(timeIntervalSince1970: 1_791_460_800),
                zone: GooseClock.defaultHostZone(at: Date(timeIntervalSince1970: 1_791_460_800))
            ).snapshot()
            let args: [String: Any] = ["day": "2026-10-02", "from": "2026-10-01", "to": "2026-10-03"]
            for op in ["read.day", "read.dailyRows", "read.hasAnyDay", "charge.drivers", "read.chargeProvenanceRange",
                       "read.dayEffort", "read.usualRange", "read.monthChange", "read.weekChange", "read.scores",
                       "read.nightsRecorded"] {
                let text = await CoreScoreOps.run(op, args: args, reader: r, store: store, snapshot: snapshot)
                XCTAssertEqual(text == #"{"error":"readFailed"}"#, broken, op)
            }
        }
    }

    /// The rest and sick days are given by name. A Rest window that cannot be read is an error, not a week without one.
    func testRestAndSickDaysThatCannotBeReadAreNotNone() async throws {
        let store = try await WhoopStore.inMemory()
        let r = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let owner = try XCTUnwrap(SleepOverrideDevice("my-whoop")), key = owner.prefix(.restMode) + "2026-10-04"
        let window = SleepOverrideDevice.RestWindow(deviceToken: owner.token, startDay: "2026-10-04", endDay: "2026-10-05")
        try store.setThrowing(key, value: CoreRead.json(window))
        _ = try await store.upsertJournal([JournalEntry(day: "2026-10-02", question: "Feeling sick?", answeredYes: true, notes: nil)],
                                          deviceId: JournalRead.nativeSource)
        let snapshot = GooseClock.fixed(
            instant: Date(timeIntervalSince1970: 1_791_460_800),
            zone: GooseClock.defaultHostZone(at: Date(timeIntervalSince1970: 1_791_460_800))
        ).snapshot()
        let args = ["from": "2026-10-01", "to": "2026-10-07"]
        let days = await CoreScoreOps.run("read.daysLeftOut", args: args, reader: r, store: store, snapshot: snapshot)
        XCTAssertEqual(days, #"["2026-10-02","2026-10-04","2026-10-05"]"#)
        let month = await CoreScoreOps.run("read.monthChange", args: ["day": "2026-10-07"], reader: r, store: store, snapshot: snapshot)
        XCTAssertEqual(month?.contains(
            #""hrv":{"earlier":{"days":0,"leftOut":0,"needed":14},"recent":{"days":0,"leftOut":3,"needed":14}}"#), true, month ?? "nil")
        try store.setThrowing(key, value: "{")
        for op in ["read.daysLeftOut", "read.monthChange", "read.weekChange"] {
            let unread = await CoreScoreOps.run(op, args: args.merging(["day": "2026-10-07"]) { $1 }, reader: r, store: store, snapshot: snapshot)
            XCTAssertEqual(unread, #"{"error":"readFailed"}"#, op)
        }
    }

    func testWeightHistoryUsesRecordedDailyWeightAndPreservesGaps() async throws {
        let r = try await reader()
        let day = "2026-10-02"
        _ = try await r.store.upsertMetricSeries([MetricPoint(day: day, key: "weight", value: 78.4)],
                                                 deviceId: MetricResolver.healthConnectSource)
        let points = await CoreRead.series(.weight, from: "2026-10-01", to: "2026-10-03", reader: r)
        XCTAssertEqual(points, [CoreRead.Point(day: day, value: 78.4)])
    }

    func testJSONHasSortedKeysAndNullsForGaps() {
        let json = CoreRead.json(CoreRead.Point(day: "2026-10-02", value: 1.5))
        XCTAssertEqual(json, #"{"day":"2026-10-02","isOpen":false,"value":1.5}"#)
    }

    func testStepsAndSpO2TheStrapLacksComeFromThePhonesHealthStore() async throws {
        let r = try await reader()
        // A WHOOP 4.0 counts no steps: Health Connect's counts fill the days, including one with no strap row.
        _ = try await r.store.upsertAppleDaily([
            AppleDaily(day: "2026-10-02", steps: 7_000, activeKcal: nil, basalKcal: nil, vo2max: nil, avgHr: nil, maxHr: nil,
                       walkingHr: nil, weightKg: nil),
            AppleDaily(day: "2026-10-04", steps: 8_000, activeKcal: nil, basalKcal: nil, vo2max: nil, avgHr: nil, maxHr: nil,
                       walkingHr: nil, weightKg: nil),
        ], deviceId: MetricResolver.healthConnectSource)
        _ = try await r.store.upsertMetricSeries([MetricPoint(day: "2026-10-03", key: "spo2", value: 96)],
                                                 deviceId: MetricResolver.healthConnectSource)
        let steps = await CoreRead.series(.steps, from: "2026-10-01", to: "2026-10-05", reader: r)
        XCTAssertEqual(steps, [CoreRead.Point(day: "2026-10-02", value: 7_000, stepSource: "Phone"), CoreRead.Point(day: "2026-10-04", value: 8_000, stepSource: "Phone")])
        let spo2 = await CoreRead.series(.spo2, from: "2026-10-01", to: "2026-10-05", reader: r)
        XCTAssertEqual(spo2, [CoreRead.Point(day: "2026-10-03", value: 96, spo2Source: "health-connect")])
    }

    func testSpO2DayAndSeriesIgnoreStaleComputedPercentagesAndCandidatePoints() async throws {
        let store = try await WhoopStore.inMemory()
        let active = "whoop-SYNTH01"
        let days = ["2025-02-10", "2025-02-11", "2025-02-12", "2025-02-13"]
        func row(_ day: String, spo2: Double?) -> DailyMetric {
            DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                        lightMin: nil, disturbances: nil, restingHr: 51, avgHrv: nil, recovery: nil,
                        strain: nil, exerciseCount: nil, spo2Pct: spo2)
        }
        _ = try await store.upsertDailyMetrics(days.map { row($0, spo2: 95) }, deviceId: active + "-noop")
        _ = try await store.upsertDailyMetrics([row(days[0], spo2: nil), row(days[1], spo2: 97)], deviceId: "my-whoop")
        _ = try await store.upsertMetricSeries(days.map { .init(day: $0, key: "spo2_candidate", value: 94) },
                                              deviceId: active + "-noop")
        _ = try await store.upsertMetricSeries([days[0], days[1], days[3]].map { .init(day: $0, key: "spo2", value: 98) },
                                              deviceId: "health-connect")
        _ = try await store.upsertMetricSeries([
            .init(day: days[0], key: "spo2", value: 0),
            .init(day: days[1], key: "spo2", value: 99),
            .init(day: days[3], key: "spo2", value: 96),
        ], deviceId: "apple-health")
        let r = StoreReader(store: store, activeDeviceId: active, registeredWhoopIds: [active])

        let expected = [
            CoreRead.Point(day: days[0], value: 98, spo2Source: "health-connect"),
            CoreRead.Point(day: days[1], value: 97, spo2Source: "my-whoop"),
            CoreRead.Point(day: days[3], value: 96, spo2Source: "apple-health"),
        ]
        let series = await CoreRead.series(.spo2, from: days[0], to: days[3], reader: r)
        XCTAssertEqual(series, expected)
        for key in days {
            let coreDay = await CoreRead.day(key, reader: r)
            let day = try XCTUnwrap(coreDay)
            let point = expected.first { $0.day == key }
            XCTAssertEqual(day.spo2, point?.value)
            XCTAssertEqual(day.spo2Source, point?.spo2Source)
        }
    }

    /// The wearer chooses where steps come from (`StepsSource`): automatically the strap's count wins a day the phone
    /// also counted, the strap alone leaves the phone's days out, the phone alone leaves the strap's out.
    func testTheChosenStepsSourceDecidesTheCount() async throws {
        let r = try await reader()
        defer { UserDefaults.standard.removeObject(forKey: StepsSource.defaultsKey) }
        _ = try await r.store.upsertAppleDaily([
            AppleDaily(day: "2026-10-02", steps: 7_000, activeKcal: nil, basalKcal: nil, vo2max: nil, avgHr: nil, maxHr: nil,
                       walkingHr: nil, weightKg: nil),
            AppleDaily(day: "2026-10-03", steps: 6_000, activeKcal: nil, basalKcal: nil, vo2max: nil, avgHr: nil, maxHr: nil,
                       walkingHr: nil, weightKg: nil),
        ], deviceId: MetricResolver.healthConnectSource)
        _ = try await r.store.upsertDailyMetrics([DailyMetric(day: "2026-10-03", totalSleepMin: nil, efficiency: nil, deepMin: nil,
                                                              remMin: nil, lightMin: nil, disturbances: nil, restingHr: nil,
                                                              avgHrv: nil, recovery: nil, strain: nil, exerciseCount: nil,
                                                              steps: 9_000)], deviceId: r.activeDeviceId)
        _ = try await r.store.upsertMetricSeries([MetricPoint(day: "2026-10-01", key: "steps_est", value: 4_200)],
                                                 deviceId: r.activeDeviceId + "-noop")
        let points = await CoreRead.series(.steps, from: "2026-10-01", to: "2026-10-05", reader: r)
        XCTAssertEqual(points.map(\.stepSource), ["Estimate", "Phone", "Strap"])
        func counts() async -> [String: Double] {
            Dictionary(uniqueKeysWithValues: await CoreRead.series(.steps, from: "2026-10-01", to: "2026-10-05", reader: r)
                .map { ($0.day, $0.value) })
        }
        let automatic = await counts()
        XCTAssertEqual(automatic, ["2026-10-01": 4_200, "2026-10-02": 7_000, "2026-10-03": 9_000])
        UserDefaults.standard.set(StepsSource.strap.rawValue, forKey: StepsSource.defaultsKey)
        let strap = await counts()
        XCTAssertEqual(strap, ["2026-10-01": 4_200, "2026-10-03": 9_000])
        UserDefaults.standard.set(StepsSource.phone.rawValue, forKey: StepsSource.defaultsKey)
        let phone = await counts()
        XCTAssertEqual(phone, ["2026-10-02": 7_000, "2026-10-03": 6_000])
    }
}
