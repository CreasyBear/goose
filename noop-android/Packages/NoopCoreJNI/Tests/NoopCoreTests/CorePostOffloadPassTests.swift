import XCTest
@testable import NoopCore
import StrandCore
import WhoopProtocol
import WhoopStore

/// The pass the Android client asks for after a completed offload runs as Apple's `AppModel` runs that one: skipped
/// when no sensor row moved, and otherwise deriving only the days whose raw inputs moved. In the background it also
/// follows `RescoreBackgroundPolicy` (30-min spacing, 10s/10s CPU pacing, foreground flush) while immediately settling
/// any blocking `ShadowSession.AnalysisReceipt` so `analyzeAndWait` never hangs.
@MainActor
final class CorePostOffloadPassTests: XCTestCase {
    private let profile = CoreAnalysis.Profile(age: 40, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0)

    /// One reading a minute from 08:00 to 20:00 local time on the day `daysAgo` before today.
    private func daytimeHeartRate(daysAgo: Int) -> [HRSample] {
        let midnight = Calendar.current.startOfDay(for: Date().addingTimeInterval(-Double(daysAgo) * 86_400))
        let start = Int(midnight.timeIntervalSince1970) + 8 * 3_600
        return (0..<(12 * 60)).map { HRSample(ts: start + $0 * 60, bpm: 70 + ($0 % 30)) }
    }

    private func settings(afterOffload: Bool, rawMutation: Bool = false) -> CoreAnalysis.Settings {
        var settings = CoreAnalysis.Settings.standard
        settings.afterOffload = afterOffload
        settings.rawMutation = rawMutation
        return settings
    }

    func testAPassAfterAnOffloadSkipsWithoutNewDataAndKeepsTheDaysThatDidNotMove() async throws {
        CoreAnalysis.Background.resetForTesting(background: false)
        defer { CoreAnalysis.Background.resetForTesting(background: true) }
        _ = CoreAnalysis.PassLog.drain()

        let store = try await WhoopStore.inMemory()
        for daysAgo in 2...4 {
            try await store.insert(Streams(hr: daytimeHeartRate(daysAgo: daysAgo)),
                                   deviceId: "my-whoop", clock: .strapClockRaw)
        }
        _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                                   settings: settings(afterOffload: false), days: 5)
        let full = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(full.contains { $0.hasPrefix("re-score: cost cpu=") },
                      "every pass reports what it cost: \(full)")

        _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                                   settings: settings(afterOffload: true), days: 5)
        let unchanged = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(unchanged.contains { $0.contains("newData=no") && $0.contains("skipped") },
                      "an offload that banked nothing new scores nothing: \(unchanged)")

        try await store.insert(Streams(hr: daytimeHeartRate(daysAgo: 1)),
                               deviceId: "my-whoop", clock: .strapClockRaw)
        _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                                   settings: settings(afterOffload: true), days: 5)
        let summary = try XCTUnwrap(CoreAnalysis.PassLog.drain().first { $0.hasPrefix("reuse summary:") })
        let reused = try XCTUnwrap(Int(summary.split(separator: " ")
            .first { $0.hasPrefix("reused=") }?.dropFirst("reused=".count) ?? ""))
        XCTAssertGreaterThanOrEqual(reused, 2, "the days the offload did not touch are kept: \(summary)")

        // Keeping a day must not change a score: a full pass over the same store writes the same rows.
        func scores() async throws -> [String] {
            try await store.dailyMetrics(deviceId: "my-whoop-noop", from: "2000-01-01", to: "2100-01-01").map {
                "\($0.day) strain=\(String(describing: $0.strain)) recovery=\(String(describing: $0.recovery)) "
                    + "sleep=\(String(describing: $0.totalSleepMin)) rhr=\(String(describing: $0.restingHr))"
            }
        }
        let afterReuse = try await scores()
        XCTAssertFalse(afterReuse.isEmpty)
        _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                                   settings: settings(afterOffload: false), days: 5)
        _ = CoreAnalysis.PassLog.drain()
        let afterFull = try await scores()
        XCTAssertEqual(afterReuse, afterFull, "the post-offload pass stores what a full pass stores")
    }

    /// Goose persists `DailyAnalysis.analyzeWatermarkKey` in SQLite `coreHostState` via `CoreAnalysis.Host`,
    /// so the watermark outlives a cold process restart without `CoreDefaults`.
    func testTheWatermarkOutlivesTheProcessViaCoreHostState() async throws {
        CoreAnalysis.Background.resetForTesting(background: false)
        defer { CoreAnalysis.Background.resetForTesting(background: true) }
        let store = try await WhoopStore.inMemory()
        try await store.insert(Streams(hr: daytimeHeartRate(daysAgo: 1)),
                               deviceId: "my-whoop", clock: .strapClockRaw)
        _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                                   settings: settings(afterOffload: false), days: 3)
        XCTAssertNotNil(store.coreHostStateString(forKey: DailyAnalysis.analyzeWatermarkKey))

        CoreAnalysis.clearInMemoryHostCache()
        _ = CoreAnalysis.PassLog.drain()
        _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                                   settings: settings(afterOffload: true), days: 3)
        let lines = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(lines.contains { $0.contains("newData=no") && $0.contains("skipped") },
                      "after a restart an offload with nothing new still skips: \(lines)")
    }

    /// Apple's background rules (`RescoreBackgroundPolicy`): a post-offload pass in the background starts at most
    /// every 30 minutes, the one put off runs when the app comes to the front, and nothing else is ever put off.
    func testABackgroundOffloadPassIsSpacedAndRunsInFront() {
        CoreAnalysis.Background.resetForTesting(background: true)
        defer { CoreAnalysis.Background.resetForTesting(background: true) }
        _ = CoreAnalysis.PassLog.drain()
        func request(afterOffload: Bool) -> AnalysisRuns.Request {
            .init(profile: profile, settings: settings(afterOffload: afterOffload), deviceId: "a")
        }
        XCTAssertTrue(CoreAnalysis.Background.admit(request(afterOffload: true)), "the first pass runs")
        let started = Date()
        CoreAnalysis.Background.passWillWork(now: started)

        XCTAssertFalse(CoreAnalysis.Background.admit(request(afterOffload: true), now: started.addingTimeInterval(600)),
                       "ten minutes later, in the background, the next one waits")
        XCTAssertTrue(CoreAnalysis.PassLog.drain().contains { $0.hasPrefix("re-score: deferred (post-offload)") })
        XCTAssertTrue(CoreAnalysis.Background.admit(request(afterOffload: false), now: started.addingTimeInterval(600)),
                      "a setting or a repair is never put off")
        XCTAssertNil(CoreAnalysis.Background.set(background: true))
        XCTAssertNotNil(CoreAnalysis.Background.set(background: false), "in front, the put-off pass is handed back")
        XCTAssertNil(CoreAnalysis.Background.set(background: false), "once")
        XCTAssertTrue(CoreAnalysis.Background.admit(request(afterOffload: true), now: started.addingTimeInterval(700)),
                      "in front nothing waits")

        _ = CoreAnalysis.Background.set(background: true)
        XCTAssertFalse(CoreAnalysis.Background.admit(request(afterOffload: true), now: started.addingTimeInterval(900)))
        XCTAssertTrue(CoreAnalysis.Background.admit(request(afterOffload: true),
                                                    now: started.addingTimeInterval(RescoreBackgroundPolicy.backgroundSpacingSeconds + 60)),
                      "past the spacing the next offload runs and settles the put-off one")
        XCTAssertNil(CoreAnalysis.Background.set(background: false), "nothing is owed any more")
    }

    /// The whole way through the session, on a phone that has no strap near: scoring waits for a sync that runs, and for
    /// none that never begins.
    func testAnOwedPassRunsOnceInFrontWhenNoSyncEverBegins() async throws {
        final class Count: @unchecked Sendable {
            private let lock = NSLock()
            private var passes = 0
            func add() { lock.withLock { passes += 1 } }
            var now: Int { lock.withLock { passes } }
        }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("owed-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let count = Count()
        CoreAnalysis.Background.resetForTesting(background: true)
        ShadowSession.setAnalysisPassForTesting { count.add() }
        defer {
            ShadowSession.setAnalysisPassForTesting(nil)
            CoreAnalysis.Background.resetForTesting(background: true)
        }
        XCTAssertEqual(ShadowSession.open(path: dir.appendingPathComponent("s.sqlite").path, deviceId: "my-whoop",
                                          archiveRoot: dir.path, appVersion: "1", calls: ShadowSession.strapCalls), 0)
        defer { ShadowSession.stop() }
        func settle() async { _ = await Task.detached { ShadowSession.awaitQueuedEvents(closing: false) }.value }

        CoreAnalysis.Background.passWillWork()
        ShadowSession.send(.analyze(profile, settings(afterOffload: true)))
        await settle()
        XCTAssertEqual(count.now, 0, "in the background it is put off")
        XCTAssertFalse(ShadowSession.scoringWaits, "and not because of a strap")
        for _ in 0..<2 {
            _ = await CoreCall.run("analysis.background", #"{"background":false}"#)
            await settle()
            XCTAssertEqual(count.now, 1, "in front it runs, and once")
            _ = await CoreCall.run("analysis.background", #"{"background":true}"#)
        }
    }

    func testOverlappingActivePassesPreservePassInProgressUntilAllFinish() {
        CoreAnalysis.Background.resetForTesting(background: true)
        defer { CoreAnalysis.Background.resetForTesting(background: true) }
        let started = Date()
        CoreAnalysis.Background.passWillWork(now: started)
        let req = AnalysisRuns.Request(profile: profile, settings: settings(afterOffload: true), deviceId: "a")

        CoreAnalysis.Background.passRunning(true)
        CoreAnalysis.Background.passRunning(true)
        CoreAnalysis.Background.passRunning(false)
        XCTAssertTrue(CoreAnalysis.Background.admit(req, now: started.addingTimeInterval(60)),
                      "one overlapping pass is still active so spacing does not defer")

        CoreAnalysis.Background.passRunning(false)
        CoreAnalysis.Background.passRunning(false) // extra decrement must not underflow
        XCTAssertFalse(CoreAnalysis.Background.admit(req, now: started.addingTimeInterval(60)),
                       "once all active passes finish, spacing defers again")
        _ = CoreAnalysis.PassLog.drain()
    }

    func testRescoreBackgroundPolicyPacingMath() {
        XCTAssertEqual(RescoreBackgroundPolicy.backgroundSpacingSeconds, 1800)
        XCTAssertEqual(RescoreBackgroundPolicy.backgroundWorkQuantumSeconds, 10)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 9.9, isBackground: true), 0)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 10.0, isBackground: true), 10.0)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 45.0, isBackground: true), 30.0)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 15.0, isBackground: false), 0)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: .nan, isBackground: true), 0)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: .infinity, isBackground: true), 0)
    }

    func testOnlyThePostOffloadPassOptsIntoAfterOffload() {
        var s = CoreAnalysis.Settings.standard
        var p = profile
        CoreAnalysis.applyExtras(#"{"afterOffload":true}"#, to: &s, profile: &p)
        XCTAssertTrue(s.afterOffload)
        XCTAssertTrue(s.permitsReuse)

        CoreAnalysis.applyExtras("{}", to: &s, profile: &p)
        XCTAssertFalse(s.afterOffload, "absent key resets afterOffload")
        XCTAssertFalse(s.permitsReuse)
    }

    /// strap-47: a pass that began before the sync rests between two days for as long as the sync lasts, and goes on.
    func testARunningPassRestsWhileTheStrapHandsOverItsHistory() async {
        final class Strap: @unchecked Sendable { var isBusy = true }
        final class Step: @unchecked Sendable { var wentOn = false }
        let strap = Strap(), step = Step()
        CoreAnalysis.Background.rests { strap.isBusy }
        defer { CoreAnalysis.Background.rests(while: nil) }
        let pass = Task.detached {
            var mark = DispatchTime.now().uptimeNanoseconds
            await CoreAnalysis.Background.pace(since: &mark)
            step.wentOn = true
        }
        try? await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertFalse(step.wentOn)
        strap.isBusy = false
        await pass.value
        XCTAssertTrue(step.wentOn)
    }

    func testAFullPassStaysFullWhenAPostOffloadPassJoinsIt() async {
        final class Held: @unchecked Sendable { var value = true }
        let holding = Held()
        var ran: [(afterOffload: Bool, rawMutation: Bool)] = []
        let runs = AnalysisRuns(hold: { holding.value }, pollStep: .milliseconds(5)) {
            ran.append(($0.settings.afterOffload, $0.settings.rawMutation))
        }
        func joined(_ first: CoreAnalysis.Settings, _ second: CoreAnalysis.Settings) async -> [(afterOffload: Bool, rawMutation: Bool)] {
            ran = []; holding.value = true
            runs.request(.init(profile: profile, settings: first, deviceId: "a"))
            runs.request(.init(profile: profile, settings: second, deviceId: "a"))
            holding.value = false
            await runs.settled()
            return ran
        }
        let fullFirst = await joined(settings(afterOffload: false), settings(afterOffload: true))
        XCTAssertEqual(fullFirst.map(\.afterOffload), [false], "a post-offload request joining a full one leaves it full")
        let fullSecond = await joined(settings(afterOffload: true), settings(afterOffload: false))
        XCTAssertEqual(fullSecond.map(\.afterOffload), [false], "and the other way round")
        let bothAfterOffload = await joined(settings(afterOffload: true), settings(afterOffload: true))
        XCTAssertEqual(bothAfterOffload.map(\.afterOffload), [true], "two post-offload requests stay a post-offload pass")
        let rawAndOffload = await joined(settings(afterOffload: false, rawMutation: true), settings(afterOffload: true))
        XCTAssertEqual(rawAndOffload.map(\.afterOffload), [false], "rawMutation + afterOffload drops skipIfUnchanged")
        XCTAssertEqual(rawAndOffload.map(\.rawMutation), [true], "but preserves day reuse")
    }

    func testTheCostLineReadsLikeTheApplesOne() {
        XCTAssertEqual(CoreAnalysis.passCostLine(cpuSeconds: 12.34, elapsedSeconds: 20),
                       "re-score: cost cpu=12.3s elapsed=20.0s cpuShare=62%")
        XCTAssertEqual(CoreAnalysis.passCostLine(cpuSeconds: nil, elapsedSeconds: 3),
                       "re-score: cost cpu=n/a elapsed=3.0s cpuShare=n/a")
        XCTAssertNotNil(CoreAnalysis.processCPUSeconds())
    }

    func testTheLogKeepsTheNewestLinesUntilCollected() {
        _ = CoreAnalysis.PassLog.drain()
        for i in 0..<(CoreAnalysis.PassLog.capacity + 5) { CoreAnalysis.PassLog.append("line \(i)") }
        let lines = CoreAnalysis.PassLog.drain()
        XCTAssertEqual(lines.count, CoreAnalysis.PassLog.capacity)
        XCTAssertEqual(lines.first, "line 5")
        XCTAssertEqual(CoreAnalysis.PassLog.drain(), [], "collected lines are gone")
    }

    /// CRITICAL DEADLOCK GUARD: Goose's `WhoopHistoryStore.kt` blocks on `CoreAnalysis.analyzeAndWait(...)` via
    /// `ShadowSession.AnalysisReceipt`. When `CoreAnalysis.Background.admit(request)` defers a background pass,
    /// `ShadowSession` must immediately settle the receipt with `false` and strip `owed.completions` before stashing.
    func testDeferredBackgroundRequestSettlesAnalysisReceiptImmediatelyAndFlushesInForeground() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("defer-receipt-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        CoreAnalysis.Background.resetForTesting(background: true)
        defer {
            ShadowSession.stop()
            CoreAnalysis.Background.resetForTesting(background: true)
            try? FileManager.default.removeItem(at: dir)
        }
        let dbPath = dir.appendingPathComponent("core.sqlite").path
        XCTAssertEqual(ShadowSession.start(path: dbPath, deviceId: "my-whoop"), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        try await store.insert(Streams(hr: daytimeHeartRate(daysAgo: 1)),
                               deviceId: "my-whoop", clock: .strapClockRaw)
        CoreAnalysis.Background.passWillWork(now: Date())
        _ = CoreAnalysis.PassLog.drain()

        let receipt = try XCTUnwrap(ShadowSession.queueAnalysis(
            owner: "my-whoop", profile: profile, settings: settings(afterOffload: true)))
        let settledResult: Bool? = await withCheckedContinuation { continuation in
            DispatchQueue.global().async {
                let done = DispatchSemaphore(value: 0)
                final class Box: @unchecked Sendable { var value: Bool? }
                let box = Box()
                DispatchQueue.global().async {
                    box.value = receipt.wait()
                    done.signal()
                }
                let ok = done.wait(timeout: .now() + 5.0) == .success
                continuation.resume(returning: ok ? box.value : nil)
            }
        }
        XCTAssertEqual(settledResult, false, "deferred background receipt must settle immediately with false")

        let deferredLog = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(deferredLog.contains { $0.hasPrefix("re-score: deferred (post-offload)") },
                      "deferral reason logged: \(deferredLog)")

        // Returning to foreground must run the stashed owed pass cleanly without double-completing the receipt.
        let bgReply = await CoreCall.run("analysis.background", #"{"background":false}"#)
        XCTAssertEqual(bgReply, #"{"ok":true}"#)
        let drained: Bool = await withCheckedContinuation { continuation in
            DispatchQueue.global().async {
                continuation.resume(returning: ShadowSession.awaitQueuedEvents())
            }
        }
        XCTAssertTrue(drained)
        let fgLog = CoreAnalysis.PassLog.drain()
        XCTAssertTrue(fgLog.contains { $0.hasPrefix("re-score: cost cpu=") },
                      "foreground flush ran the owed pass and logged CPU cost: \(fgLog)")
    }
}
