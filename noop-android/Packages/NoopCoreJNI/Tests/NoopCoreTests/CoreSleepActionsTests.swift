import Foundation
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

    private func withSession(_ run: (WhoopStore, String) async throws -> Void) async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let path = dir.appendingPathComponent("fixture.sqlite").path
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: device), 0)
        try await run(XCTUnwrap(ShadowSession.storeAndPath?.store), path)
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
        // Record only statement kinds, on the disposable store's writer connection.
        final class Trace { var events: [String] = [] }
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 60, light: 1), fragment(start + 120, start + 180, light: 1)]
            _ = try await store.upsertSleepSessions(rows, deviceId: device)
            let ids = rows.compactMap(SleepNightOverrides.sessionId)
            let cases: [(String, [String: Any], [String])] = [
                ("sleep.confirmWake", ["sessionId": ids[1], "endEpochMs": rows[1].endTs * 1000],
                 ["begin", "row", "save", "commit"]),
                ("sleep.mergeSplit", ["sessionIds": ids], ["begin", "row", "row", "save", "commit"])]
            for (op, args, expected) in cases {
                let trace = Trace()
                try await store.registryWriter.writeWithoutTransaction { db in
                    db.trace { event in
                        guard case .statement(let statement) = event else { return }
                        let sql = statement.sql.uppercased()
                        if sql.hasPrefix("BEGIN") { trace.events.append("begin") }
                        if sql.contains("FROM SLEEPSESSION ") || sql.contains("FROM SLEEPSESSION\n") { trace.events.append("row") }
                        if sql.hasPrefix("INSERT INTO COREHOSTSTATE") { trace.events.append("save") }
                        if sql.hasPrefix("COMMIT") { trace.events.append("commit") }
                    }
                }
                let result = try await rpc(op, args)
                let observed = try await store.registryWriter.writeWithoutTransaction { db in
                    db.trace(nil)
                    return trace.events
                }
                XCTAssertEqual(result["ok"] as? Bool, true)
                XCTAssertEqual(observed, expected)
            }
        }
    }

    func testStorageFailuresReachEveryAction() async throws {
        try await withSession { store, _ in
            let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: date))
            let rows = [fragment(start, start + 60, light: 1), fragment(start + 120, start + 180, light: 1)]
            _ = try await store.upsertSleepSessions(rows, deviceId: device)
            let ids = rows.compactMap(SleepNightOverrides.sessionId)
            // Deliberately incompatible host-state table in this disposable database.
            try await store.registryWriter.write { db in
                try db.execute(sql: "DROP TABLE IF EXISTS coreHostState")
                try db.execute(sql: "CREATE TABLE coreHostState (wrong INTEGER)")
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
                // A destination wake already exists on this date. Its original payload wins.
                let existing = fragment(start + 600, start + 720, light: 2)
                _ = try await store.upsertSleepSessions([existing], deviceId: new)
                let canonicalId = "\(new):\(existing.startTs)"
                let saved = try await rpc("sleep.confirmWake", ["deviceId": new, "sessionId": canonicalId,
                                                                "endEpochMs": existing.endTs * 1000])
                XCTAssertEqual(saved["ok"] as? Bool, true)
                if registryAdoption {
                    let registry = DeviceRegistryStore(dbQueue: store.registryWriter)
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
                    XCTAssertEqual((listed["wakeConfirm"] as? [String: Any])?["sessionId"] as? String,
                                   owner == new ? canonicalId : ids[1])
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
            let rows = [fragment(start, start + 60, light: 1), fragment(start + 240, start + 360, light: 2)]
            for isMissing in [false, true] {
                let old = "fixture:alias-\(isMissing)", new = "fixture:target-\(isMissing)"
                _ = try await store.upsertSleepSessions(rows, deviceId: old)
                let ids = rows.map { "\(old):\($0.startTs)" }
                let merge = try await rpc("sleep.mergeSplit", ["deviceId": old, "sessionIds": ids])
                let wake = try await rpc("sleep.confirmWake", ["deviceId": old, "sessionId": ids[1],
                                                               "endEpochMs": rows[1].endTs * 1000])
                XCTAssertEqual(merge["ok"] as? Bool, true)
                XCTAssertEqual(wake["ok"] as? Bool, true)
                if isMissing { _ = try await store.deleteSleepSession(deviceId: old, startTs: rows[1].startTs) }
                // A canonical row with the same immutable start cannot stand in for a missing or skipped source row.
                _ = try await store.upsertSleepSessions([rows[1]], deviceId: new)
                let result = try await rpc("device.reKey", ["from": old, "to": new])
                XCTAssertEqual(result["ok"] as? Bool, true)
                let listed = try await rpc("sleep.listOverrides", ["deviceId": new])
                XCTAssertTrue(listed["splitMerge"] is NSNull)
                XCTAssertTrue(listed["wakeConfirm"] is NSNull)
                XCTAssertTrue(store.coreHostStateAll().keys.allSatisfy { !$0.hasPrefix("goose.sleep.") })
            }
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
            let settings = CoreGoalEnergy.settings([:])
            let (_, warm) = await CoreCoach.engine(reader: reader, settings: settings)
            let today = StoreReader.localDayKey(Date())
            let before = try await rpc("coach.state")
            XCTAssertNil(before["saturationEvidence"])
            _ = try await store.upsertMetricSeries([MetricPoint(day: today, key: "hrv_lt_mean_rr", value: 900),
                                                    MetricPoint(day: today, key: "hrv_lt_rmssd", value: 40)], deviceId: device + "-noop")
            let changed = try await rpc("coach.state")
            XCTAssertNotNil(changed["saturationEvidence"])
            let row = DailyMetric(day: date, totalSleepMin: 360, efficiency: nil, deepMin: nil, remMin: nil,
                                  lightMin: nil, disturbances: 0, restingHr: 55, avgHrv: 40, recovery: nil, strain: nil, exerciseCount: nil)
            _ = try await store.upsertDailyMetrics([row], deviceId: device + "-noop")
            await warm.refreshChargeHistory(from: date, to: "2025-01-03")
            XCTAssertEqual(warm.chargeBaselines(forDay: "2025-01-03")?.hrv.nValid, 1)
            var window: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": date, "activatedAtEpochMs": 1000]
            let saved = try await rpc("restMode.sync", window)
            XCTAssertEqual(saved["ok"] as? Bool, true)
            XCTAssertEqual(warm.chargeBaselines(forDay: "2025-01-03")?.hrv.nValid, 0)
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
                XCTAssertNil(warm.chargeBaselines(forDay: "2025-01-03"))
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
            try await store.registryWriter.write { db in try db.execute(sql: "DROP TABLE journal") }
            XCTAssertNil(warm.chargeBaselines(forDay: date))
            let replacement = try await WhoopStore(path: path + ".other")
            let (_, fresh) = await CoreCoach.engine(reader: StoreReader(store: replacement, activeDeviceId: device, registeredWhoopIds: []), settings: settings)
            XCTAssertFalse(fresh === warm)
            XCTAssertNotNil(fresh.chargeBaselines(forDay: date))
        }
    }

    @MainActor
    func testInitializedPolicyLossInWarmAndFreshHosts() async throws {
        try await withSession { store, path in
            let reader = try XCTUnwrap(ShadowSession.reader)
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let settings = CoreGoalEnergy.settings([:])
            XCTAssertTrue(try JournalRead.restWindows(store: store, owner: owner).isEmpty)
            let metric = DailyMetric(day: date, totalSleepMin: 360, efficiency: nil, deepMin: nil, remMin: nil,
                                     lightMin: nil, disturbances: 0, restingHr: 55, avgHrv: 40, recovery: nil, strain: nil, exerciseCount: nil)
            _ = try await store.upsertDailyMetrics([metric], deviceId: device + "-noop")
            let (_, warm) = await CoreCoach.engine(reader: reader, settings: settings)
            await warm.refreshChargeHistory(from: date, to: "2025-01-03")
            XCTAssertEqual(warm.chargeBaselines(forDay: "2025-01-03")?.hrv.nValid, 1)
            let fields: [String: Any] = ["version": 1, "startDay": date, "deviceToken": owner.token, "activatedAtEpochMs": 1000]
            let saved = try await rpc("restMode.sync", fields)
            XCTAssertEqual(saved["ok"] as? Bool, true)
            XCTAssertEqual(warm.chargeBaselines(forDay: "2025-01-03")?.hrv.nValid, 0)
            // Reopen an upgraded store containing only the older, unmarked window.
            try await store.registryWriter.write { db in
                try db.execute(sql: "DELETE FROM hostInputOwnership WHERE key = ?", arguments: [owner.restModeMarker])
            }
            _ = try await WhoopStore(path: path)
            let key = owner.prefix(.restMode) + date
            try await store.registryWriter.write { db in
                try db.execute(sql: "UPDATE coreHostState SET key = key || X'00' || 'suffix' WHERE key = ?", arguments: [key])
            }
            do {
                _ = try await JournalRead.baselinePolicy(reader: reader, from: date, to: "2025-01-03")
                XCTFail("Accepted a mismatched storage key")
            } catch JournalRead.PolicyError.corruptRestWindow { }
            do {
                try await store.reKeyDeviceData(from: device, to: "other")
                XCTFail("Rekey discarded a corrupt policy")
            } catch JournalRead.PolicyError.corruptRestWindow { }
            try await store.registryWriter.write { db in try db.execute(sql: "DROP TABLE coreHostState") }
            XCTAssertNil(warm.chargeBaselines(forDay: "2025-01-03"))
            let reopened = try await WhoopStore(path: path)
            let (_, fresh) = await CoreCoach.engine(reader: StoreReader(store: reopened, activeDeviceId: device, registeredWhoopIds: []), settings: settings)
            await fresh.refreshChargeHistory(from: date, to: "2025-01-03")
            XCTAssertNil(fresh.chargeBaselines(forDay: "2025-01-03"))
            let refused = try await rpc("restMode.sync", fields)
            XCTAssertEqual(refused["error"] as? String, "storeFailed")
            try store.setThrowing("unrelated", value: "fixture")
            XCTAssertNil(fresh.chargeBaselines(forDay: "2025-01-03"))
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
        try await withSession { store, _ in
            let owner = try XCTUnwrap(SleepOverrideDevice(device))
            let next = try XCTUnwrap(SleepOverrideDevice("other"))
            let key = owner.prefix(.restMode) + date
            let good = #"{"version":1,"deviceToken":"\#(owner.token)","startDay":"2025-01-02"}"#
            try store.setThrowing(key, value: good)
            let reader = try XCTUnwrap(ShadowSession.reader)
            let sibling = owner.prefix(.wakeConfirm) + date
            let siblingValue = #"{"version":1,"deviceToken":"\#(owner.token)","nightDate":"\#(date)","startTs":1000,"confirmedEndEpochMs":2000000,"confirmedAtEpochMs":3000000}"#
            try store.setThrowing(sibling, value: siblingValue)
            try await store.registryWriter.write { db in
                try db.execute(sql: "INSERT INTO hostInputOwnership(key) VALUES (?)", arguments: [owner.restModeMarker])
            }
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
            try await store.registryWriter.write { db in
                try db.execute(sql: "UPDATE coreHostState SET key = CAST(key AS BLOB) WHERE key = ?", arguments: [sibling])
            }
            let refused = try await rpc("device.reKey", ["from": device, "to": "other"])
            XCTAssertEqual(refused["error"] as? String, "reKeyFailed")
            let deleted = try await rpc("device.deleteData", ["id": device])
            XCTAssertEqual(deleted["ok"] as? Bool, true)
            let remaining = try await store.registryWriter.read { db in
                try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM coreHostState WHERE CAST(key AS BLOB) IN (?, ?)",
                                 arguments: [Data(key.utf8), Data(sibling.utf8)])
            }
            XCTAssertEqual(remaining, 0)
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

    func testJournalAtomicDefaultsAndReadFailure() async throws {
        try await withSession { store, _ in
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
            try await store.registryWriter.write { db in try db.execute(sql: "DROP TABLE journal") }
            let read = try await rpc("journal.day", ["day": day])
            XCTAssertEqual(read["error"] as? String, "journalReadFailed")
            let write = try await rpc("journal.insertIfAbsent", ["source": source, "day": day,
                "question": "race", "answeredYes": true])
            XCTAssertEqual(write["error"] as? String, "journalWriteFailed")
        }
    }

    func testAtomicActivityOwnership() async throws {
        try await withSession { store, _ in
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
            try await store.registryWriter.write { db in try db.execute(sql: "DELETE FROM workout") }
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
            let survivor = try await store.registryWriter.read { db in try String.fetchOne(db, sql: "SELECT source FROM workout") }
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
}
