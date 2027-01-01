import Foundation
import GRDB
@testable import NoopCore
import WhoopProtocol
import WhoopStore
import XCTest

final class CoreWriteTests: XCTestCase {
    private let day = "2025-01-02"
    private let hot = 1_735_776_000
    private let id = "fixture"

    private struct Reply: Decodable {
        let ok, changed, dailyInserted: Bool?
        let error, field: String?
        let count: Int?
        let rowids: [String: [Int64]]?
    }

    private func call(_ op: String, _ json: String) async throws -> Reply {
        let answer = await CoreCall.run("write." + op, json)
        return try JSONDecoder().decode(Reply.self, from: Data(answer.utf8))
    }

    private func withStore(_ body: (WhoopStore, String) async throws -> Void) async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let path = directory.appendingPathComponent("write.sqlite").path
        addTeardownBlock {
            // A test may have reopened the file, so look up its current session at teardown.
            try await Self.closeSession(at: path)
            try FileManager.default.removeItem(at: directory)
        }
        try await body(startSession(at: path), path)
    }

    private func startSession(at path: String) throws -> WhoopStore {
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: id), 0)
        return try XCTUnwrap(ShadowSession.activeStore(forPath: path))
    }

    private func expectError(_ op: String, _ json: String, _ error: String, field: String? = nil) async throws {
        let reply = try await call(op, json)
        XCTAssertEqual(reply.error, error)
        XCTAssertEqual(reply.field, field)
        XCTAssertNil(reply.ok)
    }

    private func expectChange(_ op: String, _ json: String, changed: Bool = true, daily: Bool? = nil) async throws {
        let reply = try await call(op, json)
        XCTAssertNil(reply.error, reply.error ?? "")
        XCTAssertEqual(reply.ok, true)
        XCTAssertEqual(reply.changed, changed)
        XCTAssertEqual(reply.dailyInserted, daily)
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

    private static func closeSession(at path: String) async throws {
        guard let session = ShadowSession.storeAndPath, session.path == path else { return }
        let drained = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        XCTAssertTrue(drained, "The fixture session must finish queued work before closing")
        ShadowSession.stop()
        #if !os(Android)
        // stop() retires the writer but leaves the store available to CoreCall readers.
        ShadowSession.detachReader()
        #endif
        try session.store.close()
    }

    @discardableResult
    private func mutateStoppedSession(path: String, _ mutate: (Database) throws -> Void) async throws -> WhoopStore {
        try await Self.closeSession(at: path)
        try Self.mutateOfflineSQLite(at: path, mutate)
        return try startSession(at: path)
    }

    private func values(_ store: WhoopStore, _ sql: String) async throws -> [String] {
        try Self.readSQLiteSnapshot(at: store.databasePath) { try String.fetchAll($0, sql: sql) }
    }

    private func expectRows(_ store: WhoopStore, _ sql: String, _ expected: [String]) async throws {
        let actual = try await values(store, sql)
        XCTAssertEqual(actual, expected, sql)
    }

    private func expectSequence(_ store: WhoopStore, _ expected: Int) async throws {
        let seq = try await store.sensorWriteSeq()
        XCTAssertEqual(seq, expected)
    }

    func testMalformedBlankAndUnknownRequestsFailClosed() async throws {
        try await withStore { store, _ in
            for op in ["ingestBatch", "importHealthDay", "sleepMutation", "custody"] {
                try await expectError(op, "{", "invalidRequest")
            }
            try await expectError("ingestBatch", #"{"deviceId":" "}"#, "invalidRequest", field: "deviceId")
            try await expectError("importHealthDay", #"{"deviceId":" ","day":"2025-01-02"}"#, "invalidRequest", field: "deviceId")
            try await expectError("custody", #"{"deviceId":" ","action":"unpair"}"#, "invalidRequest", field: "deviceId")
            try await expectError("custody", #"{"deviceId":"fixture","action":"purgeEverything"}"#, "invalidRequest", field: "action")
            try await expectError("ingestBatch", """
                {"deviceId":"fixture","hrSamples":[{"ts":\(hot),"bpm":60,"tsSource":"strap-clock-raw"}],
                 "rrIntervals":[{"ts":-1,"rrMs":800,"tsSource":"strap-clock-raw"}]}
                """, "invalidRequest", field: "rrIntervals")
            try await expectError("ingestBatch", """
                {"deviceId":"fixture","hrSamples":[{"ts":\(hot),"bpm":60,"tsSource":"phone-receipt"}]}
                """, "invalidRequest", field: "hrSamples")
            try await expectRows(store, "SELECT deviceId FROM hrSample UNION ALL SELECT deviceId FROM rrInterval UNION ALL SELECT deviceId FROM dailyMetric", [])
            try await expectSequence(store, 0)
        }
    }

    func testAndroidIngestReturnsActualRowidsWithoutCountingAlternatesOrDuplicates() async throws {
        try await withStore { initialStore, path in
            var store = initialStore
            let request = """
                {"deviceId":"fixture","returnRowids":true,
                 "hrSamples":[{"ts":\(hot),"bpm":0,"tsSource":"strap-clock-raw","synced":1},
                              {"ts":\(hot),"bpm":62,"tsSource":"strap-clock-corrected"}],
                 "rrIntervals":[{"ts":\(hot),"rrMs":500,"tsSource":"strap-clock-raw","srcChannel":7,
                                 "seq":2,"ord":8,"tsSuspect":1,"synced":1}],
                 "spo2Samples":[{"ts":\(hot),"red":12,"ir":14}],
                 "skinTempSamples":[{"ts":\(hot),"raw":3310,"aux1Raw":330}],
                 "gravitySamples":[{"ts":\(hot),"x":0,"y":0,"z":1}]}
                """
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    CREATE TRIGGER fail_alternate BEFORE INSERT ON hrSampleAlt
                    BEGIN SELECT RAISE(ABORT, 'alternates rejected'); END
                    """)
            }
            try await expectError("ingestBatch", request, "writeFailed")
            try await expectRows(store, "SELECT bpm FROM hrSample", [])
            store = try await mutateStoppedSession(path: path) { try $0.execute(sql: "DROP TRIGGER fail_alternate") }

            let reply = try await call("ingestBatch", request)
            XCTAssertEqual(reply.changed, true)
            let tables = ["hrSamples": "hrSample", "rrIntervals": "rrInterval", "spo2Samples": "spo2Sample",
                          "skinTempSamples": "skinTempSample", "gravitySamples": "gravitySample"]
            for (stream, table) in tables {
                let persisted = try await values(store, "SELECT rowid FROM \(table)").compactMap(Int64.init)
                XCTAssertFalse(persisted.isEmpty)
                XCTAssertEqual(reply.rowids?[stream], stream == "hrSamples" ? persisted + [-1] : persisted)
            }
            try await expectRows(store, "SELECT json_array(seq, ord, tsSuspect, synced) FROM rrInterval", ["[2,8,1,1]"])
            try await expectRows(store, "SELECT bpm FROM hrSampleAlt", ["62"])
            let replay = try await call("ingestBatch", request)
            XCTAssertEqual(replay.changed, false)
            XCTAssertEqual(replay.rowids, reply.rowids?.mapValues { $0.map { _ in -1 } })
        }
    }

    func testIngestRollsBackOnSQLiteFailureAfterFirstStream() async throws {
        try await withStore { _, path in
            let store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    CREATE TRIGGER fail_battery BEFORE INSERT ON battery WHEN NEW.mv = -1
                    BEGIN SELECT RAISE(ABORT, 'fixture battery rejected'); END
                    """)
            }
            let good = """
                {"deviceId":"fixture","hrSamples":[{"ts":\(hot),"bpm":60,"tsSource":"strap-clock-raw"}],
                 "batterySamples":[{"ts":\(hot),"mv":3700}]}
                """
            try await expectError("ingestBatch", good.replacingOccurrences(of: "3700", with: "-1"), "writeFailed")
            try await expectRows(store, "SELECT deviceId FROM hrSample UNION ALL SELECT deviceId FROM battery", [])
            try await expectSequence(store, 0)
            try await expectChange("ingestBatch", good)
            try await expectRows(store, "SELECT bpm FROM hrSample", ["60"])
            try await expectRows(store, "SELECT mv FROM battery", ["3700"])
            try await expectSequence(store, 1)
        }
    }

    func testIdenticalPhoneAndStrapRrReplaySurvivesColdBoundaryAndReopen() async throws {
        try await withStore { store, path in
            let cold = hot - 1
            func beat(_ ts: Int, _ provenance: String, _ channel: Int, _ transport: Int, _ receive: String) -> String {
                """
                {"ts":\(ts),"rrMs":800,"tsSource":"\(provenance)","srcChannel":\(channel),"transport":\(transport)\(receive)}
                """
            }
            let coldPhone = beat(cold, "phone-receipt", 7, 3, ",\"recvMs\":1735776000123")
            let hotPhone = beat(hot, "phone-receipt", 7, 3, ",\"recvMs\":1735776000456")
            let coldStrap = beat(cold, "strap-clock-corrected", 5, 2, "")
            let hotStrap = beat(hot, "strap-clock-corrected", 5, 2, "")
            let initial = """
                {"deviceId":"fixture","hrSamples":[{"ts":\(cold),"bpm":61,"tsSource":"strap-clock-raw"}],
                 "rrIntervals":[\(coldPhone),\(coldPhone)]}
                """
            try await expectChange("ingestBatch", initial)
            let compacted = try await store.compactColdHours(olderThanDays: 0, maxHoursPerRun: 1, nowSec: Int64(hot))
            XCTAssertEqual(compacted.hoursCompacted, 1)
            // Same eight rows and wire clocks as the JVM serialization fixture.
            let batch = """
                {"deviceId":"fixture","rrIntervals":[\(coldPhone),\(coldPhone),\(coldStrap),\(coldStrap),\(hotPhone),\(hotPhone),\(hotStrap),\(hotStrap)]}
                """
            try await expectChange("ingestBatch", batch)
            try await expectSequence(store, 2)
            let before = try await rrState(store)
            XCTAssertEqual(before.cold.rr.map(\.seq), [0, 1])
            XCTAssertEqual(before.cold.rr.map(\.srcChannel), [5, 5])
            XCTAssertEqual(before.cold.rr.map(\.tsSource), ["phone-receipt", "phone-receipt"])
            XCTAssertEqual(before.cold.rr.map(\.recvMs), [1_735_776_000_123, 1_735_776_000_123])
            XCTAssertEqual(before.hot, ["[1735776000,800,0,0,5,3,\"phone-receipt\",1735776000456]",
                                        "[1735776000,800,1,1,5,3,\"phone-receipt\",1735776000456]"])
            let revision = try await store.analysisInputRevision(deviceId: id, from: cold, to: hot)
            XCTAssertEqual(revision, AnalysisInputRevision(inputRevision: 2, deviceRevision: 0))
            try await expectChange("ingestBatch", batch, changed: false)
            try await expectSequence(store, 2)
            try await Self.closeSession(at: path)
            let reopened = try startSession(at: path)
            let after = try await rrState(reopened)
            XCTAssertEqual(after.cold, before.cold)
            XCTAssertEqual(after.hot, before.hot)
            try await expectSequence(reopened, 2)
            try await expectChange("ingestBatch", batch, changed: false)
        }
    }

    func testReplayDoesNotCopyLateHotBeatIntoTheArchivedHour() async throws {
        try await withStore { store, _ in
            let cold = hot - 1
            try await store.insert(Streams(hr: [HRSample(ts: cold, bpm: 61)]), deviceId: id, clock: .strapClockRaw)
            _ = try await store.compactColdHours(olderThanDays: 0, maxHoursPerRun: 1, nowSec: Int64(hot))
            try await store.insert(Streams(rr: [RRInterval(ts: cold, rrMs: 810)]), deviceId: id, clock: .strapClockRaw)
            try await expectChange("ingestBatch", """
                {"deviceId":"fixture","rrIntervals":[{"ts":\(cold),"rrMs":810,"tsSource":"strap-clock-raw"}]}
                """, changed: false)
            let state = try await rrState(store)
            XCTAssertTrue(state.cold.rr.isEmpty)
            XCTAssertEqual(state.hot, ["[1735775999,810,0,0,null,null,\"strap-clock-raw\",null]"])
            try await expectSequence(store, 2)
        }
    }

    private func rrState(_ store: WhoopStore) async throws -> (cold: ColdHourBlock, hot: [String]) {
        try Self.readSQLiteSnapshot(at: store.databasePath) { db in
            let block = try XCTUnwrap(Row.fetchOne(db, sql: "SELECT payload, sha256 FROM coldHourBlock"))
            return (
                try ColdBlockCodec.decode(block["payload"], expectedSha256: block["sha256"]),
                try String.fetchAll(db, sql: """
                    SELECT json_array(ts, rrMs, seq, ord, srcChannel, transport, ts_source, recv_ms)
                    FROM rrInterval ORDER BY ts, rrMs, seq
                    """)
            )
        }
    }

    func testIngestScalarsSessionPrunesAndSuspectFlags() async throws {
        try await withStore { _, path in
            let store = try await mutateStoppedSession(path: path) { db in
                for ts in [100, 101] {
                    try db.execute(sql: "INSERT INTO ppgWaveformSample (deviceId, ts, samples) VALUES ('fixture', ?, X'0100')", arguments: [ts])
                    try db.execute(sql: "INSERT INTO ecgWaveformSample (deviceId, ts, sequence, record) VALUES ('fixture', ?, 0, X'01')", arguments: [ts])
                    try db.execute(sql: "INSERT INTO v18AuxSample (deviceId, ts, fields) VALUES ('fixture', ?, X'01')", arguments: [ts])
                }
            }
            let live = """
                "startTs":\(hot),"endTs":\(hot + 120),"floorBpm":100,"ceilingBpm":120,
                "inBandSec":60,"belowSec":0,"aboveSec":0,"pushCount":0,"easeCount":0,"hrSource":"strap"
                """
            let input = """
                {"deviceId":"fixture","hrSamples":[{"ts":\(hot),"bpm":60,"tsSource":"strap-clock-raw"}],
                 "rrIntervals":[{"ts":\(hot),"rrMs":500,"srcChannel":5,"tsSource":"strap-clock-raw"},
                                {"ts":\(hot),"rrMs":333,"srcChannel":5,"tsSource":"strap-clock-raw"}],
                 "gravitySamples":[{"ts":\(hot),"x":0.1,"y":0.2,"z":0.3,"dynAccel":0.4}],
                 "skinTempSamples":[{"ts":\(hot),"raw":3210,"aux2Raw":310}],
                 "spo2Samples":[{"ts":\(hot),"red":212,"ir":333}],
                 "stepsSamples":[{"ts":\(hot),"counter":62,"activityClass":1}],
                 "sleepStateSamples":[{"ts":\(hot),"state":2,"rawByte":33}],
                 "batterySamples":[{"ts":\(hot),"soc":75.0,"charging":false}],
                 "events":[{"ts":\(hot),"kind":"test","payload":{"a":true}}],
                 "liveSession":{\(live)},"waveformPrunes":{"ppg":1,"ecg":1,"v18Aux":1}}
                """
            try await expectChange("ingestBatch", input)
            try await expectSequence(store, 1)
            try await expectRows(store, "SELECT rrMs FROM rrInterval WHERE tsSuspect=1 ORDER BY rrMs", ["333", "500"])
            try await expectRows(store, "SELECT json_array(dynAccel, aux2Raw, red, counter, state, normalizedPct, payloadJSON) FROM gravitySample, skinTempSample, spo2Sample, stepSample, sleepStateSample, battery, event", [#"[0.4,310,212,62,2,75.0,"{\"a\":true}"]"#])
            for table in ["ppgWaveformSample", "ecgWaveformSample", "v18AuxSample"] {
                try await expectRows(store, "SELECT ts FROM \(table)", ["101"])
            }
            try await expectChange("ingestBatch", input, changed: false)
            let late = live.replacingOccurrences(of: #""endTs":\#(hot + 120),"#, with: "")
            try await expectChange("ingestBatch", "{\"deviceId\":\"fixture\",\"liveSession\":{\(late)}}", changed: false)
            try await expectRows(store, "SELECT endTs FROM liveSession", [String(hot + 120)])
            try await expectSequence(store, 1)
        }
    }

    func testHealthDayLateInvalidWorkoutRollsBackAndSpo2RequiresExternalCalibration() async throws {
        try await withStore { store, _ in
            let noon = hot + 43_200
            let data = """
                {"deviceId":"fixture","day":"\(day)","externalDeviceId":"external","calibratedSpo2SourceId":"strap-noop",
                 "dailyMetric":{"day":"\(day)","totalSleepMin":60,"spo2Pct":95,"spo2Red":333},
                 "sleepSessions":[{"startTs":\(noon - 3600),"endTs":\(noon),
                                   "stageMinutes":[{"stage":"light","min":60}]}],
                 "metricSeries":[{"day":"\(day)","key":"spo2","value":95},
                                 {"day":"\(day)","key":"spo2_candidate","value":94},
                                 {"day":"\(day)","key":"steps","value":12}],
                 "workouts":[{"startTs":\(noon),"endTs":\(noon + 120),"sport":"walk","source":"health-connect","durationS":120,"routePolyline":"route"}]}
                """
            try await expectError("importHealthDay", data.replacingOccurrences(of: "\"durationS\":120", with: "\"durationS\":-1"),
                                  "invalidRequest", field: "workouts")
            for table in ["dailyMetric", "sleepSession", "metricSeries", "workout", "analysisInputRevision"] {
                try await expectRows(store, "SELECT deviceId FROM \(table)", [])
            }
            try await expectSequence(store, 0)
            try await expectChange("importHealthDay", data, daily: true)
            try await expectRows(store, "SELECT json_array(totalSleepMin, spo2Pct, spo2Red) FROM dailyMetric", ["[60.0,null,null]"])
            try await expectRows(store, "SELECT key FROM metricSeries", ["steps"])
            try await expectRows(store, "SELECT routePolyline FROM workout", ["route"])
            try await expectRows(store, "SELECT endTs FROM sleepSession", [String(noon)])
            try await expectRows(store, "SELECT stagesJSON FROM sleepSession", [#"[{"min":60,"stage":"light"}]"#])
            let replaySeq = try await store.sensorWriteSeq()
            XCTAssertGreaterThan(replaySeq, 0)
            try await expectChange("importHealthDay", data, changed: false, daily: false)
            try await expectSequence(store, replaySeq)
            try await expectRows(store, "SELECT deviceId FROM analysisDeviceRevision", [])
            let calibrated = data.replacingOccurrences(of: "strap-noop", with: "fixture-watch")
                .replacingOccurrences(of: "\"deviceId\":\"fixture\"", with: "\"deviceId\":\"confirmed\"")
            try await expectChange("importHealthDay", calibrated, daily: true)
            try await expectRows(store, "SELECT spo2Pct FROM dailyMetric WHERE deviceId = 'confirmed'", ["95.0"])
            try await expectRows(store, "SELECT key FROM metricSeries ORDER BY key", ["spo2", "steps"])
        }
    }

    func testCustodyKeepsExactHistoryOnUnpairAndAtomicallyForgets() async throws {
        try await withStore { initialStore, path in
            var store = initialStore
            try store.deviceRegistry.add(pairing(id, "synthetic-peripheral"))
            try await store.upsertDevice(id: id, mac: "synthetic-peripheral", name: "Test")
            try await expectChange("ingestBatch", """
                {"deviceId":"fixture","hrSamples":[{"ts":\(hot),"bpm":62,"tsSource":"strap-clock-raw"}],
                 "rrIntervals":[{"ts":\(hot),"rrMs":810,"tsSource":"strap-clock-raw"}]}
                """)
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    INSERT INTO rawBatch (batchId, deviceId, capturedAt, deviceClockRef, wallClockRef, startTs, endTs, frameCount, byteSize, framesBlob)
                    VALUES ('imu-fixture', 'fixture', 10, 10, 10, 10, 10, 1, 2, X'1280');
                    INSERT INTO dailyMetric (deviceId, day, restingHr) VALUES ('fixture', '2025-01-02', 62),
                        ('fixture-noop', '2025-01-02', 64), ('fixture-other', '2025-01-02', 65);
                    """)
            }
            let snapshot = """
                SELECT json_array(bpm, rrMs, restingHr, hex(framesBlob), mac)
                FROM hrSample, rrInterval, rawBatch, device JOIN dailyMetric ON device.id = dailyMetric.deviceId
                """
            let expected = [#"[62,810,62,"1280","synthetic-peripheral"]"#]
            try await expectRows(store, snapshot, expected)
            try await expectChange("custody", #"{"deviceId":"fixture","action":"unpair"}"#)
            XCTAssertFalse(try store.deviceRegistry.all().contains { $0.id == id })
            try await expectRows(store, snapshot, expected)
            try await expectSequence(store, 1)
            try store.deviceRegistry.add(pairing(id, "synthetic-peripheral"))
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    CREATE TRIGGER fail_removal BEFORE DELETE ON pairedDevice WHEN OLD.id = 'fixture'
                    BEGIN SELECT RAISE(ABORT, 'fixture pairing retained'); END
                    """)
            }
            let forget = #"{"deviceId":"fixture","action":"deleteDeviceData"}"#
            try await expectError("custody", forget, "writeFailed")
            try await expectRows(store, snapshot, expected)
            try await expectRows(store, "SELECT id FROM pairedDevice WHERE id = 'fixture'", [id])
            try await expectSequence(store, 1)
            store = try await mutateStoppedSession(path: path) { try $0.execute(sql: "DROP TRIGGER fail_removal") }
            try await expectChange("custody", forget)
            try await expectRows(store, "SELECT deviceId FROM dailyMetric", ["fixture-other"])
            for table in ["rawBatch", "hrSample", "rrInterval"] { try await expectRows(store, "SELECT deviceId FROM \(table)", []) }
            try await expectRows(store, "SELECT id FROM pairedDevice WHERE id = 'fixture' UNION ALL SELECT id FROM device WHERE id = 'fixture'", [])
            try await expectSequence(store, 2)
            try await expectChange("custody", forget, changed: false)
            try await expectSequence(store, 2)
        }
    }

    func testClearRecordingsKeepsPairingAndRollsBackBothNamespaces() async throws {
        try await withStore { initialStore, path in
            var store = initialStore
            try store.deviceRegistry.add(pairing(id, "watch", status: .active))
            try await store.upsertDevice(id: id, mac: "watch", name: nil)
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    INSERT INTO dailyMetric (deviceId, day, restingHr) VALUES ('fixture', '2025-01-02', 60),
                        ('fixture-noop', '2025-01-02', 61), ('fixture-other', '2025-01-02', 62);
                    CREATE TRIGGER fail_clear BEFORE DELETE ON dailyMetric WHEN OLD.deviceId = 'fixture-noop'
                    BEGIN SELECT RAISE(ABORT, 'computed recordings retained'); END
                    """)
            }
            let request = #"{"deviceId":"fixture","action":"clearRecordings"}"#
            try await expectError("custody", request, "writeFailed")
            let ids = "SELECT deviceId FROM dailyMetric ORDER BY deviceId"
            try await expectRows(store, ids, ["fixture", "fixture-noop", "fixture-other"])
            store = try await mutateStoppedSession(path: path) { try $0.execute(sql: "DROP TRIGGER fail_clear") }
            try await expectChange("custody", request)
            try await expectRows(store, ids, ["fixture-other"])
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), id)
            try await expectRows(store, "SELECT mac FROM device WHERE id = 'fixture'", ["watch"])
            try await expectChange("custody", request, changed: false)
        }
    }

    private func pairing(_ id: String, _ peripheral: String, status: DeviceStatus = .paired) -> PairedDevice {
        PairedDevice(id: id, brand: "WHOOP", model: "test", peripheralId: peripheral,
                     sourceKind: .liveBLE, capabilities: [.hr], status: status, addedAt: hot, lastSeenAt: hot)
    }

    func testVerifiedSerialConflictDoesNotRekeyThenExactAdoptionSucceeds() async throws {
        try await withStore { initialStore, path in
            var store = initialStore
            try store.deviceRegistry.add(pairing(id, "fixture-old", status: .active))
            try store.deviceRegistry.add(pairing("serial", "fixture-conflict"))
            try await store.upsertDevice(id: id, mac: "fixture-old", name: nil)
            store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    INSERT INTO dailyMetric (deviceId, day, restingHr) VALUES ('fixture-noop', '2025-01-02', 60),
                        ('fixture-other', '2025-01-02', 61)
                    """)
            }
            let adopt = #"{"deviceId":"fixture","action":"adoptSerial","serialId":"serial","peripheralId":"fixture-old"}"#
            try await expectError("custody", adopt, "conflictingTarget", field: "serialId")
            try await expectError("custody", adopt.replacingOccurrences(of: "fixture-old", with: "stale"), "pairingMismatch", field: "peripheralId")
            try await expectRows(store, "SELECT deviceId FROM dailyMetric ORDER BY deviceId", ["fixture-noop", "fixture-other"])
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), id)
            try await expectSequence(store, 0)
            try store.deviceRegistry.archive("serial")
            try await expectChange("custody", adopt)
            try await expectRows(store, "SELECT deviceId FROM dailyMetric ORDER BY deviceId", ["fixture-other", "serial-noop"])
            try await expectRows(store, "SELECT id FROM device WHERE mac = 'fixture-old'", ["serial"])
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), "serial")
            try await expectSequence(store, 1)
            try await expectChange("custody", adopt, changed: false)
        }
    }

    func testSleepMutationsKeepEditedGuard() async throws {
        try await withStore { store, _ in
            try await store.withSleepUndoWrite { [hot] ctx in
                _ = try ctx.upsertFullSleepSession(
                    owner: "fixture",
                    row: CachedSleepSession(
                        startTs: hot, endTs: hot + 120, efficiency: nil, restingHr: nil, avgHrv: nil,
                        stagesJSON: nil, userEdited: false
                    ),
                    motionJSON: nil, sleepStateJSON: nil
                )
                _ = try ctx.upsertFullSleepSession(
                    owner: "fixture",
                    row: CachedSleepSession(
                        startTs: hot + 180, endTs: hot + 300, efficiency: nil, restingHr: nil, avgHrv: nil,
                        stagesJSON: nil, userEdited: true
                    ),
                    motionJSON: nil, sleepStateJSON: nil
                )
            }
            let key = "\"deviceId\":\"fixture\",\"startTs\":\(hot + 180)"
            let stages = "{\(key),\"action\":\"stages\",\"stages\":[{\"start\":\(hot + 180),\"end\":\(hot + 300),\"stage\":\"light\"}]}"
            try await expectChange("sleepMutation", stages.replacingOccurrences(of: "\"startTs\":\(hot + 180)", with: "\"startTs\":\(hot)"), changed: false)
            try await expectChange("sleepMutation", stages)
            let unchanged = try await call("sleepMutation", stages)
            XCTAssertEqual(unchanged.changed, false)
            XCTAssertEqual(unchanged.count, 1)
            try await expectChange("sleepMutation", "{\(key),\"action\":\"motion\",\"motion\":[0.1,0.2]}")
            try await expectChange("sleepMutation", "{\(key),\"action\":\"sleepState\",\"states\":[1,2]}")
            try await expectRows(store, "SELECT motionJSON || sleepStateJSON FROM sleepSession WHERE userEdited = 1", ["[0.1,0.2][1,2]"])
            try await expectError("sleepMutation", "{\(key),\"action\":\"motion\"}", "invalidRequest", field: "motion")
            try await expectChange("sleepMutation", "{\(key),\"action\":\"motion\",\"motion\":null}")
            try await expectRows(store, "SELECT sleepStateJSON FROM sleepSession WHERE userEdited = 1 AND motionJSON IS NULL", ["[1,2]"])
            try await expectSequence(store, 4)
        }
    }
}
