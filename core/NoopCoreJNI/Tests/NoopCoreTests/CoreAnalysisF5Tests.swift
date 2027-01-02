import Foundation
import GRDB
@testable import NoopCore
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

@MainActor
final class CoreAnalysisF5Tests: XCTestCase {
    private let owner = "whoop-SYNTH01"
    private var computed: String { owner + "-noop" }
    private let profile = CoreAnalysis.Profile(age: 40, sex: "male", weightKg: 80, heightCm: 180,
                                               hrMaxOverride: 0, stepTicksPerStep: 1.2)

    override func setUp() {
        super.setUp()
        MainActor.assumeIsolated {
            CoreAnalysis.Background.resetForTesting(background: false)
            _ = CoreAnalysis.PassLog.drain()
        }
    }

    override func tearDown() {
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: true) }
        super.tearDown()
    }

    private func midnight(_ ago: Int) -> Int {
        let date = Calendar.current.date(byAdding: .day, value: -ago, to: Calendar.current.startOfDay(for: Date()))!
        return Int(date.timeIntervalSince1970)
    }

    private func day(_ ago: Int) -> String { HostTimeZone.dayKey(forEpoch: midnight(ago) + 12 * 3600) }

    private func rpc(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
        let input = try JSONSerialization.data(withJSONObject: args)
        let result = await CoreCall.run(op, String(decoding: input, as: UTF8.self))
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(result.utf8)) as? [String: Any], result)
    }

    private func mutate(_ op: String, _ args: [String: Any]) async throws {
        let result = try await rpc(op, args)
        XCTAssertEqual(result["changes"] as? Int, 1, "\(result)")
    }

    private func pass(_ store: WhoopStore, days: Int, offload: Bool = false) async {
        var settings = CoreAnalysis.loadLastSettings(from: store)
        settings.sleepStagerMethod = .v2
        settings.afterOffload = offload
        _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, settings: settings, days: days)
    }

    private func metric(_ store: WhoopStore, _ ago: Int) async throws -> DailyMetric {
        let rows = try await store.dailyMetrics(deviceId: computed, from: day(ago), to: day(ago))
        return try XCTUnwrap(rows.first)
    }

    private func seedBaselines(_ store: WhoopStore) async throws {
        let rows = (10...16).map { ago in
            DailyMetric(day: day(ago), totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                        lightMin: nil, disturbances: nil, restingHr: 57 + ago % 3, avgHrv: Double(28 + ago % 4),
                        recovery: nil, strain: nil, exerciseCount: nil)
        }
        _ = try await store.upsertDailyMetrics(rows, deviceId: "my-whoop")
    }

    /// A strap-supplied 475-minute hypnogram, independent of motion-stage classification.
    @discardableResult
    private func providedNight(_ store: WhoopStore, ago: Int, minutes: Int = 475,
                               deviceId: String? = nil) async throws -> CachedSleepSession {
        let deviceId = deviceId ?? owner
        let start = midnight(ago), end = start + minutes * 60
        let stages = AnalyticsEngine.encodeStages([
            .init(start: start, end: start + 90 * 60, stage: "deep"),
            .init(start: start + 90 * 60, end: end, stage: "light"),
        ])
        let session = CachedSleepSession(startTs: start, endTs: end, efficiency: 1, restingHr: 55,
                                         avgHrv: 35, stagesJSON: stages, deviceId: deviceId)
        _ = try await store.upsertSleepSessions([session], deviceId: deviceId)
        let hr = stride(from: start, to: end, by: 30).map { HRSample(ts: $0, bpm: 55) }
        try await store.insert(Streams(hr: hr), deviceId: deviceId, clock: .strapClockRaw)
        return session
    }

    func testCanonicalDismissalPreservesSettingsAndUndoRestoresRestAndCharge() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("fixture.sqlite").path
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: owner), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let night = try await providedNight(store, ago: 2)
        _ = try await store.upsertSleepSessions([night], deviceId: "my-whoop")
        try await seedBaselines(store)
        _ = try await providedNight(store, ago: 6)
        var settings = CoreAnalysis.Settings.standard
        settings.sleepStagerMethod = .v2
        settings.motionAwareWake = true
        settings.deepHrvWindow = false
        settings.hrvBaselineEpoch = Double(midnight(28))
        settings.recoveryBaselineEpoch = Double(midnight(29))
        settings.dismissedSleepSpans = ["\(midnight(50)):\(midnight(50) + 300)"]
        settings.dismissedWorkoutSpans = ["\(midnight(2) + 45000):\(midnight(2) + 46000)"]
        _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, settings: settings, days: 8)
        let before = try await metric(store, 2)
        XCTAssertEqual(before.totalSleepMin, 475)
        XCTAssertNotNil(before.recovery)
        let date = day(2)
        let restBefore = try await store.metricSeries(deviceId: computed, key: "sleep_performance", from: date, to: date)
        XCTAssertNotNil(restBefore.first)

        _ = CoreAnalysis.PassLog.drain()
        try await mutate("sleep.writeDismissals", ["rows": [
            ["deviceId": "my-whoop", "startTs": night.startTs, "endTs": night.endTs, "managementVisible": true],
        ]])
        try await mutate("sleep.deleteSession", ["deviceId": "my-whoop", "startTs": night.startTs])
        let result = try await rpc("analysis.rescoreAfterEdit", ["day": date, "days": 8])
        XCTAssertEqual(result["ok"] as? Bool, true)
        let lines = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(lines.contains { $0.hasPrefix("reuse day=\(date) reuse=false") && $0.contains("semanticSignature") }, "\(lines)")
        XCTAssertFalse(lines.contains { $0.hasPrefix("reuse day=\(day(6)) reuse=false") }, "\(lines)")
        let after = try await metric(store, 2)
        XCTAssertNil(after.totalSleepMin)
        XCTAssertNil(after.recovery)
        let restAfter = try await store.metricSeries(deviceId: computed, key: "sleep_performance", from: date, to: date)
        XCTAssertTrue(restAfter.isEmpty)
        let computedRows = try await store.sleepSessions(deviceId: computed, from: night.startTs, to: night.endTs, limit: 10)
        XCTAssertTrue(computedRows.isEmpty)
        let reader = try XCTUnwrap(ShadowSession.reader)
        let projected = await CoreRead.nights(from: night.startTs, to: night.endTs, reader: reader, offsetSec: 0)
        XCTAssertTrue(projected.isEmpty)
        let stored = try await store.dayScanFingerprints(deviceId: computed, from: date, to: date)
        let signature = try XCTUnwrap(stored[date]?.semanticSignature)
        for field in ["sleepMethod=v2", "motionAwareWake=1", "hrvEpoch=\(settings.hrvBaselineEpoch)"] {
            XCTAssertTrue(signature.contains(field), signature)
        }
        XCTAssertEqual(CoreAnalysis.loadLastSettings(from: store), settings)
        XCTAssertEqual(CoreAnalysis.loadLastProfile(from: store), profile)

        let repeatResult = try await rpc("analysis.rescoreAfterEdit", ["day": date, "days": 8])
        XCTAssertEqual(repeatResult["ok"] as? Bool, true)
        let steady = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(steady.contains { $0.hasPrefix("re-score: scanned 0 day(s), reused ") }, "\(steady)")

        try await mutate("sleep.deleteDismissal", ["deviceId": "my-whoop", "startTs": night.startTs])
        let undone = try await rpc("analysis.rescoreAfterEdit", ["day": date, "days": 8])
        XCTAssertEqual(undone["ok"] as? Bool, true)
        let restored = try await metric(store, 2)
        XCTAssertEqual(restored.totalSleepMin, before.totalSleepMin)
        XCTAssertEqual(restored.recovery, before.recovery)
        let restRestored = try await store.metricSeries(deviceId: computed, key: "sleep_performance", from: date, to: date)
        XCTAssertEqual(restRestored, restBefore)

        // A stage-only correction must miss even when its edited span hasn't moved.
        let editedStages = AnalyticsEngine.encodeStages([
            .init(start: night.startTs, end: night.startTs + 1800, stage: "awake"),
            .init(start: night.startTs + 1800, end: night.endTs, stage: "light"),
        ])
        for stages in [night.stagesJSON, editedStages] {
            // The row as an edit leaves it, with these stages.
            let corrected = try XCTUnwrap(stages)
            try await store.withSleepUndoWrite { [owner] ctx in
                _ = try ctx.upsertFullSleepSession(
                    owner: owner,
                    row: CachedSleepSession(
                        startTs: night.startTs,
                        endTs: night.endTs,
                        efficiency: 1,
                        restingHr: 55,
                        avgHrv: 35,
                        stagesJSON: corrected,
                        userEdited: true
                    ),
                    motionJSON: nil,
                    sleepStateJSON: nil
                )
            }
            _ = CoreAnalysis.PassLog.drain()
            let edited = try await rpc("analysis.rescoreAfterEdit", ["day": date, "days": 8])
            XCTAssertEqual(edited["ok"] as? Bool, true)
            let changed = CoreAnalysis.PassLog.drain()
            XCTAssertTrue(changed.contains { $0.hasPrefix("reuse day=\(date) reuse=false") && $0.contains("semanticSignature") },
                          "\(changed)")
            let repeated = try await rpc("analysis.rescoreAfterEdit", ["day": date, "days": 8])
            XCTAssertEqual(repeated["ok"] as? Bool, true)
            let reused = CoreAnalysis.PassLog.drain()
            XCTAssertTrue(reused.contains { $0.hasPrefix("re-score: scanned 0 day(s), reused ") }, "\(reused)")
        }
        let edited = try await metric(store, 2)
        XCTAssertEqual(edited.totalSleepMin, 445)
    }

    func testDatedWhoopFileRefreshesSuccessorChargeWithoutRawScan() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("fixture.sqlite").path, deviceId: owner), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        try await seedBaselines(store)
        _ = try await providedNight(store, ago: 2)
        await pass(store, days: 5)
        await pass(store, days: 5, offload: true)
        let before = try await metric(store, 2)
        let priorCharge = try XCTUnwrap(before.recovery, "\(before)")
        let prior = try await store.analysisInputRevision(deviceId: owner, from: midnight(5), to: midnight(0))
        _ = CoreAnalysis.PassLog.drain()
        let file = dir.appendingPathComponent("physiological_cycles.csv")
        let csv = "Cycle start time,Cycle end time,Cycle timezone,Wake onset,Resting heart rate (bpm),Heart rate variability (ms)\n"
            + "\(day(10)) 00:00:00,\(day(10)) 20:00:00,UTC,\(day(10)) 07:00:00,60,92\n"
        try csv.write(to: file, atomically: true, encoding: .utf8)
        let imported = try await rpc("import.file", ["kind": "whoop", "path": file.path, "deviceId": "my-whoop"])
        XCTAssertNil(imported["error"], "\(imported)")
        let importedDays = try await store.dailyMetrics(deviceId: "my-whoop", from: day(10), to: day(10))
        XCTAssertEqual(importedDays.first?.avgHrv, 92)
        await pass(store, days: 5, offload: true)
        let after = try await metric(store, 2)
        XCTAssertNotEqual(try XCTUnwrap(after.recovery), priorCharge)
        let lines = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(lines.contains { $0.hasPrefix("re-score: scanned 0 day(s), reused ") }, "\(lines)")
        let afterRevision = try await store.analysisInputRevision(deviceId: owner, from: midnight(5), to: midnight(0))
        XCTAssertEqual(afterRevision, prior)
    }

    /// The nights of a strap worn before count from the first pass on, as they do once this strap has scored them.
    func testTheNightsOfAFormerStrapCountInTheFirstPass() async throws {
        let cold = try await WhoopStore.inMemory(), warm = try await WhoopStore.inMemory()
        let previousStrap = "whoop-HISTORY"
        for store in [cold, warm] {
            let registry = store.deviceRegistry
            for id in [owner, previousStrap] {
                try registry.add(PairedDevice(id: id, brand: "WHOOP", model: "5.0", sourceKind: .liveBLE,
                                              capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
            }
            try registry.setActive(owner)
            try await seedBaselines(store)
            for ago in (4...11).reversed() {
                _ = try await providedNight(store, ago: ago, minutes: 300 + ago % 4 * 50, deviceId: previousStrap)
            }
        }
        await pass(warm, days: 12)
        for store in [warm, cold] { _ = try await providedNight(store, ago: 2) }
        await pass(warm, days: 12, offload: true)
        await pass(cold, days: 12)
        let first = try await metric(cold, 2)
        let expected = try await metric(warm, 2)
        let coldCharge = try XCTUnwrap(first.recovery, "\(first)")
        let warmCharge = try XCTUnwrap(expected.recovery, "\(expected)")
        XCTAssertEqual(coldCharge, warmCharge, accuracy: 1e-6)
        let raw = try await cold.sensorWriteSeq()
        CoreAnalysis.invalidateRetainedEngine()
        await pass(cold, days: 12, offload: true)
        let converged = try await metric(cold, 2)
        XCTAssertEqual(converged.recovery, expected.recovery)
        let after = try await cold.sensorWriteSeq()
        XCTAssertEqual(after, raw)
    }

    func testEditedDaySteadyStateScaling() async throws {
        func steadyState(days: Int) async throws -> Double {
            let store = try await WhoopStore.inMemory()
            for ago in 1...days {
                let start = midnight(ago) + 12 * 3600
                let hr = (0..<220).map { HRSample(ts: start + $0 * 60, bpm: 75) }
                try await store.insert(Streams(hr: hr), deviceId: owner, clock: .strapClockRaw)
            }
            let day = day(2), editedStart = midnight(2) + 3600
            let stages = AnalyticsEngine.encodeStages([.init(start: editedStart, end: editedStart + 3600, stage: "light")])
            _ = try await store.insertManualSleepSession(deviceId: computed, startTs: editedStart,
                                                          endTs: editedStart + 3600, efficiency: 1, stagesJSON: stages)
            await pass(store, days: days)
            _ = await CoreAnalysis.rescoreAfterEdit(store: store, deviceId: owner, day: day, days: days)
            let rows = try await store.dayScanFingerprints(deviceId: computed, from: self.day(days - 1), to: self.day(0))
            XCTAssertEqual(rows.count, days)
            let clock = ContinuousClock()
            var times: [Double] = []
            for _ in 0..<5 {
                _ = CoreAnalysis.PassLog.drain()
                let start = clock.now
                let ok = await CoreAnalysis.rescoreAfterEdit(store: store, deviceId: owner, day: day, days: days)
                let elapsed = start.duration(to: clock.now).components
                times.append(Double(elapsed.seconds) + Double(elapsed.attoseconds) / 1e18)
                let lines = CoreAnalysis.PassLog.drain()
                XCTAssertTrue(ok)
                XCTAssertTrue(lines.contains { $0.hasPrefix("re-score: scanned 0 day(s), reused \(days) ") }, "\(lines)")
            }
            return times.sorted()[times.count / 2]
        }
        let small = try await steadyState(days: 8)
        let large = try await steadyState(days: 64)
        let ratio = large / small
        print(String(format: "F5 steady-state reuse: 8d %.4fs; 64d %.4fs; %.2fx", small, large, ratio))
        XCTAssertLessThan(ratio, 9)
    }
}
