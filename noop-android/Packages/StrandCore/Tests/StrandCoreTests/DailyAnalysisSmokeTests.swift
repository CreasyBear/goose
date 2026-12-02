import XCTest
import GRDB
import StrandAnalytics
@testable import StrandCore
import WhoopProtocol
import WhoopStore

/// The whole daily pass runs inside StrandCore against a real store, with platform services reduced to what a
/// store alone can answer. On Android this is the proof that the engine runs there, not only that it builds.
@MainActor
final class DailyAnalysisSmokeTests: XCTestCase {
    private final class StoreServices: AnalysisDataServices {
        let reader: StoreReader
        var days: [DailyMetric] = []
        private(set) var refreshes = 0
        private(set) var cardioRecomputes = 0
        private(set) var energyRefreshDays: [Int] = []

        init(reader: StoreReader) { self.reader = reader }

        /// Runs once, inside the next `storeHandle` call (the first read of a pass), then clears itself.
        var onStoreHandle: (@MainActor () -> Void)?
        private(set) var storeHandleCalls = 0
        func storeHandle() async -> WhoopStore? {
            storeHandleCalls += 1
            if let hook = onStoreHandle { onStoreHandle = nil; hook() }
            return reader.store
        }
        func refresh(days nDays: Int) async { refreshes += 1 }
        func dailyMetrics(fromDay: String, toDay: String) async -> [DailyMetric] {
            await reader.unionDailyMetrics(from: fromDay, to: toDay)
        }
        func fillCardioLoadLedger() async {}
        func recomputeCardioLoadHistory() async { cardioRecomputes += 1 }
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
        func refreshWhoopEnergyModel(days: Int, profile: UserProfile) async -> Bool {
            energyRefreshDays.append(days)
            return true
        }
        func noteEnergyInputsRederived(dayStartTs: Int) async {}
        func fillRecordedWorkoutHeartRate(from: Int, to: Int) async throws -> Int { 0 }
        func fillAppleWorkoutHeartRate(from: Int, to: Int) async throws -> Int { 0 }
        func ensureEnergyHistoryCurrent(profile: UserProfile, waitIfRunning: Bool) async {}
        func dismissedSleepWindows() -> [(start: Int, end: Int)] { [] }
        var dismissedWorkoutSpans: [String] = []
        func rawWorkoutRows(from lo: Int, to hi: Int) async -> [WorkoutRow] {
            await reader.rawWorkoutRows(from: lo, to: hi, dismissedDetectedSpans: dismissedWorkoutSpans)
        }
        func dismissedDetectedWorkoutWindows() -> [Range<Int>] { WorkoutSource.dismissedWindows(dismissedWorkoutSpans) }
        func correctLegacyWorkoutEnergy(profile base: UserProfile) async throws -> Int? { nil }
        func bodyMetrics(days: Int) async -> BodyMetrics {
            await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: days)
        }
        func weightSeries(days: Int) async -> [WeightPoint] {
            await WeightSeries.series(reader: reader, from: "0000-01-01", to: "9999-12-31")
        }
        func agelessLongSessions(days: Int) async -> [HealthspanVO2.LongSession] { [] }
        func trainingSessions(from lo: Int, to hi: Int) async -> TrainingSessionFusionResult {
            TrainingSessionResolver.resolve(rows: [], metadata: [], links: [], preferences: [])
        }
    }

    private final class Profile: AnalysisProfileSource {
        var age = 35
        var sex = "male"
        var weightKg = 80.0
        var heightCm = 180.0
        var waistCm = 0.0
        var hrMaxOverride = 0
        var hrMax: Int { 190 }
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
    private final class Host: AnalysisHost {
        var lines: [String] = []
        var bools: [String: Bool] = [:]
        var strings: [String: String] = [:]
        var sleepStagerMethod: SleepStager.Method = .v1
        var dayCycleMode: DayCycleMode = .persisted(nil)
        var traces: Set<TestDomain> = []
        func analysisSettings() -> AnalysisSettings {
            AnalysisSettings(spo2CandidateDisplay: false, sleepStagerV2: false,
                             motionAwareWake: false, deepHrvWindow: false, dayCycleMode: dayCycleMode,
                             rhythmAge: false, healthspan: false, hrvBaselineEpoch: 0, recoveryBaselineEpoch: 0,
                             traces: traces, sleepStagerMethod: sleepStagerMethod)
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

    func testAPassOverAStoreWithNoHeartRateFinishesWithNothingScored() async throws {
        let store = try await WhoopStore.inMemory()
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let host = Host()
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: host,
                                   messages: { "\($0)" })

        await engine.analyzeRecent(maxDays: 3, force: true, allowDayReuse: false)

        XCTAssertTrue(engine.results.isEmpty)
        XCTAssertFalse(engine.computing)
        XCTAssertNil(engine.analysisProgress, "progress is cleared on every exit")
        XCTAssertNotNil(engine.note, "a pass with nothing to score says so")
    }

    /// A data delete landing while a pass reads must not be undone by that pass's writes. The pass is
    /// dropped, the delete runs once it has ended, and the delete's re-score takes the dropped pass along
    /// with its whole window, so a wide pass does not come back as the default 21 days.
    func testADataDeleteDuringAPassDropsItAndTheRescoreKeepsItsWindow() async throws {
        let store = try await WhoopStore.inMemory()
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let host = Host()
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: host,
                                   messages: { "\($0)" })
        var relaunched: [Int] = []
        engine.launchRescoreAfterDataDelete = { [weak engine] days in
            relaunched.append(days)
            Task { await engine?.analyzeRecent(maxDays: days, force: true, allowDayReuse: false) }
        }
        var deletedWhileComputing: Bool?
        var laterPassWindows: [Int] = []
        var delete: Task<Void, Never>?
        services.onStoreHandle = { [weak engine] in
            delete = Task {
                await engine?.withScoringHeld {
                    deletedWhileComputing = engine?.computing
                    services.onStoreHandle = { laterPassWindows.append(engine?.analysisProgress?.totalDays ?? -1) }
                }
            }
        }

        await engine.analyzeRecent(maxDays: 40, force: true, allowDayReuse: false)
        await delete?.value

        XCTAssertEqual(deletedWhileComputing, false, "the delete waits for the running pass to end")
        XCTAssertEqual(relaunched, [21], "one re-score follows the delete")
        XCTAssertEqual(laterPassWindows, [40], "the re-score takes the dropped pass along with its window")
        XCTAssertFalse(engine.computing)
        XCTAssertFalse(engine.isScoringHeldForDataDelete)
    }

    /// With no pass running the delete runs at once and is followed by one re-score.
    func testADataDeleteWithNoPassRunningRunsAtOnceAndRescores() async throws {
        let store = try await WhoopStore.inMemory()
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: Host(),
                                   messages: { "\($0)" })
        var relaunched: [Int] = []
        engine.launchRescoreAfterDataDelete = { relaunched.append($0) }
        var ran = false
        await engine.withScoringHeld { ran = true }
        XCTAssertTrue(ran)
        XCTAssertEqual(relaunched, [21])
        XCTAssertEqual(services.storeHandleCalls, 0, "no pass ran around the delete")
    }

    /// Local midnight `daysAgo` calendar days back. Counted in days, not 24-hour steps, so a DST change
    /// inside the window cannot fold two keys onto one date late in the evening.
    private func dayStart(_ daysAgo: Int) -> Date {
        Calendar.current.date(byAdding: .day, value: -daysAgo, to: Calendar.current.startOfDay(for: Date()))!
    }

    private func dayKey(_ daysAgo: Int) -> String {
        StoreReader.localDayKey(dayStart(daysAgo))
    }

    func testDistantWhoop4SkinAnchorChangeMatchesForcedScores() async throws {
        let owner = "skin-anchor-fixture", computed = owner + "-noop"
        let midnight = HostTimeZone.startOfDayEpoch(for: Date())
        let older = midnight - 6 * 86400 + 3600, newer = midnight - 86400 + 3600
        let day = HostTimeZone.dayKey(forEpoch: older)
        let bounds = try XCTUnwrap(DailyAnalysis.sleepReadWindow(forDay: day, now: Int(Date().timeIntervalSince1970)))

        func run(reuse: Bool) async throws -> [[Row]] {
            let store = try await WhoopStore.inMemory()
            let registry = DeviceRegistryStore(dbQueue: store.registryWriter)
            try registry.add(PairedDevice(id: owner, brand: "WHOOP", model: "4.0", sourceKind: .liveBLE,
                                          capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
            try registry.setActive(owner)
            let host = Host()
            let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner]))
            let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: owner, host: host, messages: { "\($0)" })
            for start in [older, newer] {
                let hr = (0..<7200).map { HRSample(ts: start + $0, bpm: 55) }
                let grav = hr.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
                let skin = (0..<1200).map { SkinTempSample(ts: start + $0, raw: 1290) }
                try await store.insert(Streams(hr: hr, skinTemp: skin, gravity: grav), deviceId: owner)
            }
            func anchor() async throws -> Double? {
                let rows = try await store.skinTempSamples(deviceId: owner, from: older, to: newer + 7200, limit: Int.max)
                return Whoop4SkinTemp.deviceAnchorRaw(rows.map(\.raw))
            }
            let firstAnchor = try await anchor()
            XCTAssertEqual(firstAnchor, 1290)
            await engine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: false)
            let before = try await store.dailyMetrics(deviceId: computed, from: day, to: day)
            XCTAssertEqual(before.first?.skinTempC, 33)
            let revision = try await store.analysisInputRevision(deviceId: owner, from: bounds.from, to: bounds.to)
            XCTAssertEqual(revision.inputRevision, 1)
            let warmer = (1200..<4200).map { SkinTempSample(ts: newer + $0, raw: 1420) }
            try await store.insert(Streams(skinTemp: warmer), deviceId: owner)
            let nextRevision = try await store.analysisInputRevision(deviceId: owner, from: bounds.from, to: bounds.to)
            let nextAnchor = try await anchor()
            XCTAssertEqual(nextRevision, revision)
            XCTAssertEqual(nextAnchor, 1420)
            await engine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: reuse)
            let after = try await store.dailyMetrics(deviceId: computed, from: day, to: day)
            XCTAssertEqual(after.count, 1)
            XCTAssertNil(after.first?.skinTempC, "older local revision \(revision.inputRevision), got \(String(describing: after.first?.skinTempC))")
            let snapshot = try await store.registryWriter.read { db in
                try ["SELECT * FROM dailyMetric ORDER BY deviceId,day",
                     "SELECT * FROM dayScanFingerprint ORDER BY deviceId,day",
                     "SELECT * FROM sleepSession ORDER BY deviceId,startTs",
                     "SELECT * FROM metricSeries ORDER BY deviceId,day,key",
                     "SELECT * FROM scoreInputProvenance ORDER BY deviceId,day,key",
                     "SELECT key,value FROM coreHostState WHERE key GLOB 'sleep.epochs*' ORDER BY key"].map {
                    try Row.fetchAll(db, sql: $0)
                }
            }
            if reuse {
                host.lines.removeAll()
                await engine.analyzeRecent(maxDays: 8, force: true, allowDayReuse: true)
                XCTAssertTrue(host.lines.contains { $0.hasPrefix("re-score: scanned 0 day(s), reused 4 ") })
            }
            return snapshot
        }
        let reference = try await run(reuse: false)
        let incremental = try await run(reuse: true)
        XCTAssertEqual(incremental, reference, "persisted metrics, sessions, series, score ownership and sleep sidecars")
    }

    func testMGPolicyUpgradeReplacesStoredDayOnceWithoutNewRawRows() async throws {
        let store = try await WhoopStore.inMemory()
        let owner = "synthetic-strap", computed = owner + "-noop"
        let start = Int(dayStart(1).timeIntervalSince1970) + 3600
        let day = dayKey(1)
        let hr = (0..<7200).map { HRSample(ts: start + $0, bpm: 55) }
        let gravity = hr.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
        try await store.insert(Streams(hr: hr, gravity: gravity), deviceId: owner)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner]))
        let host = Host()
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: owner, host: host, messages: { "\($0)" })
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: true)
        let watermark = try XCTUnwrap(host.strings["noop.analyzeWatermark"])
        let nights = try await store.sleepSessions(deviceId: computed, from: start, to: start + 7200, limit: 2)
        let night = try XCTUnwrap(nights.first)
        let key = "sleep.epochs.v1:\(computed):\(night.startTs)"
        let expected = try XCTUnwrap(store.getThrowing(key))
        let before = try await store.dayScanFingerprints(deviceId: computed, from: day, to: day)
        host.strings["noop.analyzeWatermark"] = watermark.replacingOccurrences(of: "sleep-policy-2", with: "w52-v1")
        try await store.registryWriter.write { db in
            try db.execute(sql: "UPDATE dayScanFingerprint SET scoringVersion = 1 WHERE deviceId = ?", arguments: [computed])
            try db.execute(sql: "UPDATE dailyMetric SET totalSleepMin = 0.5 WHERE deviceId = ?", arguments: [computed])
        }
        try store.setThrowing(key, value: "old-sidecar")
        for pass in 0..<2 {
            host.lines.removeAll()
            await engine.analyzeRecent(maxDays: 2, force: false, allowDayReuse: true)
            let after = try await store.dayScanFingerprints(deviceId: computed, from: day, to: day)
            let metrics = try await store.dailyMetrics(deviceId: computed, from: day, to: day)
            XCTAssertEqual(after[day]?.inputRevision, before[day]?.inputRevision)
            XCTAssertEqual(after[day]?.scoringVersion, 2)
            XCTAssertGreaterThan(metrics.first?.totalSleepMin ?? 0, 60)
            XCTAssertEqual(try store.getThrowing(key), expected)
            XCTAssertEqual(host.strings["noop.analyzeWatermark"], watermark)
            XCTAssertEqual(host.lines.contains { $0.hasPrefix("reuse day=\(day) reuse=false") }, pass == 0)
        }
    }

    func testColdSplitAndWakeEditsChangeRawScanProvenanceWithoutRawWrites() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("fixture.sqlite").path
        let owner = "fixture-splits", computed = owner + "-noop"
        let midnight = HostTimeZone.startOfDayEpoch(for: Date()) - 2 * 86400
        let spans = [(midnight + 3600, midnight + 10800), (midnight + 18000, midnight + 21600),
                     (midnight + 32400, midnight + 36000)]
        let day = HostTimeZone.dayKey(forEpoch: midnight + 10800)
        let actions = try SleepNightOverrides(deviceId: computed, nightDate: day)
        let source = try await WhoopStore(path: path)
        for (start, end) in spans {
            let stages = AnalyticsEngine.encodeStages([StageSegment(start: start, end: end, stage: "light")])
            let night = CachedSleepSession(startTs: start, endTs: end, efficiency: 1, restingHr: 55,
                                           avgHrv: 45, stagesJSON: stages)
            _ = try await source.upsertSleepSessions([night], deviceId: owner)
            let hr = stride(from: start, to: end, by: 5).map { HRSample(ts: $0, bpm: 55) }
            try await source.insert(Streams(hr: hr), deviceId: owner)
        }
        func scan(reuse: Bool) async throws -> ([MetricPoint], [String: String]) {
            // An independent connection and host model a restart between durable action and scoring.
            let store = try await WhoopStore(path: path)
            let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner]))
            let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: owner, host: Host(),
                                       messages: { "\($0)" })
            await engine.analyzeRecent(maxDays: 4, force: true, allowDayReuse: reuse)
            var points: [MetricPoint] = []
            for key in SleepProvenanceKeys.all.sorted() {
                points += try await store.metricSeries(deviceId: computed, key: key, from: day, to: day)
            }
            return (points, store.coreHostStateAll().filter { $0.key.hasPrefix("sleep.epochs.") })
        }
        let original = try await scan(reuse: false)
        XCTAssertFalse(original.0.isEmpty)
        let raw = try await source.sensorWriteSeq()
        let ids = spans.suffix(2).map { "\(computed):\($0.0)" }
        _ = try await actions.mergeSplit(store: source, sessionIds: ids, nowEpochMs: spans[2].1 * 1000)
        try await actions.confirmWake(store: source, sessionId: ids[1], endEpochMs: spans[2].1 * 1000,
                                      nowEpochMs: spans[2].1 * 1000)
        try await source.registryWriter.write { db in
            try db.execute(sql: """
                CREATE TRIGGER fail_epoch_write BEFORE INSERT ON coreHostState
                WHEN NEW.key GLOB 'sleep.epochs.v1:*'
                BEGIN SELECT RAISE(ABORT, 'synthetic interrupted edit'); END
                """)
        }
        _ = try await scan(reuse: true)
        let failed = try await source.dayScanFingerprints(deviceId: computed, from: day, to: day)
        XCTAssertNil(failed[day], "a failed sidecar cannot certify an edit")
        try await source.registryWriter.write { db in try db.execute(sql: "DROP TRIGGER fail_epoch_write") }
        let changed = try await scan(reuse: true)
        let full = try await scan(reuse: false)
        XCTAssertEqual(changed.0, full.0)
        XCTAssertEqual(changed.1, full.1)
        XCTAssertNotEqual(changed.0, original.0)
        XCTAssertNotEqual(changed.1, original.1)
        XCTAssertTrue(try actions.clear(.wakeConfirm, store: source))
        XCTAssertTrue(try actions.clear(.splitMerge, store: source))
        let cleared = try await scan(reuse: true)
        let clearedFull = try await scan(reuse: false)
        XCTAssertEqual(cleared.0, clearedFull.0)
        XCTAssertEqual(cleared.1, clearedFull.1)
        XCTAssertEqual(cleared.0, original.0)
        let after = try await source.sensorWriteSeq()
        XCTAssertEqual(after, raw)
    }

    func testMGComparisonUsesDailyWindowAcrossOffsetTransition() throws {
        HostTimeZone.configure(tzId: "America/New_York")
        defer { HostTimeZone.reset() }
        let day = "2026-11-01"
        let civilMidnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day))
        let now = civilMidnight + 2 * 86_400
        let bounds = try XCTUnwrap(DailyAnalysis.sleepReadWindow(forDay: day, now: now))
        // On fall-back day, ordinary scoring selects the noon offset and its fixed 24-hour window.
        XCTAssertEqual(bounds.from, civilMidnight + 3600 - StreamReadCap.lookbackSeconds)
        XCTAssertEqual(bounds.to, civilMidnight + 3600 + 86_400)
    }

    func testMGPolicyUpgradeProtectsPerthOverlapOverrides() async throws {
        HostTimeZone.configure(tzId: "Australia/Perth", tzOffsetSec: 8 * 3600, transitions: nil)
        defer { HostTimeZone.reset() }
        let store = try await WhoopStore.inMemory()
        let owner = "perth-strap", computed = owner + "-noop"
        let start = HostTimeZone.startOfDayEpoch(for: Date()) - 86400 - 3600
        let day = HostTimeZone.dayKey(forEpoch: start + 7199)
        let hr = (0..<7200).map { HRSample(ts: start + $0, bpm: 55) }
        let gravity = hr.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
        let aux = hr.map { V18AuxSample(ts: $0.ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80) }
        try await store.insert(Streams(hr: hr, gravity: gravity, v18Aux: aux), deviceId: owner)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner]))
        let host = Host()
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: owner, host: host, messages: { "\($0)" })
        await engine.analyzeRecent(maxDays: 3, force: true, allowDayReuse: true)
        let watermark = try XCTUnwrap(host.strings["noop.analyzeWatermark"])
        let before = try await store.dayScanFingerprints(deviceId: computed, from: day, to: day)
        let revision = try XCTUnwrap(before[day]?.inputRevision)
        let rows = try await store.sleepSessions(deviceId: computed, from: start - 3600, to: start + 7200, limit: 5)
        let night = try XCTUnwrap(rows.first)
        let confirmed = night.withStartTs(night.startTs - 60)
        let split = night.withStartTs(night.startTs - 120)
        let splitTail = night.withStartTs(start + 3600)
        _ = try await store.upsertSleepSessions([confirmed, split, splitTail], deviceId: computed)
        let namespace = try XCTUnwrap(SleepOverrideDevice(computed))
        let wake = SleepOverrideDevice.StoredWake(deviceToken: namespace.token, nightDate: day, startTs: confirmed.startTs,
            confirmedEndEpochMs: confirmed.endTs * 1000, confirmedAtEpochMs: confirmed.endTs * 1000)
        let splitOverride = SleepOverrideDevice.StoredSplit(deviceToken: namespace.token, nightDate: day,
            starts: [split.startTs, splitTail.startTs], createdAtEpochMs: split.endTs * 1000)
        let wakeKey = namespace.prefix(.wakeConfirm) + day, splitKey = namespace.prefix(.splitMerge) + day
        let wakeJSON = String(decoding: try JSONEncoder().encode(wake), as: UTF8.self)
        let splitJSON = String(decoding: try JSONEncoder().encode(splitOverride), as: UTF8.self)
        try store.setThrowing(wakeKey, value: wakeJSON)
        try store.setThrowing(splitKey, value: splitJSON)
        let prefix = "sleep.epochs.v1:\(computed):"
        let oldKeys = [confirmed, split, splitTail].map { prefix + String($0.startTs) }
        for key in oldKeys { try store.setThrowing(key, value: "old-sidecar") }
        let keys = oldKeys + [prefix + String(night.startTs)]
        try store.setThrowing("sleep.epochs.index.v1", value: String(decoding: try JSONEncoder().encode(keys), as: UTF8.self))
        host.strings["noop.analyzeWatermark"] = watermark.replacingOccurrences(of: "sleep-policy-2", with: "w52-v1")
        try await store.registryWriter.write { db in
            try db.execute(sql: "UPDATE dayScanFingerprint SET scoringVersion = 1 WHERE deviceId = ?", arguments: [computed])
        }
        for pass in 0..<2 {
            host.lines.removeAll()
            await engine.analyzeRecent(maxDays: 3, force: false, allowDayReuse: true)
            let after = try await store.sleepSessions(deviceId: computed, from: start - 3600, to: start + 7200, limit: 5)
            XCTAssertEqual(Set(after.map(\.startTs)), [confirmed.startTs, split.startTs, splitTail.startTs])
            XCTAssertEqual(try store.getThrowing(wakeKey), wakeJSON)
            XCTAssertEqual(try store.getThrowing(splitKey), splitJSON)
            for key in oldKeys { XCTAssertEqual(try store.getThrowing(key), "old-sidecar") }
            XCTAssertNil(try store.getThrowing(prefix + String(night.startTs)))
            let index = try XCTUnwrap(store.getThrowing("sleep.epochs.index.v1"))
            XCTAssertEqual(Set(try JSONDecoder().decode([String].self, from: Data(index.utf8))), Set(oldKeys))
            let fingerprints = try await store.dayScanFingerprints(deviceId: computed, from: day, to: day)
            XCTAssertEqual(fingerprints[day]?.scoringVersion, 2)
            XCTAssertEqual(fingerprints[day]?.inputRevision, revision)
            XCTAssertEqual(host.strings["noop.analyzeWatermark"], watermark)
            XCTAssertEqual(host.lines.contains { $0.hasPrefix("reuse day=\(day) reuse=false") }, pass == 0)
        }
    }

    func testMGPolicyUpgradeRetiresRejectedDeskNightOnce() async throws {
        let store = try await WhoopStore.inMemory()
        let owner = "synthetic-desk", computed = owner + "-noop"
        let start = Int(dayStart(1).timeIntervalSince1970) + 3600
        let day = dayKey(1)
        let hr = (0..<7200).map { HRSample(ts: start + $0, bpm: 55) }
        let gravity = hr.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
        let band = hr.map { SleepStateSample(ts: $0.ts, state: 2, rawByte: 0x21) }
        let aux = hr.map { V18AuxSample(ts: $0.ts, hrQualityFlags: 128, opticalBaselineA: 0, opticalBaselineB: 0) }
        try await store.insert(Streams(hr: hr, gravity: gravity, sleepState: band, v18Aux: aux), deviceId: owner)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner]))
        let host = Host()
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: owner, host: host, messages: { "\($0)" })
        let desk = CachedSleepSession(startTs: start, endTs: start + 7200, efficiency: nil,
                                      restingHr: 55, avgHrv: nil, stagesJSON: nil)
        let preserved = CachedSleepSession(startTs: start + 86400, endTs: start + 86400 + 3600,
                                           efficiency: nil, restingHr: nil, avgHrv: nil, stagesJSON: nil, userEdited: true)
        _ = try await store.upsertSleepSessions([preserved], deviceId: computed)
        _ = try await store.upsertSleepSessions([desk], deviceId: "synthetic-import")
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: true)
        let watermark = try XCTUnwrap(host.strings["noop.analyzeWatermark"])
        let fingerprint = try await store.dayScanFingerprints(deviceId: computed, from: day, to: day)
        let revision = try XCTUnwrap(fingerprint[day]?.inputRevision)
        let confirmed = CachedSleepSession(startTs: start + 10000, endTs: start + 11800, efficiency: nil,
                                           restingHr: nil, avgHrv: nil, stagesJSON: nil)
        let namespace = try XCTUnwrap(SleepOverrideDevice(computed))
        let wake = SleepOverrideDevice.StoredWake(deviceToken: namespace.token, nightDate: day,
            startTs: confirmed.startTs, confirmedEndEpochMs: confirmed.endTs * 1000, confirmedAtEpochMs: confirmed.endTs * 1000)
        let wakeKey = namespace.prefix(.wakeConfirm) + day
        let wakeJSON = String(decoding: try JSONEncoder().encode(wake), as: UTF8.self)
        try store.setThrowing(wakeKey, value: wakeJSON)
        _ = try await store.upsertSleepSessions([desk, confirmed], deviceId: computed)
        let key = "sleep.epochs.v1:\(computed):\(start)"
        try store.setThrowing(key, value: "old-sidecar")
        try store.setThrowing("sleep.epochs.index.v1", value: "[\"\(key)\"]")
        host.strings["noop.analyzeWatermark"] = watermark.replacingOccurrences(of: "sleep-policy-2", with: "w52-v1")
        try await store.registryWriter.write { db in
            try db.execute(sql: "UPDATE dayScanFingerprint SET scoringVersion = 1 WHERE deviceId = ? AND day = ?", arguments: [computed, day])
            try db.execute(sql: "UPDATE dailyMetric SET totalSleepMin = 120 WHERE deviceId = ? AND day = ?", arguments: [computed, day])
        }
        for pass in 0..<2 {
            host.lines.removeAll()
            await engine.analyzeRecent(maxDays: 2, force: false, allowDayReuse: true)
            let after = try await store.dayScanFingerprints(deviceId: computed, from: day, to: day)
            let metrics = try await store.dailyMetrics(deviceId: computed, from: day, to: day)
            let computedRows = try await store.sleepSessions(deviceId: computed, from: start, to: preserved.endTs, limit: 5)
            let imported = try await store.sleepSessions(deviceId: "synthetic-import", from: start, to: desk.endTs, limit: 5)
            XCTAssertNil(try XCTUnwrap(metrics.first).totalSleepMin)
            XCTAssertEqual(Set(computedRows.map(\.startTs)), [confirmed.startTs, preserved.startTs])
            XCTAssertEqual(try store.getThrowing(wakeKey), wakeJSON)
            XCTAssertEqual(computedRows.first { $0.startTs == preserved.startTs }?.userEdited, true)
            XCTAssertEqual(imported.map(\.startTs), [start])
            XCTAssertNil(try store.getThrowing(key))
            XCTAssertFalse(try store.getThrowing("sleep.epochs.index.v1")?.contains(key) == true)
            XCTAssertEqual(after[day]?.scoringVersion, 2)
            XCTAssertEqual(after[day]?.inputRevision, revision)
            XCTAssertEqual(host.strings["noop.analyzeWatermark"], watermark)
            XCTAssertEqual(host.lines.contains { $0.hasPrefix("reuse day=") && $0.contains("reuse=false") }, pass == 0)
        }
    }

    func testSwitchingSleepMethodInvalidatesPersistedDayReuseInBothDirections() async throws {
        let store = try await WhoopStore.inMemory()
        let deviceId = "my-whoop"
        let yesterday = Calendar.current.date(byAdding: .day, value: -1,
                                              to: Calendar.current.startOfDay(for: Date()))!
        let start = Int(yesterday.timeIntervalSince1970)
        let day = StoreReader.localDayKey(yesterday)
        let end = start + 8 * 3_600
        let hr = stride(from: start - 24 * 3_600, to: end, by: 60).map {
            HRSample(ts: $0, bpm: $0 < start ? 70 : 50)
        }
        let gravity = stride(from: start, to: end, by: 60).map {
            GravitySample(ts: $0, x: 0, y: 0, z: 1)
        }
        try await store.insert(Streams(hr: hr, gravity: gravity), deviceId: deviceId)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: deviceId,
                                                         registeredWhoopIds: []))
        let host = Host()
        host.sleepStagerMethod = .v2
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: deviceId,
                                   host: host, messages: { "\($0)" })

        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: true)
        let originalRows = try await store.dayScanFingerprints(deviceId: deviceId + "-noop",
                                                              from: day, to: day)
        let original = try XCTUnwrap(originalRows[day], "The real pass must persist a reusable day")
        let originalSignature = try XCTUnwrap(original.semanticSignature)

        // No raw, profile, recipe or calendar input changes between these passes. The persisted
        // semantic fingerprint must prevent the previous method's result from being reused.
        for method in [SleepStager.Method.v3, .v2] {
            host.sleepStagerMethod = method
            host.lines.removeAll()
            await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: true)
            let rows = try await store.dayScanFingerprints(deviceId: deviceId + "-noop", from: day, to: day)
            let updated = try XCTUnwrap(rows[day])
            XCTAssertEqual(updated.inputRevision, original.inputRevision)
            XCTAssertEqual(updated.deviceRevision, original.deviceRevision)
            let signature = try XCTUnwrap(updated.semanticSignature)
            if method == .v3 {
                XCTAssertNotEqual(signature, originalSignature)
            } else {
                XCTAssertEqual(signature, originalSignature)
            }
            XCTAssertTrue(host.lines.contains {
                $0.hasPrefix("reuse day=\(day) reuse=false miss=") && $0.contains("semanticSignature")
            }, "A method switch must recompute the stored day even when reuse is allowed: \(host.lines)")
            XCTAssertTrue(host.lines.contains {
                $0.hasPrefix("reuse semantic diff") && $0.contains("sleepMethod:")
            }, "The cache miss must be attributed to the pipeline method")
        }
    }

    /// A store one recipe behind runs the whole rebuild: every step once, the weekly scores for every week
    /// the raw history covers, the stress proxy over the history, and only then both cursors.
    func testAMigrationRunsTheRebuildAndMovesTheRecipeLast() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.setCursor(AnalysisRecipe.cursor, AnalysisRecipe.currentVersion - 1)
        // A few raw samples 20 days back mark where the raw history begins (too few to score a day).
        let rawStart = Int(dayStart(20).timeIntervalSince1970) + 12 * 3_600
        try await store.insert(Streams(hr: (0..<10).map { HRSample(ts: rawStart + $0 * 60, bpm: 60) }),
                               deviceId: "my-whoop")
        // Three weeks of computed days with a slowly moving resting rate and HRV.
        let rows = (0...21).map { ago in
            DailyMetric(day: dayKey(ago), totalSleepMin: 420 + Double(ago % 3) * 10, efficiency: nil,
                        deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                        restingHr: 52 + ago % 4, avgHrv: 60 + Double(ago % 5), recovery: nil, strain: nil,
                        exerciseCount: nil)
        }
        _ = try await store.upsertDailyMetrics(rows, deviceId: "my-whoop-noop")
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let host = Host()
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: host,
                                   messages: { "\($0)" })

        let ok = await engine.prepareAnalysisRecipe()

        XCTAssertTrue(ok)
        // The cost of a rebuild is logged: where it started, every step, the whole run.
        let label = AnalysisRecipe.label(AnalysisRecipe.currentVersion)
        let rebuildLines = host.lines.filter { $0.hasPrefix("rebuild \(label): ") }
        XCTAssertTrue(rebuildLines.first?.contains("start from") ?? false, rebuildLines.first ?? "no lines")
        XCTAssertEqual(rebuildLines.filter { $0.contains(" done, ") }.count,
                       AnalysisRecipe.RebuildStep.allCases.count)
        XCTAssertTrue(rebuildLines.last?.contains("finished, ") ?? false)
        let recipe = try await store.cursor(AnalysisRecipe.cursor)
        let position = try await store.cursor(AnalysisRecipe.rebuildCursor)
        XCTAssertEqual(recipe, AnalysisRecipe.currentVersion)
        XCTAssertEqual(position, AnalysisRecipe.rebuildPosition(target: AnalysisRecipe.currentVersion,
                                                                after: .publish))
        XCTAssertEqual(services.cardioRecomputes, 1)
        XCTAssertEqual(services.energyRefreshDays, [21], "21 days of raw history price the standard window")
        let vitality = try await store.metricSeries(deviceId: "my-whoop-noop", key: "vitality",
                                                    from: "0000-01-01", to: "9999-12-31")
        var expected: [String] = []
        var saturday = DailyAnalysis.saturdayKey(onOrBefore: dayKey(20))
        while saturday <= dayKey(0) {
            expected.append(saturday)
            saturday = WeeklyDigestEngine.addDays(saturday, 7)
        }
        XCTAssertEqual(vitality.map(\.day), expected, "one weekly row per week the raw history covers")
        let stress = try await store.metricSeries(deviceId: MetricResolver.whoopSource, key: "stress",
                                                  from: "0000-01-01", to: "9999-12-31")
        XCTAssertEqual(stress.count, rows.count - 1, "every day after the first has a stress reading")
    }

    /// A rebuild interrupted after its energy step resumes with the one step still owed.
    func testAnInterruptedRebuildRunsOnlyTheStepsStillOwed() async throws {
        let store = try await WhoopStore.inMemory()
        let target = AnalysisRecipe.currentVersion
        try await store.setCursor(AnalysisRecipe.cursor, target - 1)
        try await store.setCursor(AnalysisRecipe.rebuildCursor,
                                  AnalysisRecipe.rebuildPosition(target: target, after: .energyHistory))
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: Host(),
                                   messages: { "\($0)" })

        let ok = await engine.prepareAnalysisRecipe()

        XCTAssertTrue(ok)
        XCTAssertEqual(services.cardioRecomputes, 0)
        XCTAssertTrue(services.energyRefreshDays.isEmpty)
        XCTAssertEqual(services.refreshes, 1, "only the publish step ran")
        let recipe = try await store.cursor(AnalysisRecipe.cursor)
        XCTAssertEqual(recipe, target)
    }

    // MARK: - Effort's workout time (#2438)

    /// Yesterday as the smoke tests above build it (a night at 50 bpm after a day at 70), then a still day at
    /// 70 once a minute. `walk` adds a detected bout at 15:00: a 15-minute warm-up at 100 bpm (below 50 % HRR)
    /// and 20 minutes at 155, both moving, once a second. `lowHour` adds an hour at 100 bpm sitting still from
    /// 18:00, once a second, which no detector takes for a workout.
    private func seedYesterday(_ store: WhoopStore, walk: Bool, lowHour: Bool) async throws -> (start: Int, day: String) {
        let yesterday = Calendar.current.date(byAdding: .day, value: -1, to: Calendar.current.startOfDay(for: Date()))!
        let start = Int(yesterday.timeIntervalSince1970)
        let walkStart = start + 15 * 3_600, walkEnd = walkStart + 35 * 60
        let lowStart = start + 18 * 3_600, lowEnd = lowStart + 3_600
        var hr = stride(from: start - 24 * 3_600, to: start + 22 * 3_600, by: 60).filter {
            !(walk && $0 >= walkStart && $0 < walkEnd) && !(lowHour && $0 >= lowStart && $0 < lowEnd)
        }.map { HRSample(ts: $0, bpm: $0 < start || $0 >= start + 8 * 3_600 ? 70 : 50) }
        var gravity = hr.filter { $0.ts >= start }.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
        if walk {
            for t in walkStart ..< walkEnd {
                hr.append(HRSample(ts: t, bpm: t < walkStart + 15 * 60 ? 100 : 155))
                gravity.append(GravitySample(ts: t, x: Double(t % 2) * 0.5, y: 0, z: 1))
            }
        }
        if lowHour {
            for t in lowStart ..< lowEnd {
                hr.append(HRSample(ts: t, bpm: 100))
                gravity.append(GravitySample(ts: t, x: 0, y: 0, z: 1))
            }
        }
        try await store.insert(Streams(hr: hr.sorted { $0.ts < $1.ts }, gravity: gravity.sorted { $0.ts < $1.ts }),
                               deviceId: "my-whoop")
        return (start, StoreReader.localDayKey(yesterday))
    }

    private func storedEffort(_ store: WhoopStore, _ day: String) async throws -> Double {
        let row = try await store.dailyMetrics(deviceId: "my-whoop-noop", from: day, to: day).first
        return try XCTUnwrap(row?.strain)
    }

    private func workout(_ start: Int, _ end: Int, sport: String, source: String) -> WorkoutRow {
        WorkoutRow(startTs: start, endTs: end, sport: sport, source: source, durationS: Double(end - start),
                   energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil,
                   notes: nil, steps: nil)
    }

    /// The stored day and `LiveEffort` read one resolver, the union the Workouts list shows: an activity file,
    /// a lifting session and a retained strap's recording count, a dismissed detected row does not.
    func testEffortWorkoutTimeIsTheUnionTheWorkoutsListShows() async throws {
        let store = try await WhoopStore.inMemory()
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "new-mg",
                                                         registeredWhoopIds: ["new-mg", "old-five"]))
        let t = Int(Date().timeIntervalSince1970) - 10 * 3_600
        _ = try await store.upsertWorkouts([workout(t, t + 600, sport: "Walking", source: "activity-file")],
                                           deviceId: "activity-file")
        _ = try await store.upsertWorkouts([workout(t + 1_000, t + 1_600, sport: "Squat", source: "lifting")],
                                           deviceId: "lifting")
        _ = try await store.upsertWorkouts([workout(t + 2_000, t + 2_600, sport: "Running", source: "manual")],
                                           deviceId: "old-five")
        _ = try await store.upsertWorkouts([workout(t + 3_000, t + 3_600, sport: "detected", source: "my-whoop-noop")],
                                           deviceId: "my-whoop-noop")
        services.dismissedWorkoutSpans = ["\(t + 3_000):\(t + 3_600)"]

        let spans = await DailyAnalysis.effortWorkoutSpans(services: services, from: t - 60, to: t + 4_000)

        XCTAssertEqual(Set(spans.map(\.lowerBound)), [t, t + 1_000, t + 2_000])
    }

    /// A workout imported after its day was scored reaches that day's stored Effort: the pass reads it
    /// (the activity-file namespace was never read for the stored day) and the day's signature sees it, so a
    /// pass allowed to reuse days re-derives this one instead of keeping the old Effort.
    func testAWorkoutImportedLaterReachesTheStoredDay() async throws {
        let store = try await WhoopStore.inMemory()
        let (start, day) = try await seedYesterday(store, walk: false, lowHour: true)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let host = Host()
        host.dayCycleMode = .midnight
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: host,
                                   messages: { "\($0)" })
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: true)
        let before = try await storedEffort(store, day)

        let lowStart = start + 18 * 3_600
        _ = try await store.upsertWorkouts([workout(lowStart, lowStart + 3_600, sport: "Walking",
                                                    source: "activity-file")], deviceId: "activity-file")
        host.lines.removeAll()
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: true)

        let after = try await storedEffort(store, day)
        XCTAssertGreaterThan(after, before,
                             "the hour below 50 % HRR counts once it is workout time")
        XCTAssertTrue(host.lines.contains {
            $0.hasPrefix("reuse day=\(day) reuse=false miss=") && $0.contains("semanticSignature")
        }, "the import must re-derive the day, not reuse it: \(host.lines)")
    }

    /// With activity detection on, the pass stores the day's suggestions for the screens to read; off, it
    /// stores nothing. The walk-shaped bout of the fixture has no step stream, so it is a heart-rate span.
    func testThePassStoresActivitySuggestionsOnlyWhenDetectionIsOn() async throws {
        let store = try await WhoopStore.inMemory()
        let (start, _) = try await seedYesterday(store, walk: true, lowHour: false)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let host = Host()
        host.dayCycleMode = .midnight
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: host,
                                   messages: { "\($0)" })
        let walkStart = start + 15 * 3_600
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
        var stored = try await store.activityCandidates(deviceId: "my-whoop", from: start, to: start + 86_400)
        XCTAssertTrue(stored.isEmpty)

        host.bools[ActivitySuggestions.enabledKey] = true
        host.traces = [.workouts]
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
        stored = try await store.activityCandidates(deviceId: "my-whoop", from: start, to: start + 86_400)
        let hit = try XCTUnwrap(stored.first { $0.track == "heartRate" && abs($0.startTs - walkStart) <= 120 },
                                "got \(stored)")
        XCTAssertEqual((hit.endTs - hit.startTs) / 60, 35, accuracy: 2)
        XCTAssertEqual(hit.ruleVersion, ActivityCandidates.ruleVersion)
        XCTAssertTrue(host.lines.contains { $0.hasPrefix("activityShadow") && $0.contains("track=heartRate rule=\(ActivityCandidates.ruleVersion)") },
                      "got \(host.lines.filter { $0.hasPrefix("activityShadow") })")
    }

    /// The Workouts test mode writes one shadow line per bout of the day, scored against the wearer's own
    /// entries; a confirmed suggestion is not ground truth, a hand-logged session is. Off, nothing is written.
    func testShadowLinesScoreEachBoutAgainstTheWearersOwnEntries() async throws {
        let store = try await WhoopStore.inMemory()
        let (start, day) = try await seedYesterday(store, walk: true, lowHour: false)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let host = Host()
        host.dayCycleMode = .midnight
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: host,
                                   messages: { "\($0)" })
        let walkStart = start + 15 * 3_600
        let shadow = { host.lines.filter { $0.hasPrefix("activityShadow day=\(day) track=dayBout rule=v0") } }

        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
        XCTAssertTrue(shadow().isEmpty, "the test mode is off")

        host.traces = [.workouts]
        _ = try await store.upsertWorkouts([workout(walkStart, walkStart + 35 * 60, sport: "Walking",
                                                    source: WorkoutSource.confirmedSuggestionSource)],
                                           deviceId: "my-whoop")
        host.lines.removeAll()
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
        XCTAssertFalse(shadow().isEmpty, "got \(host.lines.filter { $0.hasPrefix("activityShadow") })")
        XCTAssertTrue(shadow().allSatisfy { $0.hasSuffix("result=unlabelled") },
                      "a confirmed suggestion is not an entry: \(shadow())")

        _ = try await store.upsertWorkouts([workout(walkStart, walkStart + 35 * 60, sport: "Walking",
                                                    source: "manual")], deviceId: "my-whoop")
        host.lines.removeAll()
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
        XCTAssertTrue(shadow().contains { $0.hasSuffix("result=matched kind=walk") }, "got \(shadow())")
    }

    /// The activity refresh stores what the full pass stores from the same streams, detected bout included,
    /// and a dismissed bout leaves both. It never lowers the value already stored for the day.
    func testTheActivityRefreshScoresTheDayAsTheFullPassDoes() async throws {
        let store = try await WhoopStore.inMemory()
        let (start, day) = try await seedYesterday(store, walk: true, lowHour: false)
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let host = Host()
        host.dayCycleMode = .midnight
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: host,
                                   messages: { "\($0)" })
        let lateThatDay = Date(timeIntervalSince1970: TimeInterval(start + 23 * 3_600))

        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
        let passed = try await storedEffort(store, day)
        // Clear the stored value so the refresh's own score is what lands.
        _ = try await store.updateDailyStrains([(day: day, strain: 0)], deviceId: "my-whoop-noop")
        _ = await engine.refreshCurrentDayActivity(now: lateThatDay)
        let refreshed = try await storedEffort(store, day)
        XCTAssertEqual(refreshed, passed, accuracy: 1e-9,
                       "the refresh counts the warm-up inside the detected bout, as the pass does")

        services.dismissedWorkoutSpans = ["\(start + 15 * 3_600):\(start + 15 * 3_600 + 60)"]
        await engine.analyzeRecent(maxDays: 2, force: true, allowDayReuse: false)
        let dismissed = try await storedEffort(store, day)
        XCTAssertLessThan(dismissed, passed, "a dismissed bout's warm-up is not workout time")
        _ = try await store.updateDailyStrains([(day: day, strain: 0)], deviceId: "my-whoop-noop")
        _ = await engine.refreshCurrentDayActivity(now: lateThatDay)
        let refreshedDismissed = try await storedEffort(store, day)
        XCTAssertEqual(refreshedDismissed, dismissed, accuracy: 1e-9)

        _ = try await store.updateDailyStrains([(day: day, strain: dismissed + 5)], deviceId: "my-whoop-noop")
        _ = await engine.refreshCurrentDayActivity(now: lateThatDay)
        let floored = try await storedEffort(store, day)
        XCTAssertEqual(floored, dismissed + 5, accuracy: 1e-9,
                       "the refresh never lowers the stored value; the next full pass decides")
    }

    // MARK: - Rebuild

    /// The daily step returns only once the heal re-pass a pass queued for itself has finished. The queue
    /// resumes a pass's waiters and starts the queued re-pass in one synchronous stretch, so a check for a
    /// queued request after `analyzeRecent` returned found none and the later steps ran beside the re-pass.
    func testTheDailyHistoryStepWaitsForTheHealRepass() async throws {
        let store = try await WhoopStore.inMemory()
        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: "my-whoop",
                                                         registeredWhoopIds: []))
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: "my-whoop", host: Host(),
                                   messages: { "\($0)" })
        // The first pass queues a follow-up while it runs, as the #899 heal does.
        services.onStoreHandle = { [weak engine] in engine?.enqueueFollowup(maxDays: 3, reason: .semanticChange) }

        try await engine.runDailyHistoryPass(days: 3)

        XCTAssertGreaterThanOrEqual(services.storeHandleCalls, 2, "the step's pass and the queued re-pass both ran")
        XCTAssertFalse(engine.computing, "no pass is still running when the step returns")
    }
}
