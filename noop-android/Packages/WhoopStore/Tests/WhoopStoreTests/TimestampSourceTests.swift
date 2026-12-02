import XCTest
import GRDB
import OuraProtocol
import WhoopProtocol
@testable import WhoopStore

final class TimestampSourceTests: XCTestCase {
    private var tempPaths: [String] = []

    override func tearDown() {
        for path in tempPaths {
            for suffix in ["", "-wal", "-shm"] {
                try? FileManager.default.removeItem(atPath: path + suffix)
            }
        }
    }

    private func makeTempPath(_ name: String) -> String {
        let path = NSTemporaryDirectory() + "\(name)-\(UUID().uuidString).sqlite"
        tempPaths.append(path)
        return path
    }

    func testMigrationPreservesLegacyRowsRowidsIndexAndV91Battery() throws {
        let dbq = try DatabaseQueue()
        let migrator = WhoopStore.makeMigrator()
        try migrator.migrate(dbq, upTo: "v91-battery-source")

        try dbq.write { db in
            try db.execute(sql: """
                INSERT INTO hrSample (rowid, deviceId, ts, bpm, synced) VALUES
                    (10, 'strap', 1736000001, 58, 0),
                    (25, 'strap', 1736000002, 62, 1)
                """)
            try db.execute(sql: """
                INSERT INTO rrInterval (rowid, deviceId, ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, transport)
                VALUES
                    (30, 'strap', 1736000001, 800, 0, 0, 0, 5, NULL, 2),
                    (31, 'strap', 1736000001, 800, 1, 1, 1, 5, NULL, 2)
                """)
            try db.execute(sql: """
                INSERT INTO battery (deviceId, ts, soc, mv, synced, charging, source, normalizedPct)
                VALUES ('strap', 1736000001, 82.0, 4020, 0, 0, 'battery_level_event', 82.0)
                """)
        }

        try migrator.migrate(dbq)

        try dbq.read { db in
            let hrRows = try Row.fetchAll(db, sql: """
                SELECT rowid, ts, bpm, synced, ts_source, recv_ms FROM hrSample ORDER BY ts
                """)
            XCTAssertEqual(hrRows.count, 2)
            XCTAssertEqual(hrRows[0]["rowid"] as Int64, 10)
            XCTAssertEqual(hrRows[1]["rowid"] as Int64, 25)
            XCTAssertEqual(hrRows[0]["synced"] as Int, 0)
            XCTAssertEqual(hrRows[1]["synced"] as Int, 1)
            for row in hrRows {
                XCTAssertEqual(row["ts_source"] as String, "unknown-legacy")
                XCTAssertNil(row["recv_ms"] as Int64?)
            }

            let rrRows = try Row.fetchAll(db, sql: """
                SELECT rowid, rrMs, seq, ord, srcChannel, transport, ts_source, recv_ms
                FROM rrInterval ORDER BY seq
                """)
            XCTAssertEqual(rrRows.count, 2)
            XCTAssertEqual(rrRows[0]["rowid"] as Int64, 30)
            XCTAssertEqual(rrRows[1]["rowid"] as Int64, 31)
            for row in rrRows {
                XCTAssertEqual(row["ts_source"] as String, "unknown-legacy")
                XCTAssertNil(row["recv_ms"] as Int64?)
            }

            let indexes = try String.fetchAll(db, sql: """
                SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'rrInterval'
                """)
            XCTAssertTrue(indexes.contains("rrInterval_source_suspect"))

            let bat = try XCTUnwrap(Row.fetchOne(db, sql: "SELECT soc, source, normalizedPct FROM battery"))
            XCTAssertEqual(bat["soc"] as Double, 82.0)
            XCTAssertEqual(bat["source"] as String, "battery_level_event")
            XCTAssertEqual(bat["normalizedPct"] as Double, 82.0)
        }
    }

    func testNegativeDmlAndPreSqlValidationRejectInvalidProvenance() async throws {
        let store = try await WhoopStore.inMemory()

        let invalidStatements: [(String, StatementArguments)] = [
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 1, 60, NULL, NULL)", []),
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 2, 60, '', NULL)", []),
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 3, 60, 'bogus', NULL)", []),
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 7, 60, 'Phone-Receipt', 7001)", []),
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 8, 60, 'imported', 2.5)", []),
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 4, 60, 'phone-receipt', NULL)", []),
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 5, 60, 'phone-receipt', 0)", []),
            ("INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES ('d', 6, 60, 'unknown-legacy', 1736000006000)", []),
            ("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ts_source, recv_ms) VALUES ('d', 1, 800, 0, NULL, NULL)", []),
            ("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ts_source, recv_ms) VALUES ('d', 2, 800, 0, 'bogus', NULL)", []),
            ("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ts_source, recv_ms) VALUES ('d', 3, 800, 0, 'phone-receipt', NULL)", []),
            ("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ts_source, recv_ms) VALUES ('d', 4, 800, 0, '', NULL)", []),
            ("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ts_source, recv_ms) VALUES ('d', 5, 800, 0, 'phone-receipt', 0)", []),
            ("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ts_source, recv_ms) VALUES ('d', 6, 800, 0, 'unknown-legacy', 6001)", []),
            ("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ts_source, recv_ms) VALUES ('d', 7, 800, 0, 'strap-clock-raw', -1)", []),
            ("INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms) VALUES ('d', 1, 'unknown-legacy', 60, NULL)", []),
            ("INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms) VALUES ('d', 2, 'phone-receipt', 60, NULL)", []),
        ]

        try await store.dbWriter.write { db in
            for (sql, args) in invalidStatements {
                XCTAssertThrowsError(try db.execute(sql: sql, arguments: args), "Expected SQL rejection for: \(sql)")
            }
        }

        do {
            _ = try await store.insert(Streams(hr: [HRSample(ts: 100, bpm: 65)]),
                                       deviceId: "d", clock: .phoneReceipt)
            XCTFail("Expected WriteClockError.missingReceiveTime")
        } catch let error as WriteClockError {
            XCTAssertEqual(error, .missingReceiveTime)
        }

        do {
            _ = try await store.insert(Streams(rr: [RRInterval(ts: 100, rrMs: 800, recvMs: 0)]),
                                       deviceId: "d", clock: .phoneReceipt)
            XCTFail("Expected WriteClockError.invalidReceiveTime")
        } catch let error as WriteClockError {
            XCTAssertEqual(error, .invalidReceiveTime(0))
        }
    }

    func testRrPromotionsPreserveWriteOnceProvenance() async throws {
        let store = try await WhoopStore.inMemory()
        let rxMs: Int64 = 1_736_000_100_456
        _ = try await store.insert(
            Streams(rr: [
                RRInterval(ts: 1_736_000_100, rrMs: 810, srcChannel: .whoop5Standard,
                           transport: .whoopRealtime, recvMs: rxMs),
            ]),
            deviceId: "strap",
            clock: .phoneReceipt
        )
        _ = try await store.insert(
            Streams(rr: [
                RRInterval(ts: 1_736_000_100, rrMs: 810, srcChannel: .whoop5Historical,
                           transport: .whoopHistorical),
            ]),
            deviceId: "strap",
            clock: .strapClockRaw
        )

        try await store.dbWriter.read { db in
            let row = try XCTUnwrap(Row.fetchOne(db, sql: """
                SELECT srcChannel, transport, ts_source, recv_ms FROM rrInterval
                WHERE deviceId = 'strap' AND ts = 1736000100 AND rrMs = 810 AND seq = 0
                """))
            XCTAssertEqual(row["srcChannel"] as Int, RRSourceChannel.whoop5Historical.rawValue)
            XCTAssertEqual(row["transport"] as Int, RRTransport.whoopHistorical.rawValue)
            XCTAssertEqual(row["ts_source"] as String, "phone-receipt")
            XCTAssertEqual(row["recv_ms"] as Int64, rxMs)
        }
    }

    func testDualValueCoexistenceInBothOrdersAndLegacyPrimaryIsolation() async throws {
        let store = try await WhoopStore.inMemory()
        let base = 1_736_200_000
        let live = (0..<10).map { i in
            HRSample(ts: base + i, bpm: 70 + i, recvMs: Int64(base + i) * 1000 + 250)
        }
        let history = (0..<10).map { i in
            let delta = (i == 1 || i == 4 || i == 9) ? 4 : 0
            return HRSample(ts: base + i, bpm: 70 + i + delta)
        }

        // Order 1: live-first, history-second.
        let l1 = try await store.insert(Streams(hr: live), deviceId: "devA", clock: .phoneReceipt)
        XCTAssertEqual(l1.hr, 10)
        let h1 = try await store.insert(Streams(hr: history), deviceId: "devA", clock: .strapClockRaw)
        XCTAssertEqual(h1.hr, 0)
        // Idempotent replay
        _ = try await store.insert(Streams(hr: history), deviceId: "devA", clock: .strapClockRaw)

        let diffA = try await store.hrDifferingSeconds(deviceId: "devA", from: base, to: base + 9)
        XCTAssertEqual(diffA, 3)

        // Order 2: history-first, live-second.
        let h2 = try await store.insert(Streams(hr: history), deviceId: "devB", clock: .strapClockRaw)
        XCTAssertEqual(h2.hr, 10)
        let l2 = try await store.insert(Streams(hr: live), deviceId: "devB", clock: .phoneReceipt)
        XCTAssertEqual(l2.hr, 0)
        let diffB = try await store.hrDifferingSeconds(deviceId: "devB", from: base, to: base + 9)
        XCTAssertEqual(diffB, 3)

        try await store.dbWriter.read { db in
            for (id, primary, alternate, primarySource, alternateSource) in [
                ("devA", live, history, "phone-receipt", "strap-clock-raw"),
                ("devB", history, live, "strap-clock-raw", "phone-receipt"),
            ] {
                let rows = try Row.fetchAll(db, sql: """
                    SELECT h.ts, h.bpm, h.ts_source, h.recv_ms, a.bpm AS altBpm,
                           a.ts_source AS altSource, a.recv_ms AS altReceipt
                      FROM hrSample h JOIN hrSampleAlt a USING (deviceId, ts)
                     WHERE h.deviceId = ? ORDER BY h.ts
                    """, arguments: [id])
                XCTAssertEqual(rows.map { $0["ts"] as Int }, primary.map(\.ts))
                XCTAssertEqual(rows.map { $0["bpm"] as Int }, primary.map(\.bpm))
                XCTAssertEqual(rows.map { $0["ts_source"] as String }, Array(repeating: primarySource, count: 10))
                XCTAssertEqual(rows.map { $0["recv_ms"] as Int64? }, primary.map(\.recvMs))
                XCTAssertEqual(rows.map { $0["altBpm"] as Int }, alternate.map(\.bpm))
                XCTAssertEqual(rows.map { $0["altSource"] as String }, Array(repeating: alternateSource, count: 10))
                XCTAssertEqual(rows.map { $0["altReceipt"] as Int64? }, alternate.map(\.recvMs))
            }
        }

        // Legacy primary never produces hrSampleAlt rows.
        try await store.dbWriter.write { db in
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('devLegacy', ?, 65)",
                           arguments: [base])
        }
        let overLegacy = try await store.insert(Streams(hr: [HRSample(ts: base, bpm: 88)]),
                                                deviceId: "devLegacy", clock: .strapClockRaw)
        XCTAssertEqual(overLegacy.hr, 0)
        let legacyAltCount = try await store.dbWriter.read { db in
            try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM hrSampleAlt WHERE deviceId = 'devLegacy'") ?? -1
        }
        XCTAssertEqual(legacyAltCount, 0)
    }

    func testRoomAdoptionAssignsUnknownLegacyWithoutDrops() async throws {
        let roomPath = makeTempPath("room-v42")
        let roomQ = try DatabaseQueue(path: roomPath)
        try await roomQ.write { db in
            try db.execute(sql: """
                CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT);
                CREATE TABLE android_metadata (locale TEXT);
                PRAGMA user_version = 42;
                CREATE TABLE hrSample (deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL,
                    synced INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (deviceId, ts));
                CREATE TABLE rrInterval (deviceId TEXT NOT NULL, ts INTEGER NOT NULL, rrMs INTEGER NOT NULL,
                    seq INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (deviceId, ts, rrMs, seq));
                """)
            try db.execute(sql: "INSERT INTO hrSample VALUES ('S', 1760054400, 61, 0), ('S', 1760054401, 62, 0)")
            try db.execute(sql: "INSERT INTO rrInterval VALUES ('S', 1760054400, 980, 0, 0)")
        }
        try roomQ.close()

        let store = try await WhoopStore(path: makeTempPath("core-adopt"))
        let report = try await store.adoptRoomStore(atPath: roomPath)
        XCTAssertEqual(report.copiedRows["hrSample"], 2)
        XCTAssertEqual(report.copiedRows["rrInterval"], 1)

        try await store.dbWriter.read { db in
            let hr = try Row.fetchAll(db, sql: "SELECT bpm, ts_source, recv_ms FROM hrSample WHERE deviceId = 'S' ORDER BY ts")
            XCTAssertEqual(hr.map { $0["bpm"] as Int }, [61, 62])
            XCTAssertEqual(hr.map { $0["ts_source"] as String }, ["unknown-legacy", "unknown-legacy"])
            XCTAssertEqual(hr.map { $0["recv_ms"] as Int64? }, [nil, nil])
            let rr = try XCTUnwrap(Row.fetchOne(db, sql: "SELECT rrMs, ts_source, recv_ms FROM rrInterval WHERE deviceId = 'S'"))
            XCTAssertEqual(rr["rrMs"] as Int, 980)
            XCTAssertEqual(rr["ts_source"] as String, "unknown-legacy")
            XCTAssertNil(rr["recv_ms"] as Int64?)
        }
    }

    func testModernRoomAltAdoptionDoesNotIgnoreInvalidDataOrReplaceCanonicalSide() async throws {
        let path = makeTempPath("room-modern")
        let room = try DatabaseQueue(path: path)
        try await room.write { db in
            try db.execute(sql: """
                CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT);
                CREATE TABLE hrSampleAlt (deviceId TEXT, ts INTEGER, ts_source TEXT, bpm INTEGER, recv_ms INTEGER);
                INSERT INTO hrSampleAlt VALUES ('d', 1736000000, 'phone-receipt', 70, NULL);
                """)
        }
        let store = try await WhoopStore.inMemory()
        do {
            _ = try await store.adoptRoomStore(atPath: path)
            XCTFail("invalid modern rows must fail, not report successful adoption")
        } catch is DatabaseError {}

        try await room.write { db in
            try db.execute(sql: "UPDATE hrSampleAlt SET recv_ms = 1736000000997")
        }
        let copied = try await store.adoptRoomStore(atPath: path)
        XCTAssertEqual(copied.copiedRows["hrSampleAlt"], 1)
        try await room.write { db in try db.execute(sql: "UPDATE hrSampleAlt SET bpm = 88") }
        let replay = try await store.adoptRoomStore(atPath: path)
        XCTAssertEqual(replay.copiedRows["hrSampleAlt"], 0)
        try await store.dbWriter.read { db in
            let row = try XCTUnwrap(Row.fetchOne(db, sql: "SELECT bpm, ts_source, recv_ms FROM hrSampleAlt"))
            XCTAssertEqual(row["bpm"] as Int, 70)
            XCTAssertEqual(row["ts_source"] as String, "phone-receipt")
            XCTAssertEqual(row["recv_ms"] as Int64, 1_736_000_000_997)
        }
        try room.close()
    }

    func testMixedHistoricalBatchStoresTheAppliedClockForEachHrAndRr() async throws {
        let device = 1_741_000_000
        let wall = device + 60 * 86_400
        let stale = device - 900
        let alreadyUnix = wall - 100
        let frames = [stale, alreadyUnix].map { ts in
            ParsedFrame(ok: true, typeName: "HISTORICAL_DATA", seq: 1, cmdName: nil, crcOK: true,
                lenBytes: 0, rawHex: "", fields: [],
                parsed: ["unix": .int(ts), "heart_rate": .int(70), "rr_intervals": .intArray([800])])
        }
        let decoded = extractHistoricalStreams(frames, deviceClockRef: device, wallClockRef: wall, wallNow: wall)
        let store = try await WhoopStore.inMemory()
        _ = try await store.insert(decoded, deviceId: "history", clock: .strapClockRaw)
        try await store.dbWriter.read { db in
            for table in ["hrSample", "rrInterval"] {
                let rows = try Row.fetchAll(db, sql: "SELECT ts, ts_source, recv_ms FROM \(table) ORDER BY ts")
                XCTAssertEqual(rows.map { $0["ts"] as Int }, [wall - 900, alreadyUnix])
                XCTAssertEqual(rows.map { $0["ts_source"] as String }, ["strap-clock-corrected", "strap-clock-raw"])
                XCTAssertEqual(rows.map { $0["recv_ms"] as Int64? }, [nil, nil])
            }
        }
    }

    func testRowFoldAndTimestampHealCoverHrSampleAlt() async throws {
        let store = try await WhoopStore.inMemory()
        let goodTs = 1_736_300_000
        let badTs = 100

        // Seed alias device with primary + alt rows (both good and bad timestamps).
        _ = try await store.insert(
            Streams(hr: [
                HRSample(ts: goodTs, bpm: 70, recvMs: Int64(goodTs) * 1000 + 100),
                HRSample(ts: badTs, bpm: 71, recvMs: 100_100),
            ]),
            deviceId: "whoop-alias",
            clock: .phoneReceipt
        )
        _ = try await store.insert(
            Streams(hr: [
                HRSample(ts: goodTs, bpm: 75),
                HRSample(ts: badTs, bpm: 76),
            ]),
            deviceId: "whoop-alias",
            clock: .strapClockRaw
        )
        _ = try await store.insert(
            Streams(hr: [HRSample(ts: goodTs, bpm: 69, recvMs: Int64(goodTs) * 1000 + 200)]),
            deviceId: "my-whoop", clock: .phoneReceipt
        )
        _ = try await store.insert(Streams(hr: [HRSample(ts: goodTs, bpm: 73)]),
                                   deviceId: "my-whoop", clock: .strapClockRaw)
        _ = try await store.insert(Streams(hr: [HRSample(ts: goodTs, bpm: 78)]),
                                   deviceId: "whoop-alias", clock: .strapClockCorrected)

        let firstStep = try WhoopRowFold.foldStep(writer: store.registryWriter, identityFrom: nil, chunkSize: 1)
        XCTAssertFalse(firstStep.done)
        XCTAssertEqual(firstStep.moved, 1)
        try WhoopRowFold.fold(writer: store.registryWriter, identityFrom: nil, chunkSize: 1)
        let afterFold = try await store.hrDifferingSeconds(deviceId: "my-whoop", from: 0, to: goodTs + 10)
        XCTAssertEqual(afterFold, 2)

        // TimestampHeal purges badTs from both hrSample and hrSampleAlt, preserving goodTs.
        let heal = try await store.healImplausibleTimestamps(now: goodTs + 3600, todayLocalDayKey: "2025-01-08")
        XCTAssertTrue(heal.didChange)
        try await store.dbWriter.read { db in
            let rows = try Row.fetchAll(db, sql: "SELECT deviceId, ts, ts_source, bpm FROM hrSampleAlt ORDER BY ts_source")
            XCTAssertEqual(rows.map { $0["deviceId"] as String }, ["my-whoop", "my-whoop"])
            XCTAssertEqual(rows.map { $0["ts"] as Int }, [goodTs, goodTs])
            XCTAssertEqual(rows.map { $0["ts_source"] as String }, ["strap-clock-corrected", "strap-clock-raw"])
            XCTAssertEqual(rows.map { $0["bpm"] as Int }, [78, 73])
        }
    }

    func testOuraAndStandardHrMappingsPropagateRecvMsForPhoneReceipt() async throws {
        let store = try await WhoopStore.inMemory()
        let rxMs: Int64 = 1_750_000_000_997

        let ouraStreams = OuraStreamMapping.streams(from: [
            .hr(OuraHR(ringTimestamp: 100, bpm: 61, ibiMs: 980)),
            .ibi(OuraIBI(ringTimestamp: 100, ibiMs: 980)),
        ], atRecvMs: rxMs)
        let ouraCounts = try await store.insert(ouraStreams, deviceId: "oura-ring", clock: .phoneReceipt)
        XCTAssertEqual(ouraCounts.hr, 1)
        XCTAssertEqual(ouraCounts.rr, 1)

        let stdStreams = StandardHRMapping.samples(fromHR: 66, rr: [910], contact: .supportedDetected, atRecvMs: rxMs)
        let stdCounts = try await store.insert(stdStreams, deviceId: "std-hr", clock: .phoneReceipt)
        XCTAssertEqual(stdCounts.hr, 1)
        XCTAssertEqual(stdCounts.rr, 1)

        try await store.dbWriter.read { db in
            let ouraHr = try XCTUnwrap(Row.fetchOne(db, sql: "SELECT ts, ts_source, recv_ms FROM hrSample WHERE deviceId = 'oura-ring'"))
            XCTAssertEqual(ouraHr["ts"] as Int, Int(rxMs / 1000))
            XCTAssertEqual(ouraHr["ts_source"] as String, "phone-receipt")
            XCTAssertEqual(ouraHr["recv_ms"] as Int64, rxMs)

            let ouraRr = try XCTUnwrap(Row.fetchOne(db, sql: "SELECT ts, ts_source, recv_ms FROM rrInterval WHERE deviceId = 'oura-ring'"))
            XCTAssertEqual(ouraRr["ts"] as Int, Int(rxMs / 1000))
            XCTAssertEqual(ouraRr["ts_source"] as String, "phone-receipt")
            XCTAssertEqual(ouraRr["recv_ms"] as Int64, rxMs)

            let stdHr = try XCTUnwrap(Row.fetchOne(db, sql: "SELECT ts, ts_source, recv_ms FROM hrSample WHERE deviceId = 'std-hr'"))
            XCTAssertEqual(stdHr["ts"] as Int, Int(rxMs / 1000))
            XCTAssertEqual(stdHr["ts_source"] as String, "phone-receipt")
            XCTAssertEqual(stdHr["recv_ms"] as Int64, rxMs)
        }
    }
}
