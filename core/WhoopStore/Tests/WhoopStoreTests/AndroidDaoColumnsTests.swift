import Foundation
import XCTest
import GRDB
@testable import WhoopStore

/// Android writes these projections into the fully migrated store. In particular routePolyline
/// is persisted, while step and optical HR sync markers are synthesized only on the wire.
final class AndroidDaoColumnsTests: XCTestCase {
    private struct TableExercise {
        let table: String
        let columns: [String]
        let sentinelValues: [DatabaseValueConvertible?]
        let targetValues: [DatabaseValueConvertible?]
        let updateSQL: String
        let updateArgs: StatementArguments
        let verifyTargetSQL: String
        let verifyTargetArgs: StatementArguments
        let expectedUpdatedValue: String
        let countSQL: String
    }

    func testEveryColumnTheAndroidDaoWritesExists() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("whoop-android-dao-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let dbPath = root.appendingPathComponent("core_whoop.sqlite").path
        let exercises: [TableExercise] = [
            TableExercise(
                table: "device",
                columns: ["id", "mac", "name", "firstSeen", "lastSeen"],
                sentinelValues: ["sentinel-dev", "AA:BB:CC:00:00:01", "Sentinel Strap", 1_700_000_000, 1_700_000_100],
                targetValues: ["android-dev", "AA:BB:CC:00:00:02", "WHOOP 5MG", 1_766_000_000, 1_766_000_300],
                updateSQL: "UPDATE device SET name = ?, lastSeen = ? WHERE id = ?",
                updateArgs: ["WHOOP 5MG Adopted", 1_766_000_900, "android-dev"],
                verifyTargetSQL: "SELECT name || '|' || lastSeen FROM device WHERE id = ?",
                verifyTargetArgs: ["android-dev"],
                expectedUpdatedValue: "WHOOP 5MG Adopted|1766000900",
                countSQL: "SELECT COUNT(*) FROM device"
            ),
            TableExercise(
                table: "dailyMetric",
                columns: ["deviceId", "day", "totalSleepMin", "efficiency", "deepMin", "remMin", "lightMin", "disturbances",
                          "restingHr", "avgHrv", "recovery", "strain", "exerciseCount", "spo2Pct", "skinTempDevC",
                          "respRateBpm", "steps", "activeKcalEst", "spo2Red", "spo2Ir", "avgSdnn", "skinTempC", "sleepHrOnly"],
                sentinelValues: ["sentinel-dev", "2026-12-20", 420.0, 0.88, 90.0, 100.0, 230.0, 4, 52, 68.5, 74.0, 11.2, 1, 97.0, 0.1, 14.2, 8100, 410.0, 101.0, 202.0, 61.0, 36.4, 0],
                targetValues: ["android-dev", "2026-12-22", 455.0, 0.92, 105.0, 115.0, 235.0, 3, 49, 79.2, 86.0, 14.4, 2, 98.0, -0.2, 13.8, 10450, 620.0, 111.0, 222.0, 70.5, 36.2, 0],
                updateSQL: "UPDATE dailyMetric SET steps = ? WHERE deviceId = ? AND day = ?",
                updateArgs: [11200, "android-dev", "2026-12-22"],
                verifyTargetSQL: "SELECT CAST(steps AS TEXT) || '|' || CAST(restingHr AS TEXT) FROM dailyMetric WHERE deviceId = ? AND day = ?",
                verifyTargetArgs: ["android-dev", "2026-12-22"],
                expectedUpdatedValue: "11200|49",
                countSQL: "SELECT COUNT(*) FROM dailyMetric"
            ),
            TableExercise(
                table: "sleepSession",
                columns: ["deviceId", "startTs", "endTs", "efficiency", "restingHr", "avgHrv", "stagesJSON", "userEdited",
                          "startTsAdjusted", "motionJSON", "sleepStateJSON", "stagingSparse"],
                sentinelValues: ["sentinel-dev", 1_766_100_000, 1_766_125_200, 0.87, 53, 64.0, "[]", 0, 0, "[]", "[]", 0],
                targetValues: ["android-dev", 1_766_200_000, 1_766_228_800, 0.93, 48, 81.0, "[{\"s\":\"deep\"}]", 0, 1, "[1]", "[2]", 0],
                updateSQL: "UPDATE sleepSession SET userEdited = ? WHERE deviceId = ? AND startTs = ?",
                updateArgs: [1, "android-dev", 1_766_200_000],
                verifyTargetSQL: "SELECT CAST(userEdited AS TEXT) || '|' || stagesJSON FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                verifyTargetArgs: ["android-dev", 1_766_200_000],
                expectedUpdatedValue: "1|[{\"s\":\"deep\"}]",
                countSQL: "SELECT COUNT(*) FROM sleepSession"
            ),
            TableExercise(
                table: "metricSeries",
                columns: ["deviceId", "day", "key", "value"],
                sentinelValues: ["sentinel-dev", "2026-12-20", "hrv", 64.0],
                targetValues: ["android-dev", "2026-12-22", "hrv", 79.5],
                updateSQL: "INSERT OR REPLACE INTO metricSeries (deviceId, day, key, value) VALUES (?, ?, ?, ?)",
                updateArgs: ["android-dev", "2026-12-22", "hrv", 82.0],
                verifyTargetSQL: "SELECT printf('%.1f', value) FROM metricSeries WHERE deviceId = ? AND day = ? AND key = ?",
                verifyTargetArgs: ["android-dev", "2026-12-22", "hrv"],
                expectedUpdatedValue: "82.0",
                countSQL: "SELECT COUNT(*) FROM metricSeries"
            ),
            TableExercise(
                table: "scoreInputProvenance",
                columns: ["deviceId", "day", "key", "sourceId"],
                sentinelValues: ["sentinel-dev-noop", "2026-12-20", "recovery", "sentinel-dev"],
                targetValues: ["android-dev-noop", "2026-12-22", "recovery", "android-dev"],
                updateSQL: "UPDATE scoreInputProvenance SET sourceId = ? WHERE deviceId = ? AND day = ? AND key = ?",
                updateArgs: ["android-hc", "android-dev-noop", "2026-12-22", "recovery"],
                verifyTargetSQL: "SELECT sourceId FROM scoreInputProvenance WHERE deviceId = ? AND day = ? AND key = ?",
                verifyTargetArgs: ["android-dev-noop", "2026-12-22", "recovery"],
                expectedUpdatedValue: "android-hc",
                countSQL: "SELECT COUNT(*) FROM scoreInputProvenance"
            ),
            TableExercise(
                table: "workout",
                columns: ["deviceId", "startTs", "endTs", "sport", "source", "durationS", "energyKcal", "avgHr", "maxHr",
                          "strain", "distanceM", "zonesJSON", "notes", "routePolyline", "steps"],
                sentinelValues: ["sentinel-dev", 1_766_110_000, 1_766_113_600, "Running", "strap", 3600.0, 510.0, 148, 174, 12.1, 8200.0, "[0,10,20,20,10]", "Easy", "poly_sentinel", 7900],
                targetValues: ["android-dev", 1_766_210_000, 1_766_213_600, "Cycling", "android_hc", 3600.0, 640.0, 155, 182, 14.3, 28500.0, "[0,5,15,25,15]", "Tempo", "_p~iF~ps|U", 4321],
                updateSQL: "UPDATE workout SET routePolyline = ?, notes = ? WHERE deviceId = ? AND startTs = ? AND sport = ?",
                updateArgs: ["_p~iF~ps|U_ow~B", "Tempo loop", "android-dev", 1_766_210_000, "Cycling"],
                verifyTargetSQL: "SELECT source || '|' || routePolyline || '|' || notes || '|' || CAST(steps AS TEXT) FROM workout WHERE deviceId = ? AND startTs = ?",
                verifyTargetArgs: ["android-dev", 1_766_210_000],
                expectedUpdatedValue: "android_hc|_p~iF~ps|U_ow~B|Tempo loop|4321",
                countSQL: "SELECT COUNT(*) FROM workout"
            ),
            TableExercise(
                table: "appleDaily",
                columns: ["deviceId", "day", "steps", "activeKcal", "basalKcal", "vo2max", "avgHr", "maxHr", "walkingHr", "weightKg"],
                sentinelValues: ["sentinel-dev", "2026-12-20", 7000, 380.0, 1680.0, 49.0, 64.0, 152.0, 92.0, 76.4],
                targetValues: ["android-dev", "2026-12-22", 9800, 540.0, 1710.0, 51.5, 62.0, 168.0, 89.0, 75.8],
                updateSQL: "UPDATE appleDaily SET weightKg = ? WHERE deviceId = ? AND day = ?",
                updateArgs: [75.5, "android-dev", "2026-12-22"],
                verifyTargetSQL: "SELECT printf('%.1f', weightKg) || '|' || CAST(steps AS TEXT) FROM appleDaily WHERE deviceId = ? AND day = ?",
                verifyTargetArgs: ["android-dev", "2026-12-22"],
                expectedUpdatedValue: "75.5|9800",
                countSQL: "SELECT COUNT(*) FROM appleDaily"
            ),
            TableExercise(
                table: "labMarker",
                columns: ["id", "deviceId", "markerKey", "category", "day", "takenAt", "value", "valueText", "unit", "source", "note", "referenceText"],
                sentinelValues: ["lab-s", "sentinel-dev", "apob", "lipids", "2026-12-20", 1_766_100_000, 78.0, nil, "mg/dL", "manual", "Fasted", "<90"],
                targetValues: ["lab-a", "android-dev", "ferritin", "iron", "2026-12-22", 1_766_200_000, 92.0, "92", "ng/mL", "pdf_import", "Morning draw", "30-300"],
                updateSQL: "UPDATE labMarker SET note = ? WHERE id = ?",
                updateArgs: ["Verified morning draw", "lab-a"],
                verifyTargetSQL: "SELECT markerKey || '|' || source || '|' || note FROM labMarker WHERE id = ?",
                verifyTargetArgs: ["lab-a"],
                expectedUpdatedValue: "ferritin|pdf_import|Verified morning draw",
                countSQL: "SELECT COUNT(*) FROM labMarker"
            ),
            TableExercise(
                table: "coachMessage",
                columns: ["id", "role", "text", "provider", "createdAt", "orderIndex"],
                sentinelValues: ["msg-s", "user", "Sentinel prompt", "local", 1_766_100_000, 0],
                targetValues: ["msg-a", "assistant", "Sleep consistency improved", "local", 1_766_200_000, 1],
                updateSQL: "UPDATE coachMessage SET orderIndex = ? WHERE id = ?",
                updateArgs: [2, "msg-a"],
                verifyTargetSQL: "SELECT role || '|' || CAST(orderIndex AS TEXT) FROM coachMessage WHERE id = ?",
                verifyTargetArgs: ["msg-a"],
                expectedUpdatedValue: "assistant|2",
                countSQL: "SELECT COUNT(*) FROM coachMessage"
            ),
            TableExercise(
                table: "dayOwnership",
                columns: ["day", "deviceId", "locked"],
                sentinelValues: ["2026-12-20", "sentinel-dev", 0],
                targetValues: ["2026-12-22", "android-dev", 1],
                updateSQL: "UPDATE dayOwnership SET locked = ? WHERE day = ?",
                updateArgs: [0, "2026-12-22"],
                verifyTargetSQL: "SELECT deviceId || '|' || CAST(locked AS TEXT) FROM dayOwnership WHERE day = ?",
                verifyTargetArgs: ["2026-12-22"],
                expectedUpdatedValue: "android-dev|0",
                countSQL: "SELECT COUNT(*) FROM dayOwnership"
            ),
            TableExercise(
                table: "dismissedWorkout",
                columns: ["deviceId", "startTs", "endTs"],
                sentinelValues: ["sentinel-dev", 1_766_105_000, 1_766_106_800],
                targetValues: ["android-dev", 1_766_205_000, 1_766_206_800],
                updateSQL: "UPDATE dismissedWorkout SET endTs = ? WHERE deviceId = ? AND startTs = ?",
                updateArgs: [1_766_207_000, "android-dev", 1_766_205_000],
                verifyTargetSQL: "SELECT CAST(endTs AS TEXT) FROM dismissedWorkout WHERE deviceId = ? AND startTs = ?",
                verifyTargetArgs: ["android-dev", 1_766_205_000],
                expectedUpdatedValue: "1766207000",
                countSQL: "SELECT COUNT(*) FROM dismissedWorkout"
            ),
            TableExercise(
                table: "dismissedSleep",
                columns: ["deviceId", "startTs", "endTs", "managementVisible"],
                sentinelValues: ["sentinel-dev", 1_766_101_000, 1_766_108_000, 1],
                targetValues: ["android-dev", 1_766_201_000, 1_766_208_000, 1],
                updateSQL: "UPDATE dismissedSleep SET managementVisible = ? WHERE deviceId = ? AND startTs = ?",
                updateArgs: [0, "android-dev", 1_766_201_000],
                verifyTargetSQL: "SELECT CAST(managementVisible AS TEXT) FROM dismissedSleep WHERE deviceId = ? AND startTs = ?",
                verifyTargetArgs: ["android-dev", 1_766_201_000],
                expectedUpdatedValue: "0",
                countSQL: "SELECT COUNT(*) FROM dismissedSleep"
            ),
            TableExercise(
                table: "battery",
                columns: ["deviceId", "ts", "soc", "mv", "synced", "charging", "source", "normalizedPct"],
                sentinelValues: ["sentinel-dev", 1_766_100_000, 70.0, 3950, 1, 0, "cmd", 70.0],
                targetValues: ["android-dev", 1_766_200_000, 84.0, 4050, 1, 1, "pack_info", 84.5],
                updateSQL: "UPDATE battery SET charging = ? WHERE deviceId = ? AND ts = ?",
                updateArgs: [0, "android-dev", 1_766_200_000],
                verifyTargetSQL: "SELECT source || '|' || CAST(charging AS TEXT) || '|' || printf('%.1f', normalizedPct) FROM battery WHERE deviceId = ? AND ts = ?",
                verifyTargetArgs: ["android-dev", 1_766_200_000],
                expectedUpdatedValue: "pack_info|0|84.5",
                countSQL: "SELECT COUNT(*) FROM battery"
            ),
            TableExercise(
                table: "liveSession",
                columns: ["deviceId", "startTs", "endTs", "chargeAtStart", "floorBpm", "ceilingBpm", "inBandSec", "belowSec",
                          "aboveSec", "pushCount", "easeCount", "hrSource"],
                sentinelValues: ["sentinel-dev", 1_766_100_000, 1_766_101_800, 78.0, 130.0, 150.0, 1200.0, 300.0, 300.0, 2, 1, "whoop"],
                targetValues: ["android-dev", 1_766_200_000, 1_766_201_800, 85.0, 135.0, 155.0, 1400.0, 200.0, 200.0, 3, 2, "whoop_5mg"],
                updateSQL: "UPDATE liveSession SET inBandSec = ? WHERE deviceId = ? AND startTs = ?",
                updateArgs: [1500.0, "android-dev", 1_766_200_000],
                verifyTargetSQL: "SELECT hrSource || '|' || printf('%.0f', inBandSec) FROM liveSession WHERE deviceId = ? AND startTs = ?",
                verifyTargetArgs: ["android-dev", 1_766_200_000],
                expectedUpdatedValue: "whoop_5mg|1500",
                countSQL: "SELECT COUNT(*) FROM liveSession"
            ),
            TableExercise(
                table: "journal",
                columns: ["deviceId", "day", "question", "answeredYes", "notes", "numericValue"],
                sentinelValues: ["sentinel-dev", "2026-12-20", "Sauna", 1, "Evening", 20.0],
                targetValues: ["android-dev", "2026-12-22", "Read before bed", 1, "30 min", 30.0],
                updateSQL: "UPDATE journal SET numericValue = ? WHERE deviceId = ? AND day = ? AND question = ?",
                updateArgs: [45.0, "android-dev", "2026-12-22", "Read before bed"],
                verifyTargetSQL: "SELECT notes || '|' || printf('%.0f', numericValue) FROM journal WHERE deviceId = ? AND day = ? AND question = ?",
                verifyTargetArgs: ["android-dev", "2026-12-22", "Read before bed"],
                expectedUpdatedValue: "30 min|45",
                countSQL: "SELECT COUNT(*) FROM journal"
            ),
            TableExercise(
                table: "stepSample",
                columns: ["deviceId", "ts", "counter", "activityClass"],
                sentinelValues: ["sentinel-dev", 1_766_100_000, 1200, "walk"],
                targetValues: ["android-dev", 1_766_200_000, 3450, "run"],
                updateSQL: "UPDATE stepSample SET counter = ? WHERE deviceId = ? AND ts = ?",
                updateArgs: [3500, "android-dev", 1_766_200_000],
                verifyTargetSQL: "SELECT CAST(counter AS TEXT) || '|' || activityClass FROM stepSample WHERE deviceId = ? AND ts = ?",
                verifyTargetArgs: ["android-dev", 1_766_200_000],
                expectedUpdatedValue: "3500|run",
                countSQL: "SELECT COUNT(*) FROM stepSample"
            ),
            TableExercise(
                table: "ppgHrSample",
                columns: ["deviceId", "ts", "bpm", "conf"],
                sentinelValues: ["sentinel-dev", 1_766_100_000, 58.0, 0.91],
                targetValues: ["android-dev", 1_766_200_000, 61.5, 0.96],
                updateSQL: "INSERT OR REPLACE INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES (?, ?, ?, ?)",
                updateArgs: ["android-dev", 1_766_200_000, 62.0, 0.98],
                verifyTargetSQL: "SELECT printf('%.1f|%.2f', bpm, conf) FROM ppgHrSample WHERE deviceId = ? AND ts = ?",
                verifyTargetArgs: ["android-dev", 1_766_200_000],
                expectedUpdatedValue: "62.0|0.98",
                countSQL: "SELECT COUNT(*) FROM ppgHrSample"
            ),
        ]

        var checkedColumns = 0
        do {
            let writerStore = try await WhoopStore(path: dbPath, pruneUndoOnOpen: false)
            checkedColumns = try await writerStore.dbWriter.write { db in
                var count = 0
                for item in exercises {
                    let actual = Set(try db.columns(in: item.table).map(\.name))
                    XCTAssertEqual(Set(item.columns).subtracting(actual), [], item.table)
                    let placeholders = Array(repeating: "?", count: item.columns.count).joined(separator: ", ")
                    let insertSQL = "INSERT INTO \(item.table) (\(item.columns.joined(separator: ", "))) VALUES (\(placeholders))"
                    try db.execute(sql: insertSQL, arguments: StatementArguments(item.sentinelValues))
                    try db.execute(sql: insertSQL, arguments: StatementArguments(item.targetValues))
                    try db.execute(sql: item.updateSQL, arguments: item.updateArgs)
                    count += item.columns.count
                }
                return count
            }
        }
        XCTAssertGreaterThan(checkedColumns, 100)

        // Reopen with a fresh WhoopStore handle and verify exact target updates plus untouched sentinel rows.
        let reopened = try await WhoopStore(path: dbPath, pruneUndoOnOpen: false)
        try await reopened.dbWriter.read { db in
            for item in exercises {
                let rowCount = try Int.fetchOne(db, sql: item.countSQL)
                XCTAssertEqual(rowCount, 2, "\(item.table) expected sentinel + target rows")
                let got = try String.fetchOne(db, sql: item.verifyTargetSQL, arguments: item.verifyTargetArgs)
                XCTAssertEqual(got, item.expectedUpdatedValue, item.table)
            }
            let sentinelDeviceName = try String.fetchOne(db, sql: "SELECT name FROM device WHERE id = 'sentinel-dev'")
            XCTAssertEqual(sentinelDeviceName, "Sentinel Strap")
            let sentinelPolyline = try String.fetchOne(db, sql: "SELECT routePolyline FROM workout WHERE deviceId = 'sentinel-dev'")
            XCTAssertEqual(sentinelPolyline, "poly_sentinel")
        }

        // Negative control 1: a stale unmigrated schema missing `routePolyline` fails explicitly with zero rows written.
        let stalePath = root.appendingPathComponent("stale_unmigrated.sqlite").path
        let staleQueue = try DatabaseQueue(path: stalePath)
        try await staleQueue.write { db in
            try db.execute(sql: """
                CREATE TABLE workout (
                    deviceId TEXT NOT NULL,
                    startTs INTEGER NOT NULL,
                    endTs INTEGER NOT NULL,
                    sport TEXT NOT NULL,
                    source TEXT NOT NULL
                )
                """)
            XCTAssertThrowsError(try db.execute(
                sql: "INSERT INTO workout (deviceId, startTs, endTs, sport, source, routePolyline) VALUES ('d1', 1, 2, 'Run', 'hc', 'abc')"
            ))
            XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM workout"), 0)
        }

        // Negative control 2: an injected write failure inside a multi-row transaction rolls back completely with zero partial persistence.
        struct InjectedDaoBatchFailure: Error {}
        do {
            try await reopened.dbWriter.write { db in
                try db.execute(
                    sql: "INSERT INTO coachMessage (id, role, text, provider, createdAt, orderIndex) VALUES ('msg-partial', 'user', 'Should roll back', 'local', 1766300000, 9)"
                )
                throw InjectedDaoBatchFailure()
            }
            XCTFail("Expected transaction failure")
        } catch is InjectedDaoBatchFailure {}

        let verifiedAfterFailure = try await WhoopStore(path: dbPath, pruneUndoOnOpen: false)
        let partialCount = try await verifiedAfterFailure.dbWriter.read { db in
            try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM coachMessage WHERE id = 'msg-partial'")
        }
        XCTAssertEqual(partialCount, 0)
    }
}
