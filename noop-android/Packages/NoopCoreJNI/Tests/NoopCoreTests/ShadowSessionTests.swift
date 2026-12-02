import XCTest
import GRDB
@testable import NoopCore
import StrandCore
import WhoopProtocol
import WhoopStore

/// The shadow session as the Android client drives it: a history offload's records and END, in order, banked in
/// the core's own store, with nothing sent back to the strap, and reported banked so the Kotlin ack can follow.
final class ShadowSessionTests: XCTestCase {
    private let v25Records: [[UInt8]] = (0..<3).map { offset in
        let ts = Int(Date().timeIntervalSince1970) - 60 + offset
        var payload = [UInt8](repeating: 0, count: 73)
        for i in 0..<4 { payload[4 + i] = UInt8(truncatingIfNeeded: ts >> (i * 8)) }
        payload[71] = 64  // gravity Z = 1 g
        return frameFromPayload(payload, type: 47, seq: 25)
    }

    private func historyEnd(trim: UInt32, sequence: UInt8 = 0) -> [UInt8] {
        func le32(_ v: UInt32) -> [UInt8] { (0..<4).map { UInt8((v >> ($0 * 8)) & 0xFF) } }
        return frameFromPayload(le32(1_700_000_000) + [0, 0] + le32(0) + le32(trim) + [1, 2, 3, 4], type: 49, seq: sequence, cmd: 2)
    }

    func testAnOffloadReplayedInOrderIsBankedInTheCoresStore() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("shadow-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }

        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("core.sqlite").path, deviceId: "my-whoop"), 0)
        ShadowSession.send(.family(whoop5: false))
        ShadowSession.send(.offloadBegin(continuedAfterRows: false))
        for record in v25Records { ShadowSession.send(.offload(record)) }
        ShadowSession.send(.offload(historyEnd(trim: 70_476)))
        let expected = 3 + v25Records.count
        for _ in 0..<300 where ShadowSession.processedEvents < expected {
            try await Task.sleep(nanoseconds: 10_000_000)
        }

        XCTAssertEqual(ShadowSession.processedEvents, expected, "every event worked through, in order")
        XCTAssertGreaterThan(ShadowSession.tally.gravity, 0, "the END banked the records' motion")
        let store = try await WhoopStore(path: dir.appendingPathComponent("core.sqlite").path)
        let cursor = try await store.cursor("strap_trim")
        XCTAssertEqual(cursor, 70_476, "the core recorded the trim it would have acked; the ack itself is a no-op")

        // E-4: the chunk counts as banked for the Kotlin ack once persisted; an unknown chunk never does.
        let endFrame = historyEnd(trim: 70_476)
        let endData = await MainActor.run { Backfiller.endData(from: endFrame, family: .whoop4) }
        let end = try XCTUnwrap(endData)
        XCTAssertTrue(ShadowSession.awaitBanked(endData: end, timeout: 1))
        XCTAssertFalse(ShadowSession.awaitBanked(endData: [0, 1, 2, 3, 4, 5, 6, 7], timeout: 0.05))

        // The daily pass runs on the same store, in order after the offload, and leaves an answer.
        ShadowSession.send(.analyze(.init(age: 40, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0),
                                    .standard))
        // A settings save must not refresh platform screens before the queued analysis publishes
        // its result. Check the snapshots on the same background thread as the blocking barrier,
        // before any additional await could let an unfinished worker catch up.
        ShadowSession.send(.resetTally)
        let completion: (Bool, String?, Int, ShadowSession.Tally) = await withCheckedContinuation { continuation in
            DispatchQueue.global().async {
                let completed = ShadowSession.awaitQueuedEvents()
                continuation.resume(returning: (completed, ShadowSession.today,
                                                 ShadowSession.processedEvents, ShadowSession.tally))
            }
        }
        XCTAssertTrue(completion.0)
        XCTAssertNotNil(completion.1, "The analysis result is published before the barrier returns")
        XCTAssertGreaterThanOrEqual(completion.2, expected + 2,
                                    "Both analysis and the following reset have completed")
        XCTAssertEqual(completion.3.gravity, 0,
                       "A barrier also covers ordinary events queued after the analysis")
        XCTAssertEqual(completion.3.hr, 0)
    }

    func testBothAttemptOffersRejectTruncatedEndMetadataInBothFamilies() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("fixture.sqlite").path, deviceId: "fixture"), 0)
        for family in [DeviceFamily.whoop4, .whoop5] {
            let five = family == .whoop5
            let attempt: Int64 = five ? 5 : 4
            let short = five ? puffinCommandFrame(cmd: 2, seq: 0, payload: [], type: 49)
                             : frameFromPayload([], type: 49, cmd: 2)
            let parsed = parseFrame(short, family: family)
            XCTAssertTrue(parsed.ok)
            XCTAssertEqual(classifyHistoricalMeta(parsed), .other)
            XCTAssertTrue(ShadowSession.send(.family(whoop5: five)))
            XCTAssertTrue(ShadowSession.beginAttempt(attempt, continued: false))
            XCTAssertFalse(ShadowSession.offer(attempt, frame: short), "truncated END admitted for \(family)")
            XCTAssertFalse(ShadowSession.offer(attempt, frame: short, receipt: 9))
            XCTAssertFalse(ShadowSession.awaitReceipt(attempt, receipt: 9, timeout: 0))
            ShadowSession.endAttempt(attempt)
        }
    }

    func testAttemptRetirementAndCursorFailure() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("synthetic.sqlite").path
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: "old"), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let a: Int64 = 1 << 40, b = a + 1
        let start = frameFromPayload([], type: 49, cmd: 1)
        let end = historyEnd(trim: 4001)
        XCTAssertTrue(ShadowSession.beginAttempt(a, continued: false))
        XCTAssertTrue(ShadowSession.offer(a, frame: start))
        XCTAssertTrue(ShadowSession.offer(a, frame: v25Records[0]))
        let drained = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        XCTAssertTrue(drained)
        ShadowSession.endAttempt(a)
        ShadowSession.setDevices(activeDeviceId: "new", registeredWhoopIds: nil)
        XCTAssertTrue(ShadowSession.beginAttempt(b, continued: false))
        ShadowSession.endAttempt(a)
        XCTAssertFalse(ShadowSession.offer(a, frame: end, receipt: 4))
        XCTAssertFalse(ShadowSession.offer(b, frame: end))
        XCTAssertFalse(ShadowSession.offer(b, frame: Array(end.dropLast()), receipt: 5))
        XCTAssertTrue(ShadowSession.offer(b, frame: v25Records[1]))
        XCTAssertTrue(ShadowSession.offer(b, frame: end, receipt: 6))
        let banked = await Task.detached { ShadowSession.awaitReceipt(b, receipt: 6, timeout: 5) }.value
        XCTAssertTrue(banked)
        let rows = try await store.gravitySamples(deviceId: "new", from: 0, to: Int.max, limit: 5)
        XCTAssertEqual(rows.count, 1)
        let old = try await store.gravitySamples(deviceId: "old", from: 0, to: Int.max, limit: 5)
        XCTAssertTrue(old.isEmpty)
        try await store.registryWriter.write { db in
            try db.execute(sql: """
                CREATE TEMP TRIGGER deny_cursor BEFORE INSERT ON cursors WHEN NEW.name='strap_trim'
                BEGIN SELECT RAISE(ABORT, 'synthetic cursor failure'); END
                """)
        }
        // Identical ACK token in a different valid envelope cannot reuse the prior commit.
        XCTAssertTrue(ShadowSession.offer(b, frame: historyEnd(trim: 4001, sequence: 7), receipt: 7))
        let failed = await Task.detached { ShadowSession.awaitReceipt(b, receipt: 7, timeout: 5) }.value
        XCTAssertFalse(failed)
        ShadowSession.endAttempt(b)
        ShadowSession.endAttempt(b)
        XCTAssertFalse(ShadowSession.awaitReceipt(b, receipt: 6, timeout: 0))
        ShadowSession.stop()
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: "new"), 0)
        XCTAssertFalse(ShadowSession.offer(b, frame: end, receipt: 8))
    }

    /// A retired strap's nights stay in the screens' reads, and an in-process strap switch re-points the reader
    /// and the writers: the Room fallback reads every registered WHOOP, so the core must too.
    func testRegisteredStrapsStayInTheReadsAndASwitchFollowsTheActiveStrap() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("shadow-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer {
            ShadowSession.stop()
            ShadowSession.setDevices(activeDeviceId: "", registeredWhoopIds: [])
            try? FileManager.default.removeItem(at: dir)
        }
        let path = dir.appendingPathComponent("core.sqlite").path
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: "whoop-old"), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let night = CachedSleepSession(startTs: 1_700_000_000, endTs: 1_700_028_000, efficiency: 90,
                                       restingHr: 50, avgHrv: 60, stagesJSON: "[]")
        _ = try await store.upsertSleepSessions([night], deviceId: "whoop-old")

        // The wearer switched to a new strap; the old one stays registered (archived).
        ShadowSession.setDevices(activeDeviceId: "whoop-new", registeredWhoopIds: ["whoop-old", "whoop-new", "whoop-old"])
        let reader = try XCTUnwrap(ShadowSession.reader)
        XCTAssertEqual(reader.activeDeviceId, "whoop-new")
        XCTAssertEqual(reader.rawPhysiologyReadIds, ["whoop-new", "whoop-old", "my-whoop"])
        let nights = await reader.unionSleepSessions(from: 1_699_990_000, to: 1_700_100_000)
        XCTAssertEqual(nights.map(\.startTs), [1_700_000_000], "the retired strap's night is still read")

        // Without the registry the retired strap's night is gone, which is the bug this guards.
        ShadowSession.setDevices(activeDeviceId: "whoop-new", registeredWhoopIds: [])
        let bare = await ShadowSession.reader?.unionSleepSessions(from: 1_699_990_000, to: 1_700_100_000)
        XCTAssertEqual(bare?.count, 0)

        // The writers follow too: an offload after the switch is banked under the new strap's id.
        ShadowSession.send(.family(whoop5: false))
        ShadowSession.send(.offloadBegin(continuedAfterRows: false))
        for record in v25Records { ShadowSession.send(.offload(record)) }
        ShadowSession.send(.offload(historyEnd(trim: 70_476)))
        let completed: Bool = await withCheckedContinuation { continuation in
            DispatchQueue.global().async { continuation.resume(returning: ShadowSession.awaitQueuedEvents()) }
        }
        XCTAssertTrue(completed)
        let newGravity = try await store.gravitySamples(deviceId: "whoop-new", from: 0, to: Int.max, limit: 10)
        let oldGravity = try await store.gravitySamples(deviceId: "whoop-old", from: 0, to: Int.max, limit: 10)
        XCTAssertFalse(newGravity.isEmpty, "frames after the switch belong to the new strap")
        XCTAssertTrue(oldGravity.isEmpty)
    }

    /// The 2026-11-05 field log: a daily pass ahead of a history chunk held the chunk past the Kotlin ack's wait, in
    /// every offload of the day. The chunk must bank while a pass is still running.
    func testAHistoryChunkIsBankedWhileADailyPassRuns() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("shadow-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let gate = PassGate()
        ShadowSession.setAnalysisPassForTesting { await gate.hold() }
        defer { ShadowSession.setAnalysisPassForTesting(nil) }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("s.sqlite").path, deviceId: "my-whoop"), 0)
        defer { ShadowSession.stop() }

        ShadowSession.send(.analyze(.init(age: 40, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0),
                                    .standard))
        await gate.waitUntilHeld()
        ShadowSession.send(.family(whoop5: false))
        ShadowSession.send(.clock(device: 1_700_000_000, wall: 1_700_000_000))
        ShadowSession.send(.offloadBegin(continuedAfterRows: false))
        for record in v25Records { ShadowSession.send(.offload(record)) }
        let endFrame = historyEnd(trim: 80_000)
        ShadowSession.send(.offload(endFrame))
        let endData = await MainActor.run { Backfiller.endData(from: endFrame, family: .whoop4) }
        let end = try XCTUnwrap(endData)

        let banked: Bool = await withCheckedContinuation { continuation in
            DispatchQueue.global().async { continuation.resume(returning: ShadowSession.awaitBanked(endData: end, timeout: 10)) }
        }
        XCTAssertTrue(banked, "the chunk must not wait behind the running pass")

        // A barrier still waits for the pass, so a settings save reads the stored result and nothing earlier.
        let barrier = BarrierProbe()
        DispatchQueue.global().async { barrier.finish(ShadowSession.awaitQueuedEvents()) }
        try await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertFalse(barrier.isFinished, "the barrier must wait for the pass it follows")
        await gate.release()
        for _ in 0..<300 where !barrier.isFinished { try await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertTrue(barrier.isFinished)
    }

    @MainActor
    func testWaitingPassesBecomeOneAndKeepAWholeHistoryRequest() async {
        var ran: [(device: String, history: Bool, age: Int, force: Bool)] = []
        let gate = PassGate()
        let runs = AnalysisRuns { request in
            ran.append((request.deviceId, request.settings.historyRescore, request.profile.age, request.settings.forceHistoryScan))
            await gate.hold()
        }
        func request(age: Int, device: String = "a", history: Bool = false) -> AnalysisRuns.Request {
            var settings = CoreAnalysis.Settings.standard
            settings.historyRescore = history
            return .init(profile: .init(age: age, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0),
                         settings: settings, deviceId: device)
        }
        runs.request(request(age: 1))
        await gate.waitUntilHeld()
        runs.request(request(age: 2, history: true))
        runs.request(request(age: 3))
        runs.request(request(age: 4, device: "b"))
        await gate.release()
        await runs.settled()
        XCTAssertEqual(ran.map(\.device), ["a", "a", "b"])
        XCTAssertEqual(ran.map(\.history), [false, true, false], "an ordinary request must not swallow a history pass")
        XCTAssertTrue(ran[1].force, "the joined full history pass must scan")
        XCTAssertEqual(ran.map(\.age), [1, 3, 4], "the joined pass uses the newest profile")
    }

    /// #53, finding 1: the pass waits while the strap is handing history over, so the frames behind it
    /// are banked and the client's acks go out inside the ten seconds it waits for them.
    @MainActor
    func testAPassWaitsWhileHistoryIsStillArriving() async {
        final class Held: @unchecked Sendable { var value = true }
        let holding = Held()
        var ran = 0
        let runs = AnalysisRuns(hold: { holding.value }, pollStep: .milliseconds(5)) { _ in ran += 1 }
        runs.request(.init(profile: .init(age: 30, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0),
                           settings: .standard, deviceId: "a"))
        try? await Task.sleep(nanoseconds: 60_000_000)
        XCTAssertEqual(0, ran, "no pass may start while history is still arriving")
        holding.value = false
        await runs.settled()
        XCTAssertEqual(1, ran, "and it runs as soon as the handover is over")
    }

    /// Nothing is skipped: a pass held back still runs, and it reads what the handover banked meanwhile.
    @MainActor
    func testAHeldPassIsNotLost() async {
        final class Held: @unchecked Sendable { var value = true }
        let holding = Held()
        var ran: [Int] = []
        let runs = AnalysisRuns(hold: { holding.value }, pollStep: .milliseconds(5)) { ran.append($0.profile.age) }
        for age in [1, 2, 3] {
            runs.request(.init(profile: .init(age: age, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0),
                               settings: .standard, deviceId: "a"))
        }
        try? await Task.sleep(nanoseconds: 40_000_000)
        XCTAssertEqual([], ran)
        holding.value = false
        await runs.settled()
        XCTAssertEqual([3], ran, "the requests that waited are one pass, with the newest profile")
    }
}

/// Holds a test's daily pass open until the test releases it; passes after the release run straight through.
private actor PassGate {
    private var isOpen = false, entered = false
    private var holders: [CheckedContinuation<Void, Never>] = []
    private var watchers: [CheckedContinuation<Void, Never>] = []
    func hold() async {
        entered = true
        watchers.forEach { $0.resume() }; watchers = []
        guard !isOpen else { return }
        await withCheckedContinuation { holders.append($0) }
    }
    func waitUntilHeld() async {
        guard !entered else { return }
        await withCheckedContinuation { watchers.append($0) }
    }
    func release() {
        isOpen = true
        holders.forEach { $0.resume() }; holders = []
    }
}

private final class BarrierProbe: @unchecked Sendable {
    private let lock = NSLock()
    private var finished = false
    var isFinished: Bool { lock.withLock { finished } }
    func finish(_ completed: Bool) { lock.withLock { finished = completed } }
}
