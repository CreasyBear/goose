import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import Testing
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

/// Strain units on the live path. The strap store keeps NOOP's 0–100 Effort in `DailyMetric.strain`; Today, Trends
/// and the twin show WHOOP's 0–21 Day Strain like Android (`GooseLogic.effortToWhoopStrain`, then `formatStrain`).
/// Synthetic rows in a throwaway SQLite store, read back exactly as the live screens read them.
struct GooseStrainUnitsTests {
    static let perth = TimeZone(identifier: "Australia/Perth")!
    /// Stored effort by day (nil: a scored day with no strain) and what Android prints for it.
    static let rows: [(day: String, effort: Double?, shown: String?)] = [
        ("2026-12-07", 0, "0.0"), ("2026-12-08", 100, "21.0"), ("2026-12-09", nil, nil),
        ("2026-12-10", 25, "5.3"), // 5.25: Java rounds the shortest decimal half up, C's %.1f would print 5.2
        ("2026-12-11", 7, "1.5"), ("2026-12-12", 12, "2.5"),
    ]

    private func storedMetrics() async throws -> [DailyMetric] {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-strain-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let store = try await WhoopStore(path: dir.appendingPathComponent("whoop.sqlite").path)
        let days = Self.rows.map {
            DailyMetric(day: $0.day, totalSleepMin: 400, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                        restingHr: 55, avgHrv: 60, recovery: 50, strain: $0.effort, exerciseCount: nil)
        }
        _ = try await store.upsertDailyMetrics(days, deviceId: GooseStrapLink.canonicalDeviceId)
        let read = try await store.dailyMetrics(deviceId: GooseStrapLink.canonicalDeviceId, from: "2026-11-01", to: "2026-12-12")
        #expect(read.map(\.strain) == Self.rows.map(\.effort)) // stored as effort, untouched
        return read
    }

    private func inputs(_ metrics: [DailyMetric], at local: DateComponents) throws -> GooseScreenInputs {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = Self.perth
        let now = try #require(calendar.date(from: local))
        return GooseLiveInputs.make(.init(now: now, timeZone: Self.perth, doses: [], schedules: [], food: [], metrics: metrics))
    }

    @Test func storedEffortShowsAsAndroidDayStrainOnTodayTrendsAndASelectedDay() async throws {
        let metrics = try await storedMetrics()

        // Today (Dec 12) and the Trends series, through the built snapshots and the screens' own formatter.
        let today = try inputs(metrics, at: DateComponents(year: 2026, month: 12, day: 12, hour: 12))
        let bundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: Self.perth, inputs: today)
        #expect(GooseFormat.strain(bundle.today.metrics.dayStrain) == "2.5")
        let lane = try #require(TrendsScreen.lanes(bundle.trends, days: 21).first { $0.metric == .strain })
        let start = try #require(PkLocalDate(iso: lane.startDayIso))
        for row in Self.rows {
            let i = Int(try #require(PkLocalDate(iso: row.day)).epochDay - start.epochDay)
            let v = lane.values.values[i]
            #expect((v.isFinite ? TrendsScreen.value(Double(v), .strain) : nil) == row.shown, "\(row.day)")
        }
        // The twin's gear ledger keeps the stored effort, as Android's `todayTwinGearRecord` does.
        #expect(today.today.archive.first { $0.dayIso == "2026-12-11" }?.dayStrain == 7)
        #expect(today.today.archive.first { $0.dayIso == "2026-12-07" }?.dayStrain == 0)
        #expect(!today.today.archive.contains { $0.dayIso == "2026-12-09" })

        // The selected-day path (Dec 11 read at its last second) reads the same rows through the same mapping.
        let selected = try inputs(metrics, at: DateComponents(year: 2026, month: 12, day: 11, hour: 23, minute: 59, second: 59))
        #expect(GooseFormat.strain(selected.today.metrics.dayStrain) == "1.5")
        #expect(selected.trends.days.last { $0.dayIso == "2026-12-11" }?.dayStrain == 7 * (21.0 / 100.0))
        // A day with no row has no strain (Today says "—"), never 0.
        let empty = try inputs([], at: DateComponents(year: 2026, month: 12, day: 12, hour: 12))
        #expect(empty.today.metrics.dayStrain == nil && GooseFormat.strain(nil) == nil)
    }

    @Test func conversionMatchesAndroidAndClampsOnce() {
        #expect(GooseLiveInputs.whoopStrain(fromEffort: nil) == nil)
        #expect(GooseLiveInputs.whoopStrain(fromEffort: 7) == 7 * 0.21)
        #expect(GooseLiveInputs.whoopStrain(fromEffort: 150) == 21 && GooseLiveInputs.whoopStrain(fromEffort: -5) == 0)
        #expect(GooseFormat.strain(21) == "21.0" && GooseFormat.strain(15.75) == "15.8" && GooseFormat.strain(1.47) == "1.5")
    }
    /// The Trends 7-day strain mean prints like the lane and like Android's 7D (`formatStrain`), rounded only after the
    /// mean: four days of effort 25 (5.25) read 5.3, not C's 5.2; 20 and 30 (4.2, 6.3) average to 5.25 and read 5.3;
    /// 7 and 12 average 1.995 and read 2.0; no scored day reads nothing. Other metrics keep whole numbers. A week has a mean
    /// from four days on.
    @Test func sevenDayStrainMeanRoundsLikeItsLaneAndAndroid() throws {
        func summary(_ efforts: [String: Double]) throws -> (strain: TrendsSnapshot.Summary, hrv: TrendsSnapshot.Summary) {
            let rows = efforts.map {
                DailyMetric(day: $0.key, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
                            disturbances: nil, restingHr: nil, avgHrv: 61.5, recovery: nil, strain: $0.value, exerciseCount: nil)
            }
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = Self.perth
            let now = try #require(calendar.date(from: DateComponents(year: 2026, month: 11, day: 30, hour: 12)))
            let inputs = GooseLiveInputs.make(.init(now: now, timeZone: Self.perth, doses: [], schedules: [], food: [], metrics: rows))
            let trends = try TrendsSnapshot.build(inputs.trends)
            return (try #require(trends.summaries.first { $0.metric == .strain }), try #require(trends.summaries.first { $0.metric == .hrv }))
        }
        let lone = try summary(["2026-11-24": 25, "2026-11-25": 25, "2026-11-26": 25, "2026-11-27": 25])
        #expect(lone.strain.last7Mean == 5.25 && lone.strain.last7Count == 4)
        #expect(TrendsSummaries.meanText(lone.strain) == "5.3")
        #expect(GooseFormat.number(lone.strain.last7Mean, digits: 1) == "5.2") // the old presentation, for contrast
        #expect(TrendsSummaries.meanText(lone.hrv) == GooseFormat.number(lone.hrv.last7Mean)) // other metrics: unchanged path

        let pair = try summary(["2026-11-25": 20, "2026-11-26": 30, "2026-11-27": 20, "2026-11-28": 30])
        #expect(pair.strain.last7Count == 4 && TrendsSummaries.meanText(pair.strain) == "5.3")
        let mixed = try summary(["2026-11-27": 12, "2026-11-28": 7, "2026-11-29": 12, "2026-11-30": 7])
        #expect(TrendsSummaries.meanText(mixed.strain) == "2.0")

        let none = try summary([:])
        #expect(none.strain.last7Mean == nil && TrendsSummaries.meanText(none.strain) == nil && none.strain.last7Count == 0)
    }
}

extension GooseStrainUnitsTests {
    @MainActor
    @Test func cyclingDetailUsesTheRecordedSaturdayTrace() async throws {
        let stores = try await SamplePerson.stores()
        let reader = try GooseLiveInputs.reader(stores.whoop)
        let body = BodyDetails(ageYears: 30, maxHeartRate: 190)
        try CoreAnalysis.saveBodyDetailsChecked(body, to: stores.whoop)
        let zone = PkZone.timeZone(.current)
        let day = try #require(PkLocalDate(iso: "2026-12-19"))
        let start = Int(day.atStartOfDay(zone)) + 17 * 3600
        let route = WorkoutRoute(start: start, sport: "Cycling", source: "whoop", strainLevel: 1, isFromList: true)
        let loaded = try await WorkoutRead.read(route, day: day, body: body, reader: reader, now: SamplePerson.now, zone: zone)
        let ride = try #require(loaded)
        #expect(ride.session.seconds == 2400)
        #expect(ride.heartRate.percent == 100)
        #expect(ride.heartRate.averageSource == .measured)
        #expect(ride.heartRate.averageBpm == 137)
        #expect(ride.heartRate.peakBpm == 162)
        #expect(ride.heartRate.peakAt == start + 31 * 60)
        #expect(ride.heartRateCaption(zone: zone) == "Peak 162 bpm at 17:31, average 137 bpm")
        let limits = try #require(ride.zones)
        #expect(limits.restingHR == 54)
        #expect(limits.maxHR == 190)
        #expect(limits.zones.map(\.firstBpm) == [122, 136, 150, 163, 177])
        #expect(ride.zoneRows.map(\.seconds) == [0, 0, 600, 900, 420, 480])
    }

    @Test func workoutNotesSeparateSavedFiguresFromLocalCoverage() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = try GooseLiveInputs.reader(store)
        let start = 1_790_000_000
        func detail(peak: Int?, average: Int? = nil, beats: [GooseDayLineReading] = []) async throws -> WorkoutRead {
            let row = WorkoutRow(startTs: start, endTs: start + 7200, sport: "Cycling", source: "whoop",
                                 durationS: 7200, energyKcal: nil, avgHr: average, maxHr: peak, strain: nil,
                                 distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
            let heart = try await CoreRead.workoutHeartRate(of: row, reader: reader)
            return WorkoutRead(session: GooseSession(row: row, energy: nil), heartRate: heart, beats: beats,
                               zones: nil, zoneRows: [], restingHeartRate: nil, recoveryBpm: nil, rating: nil,
                               key: nil, dayStrain: nil, count: 1, first: Int64(start))
        }
        let empty = try await detail(peak: nil)
        #expect(empty.heartRateNote == "No heart rate readings on this phone for this session.")
        #expect(empty.heartRateCaption(zone: .timeZone(Self.perth)) == nil)
        let saved = try await detail(peak: 164)
        #expect(saved.heartRateNote == "No readings on this phone to calculate an average heart rate.")
        #expect(saved.heartRateCaption(zone: .timeZone(Self.perth)) == "Peak 164 bpm")
        let supplied = try await detail(peak: 164, average: 145)
        #expect(supplied.heartRateNote == nil && supplied.noReadingsNote == empty.heartRateNote)

        _ = try await store.insert(Streams(hr: [HRSample(ts: start, bpm: 130)]),
                                   deviceId: GooseStrapLink.canonicalDeviceId, clock: .imported)
        let sparse = try await detail(peak: 164, beats: [.init(at: Int64(start), value: 130)])
        #expect(sparse.heartRate.percent == 0 && sparse.noReadingsNote == nil)
        #expect(sparse.heartRateNote == "Not enough readings to calculate an average heart rate.")
        let more = (1..<72).map { HRSample(ts: start + $0 * 60, bpm: 130) }
        _ = try await store.insert(Streams(hr: more), deviceId: GooseStrapLink.canonicalDeviceId, clock: .imported)
        let partial = try await detail(peak: 164)
        #expect(partial.heartRateNote == "Heart rate covers 60% of the minutes. An average needs 70%.")
        #expect(partial.heartRateCaption(zone: .timeZone(Self.perth)) == "Peak 164 bpm")
    }

    @Test func workoutCoverageExcludesTheEndAndPreservesAnImportedAverage() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = try GooseLiveInputs.reader(store)
        let start = 1_790_000_000
        func row(average: Int?) -> WorkoutRow {
            WorkoutRow(startTs: start, endTs: start + 600, sport: "Cycling", source: "whoop",
                       durationS: 600, energyKcal: nil, avgHr: average, maxHr: nil, strain: nil,
                       distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
        }
        let sparse = (0..<6).map { HRSample(ts: start + $0 * 60, bpm: 130) }
        _ = try await store.insert(Streams(hr: sparse + [HRSample(ts: start + 600, bpm: 200)]),
                               deviceId: GooseStrapLink.canonicalDeviceId, clock: .imported)
        let missing = try await CoreRead.workoutHeartRate(of: row(average: nil), reader: reader)
        #expect(missing.percent == 60)
        #expect(missing.averageBpm == nil && missing.peakBpm == nil && missing.peakAt == nil)
        #expect(missing.missing == .tooLittleOfTheSession)
        let supplied = try await CoreRead.workoutHeartRate(of: row(average: 145), reader: reader)
        #expect(supplied.averageBpm == 145 && supplied.averageSource == .stored)
        _ = try await store.insert(Streams(hr: [HRSample(ts: start + 360, bpm: 158)]),
                               deviceId: GooseStrapLink.canonicalDeviceId, clock: .imported)
        let admitted = try await CoreRead.workoutHeartRate(of: row(average: nil), reader: reader)
        #expect(admitted.percent == 70 && admitted.averageBpm == 134)
        #expect(admitted.peakBpm == 158 && admitted.peakAt == start + 360)
    }
}
