import Foundation
import XCTest
import GRDB
import StrandAnalytics
@testable import StrandCore
import WhoopProtocol
import WhoopStore

/// T3.2 parity and read-reduction regression tests for dirty-day incremental post-loop scoring.
///
/// Proves that a warm incremental pass (`allowDayReuse = true`, 1 dirty day) on a retained
/// `DailyAnalysis` instance produces exact numeric parity with a cold full pass (`allowDayReuse = false`)
/// across Charge, HRV, RHR, Strain, MaxHRPeak, manual/recorded workout HR, and Healthspan while issuing
/// dramatically fewer `hrSamples`, `bodyMetrics(days: 4_000)`, and `gravitySamples` reads.
@MainActor
final class DirtyDayPostLoopParityTests: XCTestCase {

    private final class InstrumentedServices: AnalysisDataServices {
        var reader: StoreReader
        var days: [DailyMetric] = []
        private(set) var bodyMetricsCalls = 0
        private(set) var fillRecordedCalls = 0
        private(set) var fillRecordedRanges: [(from: Int, to: Int)] = []
        let maxHR: Double
        let sex: String

        init(reader: StoreReader, maxHR: Double = 190, sex: String = "male") {
            self.reader = reader
            self.maxHR = maxHR
            self.sex = sex
        }

        func resetCounters() {
            bodyMetricsCalls = 0
            fillRecordedCalls = 0
            fillRecordedRanges = []
        }

        func storeHandle() async -> WhoopStore? { reader.store }
        func refresh(days nDays: Int) async {}
        func dailyMetrics(fromDay: String, toDay: String) async -> [DailyMetric] {
            await reader.unionDailyMetrics(from: fromDay, to: toDay)
        }
        func fillCardioLoadLedger() async {}
        func recomputeCardioLoadHistory() async {}
        func energyPeakMETByDay(fromDay: String, toDay: String) async -> [String: Double] { [:] }
        func workoutRows(days: Int, reconcileHrCap: Int?) async -> [WorkoutRow] {
            let now = Int(Date().timeIntervalSince1970)
            return await reader.rawWorkoutRows(from: now - days * 86_400, to: now + 86_400, dismissedDetectedSpans: [])
        }
        func selfHealEditedStages(from windowStart: Int, to windowEnd: Int, unchangedDays: Set<String>,
                                  tzOffsetSeconds: Int) async -> [CachedSleepSession] { [] }
        func resolvedSteps(from: String, to: String) async -> MetricSeriesResolution {
            await MetricResolver.resolvedSteps(store: reader.store, actualWhoopSource: reader.activeDeviceId,
                                               from: from, to: to)
        }
        func refreshWhoopEnergyModel(days: Int, profile: UserProfile) async -> Bool { true }
        func noteEnergyInputsRederived(midnight: Int) async {}
        func fillRecordedWorkoutHeartRate(from: Int, to: Int) async throws -> Int {
            fillRecordedCalls += 1
            fillRecordedRanges.append((from, to))
            return try await WorkoutHeartRateFills.fillRecorded(
                reader: reader, from: from, to: to, maxHR: maxHR, sex: sex
            ).filled
        }
        func fillAppleWorkoutHeartRate(from: Int, to: Int) async throws -> Int { 0 }
        func dismissedSleepWindows() -> [(start: Int, end: Int)] { [] }
        func rawWorkoutRows(from lo: Int, to hi: Int) async -> [WorkoutRow] {
            await reader.rawWorkoutRows(from: lo, to: hi, dismissedDetectedSpans: [])
        }
        func dismissedDetectedWorkoutWindows() -> [Range<Int>] { [] }
        func workOutStoredEnergyAgain(target: Int, until deadline: TimeInterval) async throws -> Bool { true }
        func bodyMetrics(days: Int) async -> BodyMetrics {
            bodyMetricsCalls += 1
            return await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: days)
        }
        func weightSeries(days: Int) async -> [WeightPoint] {
            await WeightSeries.series(reader: reader, from: "0000-01-01", to: "9999-12-31")
        }
        func agelessLongSessions(days: Int) async -> [HealthspanVO2.LongSession] { [] }
        func trainingSessions(from lo: Int, to hi: Int) async -> TrainingSessionFusionResult {
            TrainingSessionResolver.resolve(rows: [], metadata: [], links: [], preferences: [])
        }
    }

    private final class FixtureProfile: AnalysisProfileSource {
        var age = 35
        var sex = "male"
        var weightKg = 80.0
        var heightCm = 180.0
        var waistCm = 0.0
        var hrMaxOverride = 190
        var hrMax: Int { hrMaxOverride > 0 ? hrMaxOverride : 190 }
        var stepTicksPerStep = 1.0
        var stepsManualOverride: Double? { nil }
        var stepsCalibrationCoefficient = 0.0
        var stepsCalibrationSampleDays = 0
        var stepsCalibrationConfidence = 0.0
        var stepsCalibrationManual = false
        var stepsHasBankedMotion = false
        func analyticsProfile() -> UserProfile {
            UserProfile(weightKg: weightKg, heightCm: heightCm, age: Double(age), sex: sex)
        }
        func enteredVO2max() -> (day: String, value: Double)? { nil }
    }

    @MainActor
    private final class FixtureHost: AnalysisHost {
        var lines: [String] = []
        var bools: [String: Bool] = [:]
        var strings: [String: String] = [:]
        var healthspan = true
        var rhythmAge = true
        var traces: Set<TestDomain> = []

        func analysisSettings() -> AnalysisSettings {
            AnalysisSettings(
                spo2CandidateDisplay: false,
                sleepStagerMethod: .v2,
                motionAwareWake: false,
                deepHrvWindow: false,
                rhythmAge: rhythmAge,
                healthspan: healthspan,
                hrvBaselineEpoch: 0,
                recoveryBaselineEpoch: 0,
                traces: traces
            )
        }
        func diagnostic(_ line: String, domain: TestDomain?) { lines.append(line) }
        func storedBool(_ key: String) -> Bool { bools[key] ?? false }
        func storedString(_ key: String) -> String? { strings[key] }
        func store(_ value: Bool, forKey key: String) { bools[key] = value }
        func store(_ value: String?, forKey key: String) { strings[key] = value }
        func store(_ value: Double, forKey key: String) {}
        func passWillStart() -> AnalysisPassTicket {
            AnalysisPassTicket(owedToken: nil, cpuSecondsAtStart: nil, assertionExpiriesAtStart: 0)
        }
        func passDidFinish(_ ticket: AnalysisPassTicket, elapsedSeconds: Double) -> AnalysisPassReport {
            AnalysisPassReport(settled: true, costLine: "re-score: cost test")
        }
        nonisolated func paceIfBackgrounded(since mark: inout UInt64) async {}
        func costReading() -> (cpuSeconds: Double?, batteryPercent: Int?) { (nil, nil) }
    }

    /// Seed 7 days of realistic overnight sleep HR/RR/gravity + daytime workouts (including peak HR traces,
    /// under-scored manual workouts, recorded workouts needing HR fill, and body_fat history).
    private func seedMultiDayStore(deviceId: String, nowMidnight: Int, nowTs: Int,
                                   tzOffset: Int, includeTodaySleep: Bool = true,
                                   path: String? = nil) async throws -> WhoopStore {
        let store: WhoopStore
        if let path {
            store = try await WhoopStore(path: path)
        } else {
            store = try await WhoopStore.inMemory()
        }
        let registry = store.deviceRegistry
        try registry.add(PairedDevice(id: deviceId, brand: "WHOOP", model: "5.0", sourceKind: .liveBLE,
                                      capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
        try registry.setActive(deviceId)

        let totalDays = 8
        for offset in (0..<totalDays).reversed() {
            if offset == 0 && !includeTodaySleep { continue }
            let dayMid = nowMidnight - offset * 86_400
            let sleepStart = dayMid + 3_600 // 01:00 local
            let sleepDuration = 6 * 3_600   // 6 hours
            // Sample every 10s so 6h = 2,160 samples (plenty for sleep staging + HRV while keeping tests fast).
            var hr: [HRSample] = []
            var rr: [RRInterval] = []
            var grav: [GravitySample] = []
            hr.reserveCapacity(sleepDuration / 10 + 900)
            rr.reserveCapacity(sleepDuration / 2)
            grav.reserveCapacity(sleepDuration / 10)
            let baseBpm = 52 + (offset % 4)
            let baseRr = 960 + offset * 15
            for s in stride(from: 0, to: sleepDuration, by: 10) {
                let ts = sleepStart + s
                guard ts < nowTs else { break }
                hr.append(HRSample(ts: ts, bpm: baseBpm + (s / 600) % 3))
                grav.append(GravitySample(ts: ts, x: 0.0, y: 0.0, z: 1.0))
            }
            // Clean 1 Hz-ish RR intervals (coverage ~0.95 -> plausible, NOT over-counted).
            for s in 0..<min(3_600, max(0, nowTs - sleepStart)) {
                let ts = sleepStart + s
                let jitter = (s % 2 == 0) ? 18 : -18
                rr.append(RRInterval(ts: ts, rrMs: baseRr + jitter, ord: 0))
            }

            // Daytime workout on every past day (offset 1...6): 15-minute run at 10:00 local with a held peak.
            if offset >= 1 {
                let wStart = dayMid + 10 * 3_600
                let wDuration = 15 * 60
                let peakBpm = 164 + offset * 2
                for s in 0..<wDuration {
                    let bpm = (s >= 300 && s < 330) ? peakBpm : 148
                    hr.append(HRSample(ts: wStart + s, bpm: bpm))
                }
                // Recorded workout saved without HR (`avgHr == nil`) -> exercised by fillRecordedWorkoutHeartRate + MaxHRPeak + Healthspan.
                let recorded = WorkoutRow(
                    startTs: wStart, endTs: wStart + wDuration, sport: "Running", source: "manual",
                    durationS: Double(wDuration), energyKcal: 180, avgHr: nil, maxHr: nil,
                    strain: 8.0, distanceM: 3_000, zonesJSON: nil, notes: nil, steps: nil
                )
                // Sparse/unimprovable manual workout later in the day with no HR trace (keeps `energyKcal <= 5`
                // and `strain == nil`, so a naive pass would re-read HR on every pass forever!).
                let sparseStart = dayMid + 15 * 3_600
                let sparseManual = WorkoutRow(
                    startTs: sparseStart, endTs: sparseStart + 600, sport: "Yoga", source: "manual",
                    durationS: 600, energyKcal: 2.0, avgHr: nil, maxHr: nil,
                    strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil
                )
                _ = try await store.upsertWorkouts([recorded, sparseManual], deviceId: deviceId)
            }

            _ = try await store.insert(Streams(hr: hr, rr: rr, gravity: grav), deviceId: deviceId, clock: .strapClockRaw)
        }

        // Seed body_fat history under apple-health so cachedHealthspanBodyFat has real readings.
        let bfDay = AnalyticsEngine.dayString(nowMidnight - 3 * 86_400, offsetSec: tzOffset)
        _ = try await store.upsertMetricSeries([MetricPoint(day: bfDay, key: "body_fat", value: 16.5)],
                                               deviceId: MetricResolver.appleHealthSource)
        return store
    }

    /// Add a new workout + HR trace strictly on today (`offset == 0`) so only 1 day becomes dirty.
    private func addTodayDirtyWorkout(to store: WhoopStore, deviceId: String,
                                      nowMidnight: Int, nowTs: Int) async throws {
        // Place the workout safely inside today and strictly before `nowTs`.
        let wStart = max(nowMidnight + 60, min(nowTs - 1_200, nowMidnight + 8 * 3_600))
        let wDuration = min(900, max(120, nowTs - wStart - 10))
        guard wDuration >= 60 else { return }
        var hr: [HRSample] = []
        hr.reserveCapacity(wDuration)
        for s in 0..<wDuration {
            let bpm = (s >= 20 && s < 40) ? 184 : 155
            hr.append(HRSample(ts: wStart + s, bpm: bpm))
        }
        _ = try await store.insert(Streams(hr: hr), deviceId: deviceId, clock: .strapClockRaw)
        let todayRecorded = WorkoutRow(
            startTs: wStart, endTs: wStart + wDuration, sport: "Cycling", source: "manual",
            durationS: Double(wDuration), energyKcal: 2.0, avgHr: nil, maxHr: nil,
            strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil
        )
        _ = try await store.upsertWorkouts([todayRecorded], deviceId: deviceId)
    }

    func testWarmIncrementalSingleDirtyDayMatchesColdFullPassWithFewerHrReads() async throws {
        // Align local midnight with the UTC revision buckets so changing today cannot invalidate yesterday.
        HostTimeZone.configure(tzId: nil, tzOffsetSec: 0, transitions: nil)
        defer { HostTimeZone.reset() }

        let deviceId = "my-whoop"
        let computedId = deviceId + "-noop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let oldestDay = AnalyticsEngine.dayString(nowMidnight - 7 * 86_400, offsetSec: tzOffset)
        let newestDay = AnalyticsEngine.dayString(nowMidnight, offsetSec: tzOffset)

        // The dirty workout must not overlap today's sleep and move the global resting-HR workout input.
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("dirty-early-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let warmPath = dir.appendingPathComponent("warm.sqlite").path
        let coldPath = dir.appendingPathComponent("cold.sqlite").path
        var warmStore = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                    nowTs: nowTs, tzOffset: tzOffset, includeTodaySleep: false, path: warmPath)
        var coldStore = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                    nowTs: nowTs, tzOffset: tzOffset, includeTodaySleep: false, path: coldPath)
        defer {
            try? warmStore.close()
            try? coldStore.close()
            try? FileManager.default.removeItem(at: dir)
        }

        let warmServices = InstrumentedServices(reader: StoreReader(store: warmStore, activeDeviceId: deviceId,
                                                                    registeredWhoopIds: [deviceId]))
        let warmHost = FixtureHost()
        let warmEngine = DailyAnalysis(services: warmServices, profile: FixtureProfile(),
                                       deviceId: deviceId, host: warmHost, messages: { "\($0)" })

        // Pass 1 (cold bootstrap) + Pass 1b (steady-state settle once sleep sessions & workout peaks exist):
        // populates persisted DayScanFingerprints with settled traits and warms in-memory post-loop caches.
        await warmEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)
        let pass1Stats = warmEngine.lastPassIncrementalStats
        XCTAssertGreaterThanOrEqual(pass1Stats.maxHRPeakHrReads, 7, "cold pass scans all past workouts for MaxHRPeak")
        XCTAssertGreaterThanOrEqual(pass1Stats.healthspanHrReads, 14, "cold pass reads HR for worn days + workouts")
        XCTAssertEqual(pass1Stats.healthspanBodyMetricsReads, 1)
        XCTAssertEqual(pass1Stats.rhythmAgeGravityReads, 1)
        await warmEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        // Settle the reference store identically before mutating today.
        let coldWarmupServices = InstrumentedServices(reader: StoreReader(store: coldStore, activeDeviceId: deviceId,
                                                                          registeredWhoopIds: [deviceId]))
        let coldWarmupEngine = DailyAnalysis(services: coldWarmupServices, profile: FixtureProfile(),
                                             deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })
        await coldWarmupEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)
        await coldWarmupEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        // Mutate ONLY today on both stores.
        try await addTodayDirtyWorkout(to: warmStore, deviceId: deviceId, nowMidnight: nowMidnight, nowTs: nowTs)
        try await addTodayDirtyWorkout(to: coldStore, deviceId: deviceId, nowMidnight: nowMidnight, nowTs: nowTs)

        // Reset service counters before Pass 2.
        warmServices.resetCounters()
        let coldServices = InstrumentedServices(reader: StoreReader(store: coldStore, activeDeviceId: deviceId,
                                                                    registeredWhoopIds: [deviceId]))
        let coldEngine = DailyAnalysis(services: coldServices, profile: FixtureProfile(),
                                       deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })

        // Pass 2: Warm incremental (`allowDayReuse = true`) vs Cold full (`allowDayReuse = false`).
        await warmEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: true)
        await coldEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        let warmStats = warmEngine.lastPassIncrementalStats
        let coldStats = coldEngine.lastPassIncrementalStats

        // ── 1. Verify DRAMATIC reduction in post-loop DB reads ───────────────────────────────────────
        XCTAssertGreaterThanOrEqual(warmStats.maxHRPeakCacheHits, 12,
                                    "clean past-day workout peaks hit in-memory cache (got \(warmStats.maxHRPeakCacheHits))")
        XCTAssertLessThan(warmStats.maxHRPeakHrReads, coldStats.maxHRPeakHrReads,
                          "warm incremental MaxHRPeak should only scan dirty-day workouts")
        XCTAssertGreaterThanOrEqual(warmStats.healthspanDayCacheHits, 6,
                                    "clean past days hit Healthspan zone cache (got \(warmStats.healthspanDayCacheHits))")
        XCTAssertLessThan(warmStats.healthspanHrReads, coldStats.healthspanHrReads,
                          "warm incremental Healthspan should skip HR reads for clean past days")
        XCTAssertEqual(warmStats.healthspanBodyMetricsReads, 0, "memoized bodyFat avoids bodyMetrics(days: 4_000)")
        XCTAssertEqual(warmStats.healthspanBodyMetricsCacheHits, 1)
        XCTAssertEqual(warmServices.bodyMetricsCalls, 0)
        XCTAssertEqual(coldServices.bodyMetricsCalls, 1)
        XCTAssertGreaterThanOrEqual(warmStats.manualWorkoutRescoreSkipped, 6,
                                    "clean past-day sparse manual workouts skip redundant hrSamples reads")
        XCTAssertLessThan(warmStats.manualWorkoutRescoreHrReads, coldStats.manualWorkoutRescoreHrReads)
        XCTAssertGreaterThanOrEqual(warmStats.recordedFillSkippedClean, 6,
                                    "clean past-day recorded workouts with fills skip fillRecorded")
        XCTAssertEqual(warmStats.rhythmAgeGravityReads, 0, "clean RhythmAge skips 7-day gravity scan")
        XCTAssertEqual(warmStats.rhythmAgeSkipped, 1)
        XCTAssertEqual(coldStats.rhythmAgeGravityReads, 1)
        XCTAssertEqual(warmStats.hrvDiagDeepSweeps, 0, "non-overcount dirty day skips heavy HRV diag sweep")
        XCTAssertLessThan(warmStats.totalPostLoopHrReads * 3, coldStats.totalPostLoopHrReads,
                          "warm incremental pass should issue dramatically fewer post-loop hrSamples reads "
                          + "(warm=\(warmStats.totalPostLoopHrReads) vs cold=\(coldStats.totalPostLoopHrReads))")

        // ── 2. Verify EXACT NUMERIC PARITY across all persisted tables & outputs ─────────────────────
        let warmDailies = try await warmStore.dailyMetrics(deviceId: computedId, from: oldestDay, to: newestDay)
        let coldDailies = try await coldStore.dailyMetrics(deviceId: computedId, from: oldestDay, to: newestDay)
        XCTAssertEqual(warmDailies.count, coldDailies.count)
        XCTAssertGreaterThanOrEqual(warmDailies.count, 6)
        for (w, c) in zip(warmDailies, coldDailies) {
            XCTAssertEqual(w.day, c.day)
            XCTAssertEqual(w.recovery, c.recovery, "Charge parity on \(w.day)")
            XCTAssertEqual(w.avgHrv, c.avgHrv, "HRV parity on \(w.day)")
            XCTAssertEqual(w.restingHr, c.restingHr, "RHR parity on \(w.day)")
            XCTAssertEqual(w.strain, c.strain, "Strain parity on \(w.day)")
            XCTAssertEqual(w.totalSleepMin, c.totalSleepMin, "Sleep parity on \(w.day)")
            XCTAssertEqual(w.respRateBpm, c.respRateBpm, "Resp parity on \(w.day)")
            XCTAssertEqual(w.activeKcalEst, c.activeKcalEst, "Calories parity on \(w.day)")
        }

        // MaxHRPeak exact parity
        let warmPeaks = try await warmStore.metricSeries(deviceId: computedId, key: DailyAnalysis.workoutPeakKey,
                                                         from: oldestDay, to: newestDay)
        let coldPeaks = try await coldStore.metricSeries(deviceId: computedId, key: DailyAnalysis.workoutPeakKey,
                                                         from: oldestDay, to: newestDay)
        XCTAssertEqual(warmPeaks, coldPeaks, "MaxHRPeak series must match identically")
        XCTAssertGreaterThanOrEqual(warmPeaks.count, 6)

        // Healthspan zone minutes & weekly series exact parity
        let hsKeys = [DailyAnalysis.healthspanZone13Key, DailyAnalysis.healthspanZone45Key]
            + DailyAnalysis.healthspanWeeklyKeys
        for key in hsKeys {
            let wPts = try await warmStore.metricSeries(deviceId: computedId, key: key,
                                                        from: HealthspanWindow.dayKey(oldestDay, plus: -14),
                                                        to: newestDay)
            let cPts = try await coldStore.metricSeries(deviceId: computedId, key: key,
                                                        from: HealthspanWindow.dayKey(oldestDay, plus: -14),
                                                        to: newestDay)
            XCTAssertEqual(wPts, cPts, "Healthspan metric '\(key)' must match identically")
        }

        // Rescored manual workouts exact parity
        let warmWorkouts = try await warmStore.workouts(deviceId: deviceId, from: nowMidnight - 7 * 86_400,
                                                        to: nowTs + 86_400, limit: 200)
        let coldWorkouts = try await coldStore.workouts(deviceId: deviceId, from: nowMidnight - 7 * 86_400,
                                                        to: nowTs + 86_400, limit: 200)
        XCTAssertEqual(warmWorkouts, coldWorkouts, "Workout rows (including rescored manual workouts) must match")

        // Recorded workout HR fills exact parity (ignore updatedAtTs wall clock)
        let warmFills = try await warmStore.workoutHeartRateFills(
            deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
            from: nowMidnight - 7 * 86_400, to: nowTs + 86_400)
        let coldFills = try await coldStore.workoutHeartRateFills(
            deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
            from: nowMidnight - 7 * 86_400, to: nowTs + 86_400)
        XCTAssertEqual(Set(warmFills.keys), Set(coldFills.keys))
        XCTAssertGreaterThanOrEqual(warmFills.count, 6)
        for key in warmFills.keys {
            let wf = try XCTUnwrap(warmFills[key])
            let cf = try XCTUnwrap(coldFills[key])
            XCTAssertEqual(wf.avgHr, cf.avgHr)
            XCTAssertEqual(wf.maxHr, cf.maxHr)
            XCTAssertEqual(wf.strain, cf.strain)
            XCTAssertEqual(wf.restingHrUsed, cf.restingHrUsed)
            XCTAssertEqual(wf.hrSource, cf.hrSource)
        }
    }

    func testBodyFatMutationInvalidatesHealthspanBodyFatCache() async throws {
        let deviceId = "my-whoop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let store = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                nowTs: nowTs, tzOffset: tzOffset)
        let services = InstrumentedServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                                registeredWhoopIds: [deviceId]))
        let engine = DailyAnalysis(services: services, profile: FixtureProfile(),
                                   deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })

        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)
        XCTAssertEqual(services.bodyMetricsCalls, 1)

        // Second pass with unchanged body_fat -> hits cache, 0 extra bodyMetrics calls.
        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: true)
        XCTAssertEqual(services.bodyMetricsCalls, 1)
        XCTAssertEqual(engine.lastPassIncrementalStats.healthspanBodyMetricsCacheHits, 1)

        // Mutate body_fat in SQLite -> fingerprint changes -> cache misses and re-reads.
        let today = AnalyticsEngine.dayString(nowMidnight, offsetSec: tzOffset)
        _ = try await store.upsertMetricSeries([MetricPoint(day: today, key: "body_fat", value: 15.2)],
                                               deviceId: MetricResolver.appleHealthSource)
        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: true)
        XCTAssertEqual(services.bodyMetricsCalls, 2)
        XCTAssertEqual(engine.lastPassIncrementalStats.healthspanBodyMetricsReads, 1)
    }

    func testOverCountNightRunsFullHrvDiagnosticWhileCleanNightTakesFastPath() async throws {
        let deviceId = "my-whoop"
        let computedId = deviceId + "-noop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let yesterdayMid = nowMidnight - 86_400
        let yesterdayKey = AnalyticsEngine.dayString(yesterdayMid, offsetSec: tzOffset)

        func runNight(overCount: Bool) async throws -> (stats: DailyAnalysis.PostLoopIncrementalStats,
                                                        lines: [String], overcountFlag: Double?) {
            let store = try await WhoopStore.inMemory()
            let registry = store.deviceRegistry
            try registry.add(PairedDevice(id: deviceId, brand: "WHOOP", model: "5.0", sourceKind: .liveBLE,
                                          capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
            try registry.setActive(deviceId)
            let sleepStart = yesterdayMid + 3_600
            let sleepDuration = 6 * 3_600
            var hr: [HRSample] = []
            var grav: [GravitySample] = []
            for s in stride(from: 0, to: sleepDuration, by: 10) {
                hr.append(HRSample(ts: sleepStart + s, bpm: 54))
                grav.append(GravitySample(ts: sleepStart + s, x: 0, y: 0, z: 1))
            }
            var rr: [RRInterval] = []
            for s in 0..<3_600 {
                rr.append(RRInterval(ts: sleepStart + s, rrMs: 950, ord: 0))
                if overCount {
                    // Duplicate beat per second -> coverage ~1.90 (> 1.10 ceiling) triggers over-count diag.
                    rr.append(RRInterval(ts: sleepStart + s, rrMs: 950, ord: 1))
                }
            }
            _ = try await store.insert(Streams(hr: hr, rr: rr, gravity: grav), deviceId: deviceId, clock: .strapClockRaw)
            let host = FixtureHost()
            host.healthspan = false
            host.rhythmAge = false
            let services = InstrumentedServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                                    registeredWhoopIds: [deviceId]))
            let engine = DailyAnalysis(services: services, profile: FixtureProfile(),
                                       deviceId: deviceId, host: host, messages: { "\($0)" })
            await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
            let flag = try await store.metricSeries(deviceId: computedId, key: "hrv_rr_overcount",
                                                    from: yesterdayKey, to: yesterdayKey).first?.value
            return (engine.lastPassIncrementalStats, host.lines, flag)
        }

        let clean = try await runNight(overCount: false)
        XCTAssertEqual(clean.stats.hrvDiagDeepSweeps, 0)
        XCTAssertEqual(clean.stats.hrvDiagFastPathSkips, 1)
        XCTAssertEqual(clean.overcountFlag, 0.0)
        XCTAssertFalse(clean.lines.contains(where: { $0.hasPrefix("hrv diag ") }))

        let over = try await runNight(overCount: true)
        XCTAssertEqual(over.stats.hrvDiagDeepSweeps, 1)
        XCTAssertEqual(over.stats.hrvDiagFastPathSkips, 0)
        XCTAssertEqual(over.overcountFlag, 1.0)
        XCTAssertTrue(over.lines.contains(where: { $0.hasPrefix("hrv diag ") }))
        XCTAssertTrue(over.lines.contains(where: { $0.hasPrefix("hrv dedup ") }))
    }

    /// RECOVERY-006: the pass stores why a night has no score. It must not store "still open" for a night that ended six hours
    /// ago just because the strap stayed on.
    func testAPassDoesNotCallTheNightOpenWhileTheStrapStaysOn() async throws {
        // 13:00 local whenever the test runs, so the fixture's night, 01:00 to 07:00, ended six hours ago.
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = (13 - (nowTs % 86_400) / 3_600) * 3_600
        HostTimeZone.configure(tzId: nil, tzOffsetSec: tzOffset, transitions: nil)
        defer { HostTimeZone.reset() }

        let deviceId = "my-whoop"
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let today = AnalyticsEngine.dayString(nowMidnight, offsetSec: tzOffset)
        let store = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight, nowTs: nowTs, tzOffset: tzOffset)
        // Awake and moving, strap on, from the wake to now.
        let awake = Array(stride(from: nowMidnight + 7 * 3_600, to: nowTs, by: 30))
        _ = try await store.insert(
            Streams(hr: awake.map { HRSample(ts: $0, bpm: 84) },
                    gravity: awake.enumerated().map { GravitySample(ts: $1, x: $0 % 2 == 0 ? 0.6 : -0.6, y: 0.3, z: 0.7) }),
            deviceId: deviceId, clock: .strapClockRaw)
        let reader = StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: [deviceId])
        let engine = DailyAnalysis(services: InstrumentedServices(reader: reader), profile: FixtureProfile(),
                                   deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })
        await engine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        let night = await CoreRead.day(today, reader: reader, now: Date(timeIntervalSince1970: Double(nowTs)))
        let day = try XCTUnwrap(night, "the pass found last night")
        XCTAssertEqual(day.sleepVerdict, .wakeLooksEarly, "the strap ran on past the wake")
        XCTAssertTrue(day.sleepSettled)
        let stored = try await store.metricSeries(deviceId: deviceId + "-noop", key: "charge_reason", from: today, to: today)
        let reason = try XCTUnwrap(stored.first?.value, "the pass stored a reason for today")
        XCTAssertNotEqual(reason, Double(ChargeReason.sleepUnsettled.rawValue))
    }

    func testFullNonReusePassResetsPostLoopCachesAndRescoresAllDays() async throws {
        let deviceId = "my-whoop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let store = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                nowTs: nowTs, tzOffset: tzOffset)
        let services = InstrumentedServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                                registeredWhoopIds: [deviceId]))
        let engine = DailyAnalysis(services: services, profile: FixtureProfile(),
                                   deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })

        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)
        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)
        // Warm incremental pass uses caches.
        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: true)
        XCTAssertGreaterThan(engine.lastPassIncrementalStats.maxHRPeakCacheHits, 0)
        XCTAssertGreaterThan(engine.lastPassIncrementalStats.healthspanDayCacheHits, 0)

        // Full non-reuse pass (`allowDayReuse = false`) must clear caches and rescan everything.
        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)
        XCTAssertEqual(engine.lastPassIncrementalStats.maxHRPeakCacheHits, 0)
        XCTAssertEqual(engine.lastPassIncrementalStats.healthspanDayCacheHits, 0)
        XCTAssertEqual(engine.lastPassIncrementalStats.healthspanBodyMetricsCacheHits, 0)
        XCTAssertGreaterThanOrEqual(engine.lastPassIncrementalStats.maxHRPeakHrReads, 4)
        XCTAssertGreaterThanOrEqual(engine.lastPassIncrementalStats.healthspanHrReads, 8)
    }

    /// [H1] An under-scored manual workout on a clean past day (even when carrying sparse live avgHr/strain)
    /// must NOT be skipped on a cold cache or when `distanceM` is edited on a warm cache; it must match a
    /// cold full pass (`allowDayReuse = false`).
    func testManualWorkoutWithPersistedHrStrainAndEditedDistanceRescoresWithParity() async throws {
        let deviceId = "my-whoop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let targetDayMid = nowMidnight - 2 * 86_400
        let wStart = targetDayMid + 13 * 3_600
        let wDuration = 20 * 60

        func makeStore() async throws -> WhoopStore {
            let store = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                    nowTs: nowTs, tzOffset: tzOffset)
            // Dense 20-minute HR trace for the past-day manual workout.
            let hr = (0..<wDuration).map { HRSample(ts: wStart + $0, bpm: 158) }
            _ = try await store.insert(Streams(hr: hr), deviceId: deviceId, clock: .strapClockRaw)
            return store
        }

        // What an older build worked out of a sparse live trace, with all its digits. A 2.0 is a number that a person types, and
        // no pass writes over it (`GivenFigures`).
        let sparse = 15.0 / 7

        // (a) Under-scored manual row that ALREADY has persisted avgHr + strain (`energyKcal <= 5.0`)
        // inserted on an already-settled clean past day (keeping the day's fingerprint unchanged).
        let incStore = try await makeStore()
        let fullStore = try await makeStore()
        let underScoredWithHrAndStrain = WorkoutRow(
            startTs: wStart, endTs: wStart + wDuration, sport: "Running", source: "manual",
            durationS: Double(wDuration), energyKcal: sparse, avgHr: 120, maxHr: 135,
            strain: 3.0, distanceM: 3_500, zonesJSON: nil, notes: nil, steps: nil
        )
        for store in [incStore, fullStore] {
            _ = try await store.upsertWorkouts([underScoredWithHrAndStrain], deviceId: deviceId)
            let warmup = DailyAnalysis(
                services: InstrumentedServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                                   registeredWhoopIds: [deviceId])),
                profile: FixtureProfile(), deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" }
            )
            await warmup.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)
            await warmup.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)
            // Re-write the under-scored row with a new distanceM (does NOT bump analysisInputRevision or
            // effortWorkoutSignature because [startTs, endTs) is unchanged -> day stays in `reusedDays`).
            let edited = WorkoutRow(
                startTs: wStart, endTs: wStart + wDuration, sport: "Running", source: "manual",
                durationS: Double(wDuration), energyKcal: sparse, avgHr: 120, maxHr: 135,
                strain: 3.0, distanceM: 5_000, zonesJSON: nil, notes: nil, steps: nil
            )
            _ = try await store.upsertWorkouts([edited], deviceId: deviceId)
        }

        // Fresh engine with `allowDayReuse: true` vs cold full pass (`allowDayReuse: false`).
        let incEngine = DailyAnalysis(
            services: InstrumentedServices(reader: StoreReader(store: incStore, activeDeviceId: deviceId,
                                                               registeredWhoopIds: [deviceId])),
            profile: FixtureProfile(), deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" }
        )
        let fullEngine = DailyAnalysis(
            services: InstrumentedServices(reader: StoreReader(store: fullStore, activeDeviceId: deviceId,
                                                               registeredWhoopIds: [deviceId])),
            profile: FixtureProfile(), deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" }
        )
        await incEngine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: true)
        await fullEngine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)

        let incRows = try await incStore.workouts(deviceId: deviceId, from: wStart, to: wStart, limit: 5)
        let fullRows = try await fullStore.workouts(deviceId: deviceId, from: wStart, to: wStart, limit: 5)
        let incRow = try XCTUnwrap(incRows.first)
        let fullRow = try XCTUnwrap(fullRows.first)
        XCTAssertEqual(incRow, fullRow, "H1: fresh incremental pass must rescore under-scored manual row identically")
        XCTAssertGreaterThan(incRow.energyKcal ?? 0, 50.0, "H1: under-scored row must actually be rescored from dense HR")

        // (b) Warm engine distanceM edit on a clean past day must miss ManualWorkoutRescoreCacheKey and rescore.
        let editedAgain = WorkoutRow(
            startTs: wStart, endTs: wStart + wDuration, sport: "Running", source: "manual",
            durationS: Double(wDuration), energyKcal: sparse, avgHr: 120, maxHr: 135,
            strain: 3.0, distanceM: 6_500, zonesJSON: nil, notes: nil, steps: nil
        )
        _ = try await incStore.upsertWorkouts([editedAgain], deviceId: deviceId)
        _ = try await fullStore.upsertWorkouts([editedAgain], deviceId: deviceId)
        await incEngine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: true)
        await fullEngine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)

        let incEditedRows = try await incStore.workouts(deviceId: deviceId, from: wStart, to: wStart, limit: 5)
        let fullEditedRows = try await fullStore.workouts(deviceId: deviceId, from: wStart, to: wStart, limit: 5)
        let incEdited = try XCTUnwrap(incEditedRows.first)
        let fullEdited = try XCTUnwrap(fullEditedRows.first)
        XCTAssertEqual(incEdited, fullEdited, "H1: warm engine must invalidate manual rescore cache on distanceM edit")
        XCTAssertGreaterThan(incEdited.energyKcal ?? 0, 50.0)
    }

    /// [H2] Changing `hrMaxOverride` resets the retained engine (`recordedWorkoutFillCache.populated == false`)
    /// while `hrmaxByDay` keeps past days in `reusedDays`. A fresh engine with `allowDayReuse: true` must still
    /// refill clean past-day recorded workouts with the new `maxHR` to match a cold full pass, and then hit
    /// cache on subsequent warm passes.
    func testFreshEngineRefillsCleanDayRecordedWorkoutsAfterHrMaxOverrideChange() async throws {
        let deviceId = "my-whoop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)

        let incStore = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                   nowTs: nowTs, tzOffset: tzOffset)
        let fullStore = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                    nowTs: nowTs, tzOffset: tzOffset)

        // Initial settled passes at hrMaxOverride = 190.
        for store in [incStore, fullStore] {
            let p190 = FixtureProfile(); p190.hrMaxOverride = 190
            let svc = InstrumentedServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                               registeredWhoopIds: [deviceId]), maxHR: 190)
            let eng = DailyAnalysis(services: svc, profile: p190, deviceId: deviceId,
                                    host: FixtureHost(), messages: { "\($0)" })
            await eng.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)
            await eng.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)
        }
        let beforeFills = try await incStore.workoutHeartRateFills(
            deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
            from: nowMidnight - 7 * 86_400, to: nowTs + 86_400)
        XCTAssertGreaterThanOrEqual(beforeFills.count, 6)

        // User lowers hrMaxOverride to 170 -> RetainedEngine creates a FRESH DailyAnalysis,
        // while past days remain in `reusedDays` (hrmaxByDay applies the new override starting today).
        let p170Inc = FixtureProfile(); p170Inc.hrMaxOverride = 170
        let incSvc = InstrumentedServices(reader: StoreReader(store: incStore, activeDeviceId: deviceId,
                                                              registeredWhoopIds: [deviceId]), maxHR: 170)
        let incEngine = DailyAnalysis(services: incSvc, profile: p170Inc, deviceId: deviceId,
                                      host: FixtureHost(), messages: { "\($0)" })

        let p170Full = FixtureProfile(); p170Full.hrMaxOverride = 170
        let fullSvc = InstrumentedServices(reader: StoreReader(store: fullStore, activeDeviceId: deviceId,
                                                               registeredWhoopIds: [deviceId]), maxHR: 170)
        let fullEngine = DailyAnalysis(services: fullSvc, profile: p170Full, deviceId: deviceId,
                                       host: FixtureHost(), messages: { "\($0)" })

        await incEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: true)
        await fullEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        let incFills = try await incStore.workoutHeartRateFills(
            deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
            from: nowMidnight - 7 * 86_400, to: nowTs + 86_400)
        let fullFills = try await fullStore.workoutHeartRateFills(
            deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
            from: nowMidnight - 7 * 86_400, to: nowTs + 86_400)
        XCTAssertEqual(Set(incFills.keys), Set(fullFills.keys))
        var anyStrainChanged = false
        for key in incFills.keys {
            let inf = try XCTUnwrap(incFills[key])
            let ff = try XCTUnwrap(fullFills[key])
            XCTAssertEqual(inf.avgHr, ff.avgHr)
            XCTAssertEqual(inf.maxHr, ff.maxHr)
            XCTAssertEqual(inf.strain, ff.strain, "H2: fresh engine must recompute fill strain at new maxHR")
            XCTAssertEqual(inf.restingHrUsed, ff.restingHrUsed)
            if inf.strain != beforeFills[key]?.strain { anyStrainChanged = true }
        }
        XCTAssertTrue(anyStrainChanged, "H2: lowering maxHR from 190 to 170 must update recorded workout strain")

        // Subsequent warm pass on the SAME retained engine hits recordedWorkoutFillCache with 0 fill calls.
        incSvc.resetCounters()
        await incEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: true)
        XCTAssertEqual(incSvc.fillRecordedCalls, 0, "H2: warm pass after refill skips clean recorded workouts")
        XCTAssertGreaterThanOrEqual(incEngine.lastPassIncrementalStats.recordedFillSkippedClean, 6)
    }

    /// [M1] `bodyFatStoreFingerprint` must ignore unrelated `bodyMeasurement` markers (like `waist`) and
    /// invalidate immediately on an interior `labMarker` `body_fat` date/takenAt edit that preserves
    /// COUNT, MIN, MAX, SUM, and SUM(value^2).
    func testBodyFatLabMarkerInteriorDateEditInvalidatesCacheWithExactParity() async throws {
        let deviceId = "my-whoop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let store = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                nowTs: nowTs, tzOffset: tzOffset)

        let d10 = AnalyticsEngine.dayString(nowMidnight - 10 * 86_400, offsetSec: tzOffset)
        let d5 = AnalyticsEngine.dayString(nowMidnight - 5 * 86_400, offsetSec: tzOffset)
        let d4 = AnalyticsEngine.dayString(nowMidnight - 4 * 86_400, offsetSec: tzOffset)
        let d1 = AnalyticsEngine.dayString(nowMidnight - 1 * 86_400, offsetSec: tzOffset)

        _ = try await store.upsertLabMarkers([
            LabMarkerRow(id: "bf-10", deviceId: deviceId, markerKey: "body_fat", category: "bodyMeasurement",
                         day: d10, takenAt: nowMidnight - 10 * 86_400 + 3_600, value: 18.0, valueText: nil,
                         unit: "%", source: "manual", note: nil, referenceText: nil),
            LabMarkerRow(id: "bf-5", deviceId: deviceId, markerKey: "body_fat", category: "bodyMeasurement",
                         day: d5, takenAt: nowMidnight - 5 * 86_400 + 3_600, value: 17.0, valueText: nil,
                         unit: "%", source: "manual", note: nil, referenceText: nil),
            LabMarkerRow(id: "bf-1", deviceId: deviceId, markerKey: "body_fat", category: "bodyMeasurement",
                         day: d1, takenAt: nowMidnight - 1 * 86_400 + 3_600, value: 16.0, valueText: nil,
                         unit: "%", source: "manual", note: nil, referenceText: nil),
        ])

        let services = InstrumentedServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                                registeredWhoopIds: [deviceId]))
        let engine = DailyAnalysis(services: services, profile: FixtureProfile(),
                                   deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })

        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: false)
        XCTAssertEqual(services.bodyMetricsCalls, 1)

        // Adding an unrelated `waist` marker in `bodyMeasurement` must NOT invalidate bodyFat cache.
        _ = try await store.upsertLabMarkers([
            LabMarkerRow(id: "waist-1", deviceId: deviceId, markerKey: "waist", category: "bodyMeasurement",
                         day: d1, takenAt: nowMidnight - 1 * 86_400 + 7_200, value: 82.0, valueText: nil,
                         unit: "cm", source: "manual", note: nil, referenceText: nil),
        ])
        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: true)
        XCTAssertEqual(services.bodyMetricsCalls, 1, "M1: unrelated waist marker must not invalidate body_fat cache")
        XCTAssertEqual(engine.lastPassIncrementalStats.healthspanBodyMetricsCacheHits, 1)

        // Edit the INTERIOR body_fat reading's date/takenAt in place (d5 -> d4), preserving COUNT=3,
        // MIN(day)=d10, MAX(day)=d1, MIN(takenAt), MAX(takenAt), SUM(value), and SUM(value^2)!
        let removedInterior = try await store.deleteLabMarker(id: "bf-5")
        XCTAssertTrue(removedInterior)
        _ = try await store.upsertLabMarkers([
            LabMarkerRow(id: "bf-5", deviceId: deviceId, markerKey: "body_fat", category: "bodyMeasurement",
                         day: d4, takenAt: nowMidnight - 4 * 86_400 + 3_600, value: 17.0, valueText: nil,
                         unit: "%", source: "manual", note: nil, referenceText: nil),
        ])
        await engine.analyzeRecent(maxDays: 5, force: true, allowDayReuse: true)
        XCTAssertEqual(services.bodyMetricsCalls, 2,
                       "M1: interior body_fat date edit must invalidate exact order-sensitive fingerprint")
        XCTAssertEqual(engine.lastPassIncrementalStats.healthspanBodyMetricsReads, 1)
    }

    /// [M2] On a non-overcount night (`coverage <= 1.10`) whose respiration is `nil` (e.g. banked RR with
    /// low `beatAccurateFraction` failing the RSA gate), the HRV diagnostic fast path must still populate
    /// `respGateAcc` so `#1331` `respRateLogLine` emits `beatAccurate=... rrIntegrity=...`.
    func testFastPathPreservesRespRateLogLineWhenRespirationIsNil() async throws {
        let deviceId = "my-whoop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: nowTs)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let yesterdayMid = nowMidnight - 86_400
        let yesterdayKey = AnalyticsEngine.dayString(yesterdayMid, offsetSec: tzOffset)

        let store = try await WhoopStore.inMemory()
        let registry = store.deviceRegistry
        try registry.add(PairedDevice(id: deviceId, brand: "WHOOP", model: "5.0", sourceKind: .liveBLE,
                                      capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
        try registry.setActive(deviceId)

        let sleepStart = yesterdayMid + 3_600
        let sleepDuration = 6 * 3_600
        var hr: [HRSample] = []
        var grav: [GravitySample] = []
        for s in stride(from: 0, to: sleepDuration, by: 10) {
            hr.append(HRSample(ts: sleepStart + s, bpm: 54))
            grav.append(GravitySample(ts: sleepStart + s, x: 0, y: 0, z: 1))
        }
        // Banked-style RR: 5 intervals stamped on the SAME second every 5 seconds -> coverage = 1.00
        // (plausible, NOT over-counted), but beatAccurateFraction = 0.0 (fails RSA gate -> respRateBpm == nil).
        var rr: [RRInterval] = []
        for bucket in stride(from: 0, to: 3_600, by: 5) {
            for ord in 0..<5 {
                rr.append(RRInterval(ts: sleepStart + bucket, rrMs: 1_000, ord: ord))
            }
        }
        _ = try await store.insert(Streams(hr: hr, rr: rr, gravity: grav), deviceId: deviceId, clock: .strapClockRaw)

        let host = FixtureHost()
        host.healthspan = false
        host.rhythmAge = false
        host.traces = []
        let services = InstrumentedServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                                registeredWhoopIds: [deviceId]))
        let engine = DailyAnalysis(services: services, profile: FixtureProfile(),
                                   deviceId: deviceId, host: host, messages: { "\($0)" })
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)

        XCTAssertEqual(engine.lastPassIncrementalStats.hrvDiagDeepSweeps, 0, "M2: non-overcount night stays on fast path")
        XCTAssertEqual(engine.lastPassIncrementalStats.hrvDiagFastPathSkips, 1)
        let respLine = host.lines.first { $0.hasPrefix("resp day=\(yesterdayKey) ") }
        let line = try XCTUnwrap(respLine, "M2: respRateLogLine must be emitted")
        XCTAssertTrue(line.contains("rpm=nil"), "M2: banked RR should yield nil respiration (\(line))")
        XCTAssertTrue(line.contains("beatAccurate="), "M2: fast path must preserve beatAccurate on nil resp (\(line))")
        XCTAssertTrue(line.contains("rrIntegrity=plausible"), "M2: fast path must preserve rrIntegrity (\(line))")
    }

    /// A same-timestamp BPM update in the 00:00..04:00 early-morning tail of `day + 1` (inside `GooseDay(day)`,
    /// leaving `hrFingerprint` count and `maxTs` unchanged while `day` stays in `reusedDays`), combined with an
    /// unrelated dirty workout on today, must invalidate `HealthspanZoneCache` for `day` and match a cold full pass
    /// while older clean past days still hit the cache.
    func testEarlyMorningSameTimestampBpmOverwriteInvalidatesPreviousGooseDayWhileCleanDaysHitCache() async throws {
        // At UTC+2, `d3Key`'s night-scan window ends at `d2Mid` (22:00 UTC on `d3`), while `earlyStart` (02:30 local
        // on `d2`, 00:30 UTC on `d2`) sits inside `GooseDay(d3Key)` (`[04:00 d3, 04:00 d2)`) and stamps only `d2`'s
        // UTC revision bucket — so `d3Key` remains in `reusedDays` and only `[dayStart, dayEnd - 1]` revision checks
        // can invalidate `d3Key`'s cached zone minutes.
        let tzOffset = 2 * 3_600
        HostTimeZone.configure(tzId: nil, tzOffsetSec: tzOffset, transitions: nil)
        defer { HostTimeZone.reset() }

        let deviceId = "my-whoop"
        let computedId = deviceId + "-noop"
        let nowTs = Int(Date().timeIntervalSince1970)
        let nowMidnight = DailyAnalysis.midnightLocal(nowTs, offsetSec: tzOffset)
        let oldestDay = AnalyticsEngine.dayString(nowMidnight - 7 * 86_400, offsetSec: tzOffset)
        let newestDay = AnalyticsEngine.dayString(nowMidnight, offsetSec: tzOffset)
        let d3Mid = nowMidnight - 3 * 86_400
        let d2Mid = nowMidnight - 2 * 86_400
        let d3Key = AnalyticsEngine.dayString(d3Mid, offsetSec: tzOffset)
        let earlyStart = d2Mid + 2 * 3_600 + 1_800
        let earlyDuration = 15 * 60

        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("dirty-early-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let warmPath = dir.appendingPathComponent("warm.sqlite").path
        let coldPath = dir.appendingPathComponent("cold.sqlite").path
        var warmStore = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                    nowTs: nowTs, tzOffset: tzOffset, includeTodaySleep: false, path: warmPath)
        var coldStore = try await seedMultiDayStore(deviceId: deviceId, nowMidnight: nowMidnight,
                                                    nowTs: nowTs, tzOffset: tzOffset, includeTodaySleep: false, path: coldPath)
        defer {
            try? warmStore.close()
            try? coldStore.close()
            try? FileManager.default.removeItem(at: dir)
        }

        let d3YogaStart = d3Mid + 15 * 3_600
        let d3YogaDuration = 10 * 60
        // Cover d3's seeded 15:00 Yoga span so every workout on GooseDay(d3Key) has usable HR and healthspanPass
        // stores a real hs_zone45_min row for d3Key, while other days keep their uncovered sparse workouts.
        let d3YogaHr = (0..<d3YogaDuration).map { HRSample(ts: d3YogaStart + $0, bpm: 95) }
        let initialEarlyHr = (0..<earlyDuration).map { HRSample(ts: earlyStart + $0, bpm: 130) }
        let earlyWorkout = WorkoutRow(
            startTs: earlyStart, endTs: earlyStart + earlyDuration, sport: "Cycling", source: "manual",
            durationS: Double(earlyDuration), energyKcal: 140, avgHr: 130, maxHr: 130,
            strain: 6.0, distanceM: 6_000, zonesJSON: nil, notes: nil, steps: nil
        )
        for store in [warmStore, coldStore] {
            _ = try await store.insert(Streams(hr: d3YogaHr + initialEarlyHr), deviceId: deviceId, clock: .strapClockRaw)
            _ = try await store.upsertWorkouts([earlyWorkout], deviceId: deviceId)
        }

        let warmServices = InstrumentedServices(reader: StoreReader(store: warmStore, activeDeviceId: deviceId,
                                                                    registeredWhoopIds: [deviceId]))
        let warmHost = FixtureHost()
        let warmEngine = DailyAnalysis(services: warmServices, profile: FixtureProfile(),
                                       deviceId: deviceId, host: warmHost, messages: { "\($0)" })
        await warmEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)
        await warmEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        let coldWarmupServices = InstrumentedServices(reader: StoreReader(store: coldStore, activeDeviceId: deviceId,
                                                                          registeredWhoopIds: [deviceId]))
        let coldWarmupEngine = DailyAnalysis(services: coldWarmupServices, profile: FixtureProfile(),
                                             deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })
        await coldWarmupEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)
        await coldWarmupEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        let d3Span = try XCTUnwrap(GooseDay(iso: d3Key)?.span)
        let fpBefore = try await warmStore.hrFingerprint(deviceId: deviceId,
                                                         from: d3Span.lowerBound, to: d3Span.upperBound - 1)
        let zone45BeforeRows = try await warmStore.metricSeries(
            deviceId: computedId, key: DailyAnalysis.healthspanZone45Key, from: d3Key, to: d3Key
        )
        let zone45Before = try XCTUnwrap(zone45BeforeRows.first?.value)

        // Overwrite BPM in place on existing timestamps in 02:30..02:45 local of `d2` (unchanged count and maxTs),
        // plus an unrelated dirty workout on today.
        try warmStore.close()
        try coldStore.close()
        for path in [warmPath, coldPath] {
            let fixture: any DatabaseWriter = try DatabaseQueue(path: path)
            defer { try? fixture.close() }
            try await fixture.write { [deviceId, earlyStart, earlyDuration] db in
                try db.execute(
                    sql: "UPDATE hrSample SET bpm = 182 WHERE deviceId = ? AND ts >= ? AND ts < ?",
                    arguments: [deviceId, earlyStart, earlyStart + earlyDuration]
                )
                try WhoopStore.markAnalysisInputsChanged(db, deviceId: deviceId, timestamps: [earlyStart])
            }
        }
        warmStore = try await WhoopStore(path: warmPath, pruneUndoOnOpen: false)
        coldStore = try await WhoopStore(path: coldPath, pruneUndoOnOpen: false)
        warmServices.reader = StoreReader(store: warmStore, activeDeviceId: deviceId, registeredWhoopIds: [deviceId])
        for store in [warmStore, coldStore] {
            try await addTodayDirtyWorkout(to: store, deviceId: deviceId, nowMidnight: nowMidnight, nowTs: nowTs)
        }

        let fpAfter = try await warmStore.hrFingerprint(deviceId: deviceId,
                                                        from: d3Span.lowerBound, to: d3Span.upperBound - 1)
        XCTAssertEqual(fpAfter.count, fpBefore.count, "same-timestamp BPM update leaves HR count unchanged")
        XCTAssertEqual(fpAfter.maxTs, fpBefore.maxTs, "same-timestamp BPM update leaves HR maxTs unchanged")

        warmHost.lines.removeAll()
        warmServices.resetCounters()
        let coldServices = InstrumentedServices(reader: StoreReader(store: coldStore, activeDeviceId: deviceId,
                                                                    registeredWhoopIds: [deviceId]))
        let coldEngine = DailyAnalysis(services: coldServices, profile: FixtureProfile(),
                                       deviceId: deviceId, host: FixtureHost(), messages: { "\($0)" })

        await warmEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: true)
        await coldEngine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)

        let warmStats = warmEngine.lastPassIncrementalStats
        let coldStats = coldEngine.lastPassIncrementalStats
        XCTAssertFalse(warmHost.lines.contains { $0.hasPrefix("reuse day=\(d3Key) reuse=false") },
                       "d3 night scan stays reused while its 00:00..04:00 tail moved")
        XCTAssertGreaterThanOrEqual(warmStats.healthspanDayCacheHits, 4,
                                    "older clean past days still hit Healthspan zone cache (got \(warmStats.healthspanDayCacheHits))")
        XCTAssertLessThan(warmStats.healthspanHrReads, coldStats.healthspanHrReads)

        let zone45AfterRows = try await warmStore.metricSeries(
            deviceId: computedId, key: DailyAnalysis.healthspanZone45Key, from: d3Key, to: d3Key
        )
        let zone45After = try XCTUnwrap(zone45AfterRows.first?.value)
        XCTAssertGreaterThan(zone45After, zone45Before + 14.0,
                             "early-morning Zone 5 BPM overwrite must invalidate d3 HealthspanZoneCache")

        let hsKeys = [DailyAnalysis.healthspanZone13Key, DailyAnalysis.healthspanZone45Key]
            + DailyAnalysis.healthspanWeeklyKeys
        for key in hsKeys {
            let wPts = try await warmStore.metricSeries(deviceId: computedId, key: key,
                                                        from: HealthspanWindow.dayKey(oldestDay, plus: -14),
                                                        to: newestDay)
            let cPts = try await coldStore.metricSeries(deviceId: computedId, key: key,
                                                        from: HealthspanWindow.dayKey(oldestDay, plus: -14),
                                                        to: newestDay)
            XCTAssertEqual(wPts, cPts, "Healthspan metric '\(key)' must match cold pass after early-morning BPM update")
        }
    }
}
