import Foundation
import GooseBiohack
import os
import SQLite3
import StrandAnalytics
import Testing
import WhoopStore
@testable import GooseiOS

@Suite(.serialized)
struct GooseStoreCoordinatorLiveReadTests {
    @MainActor @Test func liveReadCompletesWhileStrapWriterIsHeld() async throws {
        let admission = GooseWriterAdmission()
        let entered = AsyncStream<Void>.makeStream()
        let release = AsyncStream<Void>.makeStream()
        let result = AsyncStream<Bool>.makeStream()
        let writer = Task {
            try await admission.withWriter(.strap) { _ in
                entered.continuation.finish()
                for await _ in release.stream {}
            }
        }
        for await _ in entered.stream {}
        let reader = Task {
            do {
                let value = try await admission.withWriter(.liveRead) { token in admission.isCurrent(token) }
                result.continuation.yield(value)
            } catch {
                result.continuation.yield(false)
            }
        }
        let timeout = Task {
            try await Task.sleep(for: .seconds(2))
            result.continuation.yield(false)
        }
        var results = result.stream.makeAsyncIterator()
        let completedBeforeRelease = await results.next()
        release.continuation.finish()
        timeout.cancel()
        try await writer.value
        await reader.value
        #expect(completedBeforeRelease == true)
    }

    @MainActor @Test func restoreWaitsForLiveReaderToReleasePools() async throws {
        let admission = GooseWriterAdmission()
        let (entered, markEntered) = AsyncStream<Void>.makeStream()
        let (release, allowExit) = AsyncStream<Void>.makeStream()
        let reader = Task {
            try await admission.withWriter(.liveRead) { _ in
                markEntered.finish()
                for await _ in release {}
            }
        }
        for await _ in entered {}
        let restoreEntered = OSAllocatedUnfairLock(initialState: false)
        let restore = Task {
            try await admission.withRestore { _ in restoreEntered.withLock { $0 = true } }
        }
        let deadline = ContinuousClock.now.advanced(by: .seconds(2))
        while admission.acceptsLiveWork && ContinuousClock.now < deadline { await Task.yield() }
        guard !admission.acceptsLiveWork else {
            allowExit.finish()
            _ = await reader.result
            _ = await restore.result
            Issue.record("Restore did not reserve admission while the read was open")
            return
        }
        #expect(!restoreEntered.withLock { $0 })
        await #expect(throws: GooseWriterAdmission.Refusal.restoring) {
            try await admission.withWriter(.liveRead) { _ in () }
        }
        allowExit.finish()
        await #expect(throws: GooseWriterAdmission.Refusal.stale) { try await reader.value }
        try await restore.value
        #expect(restoreEntered.withLock { $0 })
    }

    @Test func hotBundleOnSevenDaysOfOneHertzHeartRate() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = try await WhoopStore(path: directory.appendingPathComponent("strap.sqlite").path)
        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { store }, openBiohack: {
            try SqliteBiohackStore(path: directory.appendingPathComponent("journal.sqlite").path,
                                  zone: .timeZone(.gmt), clock: { 0 })
        })
        let anchor = 1_766_016_000
        let start = anchor - 7 * 86_400
        let id = "my-whoop"
        do {
            var db: OpaquePointer?
            let openRc = sqlite3_open_v2(store.databasePath, &db, SQLITE_OPEN_READWRITE, nil)
            defer { if let db { _ = sqlite3_close_v2(db) } }
            guard openRc == SQLITE_OK, let db else { throw GooseStoreError.unavailable }
            _ = sqlite3_busy_timeout(db, 5_000)
            let seedSQL = """
                WITH RECURSIVE seconds(ts) AS (
                    VALUES (\(start)) UNION ALL SELECT ts + 1 FROM seconds WHERE ts < \(anchor)
                )
                INSERT INTO hrSample(deviceId, ts, bpm, synced)
                SELECT '\(id)', ts, 50 + ts % 30, 0 FROM seconds;
                """
            guard sqlite3_exec(db, seedSQL, nil, nil, nil) == SQLITE_OK else { throw GooseStoreError.rejected }
        }
        let oldOnset = anchor - 5 * 86_400
        let oldWake = oldOnset + 28_800
        let stages = AnalyticsEngine.encodeStages([.init(start: oldOnset, end: oldWake, stage: "light")])
        try await store.upsertSleepSessions([.init(startTs: oldOnset, endTs: oldWake, efficiency: 1,
                                                    restingHr: 55, avgHrv: 35, stagesJSON: stages)],
                                            deviceId: id + "-noop")
        let now = Date(timeIntervalSince1970: TimeInterval(anchor))
        // Pre-open the pools so the benchmark measures the launch query and full bundle construction.
        try await coordinator.withBothStores { _, _, _ in () }
        let clock = ContinuousClock()
        var durations: [Duration] = []
        for _ in 0..<3 {
            let start = clock.now
            let bundle = try await coordinator.liveBundle(now: now, timeZone: .gmt)
            durations.append(start.duration(to: clock.now))
            let telemetry = try #require(bundle.spacetime)
            #expect(telemetry.hrSamples.count >= 288)
            #expect(telemetry.hrSamples.first?.epochSec == Int64(anchor - 86_400))
            #expect(telemetry.phaseLockNights.isEmpty)
        }
        print("1 Hz hot live bundle: \(durations)")
        #expect(durations.sorted()[1] < .milliseconds(250))

        let historical = try await coordinator.historicalPhaseLockNights(through: now, timeZone: .gmt)
        #expect(historical.first?.triggerEpochs[.sleepOnset] == Int64(oldOnset))
        #expect(historical.first?.hrSamples.isEmpty == false)
        #expect(try await coordinator.historicalPhaseLockNights(through: now, timeZone: .gmt) == historical)
    }
}
