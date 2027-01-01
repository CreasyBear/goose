import GRDB
import XCTest
@testable import WhoopStore

/// The store holds a watch's SDNN under its own name, however the day gets in (`AppleHealthDay`).
final class AppleHealthDayTests: XCTestCase {
    /// Every daily row as `source day hrv sdnn recovery restingHr`, a dash for nothing.
    private func rows(_ db: any DatabaseReader) async throws -> [String] {
        try await db.read { db in
            try Row.fetchAll(db, sql: "SELECT deviceId, day, avgHrv, avgSdnn, recovery, restingHr FROM dailyMetric ORDER BY deviceId, day")
                .map { row in
                    let numbers = ["avgHrv", "avgSdnn", "recovery", "restingHr"].map { name -> String in
                        (row[name] as Double?).map { String(Int($0)) } ?? "-"
                    }
                    return ([row["deviceId"] as String, row["day"] as String] + numbers).joined(separator: " ")
                }
        }
    }

    private func rows(_ store: WhoopStore) async throws -> [String] {
        try await store.syncRead { db in
            try Row.fetchAll(db, sql: "SELECT deviceId, day, avgHrv, avgSdnn, recovery, restingHr FROM dailyMetric ORDER BY deviceId, day")
                .map { row in
                    let numbers = ["avgHrv", "avgSdnn", "recovery", "restingHr"].map { name -> String in
                        (row[name] as Double?).map { String(Int($0)) } ?? "-"
                    }
                    return ([row["deviceId"] as String, row["day"] as String] + numbers).joined(separator: " ")
                }
        }
    }

    private func day(_ day: String, hrv: Double?, sdnn: Double? = nil, recovery: Double? = nil, rhr: Int) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                    restingHr: rhr, avgHrv: hrv, recovery: recovery, strain: nil, exerciseCount: nil, avgSdnn: sdnn)
    }

    /// Older builds wrote the SDNN as HRV and worked a Recovery out from it. What anybody else measured stays as it is.
    func testAnOlderStoreIsPutRightOnceAndTheRestStays() async throws {
        let db = try DatabaseQueue()
        try WhoopStore.makeMigrator().migrate(db, upTo: "v96-efficiency-heal")
        try await db.write { db in
            try db.execute(sql: """
                INSERT INTO dailyMetric (deviceId, day, avgHrv, avgSdnn, recovery, restingHr) VALUES
                    ('apple-health', '2026-06-01', 45, NULL, 61, 52), ('apple-health', '2026-06-02', 46, 44, NULL, 53),
                    ('health-connect', '2026-06-01', 36, NULL, NULL, 51), ('my-whoop', '2026-06-01', 70, 90, 66, 50)
                """)
        }
        try WhoopStore.makeMigrator().migrate(db)
        try WhoopStore.makeMigrator().migrate(db)
        let after = try await rows(db)
        XCTAssertEqual(after, ["apple-health 2026-06-01 - 45 - 52", "apple-health 2026-06-02 - 44 - 53",
                               "health-connect 2026-06-01 36 - - 51", "my-whoop 2026-06-01 70 90 66 50"])
    }

    /// The Swift writer, a second write over the same day, and the plain SQL that Android's rows are written with.
    func testNoWriterCanPutAnSDNNInAsHRV() async throws {
        let store = try await WhoopStore.inMemory()
        let first = try await store.upsertDailyMetrics([day("2026-06-01", hrv: 45, recovery: 61, rhr: 52)], deviceId: "apple-health")
        let second = try await store.upsertDailyMetrics([day("2026-06-01", hrv: 47, recovery: 63, rhr: 54)], deviceId: "apple-health")
        XCTAssertEqual([first, second], [1, 1])
        try await store.syncWrite { db in
            try db.execute(sql: """
                INSERT INTO dailyMetric (deviceId, day, avgHrv, recovery, restingHr) VALUES
                    ('apple-health', '2026-06-02', 48, 70, 53), ('my-whoop', '2026-06-02', 72, 68, 50)
                """)
        }
        let kept = try await rows(store)
        XCTAssertEqual(kept, ["apple-health 2026-06-01 - 47 - 54", "apple-health 2026-06-02 - 48 - 53", "my-whoop 2026-06-02 72 - 68 50"])
    }

    /// The store of an old Android build is copied in after the core's own is made, so its days come late.
    func testTheDaysOfAnOldAndroidStoreArePutRightOnTheWayIn() async throws {
        let path = NSTemporaryDirectory() + "room-watch-\(UUID().uuidString).sqlite"
        defer { for end in ["", "-wal", "-shm"] { try? FileManager.default.removeItem(atPath: path + end) } }
        let room = try DatabaseQueue(path: path)
        try await room.write { db in
            try db.execute(sql: """
                CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT);
                CREATE TABLE dailyMetric (deviceId TEXT NOT NULL, day TEXT NOT NULL, avgHrv REAL, recovery REAL, restingHr INTEGER,
                    PRIMARY KEY (deviceId, day));
                INSERT INTO dailyMetric VALUES ('apple-health', '2025-10-09', 45, 61, 52), ('apple-health', '2025-10-10', 46, NULL, 53),
                    ('my-whoop', '2025-10-10', 70, 66, 50);
                """)
        }
        try room.close()
        let store = try await WhoopStore.inMemory()
        let report = try await store.adoptRoomStore(atPath: path)
        XCTAssertEqual(report.copiedRows["dailyMetric"], 3)
        let kept = try await rows(store)
        XCTAssertEqual(kept, ["apple-health 2025-10-09 - 45 - 52", "apple-health 2025-10-10 - 46 - 53", "my-whoop 2025-10-10 70 - 66 50"])
    }

    /// The repair of old daily rows from the stored series, whose `hrv` is the watch's SDNN.
    func testTheRepairOfOldDaysPutsTheSDNNInItsOwnPlace() async throws {
        let store = try await WhoopStore.inMemory()
        _ = try await store.upsertMetricSeries([.init(day: "2020-01-01", key: "hrv", value: 44),
                                                .init(day: "2020-01-01", key: "resting_hr", value: 55)], deviceId: "apple-health")
        _ = try await store.repairHealthProjectionsV1()
        let kept = try await rows(store)
        XCTAssertEqual(kept, ["apple-health 2020-01-01 - 44 - 55"])
    }
}
