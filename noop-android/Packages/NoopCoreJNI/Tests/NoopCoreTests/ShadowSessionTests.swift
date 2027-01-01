import XCTest
import GRDB
@testable import NoopCore
import StrandCore
import WhoopProtocol
import WhoopStore

/// The shadow session as the Android client drives it: a history offload's records and END, in order, banked in
/// the core's own store, with nothing sent back to the strap, and reported banked so the Kotlin ack can follow.
final class ShadowSessionTests: XCTestCase {
    private static func readSQLiteSnapshot<T>(at path: String, _ body: (Database) throws -> T) throws -> T {
        var config = Configuration()
        config.readonly = true
        let queue = try DatabaseQueue(path: path, configuration: config)
        defer { try? queue.close() }
        return try queue.read(body)
    }

    private static func mutateOfflineSQLite(at path: String, _ mutate: (Database) throws -> Void) throws {
        let queue = try DatabaseQueue(path: path)
        defer { try? queue.close() }
        try queue.write(mutate)
        try queue.close()
    }

    private func freshDirectory() throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("store-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    private func wire(_ op: String, _ json: String) async throws -> [String: Any] {
        let text = await CoreCall.run("storePort." + op, json)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    func testStorePortCommitsOnceAndDistinguishesAnAlternateHeartSourceFromReplay() async throws {
        let dir = try freshDirectory()
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("db").path, deviceId: "my-whoop"), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let raw = #"{"clock":"strap-clock-raw","rows":[{"deviceId":"my-whoop","ts":1700000000,"bpm":61,"synced":0}]}"#
        let first = try await wire("insertHr", raw)
        XCTAssertGreaterThan(try XCTUnwrap((first["value"] as? [Int])?.first), 0)
        XCTAssertEqual(first["changed"] as? Bool, true)
        let alternate = raw.replacingOccurrences(of: "strap-clock-raw", with: "imported")
        let alt = try await wire("insertHr", alternate)
        XCTAssertEqual(alt["value"] as? [Int], [-1])
        XCTAssertEqual(alt["changed"] as? Bool, true)
        let revision = try await store.analysisInputRevision(deviceId: "my-whoop", from: 1700000000, to: 1700000001)
        let replay = try await wire("insertHr", alternate)
        XCTAssertEqual(replay["value"] as? [Int], [-1])
        XCTAssertEqual(replay["changed"] as? Bool, false)

        let failure = try await wire("insertHr", """
            {"clock":"imported","rows":[
              {"deviceId":"my-whoop","ts":1700000001,"bpm":72,"synced":0},
              {"deviceId":"my-whoop","ts":1700000002,"bpm":-1,"synced":0}]}
            """)
        XCTAssertEqual(failure["error"] as? String, "invalid")
        XCTAssertNil(failure["value"])
        let after = try await store.analysisInputRevision(deviceId: "my-whoop", from: 1700000000, to: 1700000001)
        XCTAssertEqual(after, revision)
        let counts = try await store.storageRowCounts()
        XCTAssertEqual(counts["hr"], 1)
        let expected = try await store.storageByteEstimates(sampleRows: 1)
        let footprint = try await wire("storageFootprint", #"{"logicalCounts":[{"key":"hr","count":900}],"sampleRows":1}"#)
        let rows = try XCTUnwrap(footprint["value"] as? [[String: Any]])
        XCTAssertEqual(rows.compactMap { $0["key"] as? String }, ["hr", "coldHourBlock"])
        XCTAssertEqual(try XCTUnwrap(rows.first?["bytes"] as? Int), try XCTUnwrap(expected["hr"]))
    }

    func testStorePortChecksPinBeforeDemotionAndEncodesAMissingAnchorAsNull() async throws {
        let dir = try freshDirectory()
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("db").path, deviceId: "my-whoop"), 0)
        let before = try await wire("activeDeviceId", "{}")
        let active = try XCTUnwrap(before["value"] as? String)
        let added = try await wire("upsertPairedDevice", """
            {"row":{"id":"whoop-other","brand":"WHOOP","model":"5","peripheralId":"AA:BB",
            "sourceKind":"ble","capabilities":"[]","status":"paired","addedAt":1,"lastSeenAt":1}}
            """)
        XCTAssertEqual((added["value"] as? [String: Bool])?["changed"], true)
        let refused = try await wire("promotePinnedDevice", #"{"id":"whoop-other","pin":"AA:CC","now":10}"#)
        XCTAssertEqual(refused["promoted"] as? Bool, false)
        XCTAssertEqual(refused["activeDeviceId"] as? String, active)
        let accepted = try await wire("promotePinnedDevice", #"{"id":"whoop-other","pin":"AA:BB","now":11}"#)
        XCTAssertEqual(accepted["promoted"] as? Bool, true)
        XCTAssertEqual(accepted["activeDeviceId"] as? String, "whoop-other")
        let missing = try await wire("claspAnchor", #"{"reading":"absent"}"#)
        XCTAssertTrue(missing["value"] is NSNull)
        let malformed = try await wire("pairedDevices", "[]")
        XCTAssertEqual(malformed["error"] as? String, "decode")
    }

    func testRoomFlagsAndBlobBytesRoundTripThroughTheGRDBSchema() async throws {
        let dir = try freshDirectory()
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("db").path
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: "my-whoop"), 0)
        _ = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let steps = try await wire("insertSteps", #"{"rows":[{"deviceId":"d","ts":1,"counter":4,"synced":1}]}"#)
        let ppg = try await wire("insertPpgHr", #"{"rows":[{"deviceId":"d","ts":1,"bpm":80,"conf":0.8,"synced":1}]}"#)
        XCTAssertGreaterThan(try XCTUnwrap((steps["value"] as? [Int])?.first), 0)
        XCTAssertGreaterThan(try XCTUnwrap((ppg["value"] as? [Int])?.first), 0)
        let wave = #"{"rows":[{"deviceId":"d","ts":1,"samples":"AP+AAg=="}]}"#
        let inserted = try await wire("insertPpgWaveform", wave)
        let replay = try await wire("insertPpgWaveform", wave)
        XCTAssertGreaterThan(try XCTUnwrap((inserted["value"] as? [Int])?.first), 0)
        XCTAssertEqual(replay["value"] as? [Int], [-1])
        let (samples, debt) = try Self.readSQLiteSnapshot(at: path) { db in
            (
                try Data.fetchOne(db, sql: "SELECT samples FROM ppgWaveformSample"),
                try Int.fetchOne(db, sql: "SELECT changedRows FROM streamPruneDebt WHERE stream='ppg'")
            )
        }
        XCTAssertEqual(samples, Data([0, 255, 128, 2]))
        XCTAssertEqual(debt, 1)
    }

    func testFailedSweepPreservesDebtAndReopenDrainsOnlyDueDevices() async throws {
        let dir = try freshDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("db").path
        do {
            let boot = try await WhoopStore(path: path, pruneUndoOnOpen: false)
            try boot.close()
            try Self.mutateOfflineSQLite(at: path) { db in
                try db.execute(sql: """
                    INSERT INTO ecgWaveformSample VALUES ('a', 100, 1, X'01'), ('a', 100, 2, X'02'), ('b', 99, 1, X'03');
                    INSERT INTO v18AuxSample VALUES ('a', 830800, X'04'), ('a', 830801, X'05'), ('a', 2000000, X'06');
                    INSERT INTO streamPruneDebt VALUES ('a','ecg',2,2,1), ('a','v18Aux',3,3,172800), ('b','ecg',1,2,1);
                    CREATE TRIGGER fail_sweep BEFORE DELETE ON ecgWaveformSample
                    BEGIN SELECT RAISE(ABORT, 'synthetic retention failure'); END;
                    """)
            }
            let store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
            do {
                _ = try await store.checkpointWALStatus(scheduleRetryOnBusy: false)
                XCTFail("A failed sweep must be reported")
            } catch is DatabaseError {}
            try store.close()
            try Self.mutateOfflineSQLite(at: path) { db in
                XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM streamPruneDebt"), 3)
                XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM ecgWaveformSample"), 3)
                XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM v18AuxSample"), 3)
                try db.execute(sql: "DROP TRIGGER fail_sweep")
            }
        }
        let reopened = try await WhoopStore(path: path, clockNowMs: { 1_000_000_000 })
        defer { try? reopened.close() }
        let (debtDevices, ecgSeqs, auxTs) = try Self.readSQLiteSnapshot(at: path) { db in
            (
                try String.fetchAll(db, sql: "SELECT deviceId FROM streamPruneDebt"),
                try Int.fetchAll(db, sql: "SELECT sequence FROM ecgWaveformSample ORDER BY deviceId"),
                try Int.fetchAll(db, sql: "SELECT ts FROM v18AuxSample ORDER BY ts")
            )
        }
        XCTAssertEqual(debtDevices, ["b"])
        XCTAssertEqual(ecgSeqs, [2, 1])
        XCTAssertEqual(auxTs, [830801, 2000000])
    }

    func testStaleScoreCannotAdvanceChargeOrReplaceDayAndProvenance() async throws {
        let dir = try freshDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try await WhoopStore(path: dir.appendingPathComponent("db").path)
        let day = "2023-11-14", source = "my-whoop", target = "my-whoop-noop"
        let revision = try await store.analysisInputRevision(deviceId: source, from: 1699999900, to: 1700000100)
        func publish(_ value: Double, _ watermark: Int) async throws -> ScorePublication {
            let stamp = ScorePublication(sourceId: source, day: day, fromTs: 1699999900, toTs: 1700000100,
                                         revision: revision, recipe: 1, chargeWatermark: watermark)
            let metric = DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil,
                                     remMin: nil, lightMin: nil, disturbances: nil, restingHr: nil,
                                     avgHrv: nil, recovery: value, strain: nil, exerciseCount: nil)
            try await store.persistComputedScores(
                dailyMetrics: [metric], metricPoints: [.init(day: day, key: "charge", value: value)],
                provenance: [.init(day: day, key: "charge", sourceId: "provider-\(watermark)")],
                deviceId: target, from: day, to: day, publication: stamp)
            return stamp
        }
        let stamp = try await publish(42, 1)
        try store.deviceRegistry.setDayOwner(day: day, deviceId: "other", locked: true)
        do {
            _ = try await publish(80, 2)
            XCTFail("Changing the day owner must invalidate a calculation with the same revision")
        } catch CoreStoreError.incompatible {}
        try await store.deleteAllData(deviceId: "other")
        try await store.withSleepUndoWrite { ctx in
            try ctx.markAnalysisInputsChanged(deviceId: source, timestamps: [1700000000])
        }
        do {
            _ = try await publish(90, 2)
            XCTFail("Publishing against stale input must fail")
        } catch CoreStoreError.incompatible {}
        let persisted = try await store.scorePublication(deviceId: target, day: day)
        let days = try await store.dailyMetrics(deviceId: target, from: day, to: day)
        let provider = try await store.scoreInputSource(deviceId: target, day: day, key: "charge")
        XCTAssertEqual(persisted, stamp)
        XCTAssertEqual(days.first?.recovery, 42)
        XCTAssertEqual(provider, "provider-1")
        let charge = try await store.metricSeries(deviceId: target, key: "charge", from: day, to: day)
        XCTAssertEqual(charge.map(\.value), [42])
    }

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

    /// Kotlin refuses a record far outside the strap's own range, or younger than now, and keeps it apart. The core
    /// has to refuse the same one, or it also stands on a day that is not its own.
    func testTheCoreJudgesABlockByWhatCameWithItsEnd() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        // With an archive, as the app opens it: a block whose frame was refused is told only once that frame is kept.
        XCTAssertEqual(ShadowSession.open(path: dir.appendingPathComponent("basis.sqlite").path, deviceId: "strap",
                                          archiveRoot: dir.path, appVersion: "1", calls: ShadowSession.strapCalls), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let recorded = (0..<4).reduce(0) { $0 | Int(v25Records[0][11 + $1]) << (8 * $1) }    // the time it says
        func basis(oldest: Int?, newest: Int?, now: Int) -> HistoryBasis {
            HistoryBasis(clock: ClockRef(device: now, wall: now), oldestUnix: oldest, newestUnix: newest, nowUnix: now)
        }
        let month = 30 * 86_400
        let blocks: [(basis: HistoryBasis, rows: Int)] = [
            (basis(oldest: recorded - 3 * month, newest: recorded - 2 * month, now: recorded), 0),
            (basis(oldest: nil, newest: nil, now: recorded - month), 0),
            (basis(oldest: recorded - month, newest: recorded, now: recorded), 1),
        ]
        XCTAssertTrue(ShadowSession.syncBegin(1, whoop5: false, continued: false, offWrist: false))
        for (index, block) in blocks.enumerated() {
            let number = Int64(index + 1)
            XCTAssertEqual(ShadowSession.syncFrame(1, block: number, frame: v25Records[0], basis: nil), .record)
            XCTAssertEqual(ShadowSession.syncFrame(1, block: number, frame: historyEnd(trim: 5_000 + UInt32(index)),
                                                   basis: block.basis), .end)
            let answer = await Task.detached { ShadowSession.syncAnswer(1, block: number, timeout: 5) }.value
            XCTAssertNotNil(answer.endData)
            let rows = try await store.gravitySamples(deviceId: "strap", from: 0, to: Int.max, limit: 5)
            XCTAssertEqual(rows.count, block.rows, "block \(index)")
        }
    }

    func testSyncRetirementAndCursorFailure() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("synthetic.sqlite").path
        let boot = try await WhoopStore(path: path, pruneUndoOnOpen: false)
        try boot.close()
        try Self.mutateOfflineSQLite(at: path) { db in
            try db.execute(sql: """
                CREATE TRIGGER deny_cursor BEFORE INSERT ON cursors
                WHEN NEW.name = 'strap_trim'
                  AND EXISTS (SELECT 1 FROM cursors WHERE name = 'test:deny_strap_trim' AND value = 1)
                BEGIN SELECT RAISE(ABORT, 'synthetic cursor failure'); END
                """)
        }
        func open(_ deviceId: String) -> Int32 {
            ShadowSession.open(path: path, deviceId: deviceId, archiveRoot: dir.path,
                               appVersion: "1", calls: ShadowSession.strapCalls)
        }
        func give(_ sync: Int64, _ block: Int64, _ frame: [UInt8]) -> ShadowSession.FrameKind {
            ShadowSession.syncFrame(sync, block: block, frame: frame, basis: nil)
        }
        func begin(_ sync: Int64) -> Bool { ShadowSession.syncBegin(sync, whoop5: false, continued: false, offWrist: false) }
        XCTAssertEqual(open("old"), 0)
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let a: Int64 = 1 << 40, b = a + 1
        let end = historyEnd(trim: 4001)
        XCTAssertTrue(begin(a))
        XCTAssertEqual(give(a, 1, frameFromPayload([], type: 49, cmd: 1)), .start)
        XCTAssertEqual(give(a, 1, v25Records[0]), .record)
        let drained = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        XCTAssertTrue(drained)
        await Task.detached { _ = ShadowSession.syncEnd(a, timeout: 0) }.value
        ShadowSession.setDevices(activeDeviceId: "new", registeredWhoopIds: nil)
        XCTAssertTrue(begin(b))
        await Task.detached { _ = ShadowSession.syncEnd(a, timeout: 0) }.value
        XCTAssertEqual(give(a, 4, end), .refused)
        XCTAssertEqual(give(b, 6, v25Records[1]), .record)
        XCTAssertEqual(give(b, 6, end), .end)
        let told = await Task.detached { ShadowSession.syncAnswer(b, block: 6, timeout: 5) }.value
        XCTAssertNotNil(told.endData)
        let rows = try await store.gravitySamples(deviceId: "new", from: 0, to: Int.max, limit: 5)
        XCTAssertEqual(rows.count, 1)
        let old = try await store.gravitySamples(deviceId: "old", from: 0, to: Int.max, limit: 5)
        XCTAssertTrue(old.isEmpty)
        try await store.setCursor("test:deny_strap_trim", 1)
        // Identical ACK token in a different valid envelope cannot reuse the prior commit.
        XCTAssertEqual(give(b, 7, historyEnd(trim: 4001, sequence: 7)), .end)
        let failed = await Task.detached { ShadowSession.syncAnswer(b, block: 7, timeout: 5) }.value
        XCTAssertNil(failed.endData)
        await Task.detached { _ = ShadowSession.syncEnd(b, timeout: 0) }.value
        let over = await Task.detached { ShadowSession.syncAnswer(b, block: 6, timeout: 0) }.value
        XCTAssertNil(over.endData)
        ShadowSession.stop()
        XCTAssertEqual(open("new"), 0)
        XCTAssertEqual(give(b, 8, end), .refused)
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
        XCTAssertEqual(reader.sourceIDs(for: .raw).map(\.value), ["whoop-new", "whoop-old", "my-whoop"])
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

    private static func request(age: Int = 30, _ answer: (@Sendable (Bool) -> Void)? = nil) -> AnalysisRuns.Request {
        .init(profile: .init(age: age, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0), settings: .standard,
              deviceId: "a", completions: answer.map { [$0] } ?? [])
    }

    /// strap-47: whoever asks during a sync holds the one lock for writers that the strap's next block needs. It is told
    /// "not now" at once. The app asks again when the strap is done, and then hears what the one pass stored.
    @MainActor
    func testNobodyWaitsForAScoreWhileTheStrapHandsOverItsHistory() async {
        let strap = Switch(on: true), answers = Answers()
        var ran: [Int] = []
        let runs = AnalysisRuns(hold: { strap.isOn }, pollStep: .milliseconds(5)) { request in
            ran.append(request.profile.age)
            request.completions.forEach { $0(true) }
        }
        runs.request(Self.request(age: 1) { answers.add("during the sync", $0) })
        runs.whenSettled(closing: false) { answers.add("rows", true) }
        XCTAssertEqual(answers.all, ["during the sync: false", "rows: true"], "nobody waits for the strap")
        strap.isOn = false
        runs.request(Self.request(age: 2) { answers.add("after it", $0) })
        await runs.settled()
        XCTAssertEqual(ran, [2], "one pass for both")
        XCTAssertEqual(answers.all.last, "after it: true")
    }

    @MainActor
    func testAPassThatRunsLetsItsCallerGoWhenASyncBeginsAndAnswersOnce() async {
        let strap = Switch(on: false), answers = Answers(), gate = PassGate()
        let runs = AnalysisRuns(hold: { strap.isOn }, pollStep: .milliseconds(5)) { request in
            await gate.hold()
            request.completions.forEach { $0(true) }
        }
        runs.request(Self.request { answers.add("caller", $0) })
        await gate.waitUntilHeld()
        runs.whenSettled(closing: false) { answers.add("queue", true) }
        XCTAssertEqual(answers.all, [])
        strap.isOn = true
        runs.strapBegan()
        XCTAssertEqual(answers.all, ["caller: false", "queue: true"])
        await gate.release()
        strap.isOn = false
        await runs.settled()
        XCTAssertEqual(answers.all, ["caller: false", "queue: true"], "never a second time")
    }

    /// A restore replaces the store's file. No pass may write to it afterwards, not one that was put off either.
    @MainActor
    func testAStoreThatClosesWaitsForThePassThatWasPutOff() async {
        var ran = 0
        let runs = AnalysisRuns(hold: { true }, pollStep: .milliseconds(5)) { _ in ran += 1 }
        runs.request(Self.request())
        try? await Task.sleep(nanoseconds: 40_000_000)
        XCTAssertEqual(ran, 0)
        await runs.settled()
        XCTAssertEqual(ran, 1)
    }

    /// The whole way through the session: a pass runs, its caller waits, and a sync begins.
    func testABlockIsToldWhileAPassThatWasAskedForBeforeItStillRuns() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("waits-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let gate = PassGate()
        ShadowSession.setAnalysisPassForTesting { await gate.hold() }
        defer { ShadowSession.setAnalysisPassForTesting(nil) }
        XCTAssertEqual(ShadowSession.open(path: dir.appendingPathComponent("s.sqlite").path, deviceId: "my-whoop",
                                          archiveRoot: dir.path, appVersion: "1", calls: ShadowSession.strapCalls), 0)
        defer { ShadowSession.stop() }
        XCTAssertFalse(ShadowSession.scoringWaits)
        let receipt = try XCTUnwrap(ShadowSession.queueAnalysis(
            owner: "my-whoop", profile: .init(age: 40, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0),
            settings: .standard))
        await gate.waitUntilHeld()

        XCTAssertTrue(ShadowSession.syncBegin(1, whoop5: false, continued: false, offWrist: false))
        XCTAssertTrue(ShadowSession.scoringWaits)
        let committed = await Task.detached { receipt.wait() }.value
        XCTAssertFalse(committed, "the caller lets go of what it holds, though the pass has not ended")
        for frame in v25Records + [historyEnd(trim: 7)] {
            XCTAssertNotEqual(ShadowSession.syncFrame(1, block: 1, frame: frame, basis: nil), .refused)
        }
        let answer = await Task.detached { ShadowSession.syncAnswer(1, block: 1, timeout: 10) }.value
        XCTAssertNotNil(answer.endData, "the block is stored and may be told while the pass still runs")
        _ = await Task.detached { ShadowSession.syncEnd(1, timeout: 10) }.value
        XCTAssertTrue(ShadowSession.scoringWaits, "the next sync of a chain may still begin")
        await gate.release()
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

/// Whether the strap hands over its history, for a test.
private final class Switch: @unchecked Sendable {
    var isOn: Bool
    init(on: Bool) { isOn = on }
}

/// What callers were told, in order.
private final class Answers: @unchecked Sendable {
    private let lock = NSLock()
    private var told: [String] = []
    var all: [String] { lock.withLock { told } }
    func add(_ who: String, _ answer: Bool) { lock.withLock { told.append("\(who): \(answer)") } }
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
