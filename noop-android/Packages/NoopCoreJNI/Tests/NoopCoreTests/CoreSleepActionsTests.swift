import Foundation
import GooseAppState
import GooseBiohack
import GRDB
@testable import NoopCore
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

final class CoreSleepActionsTests: XCTestCase {
    private let device = "fixture"
    private let date = "2025-01-02"

    private func rpc(_ op: String, _ fields: [String: Any] = [:]) async throws -> [String: Any] {
        var args = fields
        if op.hasPrefix("sleep.") {
            args["deviceId"] = args["deviceId"] ?? device
            args["nightDate"] = args["nightDate"] ?? date
        }
        let input = try JSONSerialization.data(withJSONObject: args)
        let output = await CoreCall.run(op, String(decoding: input, as: UTF8.self))
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(output.utf8)) as? [String: Any])
    }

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

    private func stopSessionAndCloseStore() async throws {
        let activeStore = ShadowSession.storeAndPath?.store
        _ = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        ShadowSession.stop()
        await MainActor.run {}
        await Task.yield()
        await MainActor.run {}
        #if !os(Android)
        ShadowSession.detachReader()
        #endif
        try activeStore?.close()
    }

    @discardableResult
    private func mutateStoppedSession(
        path: String,
        deviceId: String? = nil,
        sampleNowMs: Int64? = nil,
        registeredWhoopIds: [String]? = nil,
        _ mutate: (Database) throws -> Void
    ) async throws -> WhoopStore {
        let targetDevice = deviceId ?? device
        try await stopSessionAndCloseStore()
        try Self.mutateOfflineSQLite(at: path, mutate)
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: targetDevice, sampleNowMs: sampleNowMs), 0)
        if let registeredWhoopIds {
            ShadowSession.setDevices(activeDeviceId: targetDevice, registeredWhoopIds: registeredWhoopIds)
        }
        return try XCTUnwrap(ShadowSession.activeStore(forPath: path))
    }

    private func withSession(_ run: (WhoopStore, String) async throws -> Void) async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let path = dir.appendingPathComponent("fixture.sqlite").path
        defer { try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: device), 0)
        do {
            try await run(XCTUnwrap(ShadowSession.activeStore(forPath: path)), path)
        } catch {
            try? await stopSessionAndCloseStore()
            throw error
        }
        try await stopSessionAndCloseStore()
    }

    private func fragment(_ start: Int, _ end: Int, light: Int) -> CachedSleepSession {
        CachedSleepSession(startTs: start, endTs: end, efficiency: nil, restingHr: nil, avgHrv: nil,
                           stagesJSON: "{\"light\":\(light)}", deviceId: device)
    }

    func testConfirmResyncAndClear() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let end = start + 3600
            let row = fragment(start, end, light: 60)
            let id = try XCTUnwrap(SleepNightOverrides.sessionId(row))
            _ = try await store.upsertSleepSessions([row], deviceId: device)
            let result = try await rpc("sleep.confirmWake", ["sessionId": id, "endEpochMs": end * 1000])
            XCTAssertEqual(result["ok"] as? Bool, true)
            XCTAssertEqual(result["confirmedEndEpochMs"] as? Int, end * 1000)
            let listed = try await rpc("sleep.listOverrides")
            XCTAssertEqual((listed["wakeConfirm"] as? [String: Any])?["sessionId"] as? String, id)
            XCTAssertTrue(listed["splitMerge"] is NSNull)
            let record = try SleepNightOverrides.readWakeConfirm(store: store, deviceId: device, nightDate: date)
            let daily = DailyMetric(day: date, totalSleepMin: 60, efficiency: nil,
                deepMin: nil, remMin: nil, lightMin: 60, disturbances: 0, restingHr: nil, avgHrv: nil,
                recovery: nil, strain: nil, exerciseCount: 0)
            _ = try await store.upsertDailyMetrics([daily], deviceId: device + "-noop")
            let reader = try XCTUnwrap(ShadowSession.reader)
            for delta in [0, 301] {
                if delta > 0 {
                    _ = try await store.upsertSleepSessions([fragment(start, end + delta, light: 65)], deviceId: device)
                }
                let rows = try await store.sleepSessions(deviceId: device, from: start, to: start, limit: 1)
                let current = try XCTUnwrap(rows.first)
                XCTAssertFalse(current.userEdited)
                let confirmed = SleepNightOverrides.isWakeConfirmed(record: record, currentSessionId: id,
                                                                   currentEndEpochMs: current.endTs * 1000)
                XCTAssertEqual(confirmed, delta == 0)
                _ = try await store.insert(Streams(hr: [HRSample(ts: current.endTs, bpm: 60)]),
                                           deviceId: device, clock: .strapClockRaw)
                let read = await CoreRead.day(date, reader: reader, now: Date(timeIntervalSince1970: Double(end + 7200)))
                XCTAssertEqual(read?.sleepSettled, delta == 0)
                let verdict = SleepWindowSettledness.verdict(sessionEndTs: current.endTs, lastHrSampleTs: current.endTs,
                                                            nowTs: end + 7200, habitualWakeSec: nil, offsetSec: 0,
                                                            wakeConfirmed: confirmed)
                XCTAssertEqual(verdict, delta == 0 ? .settled : .awaitingSync)
            }
            for expected in [true, false] {
                let result = try await rpc("sleep.clearWakeConfirm")
                XCTAssertEqual(result["cleared"] as? Bool, expected)
            }
            let absent = try await rpc("sleep.listOverrides")
            XCTAssertTrue(absent["wakeConfirm"] is NSNull)
        }
    }

    /// Today as both phones read it: a night from 01:00 to `wakeHour`, heart rate on to `lastHr` seconds after the wake, and
    /// the day's stored `recovery`. `earlierNights` before it all ended at 07:00.
    private func readToday(_ store: WhoopStore, wakeHour: Int = 7, lastHr: Int, readAt: Int, recovery: Double?,
                           earlierNights: Int = 0) async throws -> (day: CoreRead.Day, reason: String) {
        let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
        let wake = midnight + wakeHour * 3600
        var earlier: [CachedSleepSession] = []
        for back in 0..<earlierNights {
            let start = midnight - (back + 1) * 86_400 + 3600
            earlier.append(fragment(start, start + 6 * 3600, light: 360))
        }
        let tonight = fragment(midnight + 3600, wake, light: (wakeHour - 1) * 60)
        _ = try await store.upsertSleepSessions(earlier + [tonight], deviceId: device)
        let row = DailyMetric(day: date, totalSleepMin: Double((wakeHour - 1) * 60), efficiency: nil, deepMin: nil, remMin: nil,
                              lightMin: nil, disturbances: 0, restingHr: 52, avgHrv: 60, recovery: recovery, strain: nil,
                              exerciseCount: 0)
        _ = try await store.upsertDailyMetrics([row], deviceId: device + "-noop")
        let worn = stride(from: 0, through: lastHr, by: 600).map { HRSample(ts: wake + $0, bpm: 60) }
        _ = try await store.insert(Streams(hr: worn), deviceId: device, clock: .strapClockRaw)
        let reader = try XCTUnwrap(ShadowSession.reader)
        let now = Date(timeIntervalSince1970: Double(wake + readAt))
        let stored = await CoreRead.day(date, reader: reader, now: now)
        let provenance = await CoreRead.chargeProvenance(date, reader: reader, now: now)
        return (try XCTUnwrap(stored), provenance.reason)
    }

    /// RECOVERY-006: six hours of wear after waking is an ordinary day. The night is settled and its score is there.
    func testANightIsSettledAndScoredWhileTheStrapStaysOn() async throws {
        try await withSession { store, _ in
            let (day, reason) = try await readToday(store, lastHr: 6 * 3600, readAt: 6 * 3600, recovery: 72)
            XCTAssertTrue(day.sleepSettled)
            XCTAssertEqual(day.charge, 72)
            XCTAssertEqual(reason, "scored")
            // The full judgement is still there under its own name, and says nothing about the wake.
            XCTAssertEqual(day.sleepVerdict, .wakeLooksEarly)
            XCTAssertNil(day.wakeMayBeEarly)
        }
    }

    /// With no score to show, the reason is the real one and not that the night is still open.
    func testANightWithNoScoreIsNotCalledOpenBecauseTheStrapStaysOn() async throws {
        try await withSession { store, _ in
            let (day, reason) = try await readToday(store, lastHr: 6 * 3600, readAt: 6 * 3600, recovery: nil)
            XCTAssertTrue(day.sleepSettled)
            XCTAssertEqual(reason, "refused_other")
        }
    }

    /// The data ends at the wake. After 45 minutes that means the rest has not arrived, and not a second sooner.
    func testANightWhoseDataEndsAtTheWakeIsNotSettledAfterFortyFiveMinutes() async throws {
        for (readAt, settled) in [(45 * 60 - 1, true), (45 * 60, false)] {
            try await withSession { store, _ in
                let (day, reason) = try await readToday(store, lastHr: 0, readAt: readAt, recovery: nil)
                XCTAssertEqual(day.sleepSettled, settled, "\(readAt) s after the wake")
                let expected: SleepWindowSettledness.Verdict = settled ? .settled : .awaitingSync
                XCTAssertEqual(day.sleepVerdict, expected)
                XCTAssertEqual(reason, settled ? "refused_other" : "sleep_unsettled")
            }
        }
    }

    /// A 04:00 wake against a 07:00 habit is worth a note. The score stays.
    func testAWakeFarBeforeTheHabitIsNotedAndTheScoreStays() async throws {
        try await withSession { store, _ in
            let (day, _) = try await readToday(store, wakeHour: 4, lastHr: 1800, readAt: 6 * 3600, recovery: 72, earlierNights: 20)
            XCTAssertEqual(day.wakeMayBeEarly, true)
            XCTAssertTrue(day.sleepSettled)
            XCTAssertEqual(day.charge, 72)
        }
    }

    func testInvalidWireValuesAndIdentity() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let row = fragment(start, start + 600, light: 10)
            _ = try await store.upsertSleepSessions([row], deviceId: device)
            let id = try XCTUnwrap(SleepNightOverrides.sessionId(row))
            for invalid in [true, "1234", 1.25, -1, Int.max] as [Any] {
                let result = try await rpc("sleep.confirmWake", ["sessionId": id, "endEpochMs": invalid])
                XCTAssertEqual(result["error"] as? String, "invalidArguments")
            }
            let wrongScope = try await rpc("sleep.mergeSplit", ["sessionIds": [id, "other:\(start)"]])
            XCTAssertEqual(wrongScope["error"] as? String, "unknownSession")
            let wrongDate = await CoreCall.run("sleep.listOverrides", #"{"deviceId":"fixture","nightDate":"2025-02-30"}"#)
            XCTAssertTrue(wrongDate.contains("invalidArguments"))
            let listed = try await rpc("sleep.listOverrides")
            XCTAssertTrue(listed["wakeConfirm"] is NSNull)
            XCTAssertTrue(listed["splitMerge"] is NSNull)
        }
    }

    func testExplicitSplitRoundTrip() async throws {
        try await withSession { store, path in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let a = fragment(start, start + 60, light: 1)
            let b = fragment(start + 7261, start + 10861, light: 60)
            let c = fragment(start + 19 * 3600, start + 20 * 3600, light: 60)
            let rows = [a, b, c], ids = rows.compactMap(SleepNightOverrides.sessionId)
            _ = try await store.upsertSleepSessions(rows, deviceId: device)
            let automatic = SleepNight.mainGroup(rows, offsetSec: 0)
            XCTAssertFalse(automatic == [a, b])
            for (bad, code) in [([ids[0]], "invalidArguments"), ([ids[0], ids[0]], "invalidArguments"),
                                ([ids[0], "unknown"], "unknownSession"), ([ids[0], ids[2]], "invalidEnvelope")] {
                let result = try await rpc("sleep.mergeSplit", ["sessionIds": bad])
                XCTAssertEqual(result["error"] as? String, code)
            }
            let merge = try await rpc("sleep.mergeSplit", ["sessionIds": [ids[1], ids[0], ids[0]]])
            XCTAssertEqual(merge["sessionIds"] as? [String], Array(ids.prefix(2)))
            XCTAssertEqual(merge["gapMinutes"] as? Double, 7201.0 / 60)
            let key = try XCTUnwrap(SleepOverrideDevice(device)).prefix(.splitMerge) + date
            let raw = try XCTUnwrap(store.coreHostStateString(forKey: key))
            _ = try await rpc("sleep.mergeSplit", ["sessionIds": [ids[0], ids[1]]])
            XCTAssertEqual(store.coreHostStateString(forKey: key), raw)
            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: path, deviceId: device), 0)
            let reopened = try XCTUnwrap(ShadowSession.storeAndPath?.store)
            let listed = try await rpc("sleep.listOverrides")
            XCTAssertEqual((listed["splitMerge"] as? [String: Any])?["version"] as? Int, 1)
            let record = try XCTUnwrap(SleepNightOverrides.readSplitMerge(store: reopened, deviceId: device, nightDate: date))
            let fresh = try await reopened.sleepSessions(deviceId: device, from: start, to: c.endTs, limit: 10)
            XCTAssertEqual(fresh, rows)
            let main = try XCTUnwrap(SleepNight.main(fresh, offsetSec: 0, habitualMidsleepSec: nil,
                                                     splitMergeSessionIds: Set(record.sessionIds)))
            XCTAssertEqual(main.shown, [a, b])
            XCTAssertEqual(main.minutes.asleep, 61)
            XCTAssertEqual(main.minutes.awake, 7201.0 / 60)
            XCTAssertEqual(main.intervals, [.init(stage: "awake", start: 60, end: 7261)])
            let reader = try XCTUnwrap(ShadowSession.reader)
            let nights = await CoreRead.nights(from: start, to: c.endTs, reader: reader, offsetSec: 0)
            XCTAssertEqual(nights.first?.startTs, a.startTs)
            XCTAssertEqual(nights.first?.endTs, b.endTs)
            let naps = await CoreRead.naps(from: start, to: c.endTs, reader: reader, offsetSec: 0)
            XCTAssertEqual(naps.map(\.startTs), [c.startTs])
            let updated = fragment(b.startTs, b.endTs + 120, light: 62)
            _ = try await reopened.upsertSleepSessions([updated], deviceId: device)
            let synced = try await reopened.sleepSessions(deviceId: device, from: start, to: c.endTs, limit: 10)
            XCTAssertEqual(SleepNight.mainGroup(synced, offsetSec: 0, splitMergeSessionIds: Set(record.sessionIds)), [a, updated])
            for expected in [true, false] {
                let cleared = try await rpc("sleep.unmergeSplit")
                XCTAssertEqual(cleared["cleared"] as? Bool, expected)
            }
            let saved = try SleepNightOverrides.readSplitMerge(store: reopened, deviceId: device, nightDate: date)
            XCTAssertNil(saved)
            XCTAssertEqual(SleepNight.mainGroup(synced, offsetSec: 0, splitMergeSessionIds: saved.map { Set($0.sessionIds) }),
                           SleepNight.mainGroup(synced, offsetSec: 0))
        }
    }

    func testOpaqueStorageDeletionAndInvalidScopes() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let source = "fixture:owner", other = "fixture:other"
            let rows = [fragment(start, start + 60, light: 1), fragment(start + 60, start + 180, light: 2)]
            for id in [source, source + "-noop", other] {
                _ = try await store.upsertSleepSessions(rows, deviceId: id)
                let ids = rows.map { "\(id):\($0.startTs)" }
                let wake = try await rpc("sleep.confirmWake", ["deviceId": id, "sessionId": ids[1], "endEpochMs": rows[1].endTs * 1000])
                let merge = try await rpc("sleep.mergeSplit", ["deviceId": id, "sessionIds": ids])
                XCTAssertEqual(wake["ok"] as? Bool, true)
                XCTAssertEqual(merge["gapMinutes"] as? Double, 0)
            }
            let entries = store.coreHostStateAll().filter { $0.key.hasPrefix("goose.sleep.") }
            XCTAssertEqual(entries.count, 6)
            XCTAssertTrue(entries.allSatisfy { !$0.key.contains("fixture") && !$0.value.contains("fixture") })
            for bad in ["   ", source + ":" + date + "\0tail"] {
                for op in ["sleep.clearWakeConfirm", "sleep.unmergeSplit", "sleep.listOverrides"] {
                    let denied = try await rpc(op, ["deviceId": bad])
                    XCTAssertEqual(denied["error"] as? String, "invalidArguments")
                }
            }
            XCTAssertEqual(store.coreHostStateAll().filter { $0.key.hasPrefix("goose.sleep.") }, entries)
            try await store.deleteAllData(deviceId: source)
            let otherToken = try XCTUnwrap(SleepOverrideDevice(other)).token
            let survivors = store.coreHostStateAll().filter { $0.key.hasPrefix("goose.sleep.") }
            XCTAssertEqual(survivors, entries.filter { $0.key.contains(otherToken) })
            XCTAssertEqual(survivors.count, 2)
        }
    }

    func testLocalNightAndExactWakeToken() async throws {
        HostTimeZone.configure(tzId: "Asia/Singapore")
        defer { HostTimeZone.reset() }
        try await withSession { store, _ in
            // 2025-01-01 17:00 UTC is 2025-01-02 01:00 in Singapore.
            let end = 1735750800
            let a = fragment(end - 3600, end - 1800, light: 30), b = fragment(end - 1800, end, light: 30)
            _ = try await store.upsertSleepSessions([a, b], deviceId: device)
            let ids = [a, b].compactMap(SleepNightOverrides.sessionId)
            for token in ["1735750800000.00001", "1735750800000.0", "1735750800000e0"] {
                let raw = #"{"deviceId":"fixture","nightDate":"2025-01-02","sessionId":"\#(ids[1])","endEpochMs":\#(token)}"#
                let result = await CoreCall.run("sleep.confirmWake", raw)
                XCTAssertTrue(result.contains("invalidArguments"))
            }
            for day in ["2025-01-01", "2025-01-02"] {
                let wake = try await rpc("sleep.confirmWake", ["nightDate": day, "sessionId": ids[1], "endEpochMs": end * 1000])
                let merge = try await rpc("sleep.mergeSplit", ["nightDate": day, "sessionIds": ids])
                if day == date {
                    XCTAssertEqual(wake["ok"] as? Bool, true)
                    XCTAssertEqual(merge["ok"] as? Bool, true)
                } else {
                    XCTAssertEqual(wake["error"] as? String, "sessionChanged")
                    XCTAssertEqual(merge["error"] as? String, "unknownSession")
                }
            }
        }
    }

    func testOverlapAndRemovedRowRejectBeforePersisting() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 120, light: 2), fragment(start + 119, start + 360, light: 4)]
            _ = try await store.upsertSleepSessions(rows, deviceId: device)
            let ids = rows.compactMap(SleepNightOverrides.sessionId)
            let overlap = try await rpc("sleep.mergeSplit", ["sessionIds": ids])
            XCTAssertEqual(overlap["error"] as? String, "invalidEnvelope")
            _ = try await store.deleteSleepSession(deviceId: device, startTs: rows[1].startTs)
            let missing = try await rpc("sleep.mergeSplit", ["sessionIds": ids])
            XCTAssertEqual(missing["error"] as? String, "unknownSession")
            let wake = try await rpc("sleep.confirmWake", ["sessionId": ids[1], "endEpochMs": rows[1].endTs * 1000])
            XCTAssertEqual(wake["error"] as? String, "sessionChanged")
            XCTAssertTrue(store.coreHostStateAll().keys.allSatisfy { !$0.hasPrefix("goose.sleep.") })
        }
    }

    func testValidationAndUpsertShareWriterTransaction() async throws {
        try await withSession { initialStore, path in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 60, light: 1), fragment(start + 120, start + 180, light: 1)]
            _ = try await initialStore.upsertSleepSessions(rows, deviceId: device)
            let ids = try rows.map { try XCTUnwrap(SleepNightOverrides.sessionId($0)) }
            // Host state is created lazily in the session database on the first production write.
            let denyKey = "test.denySleepOverrideWrite"
            try initialStore.setThrowing(denyKey, value: "1")
            let store = try await mutateStoppedSession(path: path) { db in
                let marker = try XCTUnwrap(WhoopStore.get(db: db, key: denyKey))
                XCTAssertEqual(marker, "1")
                try db.execute(sql: """
                    CREATE TRIGGER deny_sleep_override_write BEFORE INSERT ON coreHostState
                    WHEN NEW.key LIKE 'goose.sleep.%'
                      AND EXISTS (SELECT 1 FROM coreHostState WHERE key = '\(denyKey)' AND value = '1')
                    BEGIN SELECT RAISE(ABORT, 'synthetic host state write failure'); END;
                    """)
            }
            XCTAssertEqual(try store.getThrowing(denyKey), "1")

            // Session validation runs before the coreHostState write in the shared transaction.
            let staleWake = try await rpc("sleep.confirmWake", ["sessionId": ids[1], "endEpochMs": (rows[1].endTs + 60) * 1000])
            XCTAssertEqual(staleWake["error"] as? String, "sessionChanged")
            let missingMerge = try await rpc("sleep.mergeSplit", ["sessionIds": [ids[0], "\(device):999999"]])
            XCTAssertEqual(missingMerge["error"] as? String, "unknownSession")

            // Valid inputs pass row checks, hit the host-state write failure inside the transaction, and roll back cleanly.
            let failedWake = try await rpc("sleep.confirmWake", ["sessionId": ids[1], "endEpochMs": rows[1].endTs * 1000])
            XCTAssertEqual(failedWake["error"] as? String, "storeFailed")
            let failedMerge = try await rpc("sleep.mergeSplit", ["sessionIds": ids])
            XCTAssertEqual(failedMerge["error"] as? String, "storeFailed")
            let afterRollback = store.coreHostStateAll()
            XCTAssertEqual(afterRollback[denyKey], "1")
            XCTAssertTrue(afterRollback.keys.allSatisfy { !$0.hasPrefix("goose.sleep.") })

            // Disarming allows both atomic transactions to commit; an identical merge order check then skips writing.
            XCTAssertEqual(try store.deleteThrowing(denyKey), 1)
            let okWake = try await rpc("sleep.confirmWake", ["sessionId": ids[1], "endEpochMs": rows[1].endTs * 1000])
            let okMerge = try await rpc("sleep.mergeSplit", ["sessionIds": ids])
            XCTAssertEqual(okWake["ok"] as? Bool, true)
            XCTAssertEqual(okMerge["ok"] as? Bool, true)
            let overrides = try SleepNightOverrides(deviceId: device, nightDate: date)
            XCTAssertEqual(try overrides.readWakeConfirm(store: store)?.sessionId, ids[1])
            XCTAssertEqual(try overrides.readSplitMerge(store: store)?.sessionIds, ids)

            try store.setThrowing(denyKey, value: "1")
            let unchangedMerge = try await rpc("sleep.mergeSplit", ["sessionIds": [ids[1], ids[0]]])
            XCTAssertEqual(unchangedMerge["ok"] as? Bool, true)
            XCTAssertEqual(try store.deleteThrowing(denyKey), 1)
        }
    }

    func testStorageFailuresReachEveryAction() async throws {
        try await withSession { initialStore, path in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 60, light: 1), fragment(start + 120, start + 180, light: 1)]
            _ = try await initialStore.upsertSleepSessions(rows, deviceId: device)
            let ids = rows.compactMap(SleepNightOverrides.sessionId)
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let wakeKey = owner.prefix(.wakeConfirm) + date
            let splitKey = owner.prefix(.splitMerge) + date
            // Deliberately incompatible host-state table (missing `value` column and blocking deletes) in this disposable database.
            _ = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: "DROP TABLE IF EXISTS coreHostState")
                try db.execute(sql: "CREATE TABLE coreHostState (key TEXT PRIMARY KEY)")
                try db.execute(sql: "INSERT INTO coreHostState (key) VALUES (?), (?)", arguments: [wakeKey, splitKey])
                try db.execute(sql: """
                    CREATE TRIGGER fail_host_state_delete BEFORE DELETE ON coreHostState
                    BEGIN SELECT RAISE(ABORT, 'synthetic host state delete failure'); END;
                    """)
            }
            let cases: [(String, [String: Any])] = [
                ("sleep.confirmWake", ["sessionId": ids[1], "endEpochMs": rows[1].endTs * 1000]),
                ("sleep.mergeSplit", ["sessionIds": ids]), ("sleep.listOverrides", [:]),
                ("sleep.clearWakeConfirm", [:]), ("sleep.unmergeSplit", [:])]
            for (op, args) in cases {
                let failed = try await rpc(op, args)
                XCTAssertEqual(failed["error"] as? String, "storeFailed")
                XCTAssertNil(failed["ok"])
            }
        }
    }

    func testRekeyOverridesFollowMovedRowsAndForget() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 120, light: 2), fragment(start + 240, start + 420, light: 3)]
            for registryAdoption in [false, true] {
                let old = "fixture:old-\(registryAdoption)", new = "fixture:new-\(registryAdoption)"
                for owner in [old, old + "-noop"] {
                    _ = try await store.upsertSleepSessions(rows, deviceId: owner)
                    let ids = rows.map { "\(owner):\($0.startTs)" }
                    let merge = try await rpc("sleep.mergeSplit", ["deviceId": owner, "sessionIds": ids])
                    let wake = try await rpc("sleep.confirmWake", ["deviceId": owner, "sessionId": ids[1],
                                                                   "endEpochMs": rows[1].endTs * 1000])
                    XCTAssertEqual(merge["ok"] as? Bool, true)
                    XCTAssertEqual(wake["ok"] as? Bool, true)
                }
                // An identical destination wake already exists on an equivalent destination session: its original record stays.
                _ = try await store.upsertSleepSessions([rows[1]], deviceId: new)
                let canonicalId = "\(new):\(rows[1].startTs)"
                let saved = try await rpc("sleep.confirmWake", ["deviceId": new, "sessionId": canonicalId,
                                                                "endEpochMs": rows[1].endTs * 1000])
                XCTAssertEqual(saved["ok"] as? Bool, true)
                let destBefore = try await rpc("sleep.listOverrides", ["deviceId": new])
                let destConfirmedAt = (destBefore["wakeConfirm"] as? [String: Any])?["confirmedAtEpochMs"] as? Int
                XCTAssertNotNil(destConfirmedAt)
                if registryAdoption {
                    let registry = store.deviceRegistry
                    try registry.add(PairedDevice(id: old, brand: "fixture", model: "fixture", nickname: nil, peripheralId: nil,
                                                  sourceKind: .liveBLE, capabilities: [], status: .paired, addedAt: 0, lastSeenAt: 0))
                    XCTAssertTrue(try registry.adoptSerialIdentity(from: old, to: new))
                } else {
                    let result = try await rpc("device.reKey", ["from": old, "to": new])
                    XCTAssertEqual(result["ok"] as? Bool, true)
                }
                for owner in [new, new + "-noop"] {
                    let listed = try await rpc("sleep.listOverrides", ["deviceId": owner])
                    let ids = rows.map { "\(owner):\($0.startTs)" }
                    XCTAssertEqual((listed["splitMerge"] as? [String: Any])?["sessionIds"] as? [String], ids)
                    XCTAssertEqual((listed["wakeConfirm"] as? [String: Any])?["sessionId"] as? String, ids[1])
                    if owner == new {
                        XCTAssertEqual((listed["wakeConfirm"] as? [String: Any])?["confirmedAtEpochMs"] as? Int, destConfirmedAt)
                    }
                }
                let entries = store.coreHostStateAll().filter { $0.key.hasPrefix("goose.sleep.") }
                XCTAssertEqual(entries.count, 4)
                XCTAssertTrue(entries.allSatisfy { !$0.key.contains("fixture") && !$0.value.contains("fixture") })
                let deleted = try await rpc("device.deleteData", ["id": new])
                XCTAssertEqual(deleted["ok"] as? Bool, true)
                XCTAssertTrue(store.coreHostStateAll().keys.allSatisfy { !$0.hasPrefix("goose.sleep.") })
            }
        }
    }

    func testRekeyDiscardsUnmovedReferences() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [
                fragment(start, start + 60, light: 1),
                fragment(start + 240, start + 360, light: 2),
                fragment(start + 540, start + 720, light: 3),
            ]
            // 1. Missing source session (`rows[1]` deleted on `old`): a destination row with the same immutable start
            //    must never stand in for the missing source row across either direct rekey or serial adoption.
            for registryAdoption in [false, true] {
                let old = "fixture:missing-\(registryAdoption)", new = "fixture:target-missing-\(registryAdoption)"
                _ = try await store.upsertSleepSessions(Array(rows.prefix(2)), deviceId: old)
                let ids = rows.prefix(2).map { "\(old):\($0.startTs)" }
                let merge = try await rpc("sleep.mergeSplit", ["deviceId": old, "sessionIds": ids])
                let wake = try await rpc("sleep.confirmWake", ["deviceId": old, "sessionId": ids[1],
                                                               "endEpochMs": rows[1].endTs * 1000])
                XCTAssertEqual(merge["ok"] as? Bool, true)
                XCTAssertEqual(wake["ok"] as? Bool, true)
                _ = try await store.deleteSleepSession(deviceId: old, startTs: rows[1].startTs)
                _ = try await store.upsertSleepSessions([rows[1]], deviceId: new)

                if registryAdoption {
                    let registry = store.deviceRegistry
                    try registry.add(PairedDevice(id: old, brand: "fixture", model: "fixture", nickname: nil, peripheralId: "PIN-\(old)",
                                                  sourceKind: .liveBLE, capabilities: [], status: .active, addedAt: 1, lastSeenAt: 1))
                    let adoptedMissing = try await registry.adoptVerifiedSerial(from: old, to: new, peripheralId: "PIN-\(old)")
                    XCTAssertTrue(adoptedMissing)
                } else {
                    let result = try await rpc("device.reKey", ["from": old, "to": new])
                    XCTAssertEqual(result["ok"] as? Bool, true)
                }

                let listed = try await rpc("sleep.listOverrides", ["deviceId": new])
                XCTAssertTrue(listed["splitMerge"] is NSNull)
                XCTAssertTrue(listed["wakeConfirm"] is NSNull)
                let deleted = try await rpc("device.deleteData", ["id": new])
                XCTAssertEqual(deleted["ok"] as? Bool, true)
            }

            // 2. Three-member split where one split member (`rows[1]`) was deleted on `old`, while `rows[2]` still
            //    exists identically on both `old` and `new`: the incomplete split is discarded (not substituted by `new`'s
            //    `rows[1]`), while the valid wake decision on `rows[2]` is preserved.
            let oldPartial = "fixture:partial-split-old", newPartial = "fixture:partial-split-new"
            _ = try await store.upsertSleepSessions(rows, deviceId: oldPartial)
            let allIds = rows.map { "\(oldPartial):\($0.startTs)" }
            let split3 = try await rpc("sleep.mergeSplit", ["deviceId": oldPartial, "sessionIds": allIds])
            let wake3 = try await rpc("sleep.confirmWake", ["deviceId": oldPartial, "sessionId": allIds[2],
                                                            "endEpochMs": rows[2].endTs * 1000])
            XCTAssertEqual(split3["ok"] as? Bool, true)
            XCTAssertEqual(wake3["ok"] as? Bool, true)
            _ = try await store.deleteSleepSession(deviceId: oldPartial, startTs: rows[1].startTs)
            _ = try await store.upsertSleepSessions([rows[1], rows[2]], deviceId: newPartial)

            let rekeyPartial = try await rpc("device.reKey", ["from": oldPartial, "to": newPartial])
            XCTAssertEqual(rekeyPartial["ok"] as? Bool, true)
            let listedPartial = try await rpc("sleep.listOverrides", ["deviceId": newPartial])
            XCTAssertTrue(listedPartial["splitMerge"] is NSNull)
            XCTAssertEqual((listedPartial["wakeConfirm"] as? [String: Any])?["sessionId"] as? String,
                           "\(newPartial):\(rows[2].startTs)")
            _ = try await rpc("device.deleteData", ["id": newPartial])
            XCTAssertTrue(store.coreHostStateAll().keys.allSatisfy { !$0.hasPrefix("goose.sleep.") })
        }
    }

    func testIdentityMergePreservesWakeAndSplitOnIdenticalDestinationNightAndSurvivesRestart() async throws {
        try await withSession { initialStore, path in
            var store = initialStore
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 120, light: 2), fragment(start + 360, start + 540, light: 3)]

            for useStorePortAdoption in [false, true] {
                let old = "fixture:identical-src-\(useStorePortAdoption)"
                let new = "fixture:identical-dst-\(useStorePortAdoption)"
                _ = try await store.upsertSleepSessions(rows, deviceId: old)
                // Destination already holds an identical copy of `rows[1]` (and for adoption, both split members)
                // with no destination override decision.
                let preExisting = useStorePortAdoption ? rows : [rows[1]]
                _ = try await store.upsertSleepSessions(preExisting, deviceId: new)

                let oldIds = rows.map { "\(old):\($0.startTs)" }
                let merged = try await rpc("sleep.mergeSplit", ["deviceId": old, "sessionIds": oldIds])
                let confirmed = try await rpc("sleep.confirmWake", ["deviceId": old, "sessionId": oldIds[1],
                                                                    "endEpochMs": rows[1].endTs * 1000])
                XCTAssertEqual(merged["ok"] as? Bool, true)
                XCTAssertEqual(confirmed["ok"] as? Bool, true)

                let before = try await rpc("sleep.listOverrides", ["deviceId": old])
                let beforeWake = try XCTUnwrap(before["wakeConfirm"] as? [String: Any])
                let beforeSplit = try XCTUnwrap(before["splitMerge"] as? [String: Any])
                let expectedConfirmedEnd = try XCTUnwrap(beforeWake["confirmedEndEpochMs"] as? Int)
                let expectedConfirmedAt = try XCTUnwrap(beforeWake["confirmedAtEpochMs"] as? Int)
                let expectedCreatedAt = try XCTUnwrap(beforeSplit["createdAtEpochMs"] as? Int)

                if useStorePortAdoption {
                    let pin = "PIN-\(useStorePortAdoption)"
                    try store.deviceRegistry.add(PairedDevice(
                        id: old, brand: "WHOOP", model: "5.0", nickname: nil, peripheralId: pin,
                        sourceKind: .liveBLE, capabilities: [], status: .active, addedAt: 10, lastSeenAt: 20
                    ))
                    let adoptWire = await CoreCall.run(
                        "storePort.adoptSerial",
                        #"{"from":"\#(old)","to":"\#(new)","peripheral":"\#(pin)"}"#
                    )
                    let adoptReply = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(adoptWire.utf8)) as? [String: Any])
                    XCTAssertEqual((adoptReply["value"] as? [String: Bool])?["adopted"], true)
                } else {
                    let result = try await rpc("device.reKey", ["from": old, "to": new])
                    XCTAssertEqual(result["ok"] as? Bool, true)
                }

                // Close and reopen ShadowSession on the same SQLite path to verify durability across restart.
                try await stopSessionAndCloseStore()
                XCTAssertEqual(ShadowSession.start(path: path, deviceId: new), 0)
                store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

                let expectedIds = rows.map { "\(new):\($0.startTs)" }
                let after = try await rpc("sleep.listOverrides", ["deviceId": new])
                let afterWake = try XCTUnwrap(after["wakeConfirm"] as? [String: Any])
                let afterSplit = try XCTUnwrap(after["splitMerge"] as? [String: Any])
                XCTAssertEqual(afterWake["deviceId"] as? String, new)
                XCTAssertEqual(afterWake["nightDate"] as? String, date)
                XCTAssertEqual(afterWake["sessionId"] as? String, expectedIds[1])
                XCTAssertEqual(afterWake["confirmedEndEpochMs"] as? Int, expectedConfirmedEnd)
                XCTAssertEqual(afterWake["confirmedAtEpochMs"] as? Int, expectedConfirmedAt)
                XCTAssertEqual(afterSplit["deviceId"] as? String, new)
                XCTAssertEqual(afterSplit["nightDate"] as? String, date)
                XCTAssertEqual(afterSplit["sessionIds"] as? [String], expectedIds)
                XCTAssertEqual(afterSplit["createdAtEpochMs"] as? Int, expectedCreatedAt)

                let storedSessions = try await store.sleepSessions(deviceId: new, from: start, to: start + 1_000, limit: 10)
                XCTAssertEqual(storedSessions.map(\.startTs), rows.map(\.startTs))
                let tail = try XCTUnwrap(storedSessions.last)
                XCTAssertTrue(SleepNightOverrides.confirmed(tail, store: store))
                XCTAssertEqual(
                    SleepNightOverrides.applySplitMerge(groups: storedSessions, override: Set(expectedIds))?.map(\.startTs),
                    rows.map(\.startTs)
                )
            }
        }
    }

    func testIdentityMergeRefusesDifferingSameStartSessionsAndConflictingDestinationOverridesAtomically() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 120, light: 2), fragment(start + 360, start + 540, light: 3)]
            let extra = fragment(start + 720, start + 900, light: 3)

            // 1. Differing destination session with the same immutable start (`rows[1].startTs` has different `endTs`
            //    or different `stagesJSON` on destination): refused atomically on both `storePort.adoptSerial` and `device.reKey`.
            let provDiff = "whoop-prov-diff-sleep"
            let serialDiff = "whoop-serial-diff-sleep"
            try store.deviceRegistry.add(PairedDevice(
                id: serialDiff, brand: "WHOOP", model: "5.0", nickname: "Saved", peripheralId: "OLD-PIN",
                sourceKind: .liveBLE, capabilities: [], status: .archived, addedAt: 1, lastSeenAt: 2
            ))
            try store.deviceRegistry.add(PairedDevice(
                id: provDiff, brand: "WHOOP", model: "5.0", nickname: "Live", peripheralId: "LIVE-PIN",
                sourceKind: .liveBLE, capabilities: [], status: .active, addedAt: 3, lastSeenAt: 4
            ))
            try store.deviceRegistry.setActive(provDiff)

            _ = try await store.upsertSleepSessions(rows, deviceId: provDiff)
            let provIds = rows.map { "\(provDiff):\($0.startTs)" }
            let provDiffMerge = try await rpc("sleep.mergeSplit", ["deviceId": provDiff, "sessionIds": provIds])
            XCTAssertEqual(provDiffMerge["ok"] as? Bool, true)
            let provDiffWake = try await rpc("sleep.confirmWake", ["deviceId": provDiff, "sessionId": provIds[1],
                                                                   "endEpochMs": rows[1].endTs * 1000])
            XCTAssertEqual(provDiffWake["ok"] as? Bool, true)

            // Destination holds a differing session at `rows[1].startTs` (longer endTs & light minutes).
            let differingTail = fragment(rows[1].startTs, rows[1].endTs + 180, light: 6)
            _ = try await store.upsertSleepSessions([differingTail], deviceId: serialDiff)

            let adoptDiffWire = await CoreCall.run(
                "storePort.adoptSerial",
                #"{"from":"\#(provDiff)","to":"\#(serialDiff)","peripheral":"LIVE-PIN"}"#
            )
            let adoptDiffReply = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(adoptDiffWire.utf8)) as? [String: Any])
            XCTAssertEqual(adoptDiffReply["error"] as? String, "refused")
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), provDiff)
            XCTAssertNil(try store.getThrowing("device.idGiven.v1:\(provDiff)"))

            let rekeyDiffReply = try await rpc("device.reKey", ["from": provDiff, "to": serialDiff])
            XCTAssertEqual(rekeyDiffReply["error"] as? String, "reKeyFailed")
            let provStillListed = try await rpc("sleep.listOverrides", ["deviceId": provDiff])
            XCTAssertEqual((provStillListed["wakeConfirm"] as? [String: Any])?["sessionId"] as? String, provIds[1])
            XCTAssertEqual((provStillListed["splitMerge"] as? [String: Any])?["sessionIds"] as? [String], provIds)
            let serialStillEmpty = try await rpc("sleep.listOverrides", ["deviceId": serialDiff])
            XCTAssertTrue(serialStillEmpty["wakeConfirm"] is NSNull)
            XCTAssertTrue(serialStillEmpty["splitMerge"] is NSNull)

            // 2. Conflicting destination `wakeConfirm` and `splitMerge` on the same `nightDate` refuse atomically,
            //    whereas identical destination overrides succeed cleanly.
            let provConflict = "whoop-prov-conflict-ov"
            let serialConflict = "whoop-serial-conflict-ov"
            try store.deviceRegistry.add(PairedDevice(
                id: provConflict, brand: "WHOOP", model: "5.0", nickname: nil, peripheralId: "PIN-C",
                sourceKind: .liveBLE, capabilities: [], status: .active, addedAt: 10, lastSeenAt: 20
            ))
            try store.deviceRegistry.setActive(provConflict)

            _ = try await store.upsertSleepSessions(rows, deviceId: provConflict)
            _ = try await store.upsertSleepSessions(rows + [extra], deviceId: serialConflict)
            let srcIds = rows.map { "\(provConflict):\($0.startTs)" }
            let dstIds = rows.map { "\(serialConflict):\($0.startTs)" }
            let dstExtraId = "\(serialConflict):\(extra.startTs)"

            let provConflictMerge = try await rpc("sleep.mergeSplit", ["deviceId": provConflict, "sessionIds": srcIds])
            XCTAssertEqual(provConflictMerge["ok"] as? Bool, true)
            let provConflictWake = try await rpc("sleep.confirmWake", ["deviceId": provConflict, "sessionId": srcIds[1],
                                                                       "endEpochMs": rows[1].endTs * 1000])
            XCTAssertEqual(provConflictWake["ok"] as? Bool, true)
            // Distinct destination wake (`extra` instead of `rows[1]`).
            let serialConflictWakeExtra = try await rpc("sleep.confirmWake", ["deviceId": serialConflict, "sessionId": dstExtraId,
                                                                              "endEpochMs": extra.endTs * 1000])
            XCTAssertEqual(serialConflictWakeExtra["ok"] as? Bool, true)

            let refusedWakeConflict = try await rpc("device.reKey", ["from": provConflict, "to": serialConflict])
            XCTAssertEqual(refusedWakeConflict["error"] as? String, "reKeyFailed")

            // Align destination wake to `rows[1]`, then introduce a conflicting destination split (`[rows[1], extra]`).
            let serialConflictWakeAligned = try await rpc("sleep.confirmWake", ["deviceId": serialConflict, "sessionId": dstIds[1],
                                                                                "endEpochMs": rows[1].endTs * 1000])
            XCTAssertEqual(serialConflictWakeAligned["ok"] as? Bool, true)
            let serialConflictSplitDistinct = try await rpc("sleep.mergeSplit", ["deviceId": serialConflict, "sessionIds": [dstIds[1], dstExtraId]])
            XCTAssertEqual(serialConflictSplitDistinct["ok"] as? Bool, true)

            let refusedSplitConflictWire = await CoreCall.run(
                "storePort.adoptSerial",
                #"{"from":"\#(provConflict)","to":"\#(serialConflict)","peripheral":"PIN-C"}"#
            )
            let refusedSplitConflict = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(refusedSplitConflictWire.utf8)) as? [String: Any])
            XCTAssertEqual(refusedSplitConflict["error"] as? String, "refused")
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), provConflict)
            XCTAssertNil(try store.getThrowing("device.idGiven.v1:\(provConflict)"))

            // Align destination split to the identical `[rows[0], rows[1]]` decision -> adoption succeeds cleanly.
            let serialConflictSplitAligned = try await rpc("sleep.mergeSplit", ["deviceId": serialConflict, "sessionIds": dstIds])
            XCTAssertEqual(serialConflictSplitAligned["ok"] as? Bool, true)
            let acceptedWire = await CoreCall.run(
                "storePort.adoptSerial",
                #"{"from":"\#(provConflict)","to":"\#(serialConflict)","peripheral":"PIN-C"}"#
            )
            let accepted = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(acceptedWire.utf8)) as? [String: Any])
            XCTAssertEqual((accepted["value"] as? [String: Bool])?["adopted"], true)
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), serialConflict)
            XCTAssertEqual(try store.getThrowing("device.idGiven.v1:\(provConflict)"), serialConflict)

            let finalOverrides = try await rpc("sleep.listOverrides", ["deviceId": serialConflict])
            XCTAssertEqual((finalOverrides["wakeConfirm"] as? [String: Any])?["sessionId"] as? String, dstIds[1])
            XCTAssertEqual((finalOverrides["splitMerge"] as? [String: Any])?["sessionIds"] as? [String], dstIds)

            // 3. Unrepresentable computed destination (252-byte base ID -> 257-byte `-noop` ID > 256-byte limit):
            //    refuses atomically when `src-noop` carries a live wake or split decision (without moving physical
            //    `src` rows either), while still allowing missing-source cleanup and unrelated transfers.
            let srcLong = "whoop-prov-252"
            let srcLongComputed = srcLong + "-noop"
            let target252 = String(repeating: "s", count: 252)
            XCTAssertNotNil(SleepOverrideDevice(target252))
            XCTAssertNil(SleepOverrideDevice(target252 + "-noop"))

            _ = try await store.upsertSleepSessions([rows[0]], deviceId: srcLong)
            _ = try await store.upsertSleepSessions(rows, deviceId: srcLongComputed)
            let srcLongComputedIds = rows.map { "\(srcLongComputed):\($0.startTs)" }
            let srcLongMerge = try await rpc("sleep.mergeSplit", ["deviceId": srcLongComputed, "sessionIds": srcLongComputedIds])
            XCTAssertEqual(srcLongMerge["ok"] as? Bool, true)
            let srcLongWake = try await rpc("sleep.confirmWake", ["deviceId": srcLongComputed, "sessionId": srcLongComputedIds[1],
                                                                  "endEpochMs": rows[1].endTs * 1000])
            XCTAssertEqual(srcLongWake["ok"] as? Bool, true)

            let refusedUnrepresentable = try await rpc("device.reKey", ["from": srcLong, "to": target252])
            XCTAssertEqual(refusedUnrepresentable["error"] as? String, "reKeyFailed")
            let physicalUntouched = try await store.sleepSessions(deviceId: srcLong, from: start, to: start + 1_000, limit: 10)
            XCTAssertEqual(physicalUntouched.map(\.startTs), [rows[0].startTs])
            let computedStillListed = try await rpc("sleep.listOverrides", ["deviceId": srcLongComputed])
            XCTAssertEqual((computedStillListed["wakeConfirm"] as? [String: Any])?["sessionId"] as? String, srcLongComputedIds[1])
            XCTAssertEqual((computedStillListed["splitMerge"] as? [String: Any])?["sessionIds"] as? [String], srcLongComputedIds)

            // Deleting `rows[1]` from `srcLongComputed` makes both computed overrides missing-source orphans;
            // rekeying onto `target252` now succeeds, moving physical and remaining computed rows cleanly.
            _ = try await store.deleteSleepSession(deviceId: srcLongComputed, startTs: rows[1].startTs)
            let acceptedAfterOrphan = try await rpc("device.reKey", ["from": srcLong, "to": target252])
            XCTAssertEqual(acceptedAfterOrphan["ok"] as? Bool, true)
            let movedPhysical = try await store.sleepSessions(deviceId: target252, from: start, to: start + 1_000, limit: 10)
            XCTAssertEqual(movedPhysical.map(\.startTs), [rows[0].startTs])
        }
    }

    func testStrictJSONObjectRejectsMalformedActions() async throws {
        HostTimeZone.configure(tzId: "Asia/Singapore")
        defer { HostTimeZone.reset() }
        try await withSession { store, _ in
            let end = 1735750800
            let row = fragment(end - 60, end, light: 1)
            _ = try await store.upsertSleepSessions([row], deviceId: device)
            let scope = #""deviceId":"fixture","nightDate":"2025-01-02""#
            let fields = #"\#(scope),"sessionId":"fixture:\#(row.startTs)","endEpochMs":"#
            let token = "1735750800000"
            for raw in ["{" + fields + "0" + token + "}", "{" + fields + token + ",}",
                        "{" + fields + token + #","device\u0049d":"other"}"#,
                        "{" + fields + token + #","extra":[0,]}"#,
                        "{" + fields + token + "/*comment*/}"] {
                let result = await CoreCall.run("sleep.confirmWake", raw)
                XCTAssertTrue(result.contains("invalidArguments"))
                XCTAssertTrue(store.coreHostStateAll().keys.allSatisfy { !$0.hasPrefix("goose.sleep.") })
            }
            for op in ["sleep.confirmWake", "sleep.clearWakeConfirm", "sleep.listOverrides", "sleep.mergeSplit", "sleep.unmergeSplit"] {
                for tail in [#","x":null,"\u0078":1}"#, #","x":{"n":01}}"#, #","x":[true,]}"#, ",}"] {
                    let result = await CoreCall.run(op, "{" + scope + tail)
                    XCTAssertTrue(result.contains("invalidArguments"))
                }
            }
            let valid = "{" + fields + token + #","extra":{"number":-1.25e+2,"values":[true,false,null,"a\u0022b"]}}"#
            let result = await CoreCall.run("sleep.confirmWake", valid)
            XCTAssertTrue(result.contains(#""ok":true"#))
        }
    }

    func testAggregateStageBoundsAtWriteAndRead() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let cases = [(#"[{"stage":"light","min":20},{"stage":"deep","min":8.333333333333334}]"#, true),
                         (#"{"light":20,"deep":8.333333333333334}"#, true),
                         (#"{"awake":-20,"light":48}"#, false),
                         (#"[{"stage":"awake","min":-20},{"stage":"light","min":28}]"#, false),
                         (#"{"light":true}"#, false), (#"{"light":1e999}"#, false),
                         (#"{"light":28.333335}"#, false)]
            for (i, item) in cases.enumerated() {
                let (stages, accepted) = item
                let owner = "fixture:aggregate-\(i)"
                let a = CachedSleepSession(startTs: start, endTs: start + 1700, efficiency: nil, restingHr: nil,
                                           avgHrv: nil, stagesJSON: stages, deviceId: owner)
                let b = CachedSleepSession(startTs: a.endTs, endTs: a.endTs + 3600, efficiency: nil, restingHr: nil,
                                           avgHrv: nil, stagesJSON: #"{"light":60}"#, deviceId: owner)
                _ = try await store.upsertSleepSessions([a, b], deviceId: owner)
                let ids = [a, b].compactMap(SleepNightOverrides.sessionId)
                let result = try await rpc("sleep.mergeSplit", ["deviceId": owner, "sessionIds": ids])
                XCTAssertEqual(result["ok"] as? Bool, accepted ? true : nil)
                XCTAssertEqual(result["error"] as? String, accepted ? nil : "invalidEnvelope")
                let selected = SleepNightOverrides.applySplitMerge(groups: [a, b], override: Set(ids))
                XCTAssertEqual(selected != nil, accepted)
                if accepted {
                    let main = SleepNight.main([a, b], offsetSec: 0, habitualMidsleepSec: nil, splitMergeSessionIds: Set(ids))
                    XCTAssertEqual(main?.minutes.light, 80)
                    XCTAssertEqual(main?.minutes.deep, 500.0 / 60)
                }
            }
        }
    }

    func testAllActionsValidateSurrogatesBeforeChangingOverrides() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = (0..<3).map { fragment(start + $0 * 120, start + $0 * 120 + 60, light: 1) }
            _ = try await store.upsertSleepSessions(rows, deviceId: device)
            let ids = rows.compactMap(SleepNightOverrides.sessionId)
            let scope = #""deviceId":"fixture","nightDate":"2025-01-02""#
            let wake = #","sessionId":"\#(ids[2])","endEpochMs":\#(rows[2].endTs * 1000)"#
            let split = #","sessionIds":["\#(ids[1])","\#(ids[2])"]"#
            let actions = [("sleep.confirmWake", wake), ("sleep.clearWakeConfirm", ""), ("sleep.mergeSplit", split),
                           ("sleep.unmergeSplit", ""), ("sleep.listOverrides", "")]
            for (op, args) in actions {
                let prefix = "{" + scope + args + ","
                let baselineWake = try await rpc("sleep.confirmWake", ["sessionId": ids[0], "endEpochMs": rows[0].endTs * 1000])
                let baselineSplit = try await rpc("sleep.mergeSplit", ["sessionIds": Array(ids.prefix(2))])
                XCTAssertEqual(baselineWake["ok"] as? Bool, true)
                XCTAssertEqual(baselineSplit["ok"] as? Bool, true)
                func bytes() -> [String: Data] {
                    store.coreHostStateAll().filter { $0.key.hasPrefix("goose.sleep.") }.mapValues { Data($0.utf8) }
                }
                let before = bytes()
                XCTAssertEqual(before.count, 2)
                for bad in [#""x":"\uD800""#, #""x":{"y":["\uDC00"]}"#, #""x":{"\uD800\u0041":1}"#,
                            #""x":{"y":1,"\u0079":2}"#] {
                    let result = await CoreCall.run(op, prefix + bad + "}")
                    XCTAssertEqual(result, #"{"error":"invalidArguments"}"#)
                    XCTAssertEqual(bytes(), before)
                }
                let good = await CoreCall.run(op, prefix + #""x":{"\uD800\uDC00":["\uDBFF\uDFFF"]}}"#)
                let response = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(good.utf8)) as? [String: Any])
                if op == "sleep.listOverrides" {
                    XCTAssertTrue(response["wakeConfirm"] is [String: Any])
                } else {
                    XCTAssertEqual(response["ok"] as? Bool, true)
                }
            }
        }
    }

    func testExplicitMergeClassifiesEveryStageEntry() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let segment = #"{"stage":"light","start":\#(start),"end":\#(start + 120)}"#
            let invalid = [#"[{"stage":"light","min":false},0]"#, "[\(segment)," + #"{"stage":"deep","min":-1}]"#,
                           "[0]", "not-json", #""not-json""#, "null", "false", "3", #"[{}]"#,
                           #"[{"stage":"light","start":0}]"#, #"[{"stage":"light","end":120,"min":1}]"#,
                           #"[{"stage":"light","start":120,"end":119}]"#, #"[{"stage":"other","min":1}]"#,
                           #"[{"stage":"light","start":false,"end":120}]"#, #"[{"stage":"light","start":0.5,"end":120}]"#,
                           #"[{"stage":"light","start":0,"end":120,"min":1}]"#, #"{"other":0}"#,
                           #"[{"stage":"light","min":1,}]"#, #"{"light":1,"light":0}"#,
                           #"[{"stage":"light","min":1},]"#, #"[{"stage":"light","start":null,"end":1}]"#,
                           "[\(segment)," + #"{"start":0,"end":120,"stage":"unrecognized"}]"#]
            let valid: [String?] = [nil, "", " \n ", "[]", "{}", #"{"awake":0}"#, "[\(segment)]",
                                    #"[{"stage":"light","start":\#(start).0,"end":\#(start + 120).0}]"#,
                                    #"[{"stage":"light","min":20},{"stage":"deep","min":8.333333333333334}]"#]
            let cases = invalid.map { (Optional($0), false) } + valid.map { ($0, true) }
            for (i, item) in cases.enumerated() {
                let (stages, accepted) = item
                let owner = "fixture:container-\(i)"
                let a = CachedSleepSession(startTs: start, endTs: start + 1700, efficiency: nil, restingHr: nil,
                                           avgHrv: nil, stagesJSON: stages, deviceId: owner)
                let b = CachedSleepSession(startTs: a.endTs + 120, endTs: a.endTs + 3720, efficiency: nil, restingHr: nil,
                                           avgHrv: nil, stagesJSON: #"{"light":60}"#, deviceId: owner)
                let rows = [a, b], ids = rows.compactMap(SleepNightOverrides.sessionId)
                _ = try await store.upsertSleepSessions(rows, deviceId: owner)
                let result = try await rpc("sleep.mergeSplit", ["deviceId": owner, "sessionIds": ids])
                XCTAssertEqual(result["ok"] as? Bool, accepted ? true : nil)
                XCTAssertEqual(result["error"] as? String, accepted ? nil : "invalidEnvelope")
                let actual = try XCTUnwrap(SleepNight.main(rows, offsetSec: 0, habitualMidsleepSec: nil,
                                                           splitMergeSessionIds: Set(ids)))
                if accepted {
                    XCTAssertEqual(actual.minutes.awake, 2)
                    XCTAssertEqual(actual.shown, rows)
                } else {
                    let automatic = try XCTUnwrap(SleepNight.main(rows, offsetSec: 0, habitualMidsleepSec: nil))
                    XCTAssertEqual(actual.minutes, automatic.minutes)
                    XCTAssertEqual(actual.intervals, automatic.intervals)
                    XCTAssertEqual(actual.shown, automatic.shown)
                }
            }
        }
    }

    func testExplicitStageNumbersPreserveRawPrecision() async throws {
        let invalid = [
            #"[{"stage":"light","start":1735776000.0000001,"end":1735776120}]"#,
            #"[{"stage":"light","start":1735776000,"end":1735776120.0000001}]"#,
            #"{"light":-1e-400}"#, #"[{"stage":"light","min":-1e-400}]"#,
            #"[{"stage":"light","start":1735776000,"end":1e30}]"#,
            #"[{"stage":"light","start":1735776000,"end":9223372036854775808.0}]"#
        ]
        let controls: [(String, SleepNight.Minutes)] = [
            (#"[{"stage":"light","start":1735776000.0,"end":1.73577612e9}]"#, .init(awake: 2, light: 62)),
            (#"[{"stage":"light","start":1.735776e9,"end":17357761200e-1}]"#, .init(awake: 2, light: 62)),
            (#"{"light":20,"deep":8.333333333333334}"#, .init(awake: 2, light: 80, deep: 500.0 / 60)),
            (#"{"light":1e-400,"deep":-0.000e99}"#, .init(awake: 2, light: 60))
        ]
        let cases: [(String, SleepNight.Minutes?)] = invalid.map { ($0, nil) } + controls
        for (stages, expected) in cases {
            try await withSession { store, _ in
                let start = 1735776000
                let night = HostTimeZone.dayKey(forEpoch: start + 1700)
                let b = fragment(start + 1820, start + 5420, light: 60)
                let c = fragment(start + 5540, start + 5600, light: 1)
                let prior = [b, c].compactMap(SleepNightOverrides.sessionId)
                let a = CachedSleepSession(startTs: start, endTs: start + 1700, efficiency: nil, restingHr: nil,
                                           avgHrv: nil, stagesJSON: stages, deviceId: device)
                _ = try await store.upsertSleepSessions([a, b, c], deviceId: device)
                let rows = try await store.sleepSessions(deviceId: device, from: start, to: b.startTs, limit: 2)
                    .sorted { $0.startTs < $1.startTs }
                XCTAssertEqual(rows.first?.stagesJSON, stages)
                let baseline = try await rpc("sleep.mergeSplit", ["nightDate": night, "sessionIds": prior])
                XCTAssertEqual(baseline["ok"] as? Bool, true)
                let before = store.coreHostStateAll().mapValues { Data($0.utf8) }
                let ids = rows.compactMap(SleepNightOverrides.sessionId)
                let result = try await rpc("sleep.mergeSplit", ["nightDate": night, "sessionIds": ids])
                let actual = try XCTUnwrap(SleepNight.main(rows, offsetSec: 0, habitualMidsleepSec: nil,
                                                           splitMergeSessionIds: Set(ids)))
                if let expected {
                    XCTAssertEqual(result["ok"] as? Bool, true, stages)
                    XCTAssertEqual(actual.minutes, expected, stages)
                    if stages.hasPrefix("[") {
                        XCTAssertEqual(actual.intervals.first, .init(stage: "light", start: 0, end: 120), stages)
                    }
                } else {
                    XCTAssertEqual(result["error"] as? String, "invalidEnvelope", stages)
                    XCTAssertEqual(store.coreHostStateAll().mapValues { Data($0.utf8) }, before, stages)
                    let automatic = try XCTUnwrap(SleepNight.main(rows, offsetSec: 0, habitualMidsleepSec: nil))
                    XCTAssertEqual(actual.minutes, automatic.minutes, stages)
                    XCTAssertEqual(actual.intervals, automatic.intervals, stages)
                    XCTAssertEqual(actual.shown, automatic.shown, stages)
                }
            }
        }
    }

    func testTimelineRendersExactSecondsAboveDoublePrecision() throws {
        let start = 9_007_199_254_740_992
        let a = CachedSleepSession(startTs: start, endTs: start + 60, efficiency: nil, restingHr: nil, avgHrv: nil,
                                   stagesJSON: #"[{"stage":"deep","start":9.007199254740993e15,"end":900719925474099500e-2}]"#,
                                   deviceId: device)
        let b = fragment(start + 120, start + 180, light: 1)
        let rows = [a, b], ids = Set(rows.compactMap(SleepNightOverrides.sessionId))
        let main = try XCTUnwrap(SleepNight.main(rows, offsetSec: 0, habitualMidsleepSec: nil, splitMergeSessionIds: ids))
        XCTAssertEqual(main.intervals, [.init(stage: "deep", start: 1, end: 3), .init(stage: "awake", start: 60, end: 120)])
        XCTAssertEqual(main.minutes, .init(awake: 1, light: 1, deep: 2.0 / 60))
    }

    func testRestModeScopeReplayAndLifecycle() async throws {
        try await withSession { store, path in
            let token = try XCTUnwrap(SleepOverrideDevice(device)).token
            let args: [String: Any] = ["version": 1, "deviceToken": token, "startDay": date, "endDay": "2025-01-04"]
            let malformed = #"{"deviceToken":"\#(token)",}"#
            for op in ["restMode.sync", "restMode.latest"] {
                let response = await CoreCall.run(op, malformed)
                XCTAssertTrue(response.contains("invalidArguments"))
            }
            let saved = try await rpc("restMode.sync", args)
            XCTAssertEqual(saved["ok"] as? Bool, true)
            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: path, deviceId: device), 0)
            let restarted = try XCTUnwrap(ShadowSession.storeAndPath?.store)
            func policy(_ owner: String) throws -> BaselineExclusionSet {
                try JournalRead.exclusions(store: restarted, deviceId: owner, feverDays: ["2024-12-28"])
            }
            XCTAssertTrue(try policy(device).isExcluded(day: "2024-12-28"))
            XCTAssertFalse(try policy(device).isExcluded(day: "2025-01-01"))
            XCTAssertTrue(try policy(device).isExcluded(day: "2025-01-04"))
            XCTAssertFalse(try policy(device).isExcluded(day: "2025-01-05"))
            XCTAssertFalse(try policy("other").isExcluded(day: date))
            var invalid = args
            invalid["deviceToken"] = SleepOverrideDevice("other")?.token
            let rejected = try await rpc("restMode.sync", invalid)
            XCTAssertEqual(rejected["error"] as? String, "invalidArguments")
            try await restarted.reKeyDeviceData(from: device, to: "other")
            XCTAssertTrue(try policy("other").isExcluded(day: date))
            XCTAssertFalse(try policy(device).isExcluded(day: date))
            try await restarted.deleteAllData(deviceId: "other")
            XCTAssertFalse(try policy("other").isExcluded(day: date))
        }
    }

    func testDiagnosticRPCsPreserveDirtyDefaults() {
        for op in ["workout.decoupling", "analysis.witness", "restMode.latest"] {
            XCTAssertTrue(CoreCall.pureReadOps.contains(op))
        }
        XCTAssertFalse(CoreCall.pureReadOps.contains("restMode.sync"))
    }

    @MainActor
    func testPolicyOnWarmCoachAndBackwardCivilTravel() async throws {
        try await withSession { store, path in
            let reader = try XCTUnwrap(ShadowSession.reader)
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let row = DailyMetric(day: date, totalSleepMin: 360, efficiency: nil, deepMin: nil, remMin: nil,
                                  lightMin: nil, disturbances: 0, restingHr: 55, avgHrv: 40, recovery: nil, strain: nil, exerciseCount: nil)
            _ = try await store.upsertDailyMetrics([row], deviceId: device + "-noop")
            let initial = await CoreRead.chargeDrivers("2025-01-03", reader: reader)
            XCTAssertNil(initial.inputError)
            var window: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": date, "activatedAtEpochMs": 1000]
            let saved = try await rpc("restMode.sync", window)
            XCTAssertEqual(saved["ok"] as? Bool, true)
            let quarantinedPolicy = try await JournalRead.baselinePolicy(reader: reader, from: date, to: "2025-01-03")
            XCTAssertTrue(quarantinedPolicy.exclusions.isExcluded(day: "2025-01-03"))
            let key = owner.prefix(.restMode) + date
            let raw = try XCTUnwrap(store.getThrowing(key))
            for bad in ["{", raw.replacingOccurrences(of: owner.token, with: "other"),
                        raw.replacingOccurrences(of: date, with: "2025-01-01"), raw.replacingOccurrences(of: date, with: "2025-02-30"),
                        raw.replacingOccurrences(of: #""version":1"#, with: #""version":2"#)] {
                try store.setThrowing(key, value: bad)
                do {
                    _ = try await JournalRead.baselinePolicy(reader: reader, from: date, to: "2025-01-03")
                    XCTFail("Corrupt policy released a quarantined day")
                } catch JournalRead.PolicyError.corruptRestWindow { }
                let drivers = await CoreRead.chargeDrivers(date, reader: reader)
                XCTAssertEqual(drivers.inputError, "baselineInputsUnavailable")
            }
            window["endDay"] = date
            window["expiresAtEpochMs"] = 2000
            _ = try await rpc("restMode.sync", window)
            window["startDay"] = "2025-01-01"
            window["activatedAtEpochMs"] = 3000
            window.removeValue(forKey: "endDay")
            window.removeValue(forKey: "expiresAtEpochMs")
            _ = try await rpc("restMode.sync", window)
            let latest = try await rpc("restMode.latest", ["deviceToken": owner.token])
            XCTAssertEqual(latest["startDay"] as? String, "2025-01-01")
            _ = try await mutateStoppedSession(path: path) { db in try db.execute(sql: "DROP TABLE journal") }
            let replacement = try await WhoopStore(path: path + ".other")
            defer { try? replacement.close() }
            let freshDrivers = await CoreRead.chargeDrivers(date, reader: StoreReader(store: replacement, activeDeviceId: device, registeredWhoopIds: []))
            XCTAssertNil(freshDrivers.inputError)
        }
    }

    @MainActor
    func testInitializedPolicyLossInWarmAndFreshHosts() async throws {
        try await withSession { initialStore, path in
            var store = initialStore
            var reader = try XCTUnwrap(ShadowSession.reader)
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            XCTAssertTrue(try JournalRead.restWindows(store: store, owner: owner).isEmpty)
            let metric = DailyMetric(day: date, totalSleepMin: 360, efficiency: nil, deepMin: nil, remMin: nil,
                                     lightMin: nil, disturbances: 0, restingHr: 55, avgHrv: 40, recovery: nil, strain: nil, exerciseCount: nil)
            _ = try await store.upsertDailyMetrics([metric], deviceId: device + "-noop")
            let initial = await CoreRead.chargeDrivers(date, reader: reader)
            XCTAssertNil(initial.inputError)
            let fields: [String: Any] = ["version": 1, "startDay": date, "deviceToken": owner.token, "activatedAtEpochMs": 1000]
            let saved = try await rpc("restMode.sync", fields)
            XCTAssertEqual(saved["ok"] as? Bool, true)
            let policy = try await JournalRead.baselinePolicy(reader: reader, from: date, to: "2025-01-03")
            XCTAssertTrue(policy.exclusions.isExcluded(day: "2025-01-03"))
            // Reopen an upgraded store containing only the older, unmarked window.
            _ = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: "DELETE FROM hostInputOwnership WHERE key = ?", arguments: [owner.restModeMarker])
            }
            let key = owner.prefix(.restMode) + date
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: "UPDATE coreHostState SET key = key || X'00' || 'suffix' WHERE key = ?", arguments: [key])
            }
            reader = try XCTUnwrap(ShadowSession.reader)
            do {
                _ = try await JournalRead.baselinePolicy(reader: reader, from: date, to: "2025-01-03")
                XCTFail("Accepted a mismatched storage key")
            } catch JournalRead.PolicyError.corruptRestWindow { }
            do {
                try await store.reKeyDeviceData(from: device, to: "other")
                XCTFail("Rekey discarded a corrupt policy")
            } catch JournalRead.PolicyError.corruptRestWindow { }
            try await stopSessionAndCloseStore()
            try Self.mutateOfflineSQLite(at: path) { db in try db.execute(sql: "DROP TABLE coreHostState") }
            let reopened = try await WhoopStore(path: path)
            let reopenedDrivers = await CoreRead.chargeDrivers(date, reader: StoreReader(store: reopened, activeDeviceId: device, registeredWhoopIds: []))
            XCTAssertEqual(reopenedDrivers.inputError, "baselineInputsUnavailable")
            try reopened.close()
            XCTAssertEqual(ShadowSession.start(path: path, deviceId: device), 0)
            store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
            let refused = try await rpc("restMode.sync", fields)
            XCTAssertEqual(refused["error"] as? String, "storeFailed")
            try store.setThrowing("unrelated", value: "fixture")
            try await store.reKeyDeviceData(from: device, to: "other")
            let other = try XCTUnwrap(SleepOverrideDevice("other"))
            XCTAssertTrue(try JournalRead.restWindows(store: store, owner: owner).isEmpty)
            do {
                _ = try JournalRead.restWindows(store: store, owner: other)
                XCTFail("Rekey lost the independent marker")
            } catch JournalRead.PolicyError.corruptRestWindow { }
            try await store.deleteAllData(deviceId: "other")
            XCTAssertTrue(try JournalRead.restWindows(store: store, owner: other).isEmpty)
        }
    }

    func testPersistedSleepOverrideIntegerBounds() async throws {
        try await withSession { store, _ in
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let actions = try SleepNightOverrides(deviceId: device, nightDate: date)
            let wakeKey = owner.prefix(.wakeConfirm) + date, splitKey = owner.prefix(.splitMerge) + date
            func wake(_ version: String = "1", _ start: String = "0", _ end: String = "1", _ at: String = "253402300799999") -> String {
                #"{"version":\#(version),"startTs":\#(start),"confirmedEndEpochMs":\#(end),"confirmedAtEpochMs":\#(at),"deviceToken":"\#(owner.token)","nightDate":"\#(date)"}"#
            }
            func split(_ version: String = "1", _ starts: String = "[0, 253402300799]", _ at: String = "1") -> String {
                #"{"version":\#(version),"starts":\#(starts),"createdAtEpochMs":\#(at),"deviceToken":"\#(owner.token)","nightDate":"\#(date)"}"#
            }
            try store.setThrowing(wakeKey, value: wake())
            let validWake = try XCTUnwrap(actions.readWakeConfirm(store: store))
            XCTAssertEqual(validWake.sessionId, device + ":0")
            XCTAssertEqual(validWake.confirmedEndEpochMs, 1)
            XCTAssertEqual(validWake.confirmedAtEpochMs, 253402300799999)
            try store.setThrowing(splitKey, value: split())
            let validSplit = try XCTUnwrap(actions.readSplitMerge(store: store))
            XCTAssertEqual(validSplit.sessionIds, [device + ":0", device + ":253402300799"])
            XCTAssertEqual(validSplit.createdAtEpochMs, 1)
            for raw in [wake("1.0000000000000000000001"), wake("2"), wake("1", "1.5e1"),
                        wake("1", "-1"), wake("1", "253402300800"), wake("1", "0", "253402300799999.01"),
                        wake("1", "0", "0"), wake("1", "0", "1", "null"), wake("1", "0", "1", "9223372036854775808")] {
                try store.setThrowing(wakeKey, value: raw)
                XCTAssertNil(try actions.readWakeConfirm(store: store))
            }
            for raw in [split("1e0"), split("1", "[1000.0,5000]"), split("1", "[1000,5e3]"),
                        split("1", #"["1",2]"#), split("1", "[0,-1]"), split("1", "[0,253402300800]"),
                        split("1", "[0,1]", "2.5"), split("1", "[0,1]", "253402300800000")] {
                try store.setThrowing(splitKey, value: raw)
                XCTAssertNil(try actions.readSplitMerge(store: store))
            }
        }
    }

    func testRestWindowIntegerTokenBounds() throws {
        let owner = try XCTUnwrap(SleepOverrideDevice(device))
        func decode(version: String = "1", activation: String = "1", expiry: String = "253402300799999") throws -> SleepOverrideDevice.RestWindow {
            let raw = #"{"version":\#(version),"deviceToken":"\#(owner.token)","startDay":"2025-01-02","endDay":"2025-01-02","activatedAtEpochMs":\#(activation),"expiresAtEpochMs":\#(expiry)}"#
            return try owner.decodeRestWindow(Data(raw.utf8))
        }
        let valid = try decode()
        XCTAssertEqual(valid.version, 1)
        XCTAssertEqual(valid.activatedAtEpochMs, 1)
        XCTAssertEqual(valid.expiresAtEpochMs, 253402300799999)
        for (version, activation, expiry) in [
            ("1.0000000000000000000001", "1", "2"), ("1e0", "1", "2"),
            ("1", "1.0000000000000000000001", "2"), ("1", "1", "253402300799999.01"),
            ("1", "0", "2"), ("1", "1e0", "2"), ("1", "1", "253402300800000"),
            ("1", "1", "9223372036854775808")
        ] {
            do {
                _ = try decode(version: version, activation: activation, expiry: expiry)
                XCTFail("Accepted an invalid Rest Mode integer token")
            } catch JournalRead.PolicyError.corruptRestWindow { }
        }
    }

    func testRekeyUsesPolicyReaderValidationAndRollsBack() async throws {
        try await withSession { initialStore, path in
            var store = initialStore
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let next = try XCTUnwrap(SleepOverrideDevice("other"))
            let key = owner.prefix(.restMode) + date
            let good = #"{"version":1,"deviceToken":"\#(owner.token)","startDay":"2025-01-02"}"#
            try store.setThrowing(key, value: good)
            let sibling = owner.prefix(.wakeConfirm) + date
            let siblingValue = #"{"version":1,"deviceToken":"\#(owner.token)","nightDate":"\#(date)","startTs":1000,"confirmedEndEpochMs":2000000,"confirmedAtEpochMs":3000000}"#
            try store.setThrowing(sibling, value: siblingValue)
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: "INSERT OR IGNORE INTO hostInputOwnership(key) VALUES (?)", arguments: [owner.restModeMarker])
            }
            let reader = try XCTUnwrap(ShadowSession.reader)
            let corrupt = [
                good.replacingOccurrences(of: #""version":1"#, with: #""version":1,"v\u0065rsion":1"#),
                good.replacingOccurrences(of: "}", with: #","extra":{"a":1,"a":2}}"#),
                good.replacingOccurrences(of: "}", with: ",}"),
                good.replacingOccurrences(of: "}", with: #","extra":01}"#),
                good.replacingOccurrences(of: "}", with: #","extra":"\x00"}"#),
                good.replacingOccurrences(of: "}", with: #","extra":"\uD800"}"#),
                good.replacingOccurrences(of: "2025-01-02", with: "2025-02-29"),
                good.replacingOccurrences(of: "}", with: #","endDay":"2024-12-31"}"#),
                good.replacingOccurrences(of: "}", with: #","activatedAtEpochMs":2000,"expiresAtEpochMs":1000,"endDay":"2025-01-02"}"#),
                good.replacingOccurrences(of: owner.token, with: next.token),
                good.replacingOccurrences(of: #""version":1"#, with: #""version":2"#),
            ]
            for value in corrupt {
                try store.setThrowing(key, value: value)
                do {
                    _ = try await JournalRead.baselinePolicy(reader: reader, from: date, to: date)
                    XCTFail("Policy accepted malformed Rest Mode data")
                } catch JournalRead.PolicyError.corruptRestWindow { }
                let result = try await rpc("device.reKey", ["from": device, "to": "other"])
                XCTAssertEqual(result["error"] as? String, "reKeyFailed")
                XCTAssertEqual(try store.getThrowing(key), value)
                XCTAssertEqual(try store.getThrowing(sibling), siblingValue)
                XCTAssertNil(try store.getThrowing(next.prefix(.restMode) + date))
            }

            try store.setThrowing(key, value: good)
            _ = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: "UPDATE coreHostState SET key = CAST(key AS BLOB) WHERE key = ?", arguments: [sibling])
            }
            let refused = try await rpc("device.reKey", ["from": device, "to": "other"])
            XCTAssertEqual(refused["error"] as? String, "reKeyFailed")
            let deleted = try await rpc("device.deleteData", ["id": device])
            XCTAssertEqual(deleted["ok"] as? Bool, true)
            let remaining = try Self.readSQLiteSnapshot(at: path) { db in
                try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM coreHostState WHERE CAST(key AS BLOB) IN (?, ?)",
                                 arguments: [Data(key.utf8), Data(sibling.utf8)])
            }
            XCTAssertEqual(remaining, 0)
        }
    }

    func testRestModeSameDayReactivationSurvivesReopen() async throws {
        try await exerciseRestModeReactivation(closeHour: 16, expectedStart: 15, expectedEnd: 16)
    }

    func testRestModeCancelledReactivationKeepsEarlierCoveredDay() async throws {
        // A zero-length or rolled-back second activation must not undo the morning's rest.
        for hour in [15, 14] {
            try await exerciseRestModeReactivation(closeHour: hour, expectedStart: 9, expectedEnd: 10)
        }
    }

    private func exerciseRestModeReactivation(closeHour: Int, expectedStart: Int, expectedEnd: Int) async throws {
        try await withSession { _, path in
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            func ms(_ hour: Int) -> Int { (midnight + hour * 3600) * 1000 }
            func call(_ op: String, at hour: Int, _ fields: [String: Any] = [:]) async throws -> [String: Any] {
                var args = fields
                args["deviceToken"] = owner.token
                return try await ShadowSession.withClock(.sample(nowMs: Int64(ms(hour)))) {
                    try await self.rpc(op, args)
                }
            }
            func turnOn(at hour: Int) async throws {
                let saved = try await call("restMode.sync", at: hour, [
                    "version": 1, "startDay": date, "activatedAtEpochMs": ms(hour),
                ])
                XCTAssertEqual(saved["ok"] as? Bool, true)
            }
            func reopen() async throws {
                try await self.stopSessionAndCloseStore()
                XCTAssertEqual(ShadowSession.start(path: path, deviceId: self.device), 0)
            }
            func check(at hour: Int, start: Int, end: Int? = nil) async throws {
                let latest = try await call("restMode.latest", at: hour)
                XCTAssertNil(latest["priorClosedMs"])
                XCTAssertEqual(latest["deviceToken"] as? String, owner.token)
                XCTAssertEqual(latest["startDay"] as? String, date)
                XCTAssertEqual(latest["endDay"] as? String, end == nil ? nil : date)
                let activated = latest["activatedAtEpochMs"] as? Int
                let expires = latest["expiresAtEpochMs"] as? Int
                XCTAssertEqual(activated, ms(start))
                XCTAssertEqual(expires, end.map(ms))
                // Android's RestWindow.active treats the expiry as exclusive.
                let active = activated.map { $0 <= ms(hour) } == true && (expires.map { ms(hour) < $0 } ?? true)
                XCTAssertEqual(active, end == nil)

                let reader = try XCTUnwrap(ShadowSession.reader)
                let through = end == nil ? date : "2025-01-03"
                let covered: Set<String> = ["2024-12-30", "2024-12-31", date]
                let days = try await CoreRead.daysLeftOut(from: "2024-12-29", to: through, reader: reader)
                XCTAssertEqual(days, covered)
                XCTAssertEqual(try CoreRead.daysLeftOutNow(from: "2024-12-29", to: through, reader: reader), covered)
                let other = StoreReader(store: reader.store, activeDeviceId: "other", registeredWhoopIds: [])
                let unrelated = try await CoreRead.daysLeftOut(from: "2024-12-29", to: through, reader: other)
                XCTAssertTrue(unrelated.isEmpty)
                let raw = try XCTUnwrap(reader.store.getThrowing(owner.prefix(.restMode) + date))
                XCTAssertLessThanOrEqual(raw.utf8.count, 512)
                if end != nil { XCTAssertFalse(raw.contains("priorClosedMs")) }
            }

            // A separate earlier period with an uncovered day between it and the two toggles.
            let prior = try await call("restMode.sync", at: 8, [
                "version": 1, "startDay": "2024-12-30", "endDay": "2024-12-31",
            ])
            XCTAssertEqual(prior["ok"] as? Bool, true)
            try await turnOn(at: 9)
            try await check(at: 9, start: 9)
            let morning = try await call("restMode.close", at: 10)
            XCTAssertEqual(morning["ok"] as? Bool, true)
            try await check(at: 10, start: 9, end: 10)
            try await turnOn(at: 15)
            try await reopen()
            try await check(at: 15, start: 15)
            try await turnOn(at: 15) // A retried sync must keep the closed morning interval.
            let afternoon = try await call("restMode.close", at: closeHour)
            XCTAssertEqual(afternoon["ok"] as? Bool, true)
            try await check(at: closeHour, start: expectedStart, end: expectedEnd)
            try await reopen()
            try await check(at: 17, start: expectedStart, end: expectedEnd)
        }
    }

    func testRestModePrecedingIntervalIsPrivateAndFollowsDevice() async throws {
        try await withSession { store, _ in
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let other = try XCTUnwrap(SleepOverrideDevice("other"))
            let key = owner.prefix(.restMode) + date
            let moved = other.prefix(.restMode) + date
            let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            func ms(_ hour: Int) -> Int { (midnight + hour * 3600) * 1000 }
            let clock = GooseClock.sample(nowMs: Int64(ms(15)))
            let morning: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": date, "endDay": date,
                                          "activatedAtEpochMs": ms(9), "expiresAtEpochMs": ms(10)]
            let afternoon: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": date,
                                            "activatedAtEpochMs": ms(15)]
            try await ShadowSession.withClock(clock) {
                // With no earlier coverage an immediate cancellation still leaves the day clear.
                let first = try await self.rpc("restMode.sync", afternoon)
                XCTAssertEqual(first["ok"] as? Bool, true)
                let cancelled = try await self.rpc("restMode.close", ["deviceToken": owner.token])
                XCTAssertEqual(cancelled["ok"] as? Bool, true)
                XCTAssertTrue(try JournalRead.restWindows(store: store, owner: owner).isEmpty)
                for window in [morning, afternoon] {
                    let result = try await self.rpc("restMode.sync", window)
                    XCTAssertEqual(result["ok"] as? Bool, true)
                }
                let raw = try XCTUnwrap(store.getThrowing(key))
                let stored = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])
                XCTAssertEqual(stored["priorClosedMs"] as? [Int], [ms(9), ms(10)])
                XCTAssertThrowsError(try JournalRead.restWindow(raw, owner: owner))
                for op in ["restMode.sync", "restMode.close", "restMode.latest"] {
                    let forged = try await self.rpc(op, stored)
                    XCTAssertEqual(forged["error"] as? String, "invalidArguments")
                    var wrongOwner = afternoon
                    wrongOwner["deviceToken"] = other.token
                    let foreign = try await self.rpc(op, wrongOwner)
                    XCTAssertEqual(foreign["error"] as? String, "invalidArguments")
                }
                XCTAssertEqual(try store.getThrowing(key), raw)

                try await store.reKeyDeviceData(from: self.device, to: "other")
                XCTAssertNil(try store.getThrowing(key))
                ShadowSession.setDevices(activeDeviceId: "other", registeredWhoopIds: nil)
                let closed = try await self.rpc("restMode.close", ["deviceToken": other.token])
                XCTAssertEqual(closed["ok"] as? Bool, true)
                let restored = try await self.rpc("restMode.latest", ["deviceToken": other.token])
                XCTAssertEqual(restored["deviceToken"] as? String, other.token)
                XCTAssertEqual(restored["activatedAtEpochMs"] as? Int, ms(9))
                XCTAssertEqual(restored["expiresAtEpochMs"] as? Int, ms(10))
                XCTAssertNil(restored["priorClosedMs"])

                var again = afternoon
                again["deviceToken"] = other.token
                let saved = try await self.rpc("restMode.sync", again)
                XCTAssertEqual(saved["ok"] as? Bool, true)
                XCTAssertTrue(try XCTUnwrap(store.getThrowing(moved)).contains("priorClosedMs"))
                try await store.deleteAllData(deviceId: "other")
                XCTAssertNil(try store.getThrowing(moved))
                XCTAssertTrue(try JournalRead.restWindows(store: store, owner: other).isEmpty)
                XCTAssertTrue(try JournalRead.restWindows(store: store, owner: owner).isEmpty)
            }
        }
    }

    func testRestModeInvalidPrecedingIntervalRefusesCancellation() async throws {
        try await withSession { store, _ in
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let key = owner.prefix(.restMode) + date
            let open = #"{"version":1,"deviceToken":"\#(owner.token)","startDay":"\#(date)","activatedAtEpochMs":3000"#
            for suffix in ["null", "[]", "[1]", "[1,2,3]", "[0,2]", "[2,2]", "[2,1]", "[1.0,2]", "[1,3e3]",
                           "[1,3001]", "[1,253402300800000]", #"[1,2],"priorClosedMs":[1,2]"#,
                           #"[1,2],"endDay":"2025-01-02","expiresAtEpochMs":4000"#] {
                let raw = open + #","priorClosedMs":"# + suffix + "}"
                try store.setThrowing(key, value: raw)
                XCTAssertThrowsError(try JournalRead.restWindows(store: store, owner: owner))
                let rejected = try await rpc("restMode.close", ["deviceToken": owner.token])
                XCTAssertEqual(rejected["error"] as? String, "storeFailed")
                XCTAssertEqual(try store.getThrowing(key), raw)
            }
        }
    }

    func testDisableAfterClockRollbackAndFutureReplay() async throws {
        try await withSession { store, _ in
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let today = StoreReader.localDayKey(Date()), future = StoreReader.localDayKey(Date().addingTimeInterval(172800))
            let now = Int(Date().timeIntervalSince1970 * 1000) - 10
            let args = ["deviceToken": owner.token]
            let active: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": today, "activatedAtEpochMs": now]
            var skew = active
            skew["startDay"] = future
            skew["activatedAtEpochMs"] = now + 172800000
            for closed in [false, true] {
                if closed { skew["endDay"] = future; skew["expiresAtEpochMs"] = now + 172810000 }
                for record in [skew, active, skew] {
                    let result = try await rpc("restMode.sync", record)
                    XCTAssertEqual(result["ok"] as? Bool, true)
                }
                var sameDayFuture = skew
                sameDayFuture["startDay"] = today
                let pending = try await rpc("restMode.sync", sameDayFuture)
                XCTAssertEqual(pending["ok"] as? Bool, true)
                let latest = try await rpc("restMode.latest", args)
                XCTAssertEqual(latest["startDay"] as? String, today)
                XCTAssertEqual(latest["activatedAtEpochMs"] as? Int, now)
                let disabled = try await rpc("restMode.close", args)
                XCTAssertEqual(disabled["ok"] as? Bool, true)
                let policy = try JournalRead.exclusions(store: store, deviceId: device, feverDays: [])
                XCTAssertTrue(policy.isExcluded(day: today))
                XCTAssertFalse(policy.isExcluded(day: future))
                let retained = try JournalRead.restWindows(store: store, owner: owner)
                XCTAssertEqual(retained.count, 1)
                XCTAssertEqual(retained.first?.endDay, today)
            }
        }
    }

    func testCanonicalWakeTargetInMergedAndMixedWakeDay() async throws {
        for mixed in [false, true] {
            try await withSession { store, _ in
                let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
                let a = fragment(start, start + 3600, light: 60)
                let b = fragment(start + 5400, start + 9000, light: 60)
                let nap = CachedSleepSession(startTs: start + 14400, endTs: start + 15000, efficiency: nil,
                                             restingHr: nil, avgHrv: nil, stagesJSON: mixed ? #"{"asleep":10}"# : #"{"light":10}"#,
                                             userEdited: mixed)
                _ = try await store.upsertSleepSessions([a, b], deviceId: device)
                _ = try await store.upsertSleepSessions([nap], deviceId: mixed ? device + "-noop" : device)
                let ids = [a, b].compactMap(SleepNightOverrides.sessionId)
                let merge = try await rpc("sleep.mergeSplit", ["sessionIds": ids])
                XCTAssertEqual(merge["ok"] as? Bool, true)
                let row = DailyMetric(day: date, totalSleepMin: 120, efficiency: nil, deepMin: nil, remMin: nil,
                                      lightMin: nil, disturbances: 0, restingHr: nil, avgHrv: nil, recovery: nil, strain: nil, exerciseCount: 0)
                _ = try await store.upsertDailyMetrics([row], deviceId: device)
                _ = try await store.insert(Streams(hr: [HRSample(ts: b.endTs, bpm: 60)]), deviceId: device, clock: .strapClockRaw)
                let reader = try XCTUnwrap(ShadowSession.reader)
                let now = Date(timeIntervalSince1970: Double(nap.endTs + 1800))
                let before = await CoreRead.day(date, reader: reader, now: now)
                let target = try XCTUnwrap(before?.wakeTarget)
                XCTAssertEqual(target.sessionId, ids[1])
                XCTAssertEqual(target.endTs, b.endTs)
                XCTAssertEqual(before?.sleepSettled, false)
                let result = try await rpc("sleep.confirmWake", ["sessionId": target.sessionId, "endEpochMs": target.endTs * 1000])
                XCTAssertEqual(result["ok"] as? Bool, true)
                let after = await CoreRead.day(date, reader: reader, now: now)
                XCTAssertEqual(after?.sleepSettled, true)
            }
        }
    }

    private func importJournalFixture(into store: WhoopStore, folder: URL) async throws {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try """
        Cycle start time,Cycle end time,Cycle timezone,Wake onset,Heart rate variability (ms)
        2026-12-20 22:00:00,2026-12-21 21:00:00,UTC+08:00,2026-12-21 06:00:00,91
        2026-12-21 21:00:00,,UTC+08:00,,
        2026-12-21 22:00:00,2026-12-22 22:00:00,UTC+08:00,2026-12-22 06:00:00,76
        """.write(to: folder.appendingPathComponent("physiological_cycles.csv"), atomically: true, encoding: .utf8)
        try """
        Cycle start time,Cycle timezone,Question text,Answered yes,Notes
        2026-12-20 22:00:00,UTC+08:00,Outside,Yes,
        2026-12-21 20:00:00,UTC+08:00,Unmatched,Yes,Evening
        2026-12-21 21:00:00,UTC+08:00,Start only,No,
        2026-12-21 22:00:00,UTC+08:00,Imported,Yes,
        2026-12-21 22:00:00,UTC+08:00,Both,Yes,
        2026-12-22 01:00:00,UTC+08:00,After midnight,Yes,
        """.write(to: folder.appendingPathComponent("journal_entries.csv"), atomically: true, encoding: .utf8)
        _ = try await WhoopImporter.importExport(url: folder, into: store, deviceId: "my-whoop")
    }

    func testImportedStartDatesCannotClaimThePrecedingMorning() async throws {
        try await withSession { store, path in
            let root = URL(fileURLWithPath: path).deletingLastPathComponent()
            let folder = root.appendingPathComponent("export")
            let monday = try XCTUnwrap(PkLocalDate(iso: "2026-12-21"))
            let tuesday = monday.plusDays(1)
            let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
            func check(_ reader: StoreReader) async throws {
                let ordinary = try await JournalRead.entriesThrowing(reader: reader, from: "2026-12-20",
                    to: tuesday.description, aliases: [:], aliasOrder: [:])
                XCTAssertEqual(ordinary.first { $0.question == "Unmatched" }?.day, monday.description)
                XCTAssertEqual(ordinary.first { $0.question == "Unmatched" }?.notes, "Evening")
                XCTAssertEqual(ordinary.first { $0.question == "Start only" }?.day, monday.description)
                XCTAssertEqual(ordinary.first { $0.question == "Imported" }?.day, tuesday.description)
                XCTAssertEqual(ordinary.first { $0.question == "After midnight" }?.day, tuesday.description)
                let impact = try await JournalRead.impactEntries(reader: reader, from: "2026-12-20",
                    to: tuesday.description, aliases: [:], aliasOrder: [:])
                var series = Dictionary(uniqueKeysWithValues: (1...10).map { (monday.plusDays(-Int64($0)), 60.0) })
                series[monday] = 91
                for question in ["Unmatched", "Start only", "Imported", "After midnight"] {
                    let answers = try impact.filter { $0.question == question }.map { answer in
                        JournalBehaviorRow(date: try XCTUnwrap(PkLocalDate(iso: answer.day)),
                                           canonical: question, answeredYes: answer.answeredYes)
                    }
                    XCTAssertEqual(answers.map(\.date), [monday], question)
                    func pairs(_ readings: [PkLocalDate: Double]) throws -> [JournalImpactEngine.ObservationPoint] {
                        try JournalImpactEngine.extractObservations(outcomeSeries: readings, journalRows: answers,
                            canonical: question, outcome: "HRV", lagDays: 1).observations
                    }
                    XCTAssertTrue(try pairs(series).isEmpty, question)
                    let measured = try pairs(series.merging([tuesday: 76]) { _, new in new })
                    XCTAssertEqual(measured.map(\.outcomeDate), [tuesday], question)
                    XCTAssertEqual(measured.map(\.rawValue), [76], question)
                    XCTAssertEqual(measured.map(\.answeredYes), [question != "Start only"], question)
                }
            }
            try await importJournalFixture(into: store, folder: folder)
            try await check(reader)
            try await importJournalFixture(into: store, folder: folder)
            try await check(reader)

            // iOS imports through a prepared database before publishing to the active store.
            let scratch = root.appendingPathComponent("prepared.sqlite")
            let prepared = try await WhoopStore(path: scratch.path)
            do {
                try await importJournalFixture(into: prepared, folder: folder)
                try prepared.close()
            } catch {
                try? prepared.close()
                throw error
            }
            let destination = try await WhoopStore(path: root.appendingPathComponent("destination.sqlite").path)
            defer { try? destination.close() }
            _ = try await destination.mergePreparedImportDatabase(at: scratch)
            let replay = try await destination.mergePreparedImportDatabase(at: scratch)
            XCTAssertEqual(replay, 0)
            try await check(StoreReader(store: destination, activeDeviceId: "my-whoop", registeredWhoopIds: []))
        }
    }

    func testImpactDaysResolveImportedWakeKeysBeforeNativeOverrides() async throws {
        try await withSession { store, path in
            let monday = "2026-12-21", tuesday = "2026-12-22"
            let folder = URL(fileURLWithPath: path).deletingLastPathComponent().appendingPathComponent("export")
            try await importJournalFixture(into: store, folder: folder)
            _ = try await store.upsertJournal([
                JournalEntry(day: tuesday, question: "Legacy", answeredYes: true, notes: nil)
            ], deviceId: "my-whoop")
            _ = try await store.upsertJournal([
                JournalEntry(day: monday, question: "Both", answeredYes: false, notes: nil),
                JournalEntry(day: tuesday, question: "Both", answeredYes: true, notes: nil)
            ], deviceId: JournalRead.nativeSource)

            let range = ["from": monday, "to": tuesday]
            let impact = try await rpc("journal.impactDays", range)
            let entries = try XCTUnwrap(impact["entries"] as? [[String: Any]])
            XCTAssertEqual(entries.count, 6)
            XCTAssertFalse(entries.contains { $0["question"] as? String == "Legacy" || $0["question"] as? String == "Outside" })
            XCTAssertEqual(entries.first { $0["question"] as? String == "Imported" }?["day"] as? String, monday)
            let both = entries.filter { $0["question"] as? String == "Both" }
            XCTAssertEqual(both.first { $0["day"] as? String == monday }?["answeredYes"] as? Bool, false)
            XCTAssertEqual(both.first { $0["day"] as? String == tuesday }?["answeredYes"] as? Bool, true)
            let journal = try await rpc("journal.day", range)
            let raw = try XCTUnwrap(journal["entries"] as? [[String: Any]])
            XCTAssertEqual(raw.first { $0["question"] as? String == "Legacy" }?["day"] as? String, tuesday)
            XCTAssertEqual(raw.first { $0["question"] as? String == "Imported" }?["day"] as? String, tuesday)
        }
    }

    func testJournalAtomicDefaultsAndReadFailure() async throws {
        try await withSession { store, path in
            let day = date, source = JournalRead.nativeSource
            let rows = [JournalEntry(day: day, question: "boolean", answeredYes: false, notes: nil, numericValue: nil),
                        JournalEntry(day: day, question: "numeric", answeredYes: true, notes: nil, numericValue: 3)]
            _ = try await store.upsertJournal(rows, deviceId: source)
            for row in rows {
                let result = try await rpc("journal.insertIfAbsent", ["source": source, "day": day,
                    "question": row.question, "answeredYes": true])
                XCTAssertEqual(result["inserted"] as? Bool, false)
            }
            let imported = JournalEntry(day: day, question: " Synthetic  duration ", answeredYes: true, notes: nil, numericValue: 3.5)
            _ = try await store.upsertJournal([imported], deviceId: "my-whoop")
            let aliases = #"[{"canonical":"Duration logged","kind":{"bool":{}},"group":"other","sortIndex":0,"hidden":false,"custom":false,"aliases":["Synthetic duration"]}]"#
            for question in ["synthetic duration", "Duration logged"] {
                let answer = try await rpc("journal.insertIfAbsent", ["source": source, "day": day, "question": question,
                                                                      "answeredYes": false, "expectedOwner": device, "journalCatalog": aliases])
                XCTAssertEqual(answer["inserted"] as? Bool, false)
            }
            let merged = try await rpc("journal.day", ["day": day])
            XCTAssertEqual((merged["entries"] as? [[String: Any]])?.first { $0["question"] as? String == imported.question }?["numericValue"] as? Double, 3.5)
            let stored = try await store.journalEntries(deviceId: source, from: day, to: day)
            XCTAssertEqual(stored.sorted { $0.question < $1.question }, rows)
            let mismatch = try await rpc("journal.insertIfAbsent", ["expectedOwner": "other", "source": source, "day": day,
                                                                    "question": "different", "answeredYes": true])
            XCTAssertEqual(mismatch["error"] as? String, "ownerChanged")
            let inserted = try await withThrowingTaskGroup(of: Bool.self) { group in
                for i in 0..<12 {
                    group.addTask { try await store.insertDefaultIfAbsent(deviceId: source, day: day,
                                                                          question: "race", answeredYes: i.isMultiple(of: 2)) }
                }
                var count = 0
                for try await result in group where result { count += 1 }
                return count
            }
            XCTAssertEqual(inserted, 1)
            _ = try await mutateStoppedSession(path: path) { db in try db.execute(sql: "DROP TABLE journal") }
            let read = try await rpc("journal.day", ["day": day])
            XCTAssertEqual(read["error"] as? String, "journalReadFailed")
            let write = try await rpc("journal.insertIfAbsent", ["source": source, "day": day,
                "question": "race", "answeredYes": true])
            XCTAssertEqual(write["error"] as? String, "journalWriteFailed")
        }
    }

    func testAtomicActivityOwnership() async throws {
        try await withSession { initialStore, path in
            var store = initialStore
            let start = Int(Date().timeIntervalSince1970) - 7200, end = start + 1800
            let candidate = ActivityCandidateRow(deviceId: device, track: "walk", startTs: start, endTs: end,
                ruleVersion: "fixture", avgBpm: 110, peakBpm: 130, load: 1, cadence: 100, locomotionShare: 1, kinds: ["walk"])
            try await store.replaceActivityCandidates(deviceId: device, from: start, to: end, rows: [candidate])
            let list = try await rpc("activity.list")
            let id = try XCTUnwrap((list["inbox"] as? [[String: Any]])?.first?["id"] as? String)
            let confirm: [String: Any] = ["id": id, "answer": "walk", "origin": "inbox"]
            let undo: [String: Any] = ["track": "walk", "start": start, "end": end]
            let foreign = WorkoutRow(startTs: start, endTs: end, sport: "Walking", source: "manual",
                durationS: 1800, energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil,
                zonesJSON: nil, notes: nil, steps: nil)
            _ = try await store.upsertWorkouts([foreign], deviceId: device)
            let collision = try await rpc("activity.answer", confirm)
            XCTAssertEqual(collision["error"] as? String, "workoutKeyConflict")
            let answers = try await store.activitySuggestionAnswers(from: start, to: end)
            XCTAssertTrue(answers.isEmpty)
            store = try await mutateStoppedSession(path: path) { db in try db.execute(sql: "DELETE FROM workout") }
            for _ in 0..<2 {
                let saved = try await rpc("activity.answer", confirm)
                XCTAssertEqual(saved["ok"] as? Bool, true)
            }
            for change in ["everyday", "dismiss"] {
                let rejected = try await rpc("activity.answer", ["id": id, "answer": change, "origin": "inbox"])
                XCTAssertFalse(rejected["ok"] as? Bool == true)
                let retained = try await store.activitySuggestionAnswers(from: start, to: end)
                XCTAssertEqual(retained.first?.workout?.sport, "Walking")
            }
            let owned = try await rpc("activity.undo", undo)
            XCTAssertEqual(owned["ok"] as? Bool, true)
            let recreated = try await rpc("activity.answer", confirm)
            XCTAssertEqual(recreated["ok"] as? Bool, true)
            _ = try await store.upsertWorkouts([foreign], deviceId: device)
            let replaced = try await rpc("activity.undo", undo)
            XCTAssertEqual(replaced["ok"] as? Bool, false)
            let survivor = try await store.workouts(deviceId: device, from: start, to: end, limit: 5).first?.source
            XCTAssertEqual(survivor, "manual")
        }
    }

    func testAnsweredActivitySurvivesShiftAndUndo() async throws {
        try await withSession { store, _ in
            let start = Int(Date().timeIntervalSince1970) - 7200
            var candidate = ActivityCandidateRow(deviceId: device, track: "walk", startTs: start, endTs: start + 1800,
                                                 ruleVersion: "fixture", avgBpm: 110, peakBpm: 130, load: 1,
                                                 cadence: 100, locomotionShare: 1, kinds: ["walk"])
            func replace(_ row: ActivityCandidateRow) async throws {
                try await store.replaceActivityCandidates(deviceId: device, from: start - 300, to: start + 3600, rows: [row])
            }
            func item() async throws -> [String: Any] {
                let list = try await rpc("activity.list")
                return try XCTUnwrap((list["inbox"] as? [[String: Any]])?.first)
            }
            try await replace(candidate)
            let open = try await item()
            XCTAssertEqual(open["state"] as? String, "open")
            let id = try XCTUnwrap(open["id"] as? String)
            let answer = try await rpc("activity.answer", ["id": id, "answer": "everyday", "origin": "inbox"])
            XCTAssertEqual(answer["ok"] as? Bool, true)
            candidate.startTs += 120
            candidate.endTs -= 120
            try await replace(candidate)
            let shifted = try await item()
            XCTAssertEqual(shifted["start"] as? Int, candidate.startTs)
            XCTAssertEqual(shifted["state"] as? String, "everyday")
            let undo = try await rpc("activity.undo", ["track": "walk", "start": candidate.startTs, "end": candidate.endTs])
            XCTAssertEqual(undo["ok"] as? Bool, true)
            let reopened = try await item()
            XCTAssertEqual(reopened["state"] as? String, "open")
        }
    }

    /// End-to-end Sample `"my-whoop"` night delete, cold reopen on the same SQLite file under pinned sample clock,
    /// combined `biohack.undoList`, proof-gated `dailyMetric`/`metricSeries` clearing, unrelated-day isolation, and targeted Undo restoration.
    func testSampleNightDeleteClearsStaleImportedDailyMetricSurvivesReopenAndRestoresOnUndo() async throws {
        let sampleNowSec: Int64 = 1_797_944_400 // Tue 22 Dec 2026, 21:00 AWST
        let sampleNowMs: Int64 = sampleNowSec * 1_000
        let sampleDate = Date(timeIntervalSince1970: Double(sampleNowSec))
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("sample_night_undo")
        let whoopPath = dir.appendingPathComponent("whoop_store.sqlite").path
        let journalPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer {
            ShadowSession.stop()
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }

        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop", sampleNowMs: sampleNowMs), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])

        var repoRoot = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { repoRoot.deleteLastPathComponent() }
        let sampleJSON = try String(contentsOf: repoRoot.appendingPathComponent("spec/sample-person.json"), encoding: .utf8)
        let seedRes = try await CoreV3TestSupport.call("core.seedSample", [
            "json": sampleJSON,
            "dbPath": journalPath,
            "clock": "file",
            "nowEpochSec": sampleNowSec,
            "zone": CoreV3TestSupport.perthZone,
        ])
        XCTAssertNil(seedRes["error"], "\(seedRes)")

        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let reader = try XCTUnwrap(ShadowSession.reader)
        let unrelatedBeforeRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-19", to: "2026-12-19")
        let unrelatedBefore = try XCTUnwrap(unrelatedBeforeRows.first)
        XCTAssertNotNil(unrelatedBefore.totalSleepMin)

        let rawDayBefore = await CoreRead.day("2026-12-22", reader: reader, now: sampleDate)
        let dayBefore = try XCTUnwrap(rawDayBefore)
        XCTAssertEqual(dayBefore.sleepMinutes, 460.0)
        XCTAssertEqual(try XCTUnwrap(dayBefore.efficiency), 460.0 / 507.0, accuracy: 1e-6)
        let nightRef = try XCTUnwrap(dayBefore.nightRef)
        XCTAssertEqual(nightRef.ownerId, "my-whoop")
        XCTAssertEqual(nightRef.logicalDay, "2026-12-22")

        // Create two unrelated Undo operations (one in the dose journal, one in the strap store) to verify targeted Undo preserves both.
        let extraDose = try DoseEvent("extra-dose-1", "caffeine", "Caffeine", 50, sampleNowSec - 1_800, 5.5)
        let doseWrite = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": sampleNowSec - 120,
            "op": "logDose",
            "payloadJson": try BiohackJsonCodec.encodeDose(extraDose),
        ])
        XCTAssertEqual(doseWrite["changed"] as? Bool, true)

        _ = try await store.saveCustomFood(CustomFood(
            id: "own:sample-bar", name: "Sample Bar", per100g: ["energy_kcal": 410], origin: .own, createdAt: 1, updatedAt: 1
        ))
        let deletedFoodTap = try await store.deleteCustomFood(id: "own:sample-bar", nowMs: sampleNowMs - 60_000)
        let foodTap = try XCTUnwrap(deletedFoodTap)

        // Delete the 2026-12-22 night through the production `write.sleepMutation` `deleteByRef` path (`CoreWrite.swift:468`).
        let nightRefJSON = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(nightRef).utf8)))
        let deleteOut = try await rpc("write.sleepMutation", ["action": "deleteByRef", "nightRef": nightRefJSON])
        XCTAssertEqual(deleteOut["changed"] as? Bool, true)
        let nightUndoId = try XCTUnwrap(deleteOut["undoId"] as? String)
        XCTAssertTrue(nightUndoId.hasPrefix("strap:"))

        // BEFORE Undo & BEFORE restart: `sleepSession` is gone, `my-whoop` `2026-12-22` sleep summary columns are cleared,
        // non-sleep fields (`recovery`, `strain`, `avgHrv`) stay intact, and unrelated day `2026-12-19` is untouched.
        let clearedRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let clearedRow = try XCTUnwrap(clearedRows.first)
        XCTAssertNil(clearedRow.totalSleepMin)
        XCTAssertNil(clearedRow.efficiency)
        XCTAssertNil(clearedRow.deepMin)
        XCTAssertNil(clearedRow.remMin)
        XCTAssertNil(clearedRow.lightMin)
        XCTAssertEqual(clearedRow.recovery, 82.0)
        XCTAssertEqual(clearedRow.avgHrv, 91.0)
        XCTAssertNotNil(clearedRow.strain)

        let clearedSleepSeries = try await store.metricSeries(deviceId: "my-whoop", key: "sleep_total_min", from: "2026-12-22", to: "2026-12-22")
        XCTAssertEqual(clearedSleepSeries, [])
        let unrelatedAfterDeleteRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-19", to: "2026-12-19")
        let unrelatedAfterDelete = try XCTUnwrap(unrelatedAfterDeleteRows.first)
        XCTAssertEqual(unrelatedAfterDelete, unrelatedBefore)

        let rawDayAfterDelete = await CoreRead.day("2026-12-22", reader: reader, now: sampleDate)
        let dayAfterDelete = try XCTUnwrap(rawDayAfterDelete)
        XCTAssertNil(dayAfterDelete.sleepMinutes)
        XCTAssertNil(dayAfterDelete.efficiency)
        XCTAssertNil(dayAfterDelete.rest)

        let combinedBeforeRestart = try await CoreV3TestSupport.call("biohack.undoList", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        let opsBeforeRestart = try XCTUnwrap(combinedBeforeRestart["operations"] as? [[String: Any]])
        XCTAssertEqual(opsBeforeRestart.count, 3)
        XCTAssertEqual(opsBeforeRestart.first?["id"] as? String, nightUndoId)
        XCTAssertEqual(opsBeforeRestart.first?["kind"] as? String, "night.deleted")
        XCTAssertEqual(opsBeforeRestart.first?["name"] as? String, "Night, Tue 22 Dec")
        XCTAssertEqual((opsBeforeRestart.first?["madeAtMs"] as? NSNumber)?.int64Value, sampleNowMs)
        XCTAssertEqual((opsBeforeRestart.first?["endsAtMs"] as? NSNumber)?.int64Value, sampleNowMs + UndoTap.windowMs)

        // Simulate cold restart (`gate-keep` / `-GATE_RESUME`) on the SAME SQLite file without reseeding.
        let inodeBefore = (try FileManager.default.attributesOfItem(atPath: whoopPath)[.systemFileNumber] as? NSNumber)?.uint64Value
        ShadowSession.stop()
        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop", sampleNowMs: sampleNowMs), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        let inodeAfter = (try FileManager.default.attributesOfItem(atPath: whoopPath)[.systemFileNumber] as? NSNumber)?.uint64Value
        XCTAssertEqual(inodeAfter, inodeBefore)

        let reopenedStore = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let reopenedReader = try XCTUnwrap(ShadowSession.reader)
        let undoCopyCount = try Self.readSQLiteSnapshot(at: whoopPath) { db in
            try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM undoCopy") ?? 0
        }
        XCTAssertGreaterThan(undoCopyCount, 0)

        let rawDayAcrossRestart = await CoreRead.day("2026-12-22", reader: reopenedReader, now: sampleDate)
        let dayAcrossRestart = try XCTUnwrap(rawDayAcrossRestart)
        XCTAssertNil(dayAcrossRestart.sleepMinutes)
        XCTAssertNil(dayAcrossRestart.efficiency)

        let combinedAfterRestart = try await CoreV3TestSupport.call("biohack.undoList", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        let opsAfterRestart = try XCTUnwrap(combinedAfterRestart["operations"] as? [[String: Any]])
        XCTAssertEqual(opsAfterRestart.map { $0["id"] as? String }, opsBeforeRestart.map { $0["id"] as? String })

        // Targeted Undo restores the deleted night and `"my-whoop"` `dailyMetric` / `metricSeries` while keeping unrelated Undos.
        let undoRes = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(undoRes["answer"] as? String, "done")
        XCTAssertEqual(undoRes["day"] as? String, "2026-12-22")

        let restoredSessions = try await reopenedStore.sleepSessions(
            deviceId: "my-whoop", from: nightRef.startTs - 60, to: nightRef.endTs + 60, limit: 10
        )
        XCTAssertEqual(restoredSessions.count, 1)
        XCTAssertEqual(restoredSessions.first?.startTs, nightRef.startTs)
        XCTAssertEqual(restoredSessions.first?.endTs, nightRef.endTs)

        let restoredDailyRows = try await reopenedStore.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let restoredDaily = try XCTUnwrap(restoredDailyRows.first)
        XCTAssertEqual(restoredDaily.totalSleepMin, 460.0)
        XCTAssertEqual(try XCTUnwrap(restoredDaily.efficiency), 460.0 / 507.0, accuracy: 1e-6)
        XCTAssertEqual(restoredDaily.recovery, 82.0)

        let rawDayRestored = await CoreRead.day("2026-12-22", reader: reopenedReader, now: sampleDate)
        let dayRestored = try XCTUnwrap(rawDayRestored)
        XCTAssertEqual(dayRestored.sleepMinutes, 460.0)
        XCTAssertEqual(try XCTUnwrap(dayRestored.efficiency), 460.0 / 507.0, accuracy: 1e-6)

        let combinedAfterUndo = try await CoreV3TestSupport.call("biohack.undoList", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        let remainingIds = try XCTUnwrap(combinedAfterUndo["operations"] as? [[String: Any]]).compactMap { $0["id"] as? String }
        XCTAssertEqual(remainingIds.count, 2)
        XCTAssertTrue(remainingIds.contains(foodTap.id))
        XCTAssertFalse(remainingIds.contains(nightUndoId))
    }

    /// Sibling sleep survival on the same `(source, logicalDay)` keeps imported `dailyMetric` totals intact, and a conflicting
    /// sleep added inside a deleted night's window triggers `changedSince` until undone first.
    func testSiblingSleepSessionSurvivalPreservesImportedDailyMetricAndConflictingNapBlocksUndo() async throws {
        let sampleNowMs: Int64 = 1_797_944_400_000
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("sibling_night_undo")
        let whoopPath = dir.appendingPathComponent("whoop_store.sqlite").path
        defer {
            ShadowSession.stop()
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }

        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop", sampleNowMs: sampleNowMs), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

        let nightStart = 1_797_862_680, nightEnd = 1_797_893_100
        let napStart = 1_797_915_600, napEnd = 1_797_919_200
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: "2026-12-22", totalSleepMin: 460.0, efficiency: 0.9073, deepMin: 92.0, remMin: 110.0,
                        lightMin: 258.0, disturbances: 2, restingHr: 50, avgHrv: 91.0, recovery: 82.0, strain: 60.0, exerciseCount: 1),
        ], deviceId: "my-whoop")
        _ = try await store.upsertMetricSeries([
            MetricPoint(day: "2026-12-22", key: "sleep_total_min", value: 460.0),
            MetricPoint(day: "2026-12-22", key: "sleep_efficiency", value: 90.73),
        ], deviceId: "my-whoop")
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: nightStart, endTs: nightEnd, efficiency: 0.9073, restingHr: 50, avgHrv: 91.0,
                               stagesJSON: #"[{"end":\#(nightEnd),"stage":"light","start":\#(nightStart)}]"#, deviceId: "my-whoop"),
            CachedSleepSession(startTs: napStart, endTs: napEnd, efficiency: 1.0, restingHr: nil, avgHrv: nil,
                               stagesJSON: #"[{"end":\#(napEnd),"stage":"light","start":\#(napStart)}]"#, deviceId: "my-whoop"),
        ], deviceId: "my-whoop")

        // Delete the sibling nap: because the main night survives on `("my-whoop", "2026-12-22")`, `dailyMetric` stays intact.
        let napRef = NightRef(ownerId: "my-whoop", startTs: napStart, endTs: napEnd, originKind: "healthImport",
                              logicalDay: "2026-12-22", groupStartTs: napStart, groupEndTs: napEnd)
        let napDelete = try await rpc("write.sleepMutation", [
            "action": "deleteByRef",
            "nightRef": try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(napRef).utf8))),
        ])
        XCTAssertEqual(napDelete["changed"] as? Bool, true)
        let afterNapDeleteRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let afterNapDelete = try XCTUnwrap(afterNapDeleteRows.first)
        XCTAssertEqual(afterNapDelete.totalSleepMin, 460.0)
        XCTAssertEqual(afterNapDelete.efficiency, 0.9073)
        let seriesAfterNapDelete = try await store.metricSeries(deviceId: "my-whoop", key: "sleep_total_min", from: "2026-12-22", to: "2026-12-22")
        XCTAssertEqual(seriesAfterNapDelete.map(\.value), [460.0])

        // Now delete the surviving main night: zero sessions remain on `("my-whoop", "2026-12-22")`, so imported sleep summary clears.
        let nightRef = NightRef(ownerId: "my-whoop", startTs: nightStart, endTs: nightEnd, originKind: "healthImport",
                                logicalDay: "2026-12-22", groupStartTs: nightStart, groupEndTs: nightEnd)
        let nightDelete = try await rpc("write.sleepMutation", [
            "action": "deleteByRef",
            "nightRef": try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(nightRef).utf8))),
        ])
        let nightUndoId = try XCTUnwrap(nightDelete["undoId"] as? String)
        let afterBothDeletedRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let afterBothDeleted = try XCTUnwrap(afterBothDeletedRows.first)
        XCTAssertNil(afterBothDeleted.totalSleepMin)
        XCTAssertNil(afterBothDeleted.efficiency)

        // Add a conflicting nap inside the deleted main night's window: Undo of the main night must return `changedSince`.
        let conflictStart = nightStart + 3_600, conflictEnd = nightStart + 7_200
        let conflictUndoId = UndoTap.newId()
        try await CoreSleepActions.addNap(
            strapId: "my-whoop",
            start: conflictStart,
            end: conflictEnd,
            store: store,
            now: Int(sampleNowMs / 1_000),
            undoId: conflictUndoId
        )

        let blocked = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(blocked["answer"] as? String, "changedSince")
        let stillClearedRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let stillCleared = try XCTUnwrap(stillClearedRows.first)
        XCTAssertNil(stillCleared.totalSleepMin)

        // Undo the conflicting nap first, then Undo the main night: both succeed and restore the 460m summary atomically.
        let unblockedConflict = try await rpc("undo.run", [
            "operationId": conflictUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(unblockedConflict["answer"] as? String, "done")
        let restoredNight = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(restoredNight["answer"] as? String, "done")
        let restoredMetricRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let restoredMetric = try XCTUnwrap(restoredMetricRows.first)
        XCTAssertEqual(restoredMetric.totalSleepMin, 460.0)
        XCTAssertEqual(restoredMetric.efficiency, 0.9073)
    }

    /// Updating non-sleep imported fields (such as `recovery` 82 -> 83 or clearing `restingHr` to `NULL` while `steps` is `NULL`)
    /// after deleting a night does not block Undo and is never overwritten when Undo restores the cleared sleep columns.
    func testSameDayImportedRecoveryAndNullsSurviveNightUndo() async throws {
        let sampleNowMs: Int64 = 1_797_944_400_000
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("same_day_recovery_undo")
        let whoopPath = dir.appendingPathComponent("whoop_store.sqlite").path
        defer {
            ShadowSession.stop()
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }

        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop", sampleNowMs: sampleNowMs), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        var store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

        let nightStart = 1_797_862_680, nightEnd = 1_797_893_100
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: "2026-12-22", totalSleepMin: 460.0, efficiency: 0.9073, deepMin: 92.0, remMin: 110.0,
                        lightMin: 258.0, disturbances: nil, restingHr: 50, avgHrv: 91.0, recovery: 82.0, strain: 60.0,
                        exerciseCount: 1, steps: nil),
        ], deviceId: "my-whoop")
        _ = try await store.upsertMetricSeries([
            MetricPoint(day: "2026-12-22", key: "sleep_total_min", value: 460.0),
            MetricPoint(day: "2026-12-22", key: "sleep_efficiency", value: 90.73),
            MetricPoint(day: "2026-12-22", key: "recovery", value: 82.0),
            MetricPoint(day: "2026-12-22", key: "rhr", value: 50.0),
        ], deviceId: "my-whoop")
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: nightStart, endTs: nightEnd, efficiency: 0.9073, restingHr: 50, avgHrv: 91.0,
                               stagesJSON: #"[{"end":\#(nightEnd),"stage":"light","start":\#(nightStart)}]"#, deviceId: "my-whoop"),
        ], deviceId: "my-whoop")

        let nightRef = NightRef(ownerId: "my-whoop", startTs: nightStart, endTs: nightEnd, originKind: "healthImport",
                                logicalDay: "2026-12-22", groupStartTs: nightStart, groupEndTs: nightEnd)
        let deleted = try await rpc("write.sleepMutation", [
            "action": "deleteByRef",
            "nightRef": try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(nightRef).utf8))),
        ])
        let nightUndoId = try XCTUnwrap(deleted["undoId"] as? String)

        // Verify `undoCopy` recorded ONLY the 5 non-null sleep columns (never `recovery`, `restingHr`, `steps`, or `disturbances`)
        // as a non-figure (`isFigure == 0`) copy.
        let capturedDailyBefore = try Self.readSQLiteSnapshot(at: whoopPath) { db -> [String: String] in
            let row = try XCTUnwrap(try Row.fetchOne(
                db,
                sql: "SELECT before, isFigure FROM undoCopy WHERE tapId = ? AND tableName = 'dailyMetric'",
                arguments: [nightUndoId]
            ))
            XCTAssertEqual(row["isFigure"] as Int, 0)
            let beforeText: String = try XCTUnwrap(row["before"])
            return try JSONDecoder().decode([String: String].self, from: Data(beforeText.utf8))
        }
        XCTAssertEqual(
            Set(capturedDailyBefore.keys),
            ["totalSleepMin", "efficiency", "deepMin", "remMin", "lightMin"]
        )

        // Update same-day imported `recovery` from 82 to 83, clear `restingHr` to `NULL` (keeping `steps` `NULL`),
        // and update non-sleep `metricSeries` rows without adding any sleep session.
        store = try await mutateStoppedSession(
            path: whoopPath,
            deviceId: "my-whoop",
            sampleNowMs: sampleNowMs,
            registeredWhoopIds: ["my-whoop"]
        ) { db in
            try db.execute(
                sql: "UPDATE dailyMetric SET recovery = 83.0, restingHr = NULL WHERE deviceId = 'my-whoop' AND day = '2026-12-22'"
            )
            try db.execute(
                sql: "UPDATE metricSeries SET value = 83.0 WHERE deviceId = 'my-whoop' AND day = '2026-12-22' AND key = 'recovery'"
            )
            try db.execute(
                sql: "DELETE FROM metricSeries WHERE deviceId = 'my-whoop' AND day = '2026-12-22' AND key = 'rhr'"
            )
            try db.execute(
                sql: "INSERT INTO metricSeries (deviceId, day, key, value) VALUES ('my-whoop', '2026-12-22', 'steps', 6400.0)"
            )
        }

        let undoOut = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(undoOut["answer"] as? String, "done")
        XCTAssertEqual(undoOut["day"] as? String, "2026-12-22")

        let restoredSessions = try await store.sleepSessions(deviceId: "my-whoop", from: nightStart - 60, to: nightEnd + 60, limit: 10)
        XCTAssertEqual(restoredSessions.map(\.startTs), [nightStart])

        let restoredMetricRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let restoredMetric = try XCTUnwrap(restoredMetricRows.first)
        XCTAssertEqual(restoredMetric.totalSleepMin, 460.0)
        XCTAssertEqual(restoredMetric.efficiency, 0.9073)
        XCTAssertEqual(restoredMetric.deepMin, 92.0)
        XCTAssertEqual(restoredMetric.remMin, 110.0)
        XCTAssertEqual(restoredMetric.lightMin, 258.0)
        XCTAssertNil(restoredMetric.disturbances)
        XCTAssertEqual(restoredMetric.recovery, 83.0)
        XCTAssertNil(restoredMetric.restingHr)
        XCTAssertNil(restoredMetric.steps)

        let restoredSleepSeries = try await store.metricSeries(deviceId: "my-whoop", key: "sleep_total_min", from: "2026-12-22", to: "2026-12-22")
        let preservedRecoverySeries = try await store.metricSeries(deviceId: "my-whoop", key: "recovery", from: "2026-12-22", to: "2026-12-22")
        let preservedDeletedRhr = try await store.metricSeries(deviceId: "my-whoop", key: "rhr", from: "2026-12-22", to: "2026-12-22")
        let preservedStepsSeries = try await store.metricSeries(deviceId: "my-whoop", key: "steps", from: "2026-12-22", to: "2026-12-22")
        XCTAssertEqual(restoredSleepSeries.map(\.value), [460.0])
        XCTAssertEqual(preservedRecoverySeries.map(\.value), [83.0])
        XCTAssertEqual(preservedDeletedRhr, [])
        XCTAssertEqual(preservedStepsSeries.map(\.value), [6400.0])
    }

    /// Writing a newer imported sleep field on `dailyMetric` or a newer sleep key in `metricSeries` (or deleting the
    /// `dailyMetric` row) after a night delete causes Undo to return `changedSince` atomically without mutating any table.
    func testReplacedImportedSleepFieldOrSeriesBlocksUndoAtomically() async throws {
        let sampleNowMs: Int64 = 1_797_944_400_000
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("imported_conflict_undo")
        let whoopPath = dir.appendingPathComponent("whoop_store.sqlite").path
        defer {
            ShadowSession.stop()
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }

        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop", sampleNowMs: sampleNowMs), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        var store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

        let nightStart = 1_797_862_680, nightEnd = 1_797_893_100
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: "2026-12-22", totalSleepMin: 460.0, efficiency: 0.9073, deepMin: 92.0, remMin: 110.0,
                        lightMin: 258.0, disturbances: nil, restingHr: 50, avgHrv: 91.0, recovery: 82.0, strain: 60.0,
                        exerciseCount: 1),
        ], deviceId: "my-whoop")
        _ = try await store.upsertMetricSeries([
            MetricPoint(day: "2026-12-22", key: "sleep_total_min", value: 460.0),
        ], deviceId: "my-whoop")
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: nightStart, endTs: nightEnd, efficiency: 0.9073, restingHr: 50, avgHrv: 91.0,
                               stagesJSON: #"[{"end":\#(nightEnd),"stage":"light","start":\#(nightStart)}]"#, deviceId: "my-whoop"),
        ], deviceId: "my-whoop")

        let nightRef = NightRef(ownerId: "my-whoop", startTs: nightStart, endTs: nightEnd, originKind: "healthImport",
                                logicalDay: "2026-12-22", groupStartTs: nightStart, groupEndTs: nightEnd)
        let deleted = try await rpc("write.sleepMutation", [
            "action": "deleteByRef",
            "nightRef": try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(nightRef).utf8))),
        ])
        let nightUndoId = try XCTUnwrap(deleted["undoId"] as? String)

        // Case A: newer imported `totalSleepMin` written on `dailyMetric` after delete.
        store = try await mutateStoppedSession(
            path: whoopPath,
            deviceId: "my-whoop",
            sampleNowMs: sampleNowMs,
            registeredWhoopIds: ["my-whoop"]
        ) { db in
            try db.execute(sql: "UPDATE dailyMetric SET totalSleepMin = 485.0 WHERE deviceId = 'my-whoop' AND day = '2026-12-22'")
        }
        let blockedByDaily = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(blockedByDaily["answer"] as? String, "changedSince")
        let dailyAfterCaseARows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let dailyAfterCaseA = try XCTUnwrap(dailyAfterCaseARows.first)
        XCTAssertEqual(dailyAfterCaseA.totalSleepMin, 485.0)
        let sessionsAfterCaseA = try await store.sleepSessions(deviceId: "my-whoop", from: nightStart - 60, to: nightEnd + 60, limit: 10)
        XCTAssertEqual(sessionsAfterCaseA, [])

        // Case B: `dailyMetric` sleep columns remain NULL, but a newer `sleep_total_min` row was inserted in `metricSeries`.
        store = try await mutateStoppedSession(
            path: whoopPath,
            deviceId: "my-whoop",
            sampleNowMs: sampleNowMs,
            registeredWhoopIds: ["my-whoop"]
        ) { db in
            try db.execute(sql: "UPDATE dailyMetric SET totalSleepMin = NULL WHERE deviceId = 'my-whoop' AND day = '2026-12-22'")
            try db.execute(
                sql: "INSERT INTO metricSeries (deviceId, day, key, value) VALUES ('my-whoop', '2026-12-22', 'sleep_total_min', 490.0)"
            )
        }
        let blockedBySeries = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(blockedBySeries["answer"] as? String, "changedSince")
        let seriesAfterCaseB = try await store.metricSeries(deviceId: "my-whoop", key: "sleep_total_min", from: "2026-12-22", to: "2026-12-22")
        XCTAssertEqual(seriesAfterCaseB.map(\.value), [490.0])
        let dailyAfterCaseBRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let dailyAfterCaseB = try XCTUnwrap(dailyAfterCaseBRows.first)
        XCTAssertNil(dailyAfterCaseB.totalSleepMin)
        let sessionsAfterCaseB = try await store.sleepSessions(deviceId: "my-whoop", from: nightStart - 60, to: nightEnd + 60, limit: 10)
        XCTAssertEqual(sessionsAfterCaseB, [])

        // Case C: another sleep series key (`sleep_consistency`) that had not existed before the delete is newly imported.
        store = try await mutateStoppedSession(
            path: whoopPath,
            deviceId: "my-whoop",
            sampleNowMs: sampleNowMs,
            registeredWhoopIds: ["my-whoop"]
        ) { db in
            try db.execute(sql: "DELETE FROM metricSeries WHERE deviceId = 'my-whoop' AND day = '2026-12-22' AND key = 'sleep_total_min'")
            try db.execute(
                sql: "INSERT INTO metricSeries (deviceId, day, key, value) VALUES ('my-whoop', '2026-12-22', 'sleep_consistency', 88.0)"
            )
        }
        let blockedByNewKey = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(blockedByNewKey["answer"] as? String, "changedSince")
        let sessionsAfterCaseC = try await store.sleepSessions(deviceId: "my-whoop", from: nightStart - 60, to: nightEnd + 60, limit: 10)
        XCTAssertEqual(sessionsAfterCaseC, [])

        // Case D: the imported `dailyMetric` row itself was deleted after the night delete while cleared sleep columns need restoration.
        store = try await mutateStoppedSession(
            path: whoopPath,
            deviceId: "my-whoop",
            sampleNowMs: sampleNowMs,
            registeredWhoopIds: ["my-whoop"]
        ) { db in
            try db.execute(sql: "DELETE FROM metricSeries WHERE deviceId = 'my-whoop' AND day = '2026-12-22' AND key = 'sleep_consistency'")
            try db.execute(sql: "DELETE FROM dailyMetric WHERE deviceId = 'my-whoop' AND day = '2026-12-22'")
        }
        let blockedByMissingRow = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(blockedByMissingRow["answer"] as? String, "changedSince")
        let dailyAfterCaseD = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        XCTAssertEqual(dailyAfterCaseD, [])
        let sessionsAfterCaseD = try await store.sleepSessions(deviceId: "my-whoop", from: nightStart - 60, to: nightEnd + 60, limit: 10)
        XCTAssertEqual(sessionsAfterCaseD, [])
    }

    /// When a sibling session survives on `(owner, day)`, deleting a nap writes ZERO imported `dailyMetric`/`metricSeries`
    /// Undo copies and Undo leaves any subsequent imported summary updates completely untouched.
    func testSiblingNapDeleteWritesZeroImportedUndoCopiesAndLeavesUpdatedSummariesUntouched() async throws {
        let sampleNowMs: Int64 = 1_797_944_400_000
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("sibling_noop_undo")
        let whoopPath = dir.appendingPathComponent("whoop_store.sqlite").path
        defer {
            ShadowSession.stop()
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }

        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop", sampleNowMs: sampleNowMs), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        var store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

        let nightStart = 1_797_862_680, nightEnd = 1_797_893_100
        let napStart = 1_797_915_600, napEnd = 1_797_919_200
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: "2026-12-22", totalSleepMin: 460.0, efficiency: 0.9073, deepMin: 92.0, remMin: 110.0,
                        lightMin: 258.0, disturbances: 2, restingHr: 50, avgHrv: 91.0, recovery: 82.0, strain: 60.0,
                        exerciseCount: 1),
        ], deviceId: "my-whoop")
        _ = try await store.upsertMetricSeries([
            MetricPoint(day: "2026-12-22", key: "sleep_total_min", value: 460.0),
            MetricPoint(day: "2026-12-22", key: "sleep_efficiency", value: 90.73),
        ], deviceId: "my-whoop")
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: nightStart, endTs: nightEnd, efficiency: 0.9073, restingHr: 50, avgHrv: 91.0,
                               stagesJSON: #"[{"end":\#(nightEnd),"stage":"light","start":\#(nightStart)}]"#, deviceId: "my-whoop"),
            CachedSleepSession(startTs: napStart, endTs: napEnd, efficiency: 1.0, restingHr: nil, avgHrv: nil,
                               stagesJSON: #"[{"end":\#(napEnd),"stage":"light","start":\#(napStart)}]"#, deviceId: "my-whoop"),
        ], deviceId: "my-whoop")

        let napRef = NightRef(ownerId: "my-whoop", startTs: napStart, endTs: napEnd, originKind: "healthImport",
                              logicalDay: "2026-12-22", groupStartTs: napStart, groupEndTs: napEnd)
        let napDelete = try await rpc("write.sleepMutation", [
            "action": "deleteByRef",
            "nightRef": try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(napRef).utf8))),
        ])
        let napUndoId = try XCTUnwrap(napDelete["undoId"] as? String)

        let importedUndoCopies = try Self.readSQLiteSnapshot(at: whoopPath) { db in
            try Int.fetchOne(
                db,
                sql: """
                    SELECT COUNT(*) FROM undoCopy
                    WHERE tapId = ? AND tableName IN ('dailyMetric', 'metricSeries') AND rowKey LIKE '%"tmy-whoop"%'
                    """,
                arguments: [napUndoId]
            ) ?? -1
        }
        XCTAssertEqual(importedUndoCopies, 0)

        // Modify imported `sleep_total_min`, `sleep_performance`, and `dailyMetric` (`recovery`, `totalSleepMin`) before Undo.
        store = try await mutateStoppedSession(
            path: whoopPath,
            deviceId: "my-whoop",
            sampleNowMs: sampleNowMs,
            registeredWhoopIds: ["my-whoop"]
        ) { db in
            try db.execute(
                sql: "UPDATE dailyMetric SET recovery = 86.0, totalSleepMin = 472.0 WHERE deviceId = 'my-whoop' AND day = '2026-12-22'"
            )
            try db.execute(
                sql: "UPDATE metricSeries SET value = 472.0 WHERE deviceId = 'my-whoop' AND day = '2026-12-22' AND key = 'sleep_total_min'"
            )
            try db.execute(
                sql: "INSERT INTO metricSeries (deviceId, day, key, value) VALUES ('my-whoop', '2026-12-22', 'sleep_performance', 96.0)"
            )
        }

        let undone = try await rpc("undo.run", [
            "operationId": napUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(undone["answer"] as? String, "done")

        let sessions = try await store.sleepSessions(deviceId: "my-whoop", from: nightStart - 60, to: napEnd + 60, limit: 10)
        XCTAssertEqual(sessions.map(\.startTs), [nightStart, napStart])
        let dailyAfterUndoRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let dailyAfterUndo = try XCTUnwrap(dailyAfterUndoRows.first)
        XCTAssertEqual(dailyAfterUndo.recovery, 86.0)
        XCTAssertEqual(dailyAfterUndo.totalSleepMin, 472.0)
        let sleepTotalAfterUndo = try await store.metricSeries(deviceId: "my-whoop", key: "sleep_total_min", from: "2026-12-22", to: "2026-12-22")
        let sleepPerfAfterUndo = try await store.metricSeries(deviceId: "my-whoop", key: "sleep_performance", from: "2026-12-22", to: "2026-12-22")
        XCTAssertEqual(sleepTotalAfterUndo.map(\.value), [472.0])
        XCTAssertEqual(sleepPerfAfterUndo.map(\.value), [96.0])
    }

    /// Proves that >4,000 earlier `sleepSession` rows inside the surrounding multi-day `startTs` range cannot truncate out
    /// a surviving sibling session on `(owner, day)`, and verifies live wall-clock reset after Sample teardown and failed
    /// `core.setResources` calls.
    func testSurvivingSessionCheckIsUnboundedBeyondFourThousandRowsAndLiveClockResetsAfterSample() async throws {
        let sampleNowMs: Int64 = 1_797_944_400_000
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("unbounded_survival_undo")
        let whoopPath = dir.appendingPathComponent("whoop_store.sqlite").path
        let livePath = dir.appendingPathComponent("live_after_sample.sqlite").path
        defer {
            ShadowSession.stop()
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }

        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop", sampleNowMs: sampleNowMs), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

        let nightStart = 1_797_862_680, nightEnd = 1_797_893_100
        let napStart = 1_797_915_600, napEnd = 1_797_919_200
        // Insert 4,050 prior-day sessions inside `[nightStart - 2 * 86_400, nightStart - 3_600]` so any `ORDER BY startTs ASC LIMIT 4000`
        // query over `minStart - 3 * 86_400` would drop both `nightStart` and `napStart`.
        let baseStart = nightStart - 2 * 86_400
        let priorSessions = (0..<4_050).map { idx -> CachedSleepSession in
            let s = baseStart + idx * 20
            return CachedSleepSession(
                startTs: s, endTs: s + 10, efficiency: nil, restingHr: nil, avgHrv: nil,
                stagesJSON: "[]", userEdited: false, deviceId: "my-whoop"
            )
        }
        _ = try await store.upsertSleepSessions(priorSessions, deviceId: "my-whoop")
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: "2026-12-22", totalSleepMin: 460.0, efficiency: 0.9073, deepMin: 92.0, remMin: 110.0,
                        lightMin: 258.0, disturbances: 2, restingHr: 50, avgHrv: 91.0, recovery: 82.0, strain: 60.0,
                        exerciseCount: 1),
        ], deviceId: "my-whoop")
        _ = try await store.upsertMetricSeries([
            MetricPoint(day: "2026-12-22", key: "sleep_total_min", value: 460.0),
        ], deviceId: "my-whoop")
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: nightStart, endTs: nightEnd, efficiency: 0.9073, restingHr: 50, avgHrv: 91.0,
                               stagesJSON: #"[{"end":\#(nightEnd),"stage":"light","start":\#(nightStart)}]"#, deviceId: "my-whoop"),
            CachedSleepSession(startTs: napStart, endTs: napEnd, efficiency: 1.0, restingHr: nil, avgHrv: nil,
                               stagesJSON: #"[{"end":\#(napEnd),"stage":"light","start":\#(napStart)}]"#, deviceId: "my-whoop"),
        ], deviceId: "my-whoop")

        let napRef = NightRef(ownerId: "my-whoop", startTs: napStart, endTs: napEnd, originKind: "healthImport",
                              logicalDay: "2026-12-22", groupStartTs: napStart, groupEndTs: napEnd)
        let napDelete = try await rpc("write.sleepMutation", [
            "action": "deleteByRef",
            "nightRef": try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(napRef).utf8))),
        ])
        XCTAssertEqual(napDelete["changed"] as? Bool, true)
        let napUndoId = try XCTUnwrap(napDelete["undoId"] as? String)

        let preservedDailyRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let preservedDaily = try XCTUnwrap(preservedDailyRows.first)
        XCTAssertEqual(preservedDaily.totalSleepMin, 460.0)
        XCTAssertEqual(preservedDaily.efficiency, 0.9073)
        let preservedSeries = try await store.metricSeries(deviceId: "my-whoop", key: "sleep_total_min", from: "2026-12-22", to: "2026-12-22")
        XCTAssertEqual(preservedSeries.map(\.value), [460.0])

        let undoListOut = try await rpc("undo.list", ["zone": CoreV3TestSupport.perthZone])
        let firstOp = try XCTUnwrap((undoListOut["operations"] as? [[String: Any]])?.first)
        XCTAssertEqual(firstOp["id"] as? String, napUndoId)
        XCTAssertEqual(firstOp["kind"] as? String, "nap.deleted")

        // Verify live wall-clock restoration after `ShadowSession.stop()` AND after a failed `core.setResources` call.
        ShadowSession.stop()
        let badResources = try await rpc("core.setResources", [
            "dir": dir.appendingPathComponent("missing-resources").path,
            "sampleClockNowMs": sampleNowMs,
        ])
        XCTAssertEqual(badResources["error"] as? String, "protocolSchemaUnavailable")

        let wallBeforeLiveOpen = UndoTap.nowMs
        XCTAssertEqual(ShadowSession.start(path: livePath, deviceId: "my-whoop"), 0)
        let liveStore = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        XCTAssertGreaterThanOrEqual(liveStore.clockNowMs(), wallBeforeLiveOpen)
    }

    /// Reproduces the full Android Batch K2 sample restart sequence (`Bridge.openStore` migration probe + pre-start and
    /// post-start explicit-path `CoreBiohack` ops before and after `core.setResources` + `ShadowSession.start`), proving
    /// all night `undoCopy` rows survive on the same DB inode, Today stays clear through restart, and targeted Undo
    /// restores only the deleted night while leaving the independent 120 mg caffeine dose receipt intact.
    func testAndroidSampleRestartPreservesUndoCopiesAcrossTransientOpensAndRestoresOnlyDeletedNight() async throws {
        let sampleNowSec: Int64 = 1_797_944_400
        let sampleNowMs: Int64 = sampleNowSec * 1_000
        let sampleDate = Date(timeIntervalSince1970: TimeInterval(sampleNowSec))
        let savedResDir = FoodCatalog.resourceDirectory
        let savedLang = FoodCatalog.nameLanguage
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("android_k21_transient_open_undo")
        let coreDir = dir.appendingPathComponent("core", isDirectory: true)
        try FileManager.default.createDirectory(at: coreDir, withIntermediateDirectories: true)
        let whoopPath = coreDir.appendingPathComponent("noop-core.sqlite").path
        let journalPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer {
            ShadowSession.stop()
            FoodCatalog.resourceDirectory = savedResDir
            FoodCatalog.nameLanguage = savedLang
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }
        defer { Task { await CoreV3TestSupport.release(dbPath: journalPath) } }

        var repoRoot = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { repoRoot.deleteLastPathComponent() }
        let protocolResourcesDir = repoRoot
            .appendingPathComponent("Packages/WhoopProtocol/Sources/WhoopProtocol/Resources")
            .path
        let sampleJSON = try String(
            contentsOf: repoRoot.appendingPathComponent("spec/sample-person.json"),
            encoding: .utf8
        )

        let initResources = try await rpc("core.setResources", [
            "dir": protocolResourcesDir,
            "tzId": "Australia/Perth",
            "sampleClockNowMs": sampleNowMs,
        ])
        XCTAssertEqual(initResources["ok"] as? Bool, true)
        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop"), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])

        let seedRes = try await CoreV3TestSupport.call("core.seedSample", [
            "json": sampleJSON,
            "dbPath": journalPath,
            "clock": "file",
            "nowEpochSec": sampleNowSec,
            "zone": CoreV3TestSupport.perthZone,
        ])
        XCTAssertNil(seedRes["error"], "\(seedRes)")

        let initialStore = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let initialReader = try XCTUnwrap(ShadowSession.reader)

        // Seed `my-whoop-noop` computed day figures alongside the imported `my-whoop` rows (`android-undo-deleted.db.txt`)
        // so night deletion records both non-figure (`isFigure == 0`) and computed figure (`isFigure == 1`) `undoCopy` rows.
        _ = try await initialStore.upsertDailyMetrics([
            DailyMetric(day: "2026-12-21", totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
                        disturbances: nil, restingHr: nil, avgHrv: nil, recovery: nil, strain: 0.19, exerciseCount: 0),
            DailyMetric(day: "2026-12-22", totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
                        disturbances: nil, restingHr: nil, avgHrv: nil, recovery: nil, strain: 12.22, exerciseCount: 0),
        ], deviceId: "my-whoop-noop")
        _ = try await initialStore.upsertMetricSeries([
            MetricPoint(day: "2026-12-22", key: "sleep_performance", value: 94.0),
            MetricPoint(day: "2026-12-22", key: "sleep_need_min", value: 480.0),
            MetricPoint(day: "2026-12-22", key: "sleep_consistency", value: 88.0),
        ], deviceId: "my-whoop-noop")

        // Log the independent 120 mg caffeine control dose in the synthetic journal (`undo.md` control receipt).
        let repeatCaffeine = try DoseEvent(
            "repeat-caffeine-120",
            "caffeine",
            "Caffeine",
            120,
            sampleNowSec - 300,
            5.5,
            doseAmount: 120,
            doseUnit: .mg
        )
        let caffeineWrite = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": sampleNowSec - 60,
            "op": "logDose",
            "payloadJson": try BiohackJsonCodec.encodeDose(repeatCaffeine),
        ])
        XCTAssertEqual(caffeineWrite["changed"] as? Bool, true)

        let listWithControl = try await CoreV3TestSupport.call("biohack.undoList", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        let controlOps = try XCTUnwrap(listWithControl["operations"] as? [[String: Any]])
        let caffeineUndoOp = try XCTUnwrap(controlOps.first { !((($0["id"] as? String) ?? "").hasPrefix("strap:")) })
        let caffeineUndoId = try XCTUnwrap(caffeineUndoOp["id"] as? String)

        let rawDayBefore = await CoreRead.day("2026-12-22", reader: initialReader, now: sampleDate)
        let dayBefore = try XCTUnwrap(rawDayBefore)
        XCTAssertEqual(dayBefore.sleepMinutes, 460.0)
        let initialEff = try XCTUnwrap(dayBefore.efficiency)
        XCTAssertEqual(initialEff, 460.0 / 507.0, accuracy: 1e-6)
        let nightRef = try XCTUnwrap(dayBefore.nightRef)

        // Delete the 2026-12-22 night (`write.sleepMutation` `deleteByRef`).
        let nightRefJSON = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(nightRef).utf8)))
        let deleteOut = try await rpc("write.sleepMutation", ["action": "deleteByRef", "nightRef": nightRefJSON])
        XCTAssertEqual(deleteOut["changed"] as? Bool, true)
        let nightUndoId = try XCTUnwrap(deleteOut["undoId"] as? String)
        XCTAssertTrue(nightUndoId.hasPrefix("strap:"))

        let snapshotsBeforeRestart = try Self.readSQLiteSnapshot(at: whoopPath) { db -> [String] in
            try String.fetchAll(
                db,
                sql: """
                    SELECT tableName || '|' || rowKey || '|' || COALESCE(before, 'NULL') || '|' || COALESCE(after, 'NULL')
                        || '|' || isFigure || '|' || madeAtMs || '|' || endsAtMs
                    FROM undoCopy
                    WHERE tapId = ?
                    ORDER BY tableName, rowKey
                    """,
                arguments: [nightUndoId]
            )
        }
        let figureBreakdown = try Self.readSQLiteSnapshot(at: whoopPath) { db -> (nonFigures: Int, figures: Int) in
            let nonFig = try Int.fetchOne(
                db,
                sql: "SELECT COUNT(*) FROM undoCopy WHERE tapId = ? AND isFigure = 0",
                arguments: [nightUndoId]
            ) ?? 0
            let fig = try Int.fetchOne(
                db,
                sql: "SELECT COUNT(*) FROM undoCopy WHERE tapId = ? AND isFigure = 1",
                arguments: [nightUndoId]
            ) ?? 0
            return (nonFig, fig)
        }
        XCTAssertGreaterThanOrEqual(figureBreakdown.nonFigures, 11)
        XCTAssertGreaterThanOrEqual(figureBreakdown.figures, 5)
        XCTAssertEqual(snapshotsBeforeRestart.count, figureBreakdown.nonFigures + figureBreakdown.figures)

        let rawDayAfterDelete = await CoreRead.day("2026-12-22", reader: initialReader, now: sampleDate)
        let dayAfterDelete = try XCTUnwrap(rawDayAfterDelete)
        XCTAssertNil(dayAfterDelete.sleepMinutes)
        XCTAssertNil(dayAfterDelete.efficiency)

        let listBeforeRestart = try await CoreV3TestSupport.call("biohack.undoList", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        let opsBeforeRestart = try XCTUnwrap(listBeforeRestart["operations"] as? [[String: Any]])
        let idsBeforeRestart = opsBeforeRestart.compactMap { $0["id"] as? String }
        XCTAssertTrue(idsBeforeRestart.contains(nightUndoId))
        XCTAssertTrue(idsBeforeRestart.contains(caffeineUndoId))

        let inodeBefore = (try FileManager.default.attributesOfItem(atPath: whoopPath)[.systemFileNumber] as? NSNumber)?.uint64Value

        // Simulate Android `am force-stop` cold restart before `core.setResources` or `ShadowSession.start` runs.
        ShadowSession.stop()
        XCTAssertNil(ShadowSession.activeStore(forPath: whoopPath))

        // 1. Pre-start `Bridge.openStore(path:)` migration probe (`SwiftCore.kt:188`) BEFORE `core.setResources`.
        let migrationCount = await Task.detached { [whoopPath] in
            Bridge.openStore(path: whoopPath)
        }.value
        XCTAssertGreaterThan(migrationCount, 0)

        // 1b. Pre-start explicit-path `CoreBiohack` public RPC ops (`biohack.doorBundle` with seeded programs +
        // `biohack.bloodworkVault`) BEFORE `core.setResources` or `ShadowSession.start`.
        let preStartDoorBundle = try await CoreV3TestSupport.call("biohack.doorBundle", [
            "dbPath": journalPath,
            "whoopDbPath": whoopPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": sampleNowSec,
            "todayIso": "2026-12-22",
        ])
        XCTAssertNil(preStartDoorBundle["error"], "\(preStartDoorBundle)")
        let preStartPrograms = try XCTUnwrap(preStartDoorBundle["programs"] as? [[String: Any]])
        XCTAssertFalse(preStartPrograms.isEmpty, "Seeded sample programs must drive doorBundle -> resolveWhoopStore")

        let preStartBloodwork = try await CoreV3TestSupport.call("biohack.bloodworkVault", [
            "dbPath": journalPath,
            "whoopDbPath": whoopPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": sampleNowSec,
        ])
        XCTAssertNil(preStartBloodwork["error"], "\(preStartBloodwork)")

        let preStartReadOnly = try WhoopStore.readOnly(path: whoopPath)
        try? preStartReadOnly.close()
        let snapshotsAfterPreStart = try Self.readSQLiteSnapshot(at: whoopPath) { db -> [String] in
            try String.fetchAll(
                db,
                sql: """
                    SELECT tableName || '|' || rowKey || '|' || COALESCE(before, 'NULL') || '|' || COALESCE(after, 'NULL')
                        || '|' || isFigure || '|' || madeAtMs || '|' || endsAtMs
                    FROM undoCopy
                    WHERE tapId = ?
                    ORDER BY tableName, rowKey
                    """,
                arguments: [nightUndoId]
            )
        }
        XCTAssertEqual(
            snapshotsAfterPreStart,
            snapshotsBeforeRestart,
            "Pre-start transient opens must preserve every night Undo copy row byte-for-byte"
        )

        // 2. Authoritative Sample session restart (`core.setResources` + `ShadowSession.start`) on the same DB inode,
        // followed by post-start explicit-path `CoreBiohack` ops (including symlink and `..` canonical path aliases).
        let restartResources = try await rpc("core.setResources", [
            "dir": protocolResourcesDir,
            "tzId": "Australia/Perth",
            "sampleClockNowMs": sampleNowMs,
        ])
        XCTAssertEqual(restartResources["ok"] as? Bool, true)
        XCTAssertEqual(ShadowSession.start(path: whoopPath, deviceId: "my-whoop"), 0)
        ShadowSession.setDevices(activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])

        let inodeAfter = (try FileManager.default.attributesOfItem(atPath: whoopPath)[.systemFileNumber] as? NSNumber)?.uint64Value
        XCTAssertEqual(inodeAfter, inodeBefore)

        let reopenedStore = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let reopenedReader = try XCTUnwrap(ShadowSession.reader)

        let aliasLinkDir = dir.appendingPathComponent("core-link")
        try FileManager.default.createSymbolicLink(atPath: aliasLinkDir.path, withDestinationPath: coreDir.path)
        let symlinkWhoopPath = aliasLinkDir.appendingPathComponent("noop-core.sqlite").path
        let dotDotWhoopPath = coreDir.appendingPathComponent("../core/noop-core.sqlite").path
        XCTAssertTrue(ShadowSession.activeStore(forPath: whoopPath) === reopenedStore)
        XCTAssertTrue(ShadowSession.activeStore(forPath: symlinkWhoopPath) === reopenedStore)
        XCTAssertTrue(ShadowSession.activeStore(forPath: dotDotWhoopPath) === reopenedStore)

        let postStartDoorBundle = try await CoreV3TestSupport.call("biohack.doorBundle", [
            "dbPath": journalPath,
            "whoopDbPath": symlinkWhoopPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": sampleNowSec,
            "todayIso": "2026-12-22",
        ])
        XCTAssertNil(postStartDoorBundle["error"], "\(postStartDoorBundle)")

        let snapshotsAfterPostStart = try Self.readSQLiteSnapshot(at: whoopPath) { db -> [String] in
            try String.fetchAll(
                db,
                sql: """
                    SELECT tableName || '|' || rowKey || '|' || COALESCE(before, 'NULL') || '|' || COALESCE(after, 'NULL')
                        || '|' || isFigure || '|' || madeAtMs || '|' || endsAtMs
                    FROM undoCopy
                    WHERE tapId = ?
                    ORDER BY tableName, rowKey
                    """,
                arguments: [nightUndoId]
            )
        }
        XCTAssertEqual(snapshotsAfterPostStart, snapshotsBeforeRestart)

        let rawDayAcrossRestart = await CoreRead.day("2026-12-22", reader: reopenedReader, now: sampleDate)
        let dayAcrossRestart = try XCTUnwrap(rawDayAcrossRestart)
        XCTAssertNil(dayAcrossRestart.sleepMinutes)
        XCTAssertNil(dayAcrossRestart.efficiency)
        XCTAssertEqual(dayAcrossRestart.charge, 82.0)

        let listAfterRestart = try await CoreV3TestSupport.call("biohack.undoList", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        let opsAfterRestart = try XCTUnwrap(listAfterRestart["operations"] as? [[String: Any]])
        XCTAssertEqual(opsAfterRestart.compactMap { $0["id"] as? String }, idsBeforeRestart)

        // 6. Targeted Undo restores ONLY the deleted night (`7h 40m` / `91%`) and leaves the 120 mg caffeine receipt intact.
        let undoOut = try await rpc("undo.run", [
            "operationId": nightUndoId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        XCTAssertEqual(undoOut["answer"] as? String, "done")
        XCTAssertEqual(undoOut["day"] as? String, "2026-12-22")

        let copiesAfterUndo = try Self.readSQLiteSnapshot(at: whoopPath) { db in
            try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM undoCopy WHERE tapId = ?", arguments: [nightUndoId]) ?? -1
        }
        XCTAssertEqual(copiesAfterUndo, 0)

        let rawDayRestored = await CoreRead.day("2026-12-22", reader: reopenedReader, now: sampleDate)
        let dayRestored = try XCTUnwrap(rawDayRestored)
        XCTAssertEqual(dayRestored.sleepMinutes, 460.0)
        let restoredEff = try XCTUnwrap(dayRestored.efficiency)
        XCTAssertEqual(restoredEff, 460.0 / 507.0, accuracy: 1e-6)
        XCTAssertEqual(dayRestored.charge, 82.0)

        let listAfterUndo = try await CoreV3TestSupport.call("biohack.undoList", [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": sampleNowMs,
        ])
        let opsAfterUndo = try XCTUnwrap(listAfterUndo["operations"] as? [[String: Any]])
        let idsAfterUndo = opsAfterUndo.compactMap { $0["id"] as? String }
        XCTAssertFalse(idsAfterUndo.contains(nightUndoId))
        XCTAssertTrue(idsAfterUndo.contains(caffeineUndoId))
        await CoreV3TestSupport.release(dbPath: journalPath)
    }

    /// Proves that an explicit `whoopDbPath` pointing to a DIFFERENT live SQLite database while Sample is active
    /// never reuses the Sample store or transfers `sampleClockNowMs`, that a failed `core.setResources` resets
    /// `sampleClockNowMs` to nil, and that authoritative live store opens (`pruneUndoOnOpen: true`) plus `undo.list`
    /// and `undo.run` strictly enforce 15-minute wall-clock expiry.
    func testUnmatchedBiohackWhoopDbPathNeverTransfersSampleClockAndAuthoritativeLiveOpenEnforcesWallExpiry() async throws {
        let sampleNowSec: Int64 = 1_797_944_400
        let sampleNowMs: Int64 = sampleNowSec * 1_000
        let savedResDir = FoodCatalog.resourceDirectory
        let savedLang = FoodCatalog.nameLanguage
        HostTimeZone.configure(tzId: "Australia/Perth")
        let dir = try CoreV3TestSupport.makeScratchDir("unmatched_whoop_path_clock_isolation")
        let sampleWhoopPath = dir.appendingPathComponent("sample-core.sqlite").path
        let otherLivePath = dir.appendingPathComponent("live-core.sqlite").path
        let journalPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer {
            ShadowSession.stop()
            FoodCatalog.resourceDirectory = savedResDir
            FoodCatalog.nameLanguage = savedLang
            HostTimeZone.reset()
            try? FileManager.default.removeItem(at: dir)
        }
        defer { Task { await CoreV3TestSupport.release(dbPath: journalPath) } }

        var repoRoot = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { repoRoot.deleteLastPathComponent() }
        let protocolResourcesDir = repoRoot
            .appendingPathComponent("Packages/WhoopProtocol/Sources/WhoopProtocol/Resources")
            .path

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": journalPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": sampleNowSec,
        ])

        // Seed `otherLivePath` with a distinct lab marker (`ferritin = 77.5`) plus both a fresh live-wall Undo receipt
        // (which a leaked `sampleNowMs` prune `madeAtMs > sampleNowMs + windowMs` would destroy) and an old receipt
        // dated at `sampleNowMs` (which an authoritative live open `pruneUndoOnOpen: true` must prune).
        let liveWallMs = UndoTap.nowMs
        var freshLiveTapId = ""
        var expiredAtSampleTapId = ""
        do {
            let liveSeedStore = try await WhoopStore(path: otherLivePath)
            _ = try await liveSeedStore.upsertLabMarkers([
                LabMarkerRow(
                    id: "live-ferritin-1",
                    deviceId: WhoopStore.labBookSourceId,
                    markerKey: "ferritin",
                    category: "Iron",
                    day: "2026-12-25",
                    takenAt: 1_798_160_000,
                    value: 77.5,
                    valueText: nil,
                    unit: "ng/mL",
                    source: "lab",
                    note: nil,
                    referenceText: nil
                ),
            ])
            _ = try await liveSeedStore.saveCustomFood(CustomFood(
                id: "own:live-fresh", name: "Live Fresh Oat", per100g: ["energy_kcal": 370], origin: .own, createdAt: 1, updatedAt: 1
            ))
            _ = try await liveSeedStore.saveCustomFood(CustomFood(
                id: "own:live-expired", name: "Live Expired Bar", per100g: ["energy_kcal": 410], origin: .own, createdAt: 1, updatedAt: 1
            ))
            _ = try await liveSeedStore.saveCustomFood(CustomFood(
                id: "own:live-late", name: "Live Late Yogurt", per100g: ["energy_kcal": 120], origin: .own, createdAt: 1, updatedAt: 1
            ))
            let rawFreshTap = try await liveSeedStore.deleteCustomFood(id: "own:live-fresh", nowMs: liveWallMs)
            let freshTap = try XCTUnwrap(rawFreshTap)
            freshLiveTapId = freshTap.id

            let rawExpiredSeed = try await liveSeedStore.deleteCustomFood(id: "own:live-expired", nowMs: liveWallMs - 1_000)
            let expiredSeed = try XCTUnwrap(rawExpiredSeed)
            expiredAtSampleTapId = expiredSeed.id

            let backdatedTap = UndoTap(
                .food, .deleted, id: expiredSeed.id, name: expiredSeed.name,
                moment: expiredSeed.moment, day: expiredSeed.day, nowMs: sampleNowMs
            )
            let encoder = JSONEncoder()
            encoder.outputFormatting = .sortedKeys
            let backdatedJSON = String(decoding: try encoder.encode(backdatedTap), as: UTF8.self)
            let targetId = expiredSeed.id
            let backdatedEndsMs = backdatedTap.endsAtMs
            try liveSeedStore.close()
            try Self.mutateOfflineSQLite(at: otherLivePath) { db in
                try db.execute(
                    sql: "UPDATE undoCopy SET tap = ?, madeAtMs = ?, endsAtMs = ? WHERE tapId = ?",
                    arguments: [backdatedJSON, sampleNowMs, backdatedEndsMs, targetId]
                )
            }
        }

        // Start active Sample session on `sampleWhoopPath` with pinned `sampleNowMs`.
        let setSampleRes = try await rpc("core.setResources", [
            "dir": protocolResourcesDir,
            "tzId": "Australia/Perth",
            "sampleClockNowMs": sampleNowMs,
        ])
        XCTAssertEqual(setSampleRes["ok"] as? Bool, true)
        XCTAssertEqual(ShadowSession.start(path: sampleWhoopPath, deviceId: "my-whoop"), 0)
        let sampleStore = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        XCTAssertEqual(sampleStore.clockNowMs(), sampleNowMs)
        XCTAssertNil(ShadowSession.activeStore(forPath: otherLivePath))

        // 3. Call real public `CoreBiohack` op (`biohack.bloodworkVault`) with `whoopDbPath: otherLivePath` while Sample is active.
        let vaultOut = try await CoreV3TestSupport.call("biohack.bloodworkVault", [
            "dbPath": journalPath,
            "whoopDbPath": otherLivePath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": sampleNowSec,
        ])
        XCTAssertNil(vaultOut["error"], "\(vaultOut)")
        let draws = try XCTUnwrap(vaultOut["draws"] as? [[String: Any]])
        let ferritinDraw = try XCTUnwrap(draws.first { ($0["markerKey"] as? String) == "ferritin" })
        let ferritinVal = try XCTUnwrap((ferritinDraw["value"] as? NSNumber)?.doubleValue)
        XCTAssertEqual(ferritinVal, 77.5, accuracy: 1e-6)

        // Verify `otherLivePath` neither lost `freshLiveTapId` to a transferred `sampleNowMs` prune nor pruned transiently.
        let postTransientReadOnly = try WhoopStore.readOnly(path: otherLivePath)
        try? postTransientReadOnly.close()
        let tapIdsAfterTransientRead = try Self.readSQLiteSnapshot(at: otherLivePath) { db in
            try Set(String.fetchAll(db, sql: "SELECT DISTINCT tapId FROM undoCopy"))
        }
        XCTAssertEqual(tapIdsAfterTransientRead, [freshLiveTapId, expiredAtSampleTapId])

        // 4. Failed `core.setResources` resets `sampleClockNowMs` to nil so the next `ShadowSession.start` opens on live wall time.
        ShadowSession.stop()
        _ = try await rpc("core.setResources", [
            "dir": protocolResourcesDir, "sampleClockNowMs": sampleNowMs,
        ])
        let failedRes = try await rpc("core.setResources", [
            "dir": dir.appendingPathComponent("nonexistent-protocol-dir").path,
            "sampleClockNowMs": sampleNowMs,
        ])
        XCTAssertEqual(failedRes["error"] as? String, "protocolSchemaUnavailable")

        // 5. Authoritative live open (`pruneUndoOnOpen: true`) prunes `expiredAtSampleTapId` on wall time while preserving `freshLiveTapId`.
        let wallBeforeLiveOpen = UndoTap.nowMs
        XCTAssertEqual(ShadowSession.start(path: otherLivePath, deviceId: "my-whoop"), 0)
        let liveStore = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        XCTAssertGreaterThanOrEqual(liveStore.clockNowMs(), wallBeforeLiveOpen)

        let tapIdsAfterAuthoritativeLiveOpen = try Self.readSQLiteSnapshot(at: otherLivePath) { db in
            try Set(String.fetchAll(db, sql: "SELECT DISTINCT tapId FROM undoCopy"))
        }
        XCTAssertEqual(tapIdsAfterAuthoritativeLiveOpen, [freshLiveTapId])

        // 5b. Even when an expired receipt sits unpruned in an open live store, `undo.list` hides it and `undo.run` returns `tooLate`.
        // Using `expiredWallMs = liveWallMs - UndoTap.windowMs` keeps `freshLiveTapId` (`madeAtMs == liveWallMs`) at the exact upper
        // bound of `UndoCopies.prune(db, nowMs: expiredWallMs)` (`madeAtMs > expiredWallMs + windowMs` is false), so both taps remain
        // unpruned in `undoCopy` while `lateId` (`endsAtMs == liveWallMs < liveStore.clockNowMs()`) is already expired on wall time.
        try await Task.sleep(nanoseconds: 5_000_000)
        let expiredWallMs = liveWallMs - UndoTap.windowMs
        let rawLateSeed = try await liveStore.deleteCustomFood(id: "own:live-late", nowMs: expiredWallMs)
        let lateSeed = try XCTUnwrap(rawLateSeed)
        let lateId = lateSeed.id
        let unprunedLiveTapIds = try Self.readSQLiteSnapshot(at: otherLivePath) { db in
            try Set(String.fetchAll(db, sql: "SELECT DISTINCT tapId FROM undoCopy"))
        }
        XCTAssertEqual(unprunedLiveTapIds, [freshLiveTapId, lateId])

        let liveListOut = try await rpc("undo.list", [
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": expiredWallMs + 1_000,
        ])
        let liveListedOps = try XCTUnwrap(liveListOut["operations"] as? [[String: Any]])
        XCTAssertEqual(liveListedOps.compactMap { $0["id"] as? String }, [freshLiveTapId])

        let tooLateOut = try await rpc("undo.run", [
            "operationId": lateId,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochMs": expiredWallMs + 1_000,
        ])
        XCTAssertEqual(tooLateOut["answer"] as? String, "tooLate")

        let freshUndoOut = try await rpc("undo.run", [
            "operationId": freshLiveTapId,
            "zone": CoreV3TestSupport.perthZone,
        ])
        XCTAssertEqual(freshUndoOut["answer"] as? String, "done")
        let remainingFoods = try await liveStore.customFoods()
        XCTAssertEqual(remainingFoods.map(\.id), ["own:live-fresh"])
        await CoreV3TestSupport.release(dbPath: journalPath)
    }
}
