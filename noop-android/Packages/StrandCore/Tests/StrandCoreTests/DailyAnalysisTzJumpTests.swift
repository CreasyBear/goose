import XCTest
@testable import StrandCore
import StrandAnalytics
import WhoopProtocol
import WhoopStore

@MainActor
final class DailyAnalysisTzJumpTests: XCTestCase {

    private final class StoreServices: AnalysisDataServices {
        let reader: StoreReader
        var days: [DailyMetric] = []

        init(reader: StoreReader) { self.reader = reader }
        func storeHandle() async -> WhoopStore? { reader.store }
        func refresh(days nDays: Int) async {}
        func dailyMetrics(fromDay: String, toDay: String) async -> [DailyMetric] {
            await reader.unionDailyMetrics(from: fromDay, to: toDay)
        }
        func fillCardioLoadLedger() async {}
        func recomputeCardioLoadHistory() async {}
        func energyPeakMETByDay(fromDay: String, toDay: String) async -> [String: Double] { [:] }
        func workoutRows(days: Int, reconcileHrCap: Int?) async -> [WorkoutRow] { [] }
        func selfHealEditedStages(from windowStart: Int, to windowEnd: Int, unchangedDays: Set<String>,
                                  tzOffsetSeconds: Int) async -> [CachedSleepSession] { [] }
        func resolvedSteps(from: String, to: String) async -> MetricSeriesResolution {
            await MetricResolver.resolvedSteps(store: reader.store, actualWhoopSource: reader.activeDeviceId,
                                               from: from, to: to)
        }
        func refreshWhoopEnergyModel(days: Int, profile: UserProfile) async -> Bool { true }
        func noteEnergyInputsRederived(dayStartTs: Int) async {}
        func fillRecordedWorkoutHeartRate(from: Int, to: Int) async throws -> Int { 0 }
        func fillAppleWorkoutHeartRate(from: Int, to: Int) async throws -> Int { 0 }
        func ensureEnergyHistoryCurrent(profile: UserProfile, waitIfRunning: Bool) async {}
        func dismissedSleepWindows() -> [(start: Int, end: Int)] { [] }
        func rawWorkoutRows(from lo: Int, to hi: Int) async -> [WorkoutRow] { [] }
        func dismissedDetectedWorkoutWindows() -> [Range<Int>] { [] }
        func correctLegacyWorkoutEnergy(profile base: UserProfile) async throws -> Int? { nil }
        func bodyMetrics(days: Int) async -> BodyMetrics {
            await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: days)
        }
        func weightSeries(days: Int) async -> [WeightPoint] { [] }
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
        func analysisSettings() -> AnalysisSettings {
            AnalysisSettings(spo2CandidateDisplay: false, sleepStagerV2: false,
                             motionAwareWake: false, deepHrvWindow: false,
                             dayCycleMode: .persisted(nil), rhythmAge: false, healthspan: false,
                             hrvBaselineEpoch: 0, recoveryBaselineEpoch: 0, traces: [],
                             sleepStagerMethod: .v1)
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
            AnalysisPassReport(settled: true, costLine: "re-score: test")
        }
        nonisolated func paceIfBackgrounded(since mark: inout UInt64) async {}
        func costReading() -> (cpuSeconds: Double?, batteryPercent: Int?) { (nil, nil) }
    }

    func testRecordedTzOffsetParsingAndResolveScanDayFallback() throws {
        XCTAssertEqual(DailyAnalysis.recordedTzOffset(fromSemanticSignature: "height=1|tz=28800|hrvEpoch=0"), 28800)
        XCTAssertEqual(DailyAnalysis.recordedTzOffset(fromSemanticSignature: "tz=-28800|sleepMethod=v1"), -28800)
        XCTAssertNil(DailyAnalysis.recordedTzOffset(fromSemanticSignature: "height=1|hrvEpoch=0"))
        XCTAssertNil(DailyAnalysis.recordedTzOffset(fromSemanticSignature: nil))

        // Day "2026-11-20" captured at UTC+8 (28800) must retain its original UTC+8 midnight & offset
        // even after the device moves -8 h westward to UTC (0). Unstored day retains local DST rules.
        let nowUtc = 1_795_143_600   // 2026-11-21 03:00:00 UTC
        let nowMidUtc = DailyAnalysis.midnightLocal(nowUtc, offsetSec: 0)
        let stored = DailyAnalysis.resolveScanDay(
            daysBefore: 1,
            nowLocalMidnight: nowMidUtc,
            nowOffset: 0,
            resolvedTzByDay: ["2026-11-20": 28_800],
            offsetAt: { _ in 0 }
        )
        XCTAssertEqual(stored.day, "2026-11-20")
        XCTAssertEqual(stored.dayTzOffset, 28_800)
        XCTAssertEqual(stored.dayStart, DailyAnalysis.midnightForDayKey("2026-11-20", offsetSec: 28_800))

        let unstored = DailyAnalysis.resolveScanDay(
            daysBefore: 0,
            nowLocalMidnight: nowMidUtc,
            nowOffset: 0,
            resolvedTzByDay: ["2026-11-20": 28_800],
            offsetAt: { _ in 0 }
        )
        XCTAssertEqual(unstored.day, "2026-11-21")
        XCTAssertEqual(unstored.dayTzOffset, 0)
        XCTAssertEqual(unstored.dayStart, nowMidUtc)
    }

    func testWestward8HourTzJumpPreserves21HistoricalNightDayKeys() async throws {
        defer { HostTimeZone.reset() }
        let nowEpoch = Int(Date().timeIntervalSince1970)
        let utcHour = ((nowEpoch % 86_400) + 86_400) % 86_400 / 3600
        let oldOffHrs = utcHour >= 13 ? (27 - utcHour) : (3 - utcHour)
        let oldTz = oldOffHrs * 3600
        let newTz = (oldOffHrs - 8) * 3600

        // Capture all 21 nights in oldTz where local time at nowEpoch is 03:xx on day D.
        // Each night ends at 01:30 local oldTz (safely before 03:xx on D, yet 17:30 on the
        // PREVIOUS local day after an -8 h westward jump!).
        HostTimeZone.configure(tzId: nil, tzOffsetSec: oldTz, transitions: nil)
        let store = try await WhoopStore.inMemory()
        let owner = "tz-jump-strap", computed = owner + "-noop"
        let registry = DeviceRegistryStore(dbQueue: store.registryWriter)
        try registry.add(PairedDevice(id: owner, brand: "WHOOP", model: "5.0", sourceKind: .liveBLE,
                                      capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
        try registry.setActive(owner)

        let oldTodayMid = DailyAnalysis.midnightLocal(nowEpoch, offsetSec: oldTz)
        var hrAll: [HRSample] = []
        var gravAll: [GravitySample] = []
        var auxAll: [V18AuxSample] = []
        var expectedDays: [String] = []
        for k in (0..<21).reversed() {
            let dayMid = oldTodayMid - k * 86_400
            let dayKey = AnalyticsEngine.dayString(dayMid, offsetSec: oldTz)
            expectedDays.append(dayKey)
            // 4-hour overnight sleep (21:30..01:30 oldTz) with 1h active pre-sleep wake lead-in.
            // Ends at 01:30 oldTz (before 03:xx today), yet shifts to 17:30 on D-1 after -8 h jump.
            let sleepStart = dayMid - 9_000
            let sleepEnd = dayMid + 5_400
            for ts in (sleepStart - 3_600)..<sleepStart {
                hrAll.append(HRSample(ts: ts, bpm: 82))
                gravAll.append(GravitySample(ts: ts, x: 0.35 * sin(Double(ts)), y: 0.35 * cos(Double(ts)), z: 0.85))
                auxAll.append(V18AuxSample(ts: ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80))
            }
            for ts in sleepStart..<sleepEnd {
                hrAll.append(HRSample(ts: ts, bpm: 55))
                gravAll.append(GravitySample(ts: ts, x: 0, y: 0, z: 1))
                auxAll.append(V18AuxSample(ts: ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80))
            }
        }
        try await store.insert(Streams(hr: hrAll, gravity: gravAll, v18Aux: auxAll),
                               deviceId: owner, clock: .strapClockRaw)

        let services = StoreServices(reader: StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner]))
        let host = Host()
        let engine = DailyAnalysis(services: services, profile: Profile(), deviceId: owner, host: host, messages: { "\($0)" })

        await engine.analyzeRecent(maxDays: 21, force: true, allowDayReuse: true)

        let firstDay = try XCTUnwrap(expectedDays.first)
        let lastDay = try XCTUnwrap(expectedDays.last)
        let beforeRows = try await store.dailyMetrics(deviceId: computed, from: firstDay, to: lastDay)
        XCTAssertEqual(beforeRows.count, 21, "All 21 historical nights must score in oldTz")
        XCTAssertEqual(beforeRows.map(\.day), expectedDays)
        XCTAssertTrue(beforeRows.allSatisfy { ($0.totalSleepMin ?? 0) > 0 }, "Each night must record sleep minutes")
        let beforeFps = try await store.dayScanFingerprints(deviceId: computed, from: firstDay, to: lastDay)
        XCTAssertEqual(beforeFps.count, 21)
        for day in expectedDays {
            XCTAssertEqual(DailyAnalysis.recordedTzOffset(fromSemanticSignature: beforeFps[day]?.semanticSignature), oldTz)
        }

        // Jump -8 h westward across midnight (03:xx -> 19:xx yesterday).
        HostTimeZone.configure(tzId: nil, tzOffsetSec: newTz, transitions: nil)
        host.lines.removeAll()
        await engine.analyzeRecent(maxDays: 21, force: true, allowDayReuse: true)

        let afterReuseRows = try await store.dailyMetrics(deviceId: computed, from: firstDay, to: lastDay)
        let afterReuseByDay = Dictionary(uniqueKeysWithValues: afterReuseRows.map { ($0.day, $0) })
        for row in beforeRows {
            let kept = afterReuseByDay[row.day]
            XCTAssertNotNil(kept, "Night \(row.day) vanished after -8 h TZ jump")
            XCTAssertEqual(kept?.totalSleepMin ?? -1, row.totalSleepMin ?? -2, accuracy: 1e-9,
                           "Night \(row.day) shifted sleep duration on reuse after -8 h TZ jump")
            XCTAssertEqual(kept?.restingHr, row.restingHr)
        }
        // Forced rescan after the -8 h jump must also retain each stored night's capture offset & day key.
        await engine.analyzeRecent(maxDays: 21, force: true, allowDayReuse: false)
        let afterRescoreRows = try await store.dailyMetrics(deviceId: computed, from: firstDay, to: lastDay)
        let afterRescoreByDay = Dictionary(uniqueKeysWithValues: afterRescoreRows.map { ($0.day, $0) })
        for row in beforeRows {
            let kept = afterRescoreByDay[row.day]
            XCTAssertNotNil(kept, "Night \(row.day) vanished on forced rescore after -8 h TZ jump")
            XCTAssertEqual(kept?.totalSleepMin ?? -1, row.totalSleepMin ?? -2, accuracy: 1e-9,
                           "Night \(row.day) shifted sleep duration on forced rescore after -8 h TZ jump")
        }
    }
}
