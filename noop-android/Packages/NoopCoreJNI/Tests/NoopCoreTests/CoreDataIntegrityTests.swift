import Foundation
import GooseBiohack
import GRDB
@testable import NoopCore
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

final class CoreDataIntegrityTests: XCTestCase {
    private let id = "fixture"
    private let day = "2025-01-02"
    private let hot = 1_735_776_000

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

    @discardableResult
    private func mutateStoppedSession(path: String, _ mutate: (Database) throws -> Void) async throws -> WhoopStore {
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
        try Self.mutateOfflineSQLite(at: path, mutate)
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: id), 0)
        return try XCTUnwrap(ShadowSession.storeAndPath?.store)
    }

    private func withStore(_ body: (WhoopStore, URL) async throws -> Void) async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer {
            HostTimeZone.reset()
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: directory)
        }
        let path = directory.appendingPathComponent("integrity.sqlite").path
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: id), 0)
        try await body(XCTUnwrap(ShadowSession.storeAndPath?.store), directory)
    }

    private func jsonObject(_ raw: String) throws -> [String: Any] {
        try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])
    }

    // MARK: - P0-1: Atomic JNI Batch / DeviceRegistry / Sleep Delete+Undo

    func testDeviceSetActiveIsAtomicAndRejectsMissingTarget() async throws {
        try await withStore { store, _ in
            let registry = store.deviceRegistry
            try registry.add(PairedDevice(id: "dev-a", brand: "WHOOP", model: "4.0", peripheralId: "p-a",
                                          sourceKind: .liveBLE, capabilities: [.hr], status: .active,
                                          addedAt: hot, lastSeenAt: hot))
            try registry.add(PairedDevice(id: "dev-b", brand: "WHOOP", model: "5.0", peripheralId: "p-b",
                                          sourceKind: .liveBLE, capabilities: [.hr], status: .paired,
                                          addedAt: hot + 10, lastSeenAt: hot + 10))

            // Missing target must fail WITHOUT demoting dev-a.
            let missing = try jsonObject(await CoreCall.run("device.setActive", #"{"id":"missing","now":1735776100}"#))
            XCTAssertEqual(missing["error"] as? String, "notFound")
            XCTAssertEqual(try registry.activeDeviceId(), "dev-a")

            // Valid target switches active atomically in one transaction.
            let switched = try jsonObject(await CoreCall.run("device.setActive", #"{"id":"dev-b","now":1735776200}"#))
            XCTAssertEqual(switched["ok"] as? Bool, true)
            XCTAssertEqual(try registry.activeDeviceId(), "dev-b")
            let rows = try registry.all()
                .sorted { $0.id < $1.id }
                .map { "\($0.id):\($0.status.rawValue)" }
            XCTAssertEqual(rows, ["dev-a:paired", "dev-b:active", "my-whoop:paired"])
        }
    }

    func testSleepDeleteAndUndoDeleteAreAtomicAndRestoreEditBase() async throws {
        try await withStore { store, _ in
            let start = hot + 3_600
            let end = start + 25_200
            let editBaseJSON = #"{"start":\#(start),"end":\#(end),"stages":"[]","edited":false}"#
            try await store.withSleepUndoWrite { ctx in
                _ = try ctx.upsertFullSleepSession(
                    owner: "fixture",
                    row: CachedSleepSession(
                        startTs: start, endTs: end, efficiency: nil, restingHr: nil, avgHrv: nil,
                        stagesJSON: #"[{"stage":"light","start":0,"end":1}]"#, userEdited: false
                    ),
                    motionJSON: nil, sleepStateJSON: nil
                )
                try ctx.setHostStateValue(editBaseJSON, forKey: "sleep.editBase.v1:fixture:\(start)")
            }

            let delResp = try jsonObject(await CoreCall.run("sleep.delete", """
                {"deviceId":"fixture","startTs":\(start)}
                """))
            XCTAssertEqual(delResp["changes"] as? Int, 1)
            XCTAssertEqual(delResp["editBase"] as? String, editBaseJSON)

            let afterDelete = try await store.withSleepUndoRead { ctx -> (Int, Int, String?) in
                let sessions = try ctx.sleepSessions(deviceId: "fixture", from: start, to: start, limit: 10).count
                let dismissed = try ctx.dismissedSleepEndTs(owner: "fixture", startTs: start) != nil ? 1 : 0
                let base = try ctx.hostStateValue(forKey: "sleep.editBase.v1:fixture:\(start)")
                return (sessions, dismissed, base)
            }
            XCTAssertEqual(afterDelete.0, 0)
            XCTAssertEqual(afterDelete.1, 1)
            XCTAssertNil(afterDelete.2)

            let undoResp = try jsonObject(await CoreCall.run("sleep.undoDelete", """
                {"deviceId":"fixture","startTs":\(start),"endTs":\(end),"userEdited":false,
                 "stagesJSON":"[{\\"stage\\":\\"light\\",\\"start\\":0,\\"end\\":1}]",
                 "editBase":\(String(decoding: try JSONEncoder().encode(editBaseJSON), as: UTF8.self))}
                """))
            XCTAssertEqual(undoResp["changes"] as? Int, 1)

            let afterUndo = try await store.withSleepUndoRead { ctx -> (Int, Int, String?) in
                let sessions = try ctx.sleepSessions(deviceId: "fixture", from: start, to: start, limit: 10).count
                let dismissed = try ctx.dismissedSleepEndTs(owner: "fixture", startTs: start) != nil ? 1 : 0
                let base = try ctx.hostStateValue(forKey: "sleep.editBase.v1:fixture:\(start)")
                return (sessions, dismissed, base)
            }
            XCTAssertEqual(afterUndo.0, 1)
            XCTAssertEqual(afterUndo.1, 0)
            XCTAssertEqual(afterUndo.2, editBaseJSON)
        }
    }

    func testUndoPreservesCancellationAndRedactsDistinctFailureCauses() throws {
        for (error, expected) in [(CoreStoreError.busy("private"), "busy"), (.corrupt("private"), "corrupt")] {
            let failure = try jsonObject(CoreUndoOps.failure(error))
            XCTAssertEqual(failure as? [String: String], ["error": expected])
        }
        let cancelled = try jsonObject(CoreUndoOps.failure(CancellationError()))
        XCTAssertEqual(cancelled as? [String: String], ["error": "cancelled"])
    }

    func testTypedBatchRollsBackWhenSecondWriteFails() async throws {
        try await withStore { initialStore, directory in
            let path = directory.appendingPathComponent("integrity.sqlite").path
            var store = initialStore
            let batch = """
                {"rows":[
                  {"deviceId":"fixture","day":"2025-01-02","key":"steps","value":5000},
                  {"deviceId":"fixture","day":"2025-01-03","key":"steps","value":7000}
                ]}
                """
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    CREATE TRIGGER fail_second BEFORE INSERT ON metricSeries WHEN NEW.value = 7000
                    BEGIN SELECT RAISE(ABORT,'second row'); END
                    """)
            }
            let failed = try jsonObject(await CoreCall.run("storePort.upsertMetricSeries", batch))
            XCTAssertEqual(failed["error"] as? String, "invalid")
            let afterFailure = try await store.metricSeries(deviceId: "fixture", key: "steps", from: "2025-01-01", to: "2025-01-10")
            XCTAssertEqual(afterFailure.count, 0)
            store = try await mutateStoppedSession(path: path) { try $0.execute(sql: "DROP TRIGGER fail_second") }
            let ok = try jsonObject(await CoreCall.run("storePort.upsertMetricSeries", batch))
            XCTAssertEqual((ok["value"] as? [String: Bool])?["changed"], true)
            let committed = try await store.metricSeries(deviceId: "fixture", key: "steps", from: "2025-01-01", to: "2025-01-10")
                .map { Int($0.value) }
            XCTAssertEqual(committed, [5000, 7000])
        }
    }

    func testManagementHideAffectsOnlyOneVisibleSleepOnce() async throws {
        try await withStore { store, _ in
            try await store.withSleepUndoWrite { ctx in
                _ = try ctx.insertDismissedSleepBatch([
                    (deviceId: "fixture", startTs: 100, endTs: 200, managementVisible: true),
                    (deviceId: "fixture", startTs: 300, endTs: 400, managementVisible: true),
                    (deviceId: "other", startTs: 100, endTs: 200, managementVisible: true),
                ])
            }
            for count in [1, 0] {
                let result = try jsonObject(await CoreCall.run("storePort.hideDismissedSleepFromManagement",
                                                               #"{"deviceId":"fixture","startTs":100}"#))
                XCTAssertEqual(result["value"] as? Int, count)
            }
            let visible = try await store.withSleepUndoRead { ctx -> [Int] in
                try [
                    ("fixture", 100),
                    ("fixture", 300),
                    ("other", 100),
                ].map { owner, start in
                    (try ctx.dismissedSleepManagementVisible(owner: owner, startTs: start)) == true ? 1 : 0
                }
            }
            XCTAssertEqual(visible, [0, 1, 1])
        }
    }

    func testPushCursorIsExclusiveAndRecordCannotCrossDevices() async throws {
        try await withStore { _, directory in
            let path = directory.appendingPathComponent("integrity.sqlite").path
            _ = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    INSERT INTO hrSample(rowid,deviceId,ts,bpm) VALUES
                        (91,'fixture',100,60), (92,'other',101,61), (93,'fixture',102,62), (94,'fixture',103,63)
                    """)
            }
            let page = try jsonObject(await CoreCall.run("storePort.pushPage",
                #"{"device":"fixture","table":"hrSample","after":91,"limit":1}"#))
            let records = try XCTUnwrap(page["value"] as? [[String: Any]])
            XCTAssertEqual(records.count, 1)
            let row = try XCTUnwrap(records.first)
            XCTAssertEqual(row["rowId"] as? Int, 93)
            XCTAssertEqual(try jsonObject(XCTUnwrap(row["key"] as? String)) as? [String: Int], ["ts": 102])
            XCTAssertEqual(try jsonObject(XCTUnwrap(row["data"] as? String)) as? [String: Int], ["bpm": 62])
            let absent = try jsonObject(await CoreCall.run("storePort.pushRecord",
                #"{"device":"fixture","table":"hrSample","rowId":92}"#))
            XCTAssertTrue(absent["value"] is NSNull)
            let invalid = try jsonObject(await CoreCall.run("storePort.pushPage",
                #"{"device":"fixture","table":"device","after":0,"limit":1}"#))
            XCTAssertEqual(invalid["error"] as? String, "decode")
        }
    }

    func testWorkoutReceiptReadAndHalfOpenWindowPreserveRoute() async throws {
        try await withStore { _, _ in
            let batch = """
                {"rows":[
                  {"deviceId":"fixture","startTs":100,"endTs":150,"sport":"walk","source":"manual","routePolyline":"a+b"},
                  {"deviceId":"fixture","startTs":200,"endTs":250,"sport":"run","source":"manual"}
                ]}
                """
            for changed in [true, false] {
                let receipt = try jsonObject(await CoreCall.run("storePort.upsertWorkouts", batch))
                XCTAssertEqual((receipt["value"] as? [String: Bool])?["changed"], changed)
            }
            let reply = try jsonObject(await CoreCall.run("storePort.workouts",
                #"{"deviceId":"fixture","from":100,"to":200,"limit":2}"#))
            let rows = try XCTUnwrap(reply["value"] as? [[String: Any]])
            XCTAssertEqual(rows.compactMap { $0["sport"] as? String }, ["walk", "run"])
            XCTAssertEqual(rows.first?["routePolyline"] as? String, "a+b")
            let window = try jsonObject(await CoreCall.run("storePort.pushWindow",
                #"{"device":"fixture","table":"workout","window":{"startTsInclusive":100,"endTsExclusive":200},"limit":2}"#))
            let records = try XCTUnwrap(window["value"] as? [[String: String]])
            XCTAssertEqual(records.count, 1)
            let key = try jsonObject(XCTUnwrap(records.first?["key"]))
            XCTAssertEqual(key["startTs"] as? Int, 100)
            XCTAssertEqual(key["sport"] as? String, "walk")
            let data = try jsonObject(XCTUnwrap(records.first?["data"]))
            XCTAssertEqual(data["routePolyline"] as? String, "a+b")
            XCTAssertTrue(data["notes"] is NSNull)
            for track in ["walk", "activity"] {
                let occupied = try jsonObject(await CoreCall.run("storePort.workoutOccupied",
                    #"{"owner":"fixture","start":100,"sport":"walk","track":"\#(track)","detectedStart":99,"generation":1}"#))
                XCTAssertEqual(occupied["value"] as? Bool, true)
            }
        }
    }

    func testHealthConnectTitleReplacementRefusalSurvivesReopenAndOneRetry() async throws {
        try await withStore { _, directory in
            let path = directory.appendingPathComponent("integrity.sqlite").path
            try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    INSERT INTO workout(deviceId,startTs,endTs,sport,source,notes,routePolyline) VALUES
                        ('health-connect',100,200,'Fixture run','health-connect','Fixture run','synthetic'),
                        ('health-connect',100,200,'Cycling','health-connect','other','sibling'),
                        ('other',100,200,'Fixture run','health-connect','Fixture run','foreign');
                    CREATE TRIGGER refuse_hc_run BEFORE INSERT ON workout
                    WHEN NEW.deviceId = 'health-connect' AND NEW.sport = 'Running'
                    BEGIN SELECT RAISE(ABORT,'synthetic workout refusal'); END
                    """)
            }
            func replace() async throws -> [String: Any] {
                return try jsonObject(await CoreCall.run("storePort.upsertWorkouts", """
                    {"rows":[{"deviceId":"health-connect","startTs":100,"endTs":200,
                              "sport":"Running","source":"health-connect","notes":"Fixture run"}],
                     "replacingHealthConnectTitles":[{"deviceId":"health-connect","startTs":100,"endTs":200,
                              "sport":"Fixture run","source":"health-connect","notes":"Fixture run","routePolyline":"synthetic"}]}
                    """))
            }
            func snapshot(_ db: Database) throws -> [String] {
                try String.fetchAll(db, sql: """
                    SELECT deviceId || '/' || sport || '/' || notes || '/' || IFNULL(routePolyline,'-')
                    FROM workout ORDER BY deviceId, sport
                    """)
            }
            let sibling = "health-connect/Cycling/other/sibling"
            let foreign = "other/Fixture run/Fixture run/foreign"
            let failed = try await replace()
            XCTAssertEqual(failed["error"] as? String, "invalid")
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), [sibling, "health-connect/Fixture run/Fixture run/synthetic", foreign])
                try db.execute(sql: "DROP TRIGGER refuse_hc_run")
            }
            let retried = try await replace()
            XCTAssertEqual((retried["value"] as? [String: Bool])?["changed"], true)
            let corrected = [sibling, "health-connect/Running/Fixture run/synthetic", foreign]
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), corrected)
            }
            let replay = try await replace()
            XCTAssertEqual((replay["value"] as? [String: Bool])?["changed"], false)
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), corrected)
            }
        }
    }

    func testHealthConnectTitleCorrectionKeepsFreshDetailsAndCannotReplayDeletedData() async throws {
        try await withStore { _, directory in
            let path = directory.appendingPathComponent("integrity.sqlite").path
            let old = """
                {"deviceId":"health-connect","startTs":100,"endTs":200,"sport":"Fixture run",
                 "source":"health-connect","notes":"Fixture run","distanceM":1200,"routePolyline":"old",
                 "energyKcal":55,"avgHr":120,"maxHr":170,"strain":6.5}
                """
            let fresh = """
                {"deviceId":"health-connect","startTs":100,"endTs":200,"sport":"Running",
                 "source":"health-connect","notes":"Fixture run","distanceM":0,"routePolyline":"new",
                 "avgHr":124,"maxHr":166}
                """
            func correct(_ rows: String) async throws -> [String: Any] {
                try jsonObject(await CoreCall.run("storePort.upsertWorkouts",
                    #"{"rows":[\#(rows)],"replacingHealthConnectTitles":[\#(old)]}"#))
            }
            let seed = try jsonObject(await CoreCall.run("storePort.upsertWorkouts", #"{"rows":[\#(old)]}"#))
            XCTAssertEqual((seed["value"] as? [String: Bool])?["changed"], true)
            let ambiguous = try await correct(fresh + "," + fresh.replacingOccurrences(of: "Running", with: "Cycling"))
            XCTAssertEqual(ambiguous["error"] as? String, "invalid")
            let resized = try await correct(fresh.replacingOccurrences(of: "200", with: "201"))
            XCTAssertEqual(resized["error"] as? String, "invalid")
            for changed in [true, false] {
                let receipt = try await correct(fresh)
                XCTAssertEqual((receipt["value"] as? [String: Bool])?["changed"], changed)
            }
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try String.fetchAll(db, sql: "SELECT sport FROM workout"), ["Running"])
                XCTAssertEqual(try Int.fetchOne(db, sql: """
                    SELECT COUNT(*) FROM workout WHERE distanceM = 0 AND routePolyline = 'new'
                        AND avgHr = 124 AND maxHr = 166 AND energyKcal = 55 AND strain = 6.5
                    """), 1)
                try db.execute(sql: "DELETE FROM workout")
            }
            let deleted = try await correct(fresh)
            XCTAssertEqual(deleted["error"] as? String, "stale")
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM workout"), 0)
            }
        }
    }

    func testHealthConnectTitleCleanupRefusesStaleAndProtectedRowsAndRollsBackInsert() async throws {
        try await withStore { _, directory in
            let path = directory.appendingPathComponent("integrity.sqlite").path
            try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    INSERT INTO workout(deviceId,startTs,endTs,sport,source,notes) VALUES
                        ('health-connect',100,200,'Fixture run','health-connect','edited')
                    """)
            }
            func replace(title: String = "Fixture run") async throws -> String? {
                let reply = try jsonObject(await CoreCall.run("storePort.upsertWorkouts", """
                    {"rows":[{"deviceId":"health-connect","startTs":100,"endTs":200,
                              "sport":"Running","source":"health-connect","notes":"\(title)"}],
                     "replacingHealthConnectTitles":[{"deviceId":"health-connect","startTs":100,"endTs":200,
                              "sport":"Fixture run","source":"health-connect","notes":"Fixture run"}]}
                    """))
                return reply["error"] as? String
            }
            func snapshot(_ db: Database) throws -> [String] {
                try String.fetchAll(db, sql: "SELECT sport || '/' || source || '/' || notes FROM workout ORDER BY sport")
            }
            let stale = try await replace()
            XCTAssertEqual(stale, "stale")
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), ["Fixture run/health-connect/edited"])
                try db.execute(sql: "UPDATE workout SET notes = 'Fixture run'")
            }
            let unmatched = try await replace(title: "Other title")
            XCTAssertEqual(unmatched, "invalid")
            let original = "Fixture run/health-connect/Fixture run"
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), [original])
                try db.execute(sql: """
                    INSERT INTO workout(deviceId,startTs,endTs,sport,source,notes) VALUES
                        ('health-connect',100,200,'Running','manual','protected')
                    """)
            }
            let protected = try await replace()
            XCTAssertEqual(protected, "stale")
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), [original, "Running/manual/protected"])
                try db.execute(sql: """
                    DELETE FROM workout WHERE source = 'manual';
                    INSERT INTO dismissedWorkout(deviceId,startTs,endTs) VALUES ('health-connect',100,200)
                    """)
            }
            let dismissed = try await replace()
            XCTAssertEqual(dismissed, "stale")
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), [original])
                try db.execute(sql: """
                    DELETE FROM dismissedWorkout WHERE deviceId = 'health-connect';
                    CREATE TRIGGER refuse_cleanup BEFORE DELETE ON workout
                    BEGIN SELECT RAISE(ABORT,'synthetic cleanup refusal'); END
                    """)
            }
            let failed = try await replace()
            XCTAssertEqual(failed, "invalid")
            try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try snapshot(db), [original])
            }
        }
    }

    func testDismissalRollsBackAndRetriesOnceAfterReopen() async throws {
        try await withStore { _, directory in
            let path = directory.appendingPathComponent("integrity.sqlite").path
            _ = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    INSERT INTO workout(deviceId,startTs,endTs,sport,source) VALUES
                        ('fixture',100,200,'run','fixture-noop'), ('fixture',100,200,'walk','manual');
                    CREATE TRIGGER fail_delete BEFORE DELETE ON workout
                    BEGIN SELECT RAISE(ABORT,'after tombstone'); END
                    """)
            }
            let request = #"{"deviceId":"fixture","startTs":100,"sport":"run","dismissedAt":210}"#
            for op in ["storePort.insertDismissed", "storePort.deleteWorkoutsBySport"] {
                let result = try jsonObject(await CoreCall.run(op, request))
                XCTAssertEqual(result["error"] as? String, "invalid")
            }
            let failed = try jsonObject(await CoreCall.run("storePort.dismissDetected", request))
            XCTAssertEqual(failed["error"] as? String, "invalid")
            let reopened = try await mutateStoppedSession(path: path) { db in
                XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM dismissedWorkout"), 0)
                XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM workout"), 2)
                try db.execute(sql: "DROP TRIGGER fail_delete")
            }
            for changed in [true, false] {
                let result = try jsonObject(await CoreCall.run("storePort.dismissDetected", request))
                XCTAssertEqual(result["changed"] as? Bool, changed)
                XCTAssertEqual(result["dismissed"] as? Bool, true)
            }
            let manual = try jsonObject(await CoreCall.run("storePort.dismissDetected", request.replacingOccurrences(of: "run", with: "walk")))
            XCTAssertEqual(manual["changed"] as? Bool, false)
            XCTAssertEqual(manual["dismissed"] as? Bool, false)
            let (dismissedEnds, survivorSports) = try Self.readSQLiteSnapshot(at: path) { db in
                (
                    try Int.fetchAll(db, sql: "SELECT endTs FROM dismissedWorkout"),
                    try String.fetchAll(db, sql: "SELECT sport FROM workout")
                )
            }
            XCTAssertEqual(dismissedEnds, [200])
            let receipts = try await reopened.withSleepUndoRead { ctx in
                try ctx.undoableTaps(nowMs: reopened.clockNowMs())
            }
            XCTAssertEqual(receipts.map(\.name), ["run"])
            XCTAssertEqual(survivorSports, ["walk"])
        }
    }

    func testRetiredRoutesRejectEvenValidPayloadsWithoutOpeningFilesOrWriting() async throws {
        try await withStore { store, directory in
            let other = directory.appendingPathComponent("goose_biohack.sqlite")
            let insert = #"{"sql":"INSERT INTO metricSeries (deviceId, day, key, value) VALUES ('fixture', '2025-01-02', 'steps', 5000)"}"#
            let attach = #"{"sql":"ATTACH DATABASE ? AS journal","args":["\#(other.path)"]}"#
            let vacuum = #"{"sql":"Vacuum INTO ?","args":["\#(other.path)"]}"#
            let before = try await store.analysisInputRevision(deviceId: id, from: hot, to: hot + 86_400)
            for (op, payloads) in [
                ("sql.query", [#"{"sql":"SELECT 1 AS attachment"}"#, attach.replacingOccurrences(of: "ATTACH", with: "attach"), #"{"sql":"select 1;\n ATTACH 'x' as y"}"#]),
                ("sql.exec", [#"{"statements":[\#(insert)]}"#, #"{"statements":[\#(attach)]}"#]),
                ("sql.execBatch", [#"{"batches":[[\#(insert)]]}"#, #"{"batches":[[\#(insert)],[\#(vacuum)]]}"#,
                                   #"{"batches":[[\#(attach)]]}"#]),
            ] {
                for payload in ["{}"] + payloads {
                    let result = try jsonObject(await CoreCall.run(op, payload))
                    XCTAssertEqual(result["error"] as? String, "unknownOp", op)
                }
            }
            XCTAssertFalse(FileManager.default.fileExists(atPath: other.path))
            let after = try await store.analysisInputRevision(deviceId: id, from: hot, to: hot + 86_400)
            XCTAssertEqual(before, after)
            let control = try jsonObject(await CoreCall.run("storePort.metricSeriesCount", #"{"deviceId":"fixture"}"#))
            XCTAssertEqual(control["value"] as? Int, 0)
        }
    }

    private func argsJSON(_ object: [String: Any]) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    /// The Android app reads the live core store only through these calls (Kotlin `CoreStoreFile`): each runs on the core's
    /// own SQLite beside the session's open pool, which keeps working.
    func testStoreFileCallsReadTheLiveStoreOnTheCoresOwnSQLite() async throws {
        try await withStore { store, directory in
            let path = try XCTUnwrap(ShadowSession.storeAndPath?.path)
            let verified = try jsonObject(await CoreCall.run("storeFile.verify", try argsJSON(["path": path])))
            XCTAssertEqual(verified["ok"] as? Bool, true)

            let copy = directory.appendingPathComponent("copy.sqlite")
            let snapshot = try jsonObject(await CoreCall.run("storeFile.snapshot", try argsJSON(["path": path, "dest": copy.path])))
            XCTAssertEqual(snapshot["ok"] as? Bool, true)
            XCTAssertNil(DatabaseIntegrity.quickCheckFailure(atPath: copy.path))
            let refused = try jsonObject(await CoreCall.run("storeFile.snapshot", try argsJSON(["path": path])))
            XCTAssertEqual(refused["error"] as? String, "invalid")

            // The session's pool still writes after the core's reads beside it.
            let written = try await store.upsertMetricSeries(
                [MetricPoint(day: "2025-01-02", key: "steps", value: 1)],
                deviceId: "fixture"
            )
            XCTAssertEqual(written, 1)

            let missing = try jsonObject(await CoreCall.run("storeFile.verify", try argsJSON(["path": directory.appendingPathComponent("gone/noop-core.sqlite").path])))
            XCTAssertEqual(missing["ok"] as? Bool, false)
            XCTAssertEqual(missing["cannotOpen"] as? Bool, false, "nothing was read, so nothing is known of the file")
            XCTAssertEqual(missing["notRead"] as? Bool, true)

            let broken = directory.appendingPathComponent("broken/noop-core.sqlite")
            try FileManager.default.createDirectory(at: broken.deletingLastPathComponent(), withIntermediateDirectories: true)
            try Data(repeating: 0x5A, count: 4096).write(to: broken)
            let unreadable = try jsonObject(await CoreCall.run("storeFile.verify", try argsJSON(["path": broken.path])))
            XCTAssertEqual(unreadable["ok"] as? Bool, false)
            XCTAssertEqual(unreadable["cannotOpen"] as? Bool, true)
            XCTAssertEqual(unreadable["notRead"] as? Bool, false)
        }
    }

    /// The three calls open only the core's own store: any other database (the dose journal first of all) is refused before
    /// anything opens it, and a copy never goes over a file that exists.
    func testStoreFileCallsRefuseEveryFileButTheCoresOwnStore() async throws {
        try await withStore { _, directory in
            let journal = directory.appendingPathComponent("goose_biohack.sqlite")
            let queue = try DatabaseQueue(path: journal.path)
            try await queue.write { db in try db.execute(sql: "CREATE TABLE foodLogEntry (id TEXT PRIMARY KEY)") }
            // WAL, as the app's journal is: any later open of the file (the core's read-only connection first of all)
            // leaves a -wal or -shm beside it, so the assertions below see an open that should not have happened.
            // Awaited like the gate's repair above: in an async test GRDB resolves the async overload.
            _ = try await queue.writeWithoutTransaction { db in try String.fetchOne(db, sql: "PRAGMA journal_mode=WAL") }
            try queue.close()
            XCTAssertFalse(FileManager.default.fileExists(atPath: journal.path + "-wal"), "closing the fixture left no -wal")
            let before = try Data(contentsOf: journal)
            let copy = directory.appendingPathComponent("copy.sqlite")
            for (op, args) in [
                ("storeFile.verify", ["path": journal.path] as [String: Any]),
                ("storeFile.foodRows", ["path": journal.path, "ids": ["x"]]),
                ("storeFile.snapshot", ["path": journal.path, "dest": copy.path]),
            ] {
                let answer = try jsonObject(await CoreCall.run(op, try argsJSON(args)))
                XCTAssertEqual(answer["error"] as? String, "notTheCoreStore", op)
            }
            XCTAssertFalse(FileManager.default.fileExists(atPath: copy.path))
            XCTAssertFalse(FileManager.default.fileExists(atPath: journal.path + "-wal"), "the journal was never opened")
            XCTAssertFalse(FileManager.default.fileExists(atPath: journal.path + "-shm"), "the journal was never opened")
            XCTAssertEqual(try Data(contentsOf: journal), before)

            // The session's own store, and a file named as the app names it, are accepted.
            let live = try XCTUnwrap(ShadowSession.storeAndPath?.path)
            XCTAssertTrue(CoreStoreFile.isCoreStore(live))
            XCTAssertTrue(CoreStoreFile.isCoreStore(directory.appendingPathComponent("core/noop-core.sqlite").path))
            XCTAssertFalse(CoreStoreFile.isCoreStore(directory.appendingPathComponent("noop-core.sqlite.bak").path))

            // A copy never overwrites an existing file.
            try Data("keep".utf8).write(to: copy)
            let overwrite = try jsonObject(await CoreCall.run("storeFile.snapshot", try argsJSON(["path": live, "dest": copy.path])))
            XCTAssertEqual(overwrite["error"] as? String, "destinationExists")
            XCTAssertEqual(try Data(contentsOf: copy), Data("keep".utf8))
        }
    }

    /// The ops the Android app may still send while its core-store latch is set (Kotlin `CoreRuntime.readsWhileLatched`, held
    /// to this same fixture by `CoreStoreLatchTest`) are all pure reads here.
    func testEveryOpTheAppSendsWhileItsStoreIsLatchedIsAPureRead() throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "reads-while-store-latched", withExtension: "txt", subdirectory: "Fixtures"))
        let ops = Set(try String(contentsOf: url, encoding: .utf8).split(separator: "\n").map(String.init).filter { !$0.isEmpty })
        XCTAssertFalse(ops.isEmpty)
        XCTAssertTrue(ops.isSubset(of: CoreCall.pureReadOps), "not pure reads: \(ops.subtracting(CoreCall.pureReadOps).sorted())")
        // A pure read of the defaults that starts a pass which writes the store is not one of them.
        XCTAssertFalse(ops.contains("analysis.background"))
        XCTAssertFalse(ops.contains("storePort.hideDismissedSleepFromManagement"))
        XCTAssertFalse(CoreCall.pureReadOps.contains("storePort.hideDismissedSleepFromManagement"))
        XCTAssertEqual(ops.filter { $0.hasPrefix("storePort.") }, CoreCall.pureReadOps.filter { $0.hasPrefix("storePort.") })
        XCTAssertTrue(ops.isDisjoint(with: ["sql.query", "sql.exec", "sql.execBatch", "biohack.undoStackBatch", "biohack.reconstituteVial"]))
    }

    /// Every `biohack.*` op that opens the dose journal closes it before it answers (`CoreBiohack.closeBeforeAnswering`).
    /// Android's own SQLite reopens the file as soon as the answer arrives (Kotlin `BiohackFileGate`), and the two
    /// libraries must never hold it at once: each one's close deletes the `-wal` the other is still writing to.
    func testEveryBiohackOpThatOpensTheDoseJournalClosesItBeforeAnswering() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let journal = directory.appendingPathComponent("goose_biohack.sqlite")
        // 2026-03-07 23:30 Perth (UTC+8), with one 100 mg coffee two hours earlier.
        let now: Int64 = 1_772_897_400
        let seed = try SqliteBiohackStore(path: journal.path, zone: .fixed(offsetSec: 28_800), clock: { now },
                                          observesSuspensionNotifications: false)
        try await seed.logDose(try DoseEvent("caf-1", "caffeine", "Caffeine", 100, now - 7_200,
                                             Pharmacokinetics.caffeineHalfLifeHours, doseAmount: 100, doseUnit: .mg))
        try seed.writer.close()
        XCTAssertFalse(FileManager.default.fileExists(atPath: journal.path + "-wal"), "closing the fixture left no -wal")

        let zone: [String: Any] = ["offsetSec": 28_800]
        let draft: [String: Any] = ["id": "draft", "compoundId": "caffeine", "amount": 50.0, "unit": "MG",
                                    "takenAtEpochSec": now]
        for (op, args) in [
            // The four ops spec §2 adds that open the store.
            ("biohack.caffeineAtBedtime",
             ["dbPath": journal.path, "zone": zone, "nowEpochSec": now, "bedtimeEpochSec": now + 1_800] as [String: Any]),
            ("biohack.caffeineOnBoard", ["dbPath": journal.path, "zone": zone, "nowEpochSec": now]),
            ("biohack.mealTiming", ["dbPath": journal.path, "zone": zone, "nowEpochSec": now, "dayIso": "2026-03-07"]),
            ("biohack.dosePreview", ["dbPath": journal.path, "zone": zone, "nowEpochSec": now, "draft": draft]),
            // Two of the twelve that already closed it, so a regression there fails here too.
            ("biohack.snapshot24h", ["dbPath": journal.path, "zone": zone, "nowEpochSec": now]),
            ("biohack.dueGroups", ["dbPath": journal.path, "zone": zone, "nowEpochSec": now]),
            ("biohack.doorBundle", ["dbPath": journal.path, "zone": zone, "nowEpochSec": now, "todayIso": "2026-03-07"]),
        ] {
            let routed = await CoreBiohack.run(op, try argsJSON(args))
            let answer = try jsonObject(try XCTUnwrap(routed, "\(op) is not routed"))
            XCTAssertNil(answer["error"], "\(op) failed: \(answer)")
        }
        // The one store of the process stays open between the calls, until `biohack.releaseStore` runs.
        XCTAssertFalse(CoreV3TestSupport.isHeldByNobody(journal.path), "nothing is open, so this test would show nothing")
        _ = await CoreCall.run(CoreInternalLifecycleHook.releaseStore, #"{"dbPath":"\#(journal.path)"}"#)
        XCTAssertTrue(CoreV3TestSupport.isHeldByNobody(journal.path), "biohack.releaseStore left the journal open")
    }

    /// One fixture of SQL value → text, shared with the Android test of `CoreBackup.imageFoodRows` (Android's own cursor):
    /// the core gives every value the same text, so the backup's food cut hashes the same bytes on both sides.
    func testStoreFileFoodRowsMatchTheSharedCursorTextFixture() async throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "cursor-text", withExtension: "json", subdirectory: "Fixtures"))
        let cases = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [[String: Any]])
        XCTAssertFalse(cases.isEmpty)
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = directory.appendingPathComponent("noop-core.sqlite")
        let queue = try DatabaseQueue(path: store.path)
        try await queue.write { db in
            // No declared type: every value keeps the storage class its literal gives it.
            try db.execute(sql: "CREATE TABLE foodLogEntry (id TEXT PRIMARY KEY, v)")
            for (index, item) in cases.enumerated() {
                try db.execute(sql: "INSERT INTO foodLogEntry (id, v) VALUES ('c\(index)', \(try XCTUnwrap(item["sql"] as? String)))")
            }
        }
        try queue.close()
        let ids = cases.indices.map { "c\($0)" }
        let answer = try jsonObject(await CoreCall.run("storeFile.foodRows", try argsJSON(["path": store.path, "ids": ids])))
        let rows = try XCTUnwrap(answer["rows"] as? [[String: Any]])
        XCTAssertEqual(rows.count, cases.count)
        for (index, item) in cases.enumerated() {
            let columns = try XCTUnwrap(rows[index]["columns"] as? [[Any]])
            let value = try XCTUnwrap(columns.first { $0[0] as? String == "v" })
            XCTAssertEqual(value[1] as? String, item["text"] as? String, "\(item["sql"] ?? "")")
            if item["text"] is NSNull { XCTAssertTrue(value[1] is NSNull) }
        }
    }

    /// `storeFile.foodRows` gives each value as Android's `Cursor.getString` does (`CursorWindow`: `%lld`, `%g`, text), so the
    /// backup's food cut keeps the bytes earlier builds hashed.
    func testStoreFileFoodRowsGiveTheTextAndroidsCursorGave() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let food = directory.appendingPathComponent("noop-core.sqlite")
        let queue = try DatabaseQueue(path: food.path)
        try await queue.write { db in
            try db.execute(sql: "CREATE TABLE foodLogEntry (id TEXT PRIMARY KEY, label TEXT, kcal REAL, grams INTEGER, note TEXT, big REAL, data BLOB)")
            try db.execute(sql: "INSERT INTO foodLogEntry VALUES ('m1', 'Lunch', 640.0, 100, NULL, 1234567.0, NULL)")
            try db.execute(sql: "INSERT INTO foodLogEntry VALUES ('m2', 'x', 0.1, 0, 'n', 0.000012345, NULL)")
            try db.execute(sql: "INSERT INTO foodLogEntry VALUES ('m3', 'b', 1.0, 1, NULL, 1.0, x'00')")
        }
        try queue.close()

        let answer = try jsonObject(await CoreCall.run("storeFile.foodRows", try argsJSON(["path": food.path, "ids": ["m1", "gone", "m2"]])))
        let rows = try XCTUnwrap(answer["rows"] as? [[String: Any]])
        XCTAssertEqual(rows.map { $0["id"] as? String }, ["m1", "gone", "m2"])
        func texts(_ row: [String: Any]) throws -> [String: String?] {
            let columns = try XCTUnwrap(row["columns"] as? [[Any]])
            var out: [String: String?] = [:]
            for column in columns { out[column[0] as! String] = column[1] as? String }
            return out
        }
        let m1 = try texts(rows[0])
        XCTAssertEqual(m1["kcal"], "640")
        XCTAssertEqual(m1["grams"], "100")
        XCTAssertEqual(m1["big"], "1.23457e+06")
        XCTAssertEqual(m1["note"], .some(nil))
        XCTAssertNil(rows[1]["columns"], "no such row: the id alone")
        let m2 = try texts(rows[2])
        XCTAssertEqual(m2["kcal"], "0.1")
        XCTAssertEqual(m2["big"], "1.2345e-05")
        XCTAssertEqual(m2["note"], "n")

        // Android's cursor cannot give a blob as text, and neither does the core.
        let blob = try jsonObject(await CoreCall.run("storeFile.foodRows", try argsJSON(["path": food.path, "ids": ["m3"]])))
        XCTAssertEqual(blob["error"] as? String, "foodRows")
    }

    // MARK: - P0-4: Repeat Health Connect Sync Merges Non-Null Fields & Sleep Sessions

    func testImportHealthDayMergesRepeatUpdatesAndWritesSleepIndependently() async throws {
        let day = self.day
        try await withStore { store, _ in
            let noon = hot + 43_200
            // Sync 1: partial dailyMetric (restingHr only, no sleep) + no sleepSessions.
            let sync1 = """
                {"deviceId":"health-connect","day":"\(day)",
                 "dailyMetric":{"day":"\(day)","restingHr":52}}
                """
            let r1 = try jsonObject(await CoreCall.run("write.importHealthDay", sync1))
            XCTAssertEqual(r1["dailyInserted"] as? Bool, true)
            XCTAssertEqual(r1["changed"] as? Bool, true)

            // Sync 2: same wake day arrives with sleep totals (restingHr omitted/null) AND a sleepSession.
            let sync2 = """
                {"deviceId":"health-connect","day":"\(day)",
                 "dailyMetric":{"day":"\(day)","totalSleepMin":420,"deepMin":90,"efficiency":0.91},
                 "sleepSessions":[{"startTs":\(noon - 25_200),"endTs":\(noon),
                                   "stageMinutes":[{"stage":"deep","min":90},{"stage":"light","min":330}]}]}
                """
            let r2 = try jsonObject(await CoreCall.run("write.importHealthDay", sync2))
            XCTAssertEqual(r2["dailyInserted"] as? Bool, true)
            XCTAssertEqual(r2["changed"] as? Bool, true)

            // Sync 3: dailyMetric unchanged, but a new nap session arrives for the same wake day.
            let sync3 = """
                {"deviceId":"health-connect","day":"\(day)",
                 "dailyMetric":{"day":"\(day)","totalSleepMin":420,"deepMin":90,"efficiency":0.91},
                 "sleepSessions":[{"startTs":\(noon + 7_200),"endTs":\(noon + 9_000),
                                   "stageMinutes":[{"stage":"light","min":30}]}]}
                """
            let r3 = try jsonObject(await CoreCall.run("write.importHealthDay", sync3))
            XCTAssertEqual(r3["dailyInserted"] as? Bool, false)
            XCTAssertEqual(r3["changed"] as? Bool, true)

            let metrics = try await store.dailyMetrics(deviceId: "health-connect", from: day, to: day)
            let merged = try XCTUnwrap(metrics.first)
            XCTAssertEqual(merged.restingHr, 52, "existing restingHr must survive while new fields merge")
            XCTAssertEqual(merged.totalSleepMin, 420.0)
            XCTAssertEqual(merged.deepMin, 90.0)
            XCTAssertEqual(merged.efficiency, 0.91)

            let sessions = try await store.sleepSessions(deviceId: "health-connect", from: 0, to: Int.max, limit: 10)
            XCTAssertEqual(sessions.count, 2, "both overnight and nap sessions must persist despite prior dailyMetric row")
        }
    }

    // MARK: - P0-3: WearableImporter Persists 0..1 Efficiency

    func testWearableAndXiaomiImportersStoreFractionalEfficiency() async throws {
        try await withStore { store, dir in
            // 1. WearableImporter (Oura JSON with efficiency 92 and a second night without efficiencyPct -> fallback).
            let ouraFile = dir.appendingPathComponent("oura.json")
            let ouraJSON = """
                {
                  "sleep": [
                    { "day": "2026-06-01", "bedtime_start": "2026-05-31T23:00:00+00:00",
                      "bedtime_end": "2026-06-01T07:00:00+00:00", "total_sleep_duration": 25200,
                      "deep_sleep_duration": 5400, "light_sleep_duration": 14400, "rem_sleep_duration": 5400,
                      "awake_time": 1800, "efficiency": 92 },
                    { "day": "2026-06-02", "bedtime_start": "2026-06-01T23:00:00+00:00",
                      "bedtime_end": "2026-06-02T07:00:00+00:00", "total_sleep_duration": 24000,
                      "awake_time": 6000 }
                  ]
                }
                """
            try Data(ouraJSON.utf8).write(to: ouraFile)
            _ = try await WearableImporter.importExport(url: ouraFile, into: store)

            let ouraEffs = try await store.dailyMetrics(deviceId: "oura-import", from: "2026-06-01", to: "2026-06-02")
                .compactMap(\.efficiency)
            XCTAssertEqual(ouraEffs.count, 2)
            XCTAssertEqual(ouraEffs[0], 0.92, accuracy: 1e-6)
            XCTAssertEqual(ouraEffs[1], 0.80, accuracy: 1e-6) // 400 / (400 + 100)
        }
    }

    // MARK: - P1-2: CoreGoose goose.foodDay Propagates per100g, foodId, Micronutrients, and Sex

    func testCoreGooseFoodDayPropagatesMetadataAndSex() throws {
        HostTimeZone.configure(tzId: "UTC")
        defer { HostTimeZone.reset() }
        // 5 days of sugary drinks (per100g sugar_g = 11.0, bls:N100000) + high sodium.
        // Without per100g["sugar_g"], sugaryDrinks scored 10/10; with per100g["sugar_g"]=11.0, it scores 0/10.
        let baseEpoch: Int64 = Int64(try XCTUnwrap(HostTimeZone.utcMidnightEpoch(forDayKey: "2026-05-28"))) + 43_200
        func makeWeek(includeMeta: Bool) -> [[String: Any]] {
            (0..<5).map { i in
                let ts = baseEpoch + Int64(i) * 86_400
                var entry: [String: Any] = [
                    "id": "e-\(i)",
                    "loggedAtEpochSec": ts,
                    "name": "Cola",
                    "grams": 500.0,
                    "kcal": 210.0,
                    "proteinG": 0.0,
                    "carbsG": 53.0,
                    "fatG": 0.0,
                ]
                if includeMeta {
                    entry["foodId"] = "bls:N100000"
                    entry["per100g"] = ["sugar_g": 11.0]
                    entry["sodiumMg"] = 4_000.0
                }
                return entry
            }
        }
        let lastDay = HostTimeZone.dayKey(forEpoch: Int(baseEpoch + 4 * 86_400))
        let argsWithout: [String: Any] = [
            "dayIso": lastDay,
            "dayStartEpochSec": baseEpoch + 4 * 86_400,
            "entries": [],
            "activeEnergy": [],
            "weekEntries": makeWeek(includeMeta: false),
        ]
        let argsWith: [String: Any] = [
            "dayIso": lastDay,
            "dayStartEpochSec": baseEpoch + 4 * 86_400,
            "entries": [],
            "activeEnergy": [],
            "weekEntries": makeWeek(includeMeta: true),
            "sex": "male",
        ]
        func scoreOf(_ args: [String: Any]) throws -> (Double, [String: Double]) {
            let data = try JSONSerialization.data(withJSONObject: args)
            let raw = CoreGoose.run("goose.foodDay", String(decoding: data, as: UTF8.self)) ?? ""
            let obj = try jsonObject(raw)
            let ahei = try XCTUnwrap(obj["aheiWeek"] as? [String: Any])
            let score = try XCTUnwrap(ahei["score"] as? Double)
            let parts = try XCTUnwrap(ahei["parts"] as? [[String: Any]])
            var byComp: [String: Double] = [:]
            for p in parts {
                if let c = p["component"] as? String, let pts = p["points"] as? Double { byComp[c] = pts }
            }
            return (score, byComp)
        }

        let without = try scoreOf(argsWithout)
        let with = try scoreOf(argsWith)
        XCTAssertEqual(without.1["sugaryDrinks"], 10.0)
        XCTAssertEqual(with.1["sugaryDrinks"], 0.0, "per100g sugar_g + foodId must penalize sugary drinks")
        XCTAssertEqual(with.1["sodium"], 0.0, "sodiumMg must flow into AHEI sodium component")
        XCTAssertLessThan(with.0, without.0)
    }

    // MARK: - P1-8: DST-Safe LogicalDay Rollover at 04:00 Local

    func testLogicalDayRolloverStaysAtFourAmAcrossDstTransitions() {
        // Synthetic America/New_York-like transition table:
        // Spring forward 2026-03-08 02:00 EST (-5h) -> 03:00 EDT (-4h) at 1_772_953_200.
        // Fall back 2026-11-01 02:00 EDT (-4h) -> 01:00 EST (-5h) at 1_793_512_800.
        let springTransition: Int64 = 1_772_953_200 // 2026-03-08 07:00 UTC (02:00 EST -> 03:00 EDT)
        let fallTransition: Int64 = 1_793_512_800   // 2026-11-01 06:00 UTC (02:00 EDT -> 01:00 EST)
        HostTimeZone.configure(transitions: [
            [0, -18_000],
            [springTransition, -14_400],
            [fallTransition, -18_000],
        ])
        defer { HostTimeZone.reset() }

        // Spring forward: 03:30 EDT = 07:30 UTC (still < 04:00 local -> 2026-03-07).
        XCTAssertEqual(LogicalDay.key(Date(timeIntervalSince1970: TimeInterval(springTransition + 1_800))), "2026-03-07")
        // Spring forward: 04:00 EDT = 08:00 UTC (>= 04:00 local -> 2026-03-08; fixed -4h would have said 2026-03-07!).
        XCTAssertEqual(LogicalDay.key(Date(timeIntervalSince1970: TimeInterval(springTransition + 3_600))), "2026-03-08")

        // Fall back: 03:30 EST = 08:30 UTC (still < 04:00 local -> 2026-10-31; fixed -4h would have said 2026-11-01!).
        XCTAssertEqual(LogicalDay.key(Date(timeIntervalSince1970: TimeInterval(fallTransition + 9_000))), "2026-10-31")
        // Fall back: 04:00 EST = 09:00 UTC (>= 04:00 local -> 2026-11-01).
        XCTAssertEqual(LogicalDay.key(Date(timeIntervalSince1970: TimeInterval(fallTransition + 10_800))), "2026-11-01")
    }

    func testWorkoutDeleteReplaysOnlyForTheSameActionAndKey() async throws {
        try await withStore { store, _ in
            _ = try await store.upsertWorkouts([
                WorkoutRow(startTs: 100, endTs: 200, sport: "run", source: "manual", durationS: 100,
                           energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil),
                WorkoutRow(startTs: 100, endTs: 200, sport: "walk", source: "manual", durationS: 100,
                           energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil),
                WorkoutRow(startTs: 300, endTs: 400, sport: "run", source: "manual", durationS: 100,
                           energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil),
            ], deviceId: "fixture")
            let request = #"{"deviceId":"fixture","startTs":100,"sport":"run","actionId":"delete-1"}"#
            let first = try jsonObject(await CoreCall.run("workout.delete", request))
            let undoId = try XCTUnwrap(first["undoId"] as? String)
            XCTAssertEqual(first["replayed"] as? Bool, false)
            XCTAssertEqual(first["undoAvailable"] as? Bool, true)
            // A legacy tap advances the store revision. Replay must still use the original action's revision.
            let legacy = try jsonObject(await CoreCall.run("workout.delete", #"{"deviceId":"fixture","startTs":300,"sport":"run"}"#))
            XCTAssertNotEqual(try XCTUnwrap(legacy["undoId"] as? String), undoId)
            let replay = try jsonObject(await CoreCall.run("workout.delete", request))
            XCTAssertEqual(replay["undoId"] as? String, undoId)
            XCTAssertEqual(replay["replayed"] as? Bool, true)
            XCTAssertEqual(replay["undoAvailable"] as? Bool, true)
            let other = request.replacingOccurrences(of: "run", with: "walk")
            let conflict = try jsonObject(await CoreCall.run("workout.delete", other))
            XCTAssertEqual(conflict as? [String: String], ["error": "conflictingActionId"])
            let survivors = try await store.workouts(deviceId: "fixture", from: 0, to: 500, limit: 10).map(\.sport)
            XCTAssertEqual(survivors, ["walk"])

            let undo = try jsonObject(await CoreCall.run("undo.run", """
                {"zone":{"offsetSec":0},"operationId":"\(undoId)"}
                """))
            XCTAssertEqual(undo["answer"] as? String, "done")
            let consumed = try jsonObject(await CoreCall.run("workout.delete", request))
            XCTAssertEqual(consumed["undoId"] as? String, undoId)
            XCTAssertEqual(consumed["undoAvailable"] as? Bool, false)
            XCTAssertEqual(consumed["madeAtMs"] as? Int64, try XCTUnwrap(first["madeAtMs"] as? Int64))
            XCTAssertEqual(consumed["endsAtMs"] as? Int64, try XCTUnwrap(first["endsAtMs"] as? Int64))
            let restored = try await store.workouts(deviceId: "fixture", from: 0, to: 500, limit: 10)
            XCTAssertEqual(restored.map(\.sport).sorted(), ["run", "walk"])

            let fresh = request.replacingOccurrences(of: "delete-1", with: "delete-2")
            let freshReceipt = try jsonObject(await CoreCall.run("workout.delete", fresh))
            let freshID = try XCTUnwrap(freshReceipt["undoId"] as? String)
            XCTAssertNotEqual(freshID, undoId)
            _ = try await store.deviceRegistry.clearRecordings("fixture")
            let erased = try jsonObject(await CoreCall.run("workout.delete", fresh))
            XCTAssertEqual(erased["undoId"] as? String, freshID)
            XCTAssertEqual(erased["undoAvailable"] as? Bool, false)
            XCTAssertEqual(try CoreWrite.workoutDeleteRevision(store: store), 3)
        }
    }

    func testFootprintReusesKnownCountsAndRecountsPositiveCompactedStreams() async throws {
        try await withStore { store, _ in
            _ = try await store.insert(
                Streams(
                    hr: [HRSample(ts: 100, bpm: 75)],
                    rr: [RRInterval(ts: 100, rrMs: 800, srcChannel: nil)],
                    events: [WhoopEvent(ts: 100, kind: "test", payload: [:])]
                ),
                deviceId: "fixture",
                clock: .strapClockRaw
            )
            // Deliberately different logical counts make a redundant physical recount observable.
            let physical = try await store.storageByteEstimates(sampleRows: 1)
            let request = """
                {"logicalCounts":[{"key":"events","count":3},{"key":"rr","count":0},{"key":"hr","count":900}],"sampleRows":1}
                """
            let reply = try jsonObject(await CoreCall.run("storePort.storageFootprint", request))
            let rows = try XCTUnwrap(reply["value"] as? [[String: Any]])
            XCTAssertEqual(rows.compactMap { $0["key"] as? String }, ["events", "rr", "hr", "coldHourBlock"])
            guard rows.count == 4 else { return XCTFail("Missing footprint row") }
            XCTAssertEqual(rows[0]["bytes"] as? Int, 3 * (try XCTUnwrap(physical["events"])))
            XCTAssertGreaterThan(try XCTUnwrap(physical["rr"]), 0)
            XCTAssertTrue(rows[1]["bytes"] is NSNull)
            XCTAssertEqual(rows[2]["bytes"] as? Int, try XCTUnwrap(physical["hr"]))
        }
    }
}
