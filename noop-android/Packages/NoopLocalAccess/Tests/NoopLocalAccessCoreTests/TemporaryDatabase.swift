import Foundation
import GRDB

enum TemporaryDatabase {
    static func emptyFileURL() throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("NoopLocalAccessTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent("whoop.sqlite")
        FileManager.default.createFile(atPath: url.path, contents: Data())
        return url
    }

    static func seeded() throws -> URL {
        let url = try emptyFileURL()
        let dbQueue = try DatabaseQueue(path: url.path)
        try dbQueue.write { db in
            try createSchema(db)
            try seed(db)
        }
        return url
    }

    static func seededTwin(deviceId: String = "my-whoop", referenceDate: Date = Date()) throws -> (coreURL: URL, biohackURL: URL) {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyy-MM-dd"
        let today = formatter.string(from: referenceDate)
        let yesterday = formatter.string(from: referenceDate.addingTimeInterval(-86_400))
        let nowTs = Int(referenceDate.timeIntervalSince1970)
        let computedId = deviceId + "-noop"

        let coreURL = try emptyFileURL()
        let dbQueue = try DatabaseQueue(path: coreURL.path)
        try dbQueue.write { db in
            try createSchema(db)
            try db.execute(sql: "INSERT INTO grdb_migrations(identifier) VALUES ('v1'), ('v92-ts-source')")
            try db.execute(sql: "ALTER TABLE hrSample ADD COLUMN ts_source TEXT NOT NULL DEFAULT 'unknown-legacy'")
            try db.execute(sql: "ALTER TABLE hrSample ADD COLUMN recv_ms INTEGER")
            try db.execute(sql: """
                CREATE TABLE hrSampleAlt(
                    deviceId TEXT NOT NULL, ts INTEGER NOT NULL, ts_source TEXT NOT NULL,
                    bpm INTEGER NOT NULL, recv_ms INTEGER, PRIMARY KEY(deviceId, ts, ts_source)
                )
                """)
            try db.execute(sql: """
                CREATE TABLE v18AuxSample(
                    deviceId TEXT NOT NULL, ts INTEGER NOT NULL, fields BLOB NOT NULL,
                    PRIMARY KEY(deviceId, ts)
                )
                """)
            try db.execute(sql: """
                CREATE TABLE journal(
                    deviceId TEXT NOT NULL, day TEXT NOT NULL, question TEXT NOT NULL,
                    answeredYes INTEGER NOT NULL, notes TEXT, numericValue DOUBLE,
                    PRIMARY KEY(deviceId, day, question)
                )
                """)
            try db.execute(sql: """
                CREATE TABLE labMarker(
                    id TEXT PRIMARY KEY, deviceId TEXT NOT NULL, markerKey TEXT NOT NULL,
                    category TEXT NOT NULL, day TEXT NOT NULL, takenAt INTEGER NOT NULL,
                    value DOUBLE, valueText TEXT, unit TEXT NOT NULL, source TEXT NOT NULL,
                    note TEXT, referenceText TEXT
                )
                """)
            try db.execute(sql: """
                CREATE TABLE foodLogEntry(
                    id TEXT PRIMARY KEY, loggedAt INTEGER NOT NULL, day TEXT NOT NULL,
                    meal TEXT, foodId TEXT, name TEXT NOT NULL, brand TEXT,
                    grams DOUBLE, portionLabel TEXT, per100g TEXT, totals TEXT NOT NULL,
                    origin TEXT NOT NULL, recipeId TEXT, healthId TEXT,
                    createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, estimatedKeys TEXT
                )
                """)
            try db.execute(sql: "CREATE TABLE coreHostState(key TEXT PRIMARY KEY, value TEXT NOT NULL)")

            try db.execute(sql: """
                INSERT INTO dailyMetric(deviceId, day, totalSleepMin, efficiency, restingHr, avgHrv, recovery, strain)
                VALUES (?, ?, 440, 92, 49, 74, 78, 11.2), (?, ?, 430, 89, 51, 68, 70, 9.8)
                """, arguments: [deviceId, yesterday, computedId, today])
            try db.execute(sql: """
                INSERT INTO metricSeries(deviceId, day, key, value)
                VALUES
                    (?, ?, 'hrv', 74),
                    ('health-connect', ?, 'hrv', 69),
                    ('health-connect', ?, 'resting_hr', 52),
                    (?, ?, 'hrv_lt_rmssd', 68.5),
                    (?, ?, 'slp_ep_scored', 880),
                    (?, ?, 'charge_score_raw', 70),
                    ('food-log', ?, 'calories_in', 2400),
                    ('food-log', ?, 'protein_g', 175),
                    ('nutrition-csv', ?, 'calories_in', 2100),
                    ('nutrition-csv', ?, 'carbs_g', 220),
                    ('nutrition-csv', ?, 'fat_g', 70),
                    ('lab-book', ?, 'apob', 74)
                """, arguments: [
                    deviceId, yesterday,
                    today,
                    today,
                    computedId, today,
                    computedId, today,
                    computedId, today,
                    today,
                    today,
                    yesterday,
                    yesterday,
                    yesterday,
                    today,
                ])
            try db.execute(sql: """
                INSERT INTO appleDaily(deviceId, day, steps, activeKcal, vo2max, avgHr, maxHr, weightKg)
                VALUES ('health-connect', ?, 9200, 480, 49.5, 67, 155, 76.2)
                """, arguments: [today])
            try db.execute(sql: """
                INSERT INTO sleepSession(deviceId, startTs, endTs, efficiency, restingHr, avgHrv)
                VALUES (?, ?, ?, 92, 49, 74)
                """, arguments: [deviceId, nowTs - 36_000, nowTs - 10_000])
            try db.execute(sql: """
                INSERT INTO workout(deviceId, startTs, endTs, sport, source, durationS, energyKcal, avgHr, maxHr, strain)
                VALUES
                    (?, ?, ?, 'run', 'whoop', 1800, 320, 145, 172, 10.5),
                    ('health-connect', ?, ?, 'sailing', 'health-connect', 3600, 410, 128, 162, 12.1)
                """, arguments: [deviceId, nowTs - 7200, nowTs - 5400, nowTs - 14400, nowTs - 10800])
            try db.execute(sql: """
                INSERT INTO journal(deviceId, day, question, answeredYes, notes, numericValue)
                VALUES
                    (?, ?, 'Caffeine late?', 0, 'imported-answer', NULL),
                    ('noop-journal', ?, 'Caffeine late?', 1, 'native-override', 120.0),
                    (?, ?, 'Magnesium?', 1, 'imported-only', 144.0)
                """, arguments: [deviceId, today, today, deviceId, yesterday])
            try db.execute(sql: """
                INSERT INTO labMarker(id, deviceId, markerKey, category, day, takenAt, value, valueText, unit, source, note, referenceText)
                VALUES ('lm-1', 'lab-book', 'apob', 'lipids', ?, ?, 74.0, NULL, 'mg/dL', 'csv', 'fasting', '<90')
                """, arguments: [today, nowTs - 3600])
            try db.execute(sql: """
                INSERT INTO foodLogEntry(id, loggedAt, day, meal, foodId, name, brand, grams, portionLabel, per100g, totals, origin, recipeId, healthId, createdAt, updatedAt, estimatedKeys)
                VALUES ('fl-1', ?, ?, 'dinner', 'salmon', 'Wild Salmon', NULL, 200.0, '200 g', NULL, '{"energy_kcal":416,"protein_g":40,"carbs_g":0,"fat_g":26}', 'search', NULL, NULL, ?, ?, NULL)
                """, arguments: [nowTs - 1800, today, nowTs - 1800, nowTs - 1800])
            try db.execute(sql: """
                INSERT INTO hrSample(deviceId, ts, bpm, ts_source, recv_ms)
                VALUES
                    (?, ?, 62, 'phone-receipt', ?),
                    (?, ?, 60, 'strap-clock-corrected', NULL)
                """, arguments: [deviceId, nowTs - 120, (nowTs - 120) * 1000, deviceId, nowTs - 60])
            try db.execute(sql: """
                INSERT INTO hrSampleAlt(deviceId, ts, ts_source, bpm, recv_ms)
                VALUES (?, ?, 'strap-clock-raw', 61, NULL)
                """, arguments: [deviceId, nowTs - 120])
            try db.execute(sql: """
                INSERT INTO v18AuxSample(deviceId, ts, fields)
                VALUES (?, ?, X'01020304'), (?, ?, X'05060708')
                """, arguments: [deviceId, nowTs - 300, deviceId, nowTs - 60])
            try db.execute(sql: """
                INSERT INTO coreHostState(key, value)
                VALUES
                    ('charge.model.active', 'recovery-v1'),
                    ('sleep.engine.active', 'v3'),
                    ('sleep.epochs.v1:blob', 'SECRET_SHOULD_NOT_SURFACE')
                """)
        }

        let bioDir = coreURL.deletingLastPathComponent()
        let biohackURL = bioDir.appendingPathComponent("goose_biohack.sqlite")
        FileManager.default.createFile(atPath: biohackURL.path, contents: Data())
        let bioQueue = try DatabaseQueue(path: biohackURL.path)
        try bioQueue.write { db in
            try db.execute(sql: "CREATE TABLE biomarker_panels(id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            let payload = """
            {"panelId":"panel-1","date":"\(yesterday)","labName":"Quest","readings":[{"markerKey":"hs_crp","displayName":"hs-CRP","value":0.4,"unit":"mg/L","date":"\(yesterday)","labName":"Quest","qualifier":""}]}
            """
            try db.execute(sql: "INSERT INTO biomarker_panels(id, panelDate, payload) VALUES ('panel-1', ?, ?)", arguments: [yesterday, payload])
        }

        return (coreURL, biohackURL)
    }

    static func foreignNoopLike() throws -> URL {
        let url = try emptyFileURL()
        let dbQueue = try DatabaseQueue(path: url.path)
        try dbQueue.write { db in
            try db.execute(sql: "CREATE TABLE device(id TEXT PRIMARY KEY)")
            try db.execute(sql: "CREATE TABLE hrSample(deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL, PRIMARY KEY(deviceId, ts))")
        }
        return url
    }

    private static func createSchema(_ db: Database) throws {
        try db.execute(sql: "CREATE TABLE grdb_migrations(identifier TEXT PRIMARY KEY)")
        try db.execute(sql: """
            CREATE TABLE dailyMetric(
                deviceId TEXT NOT NULL, day TEXT NOT NULL, totalSleepMin DOUBLE, efficiency DOUBLE,
                deepMin DOUBLE, remMin DOUBLE, lightMin DOUBLE, disturbances INTEGER,
                restingHr INTEGER, avgHrv DOUBLE, recovery DOUBLE, strain DOUBLE,
                exerciseCount INTEGER, spo2Pct DOUBLE, skinTempDevC DOUBLE, respRateBpm DOUBLE,
                steps INTEGER, activeKcalEst DOUBLE, PRIMARY KEY(deviceId, day)
            )
            """)
        try db.execute(sql: """
            CREATE TABLE metricSeries(
                deviceId TEXT NOT NULL, day TEXT NOT NULL, key TEXT NOT NULL, value DOUBLE NOT NULL,
                PRIMARY KEY(deviceId, day, key)
            )
            """)
        try db.execute(sql: """
            CREATE TABLE appleDaily(
                deviceId TEXT NOT NULL, day TEXT NOT NULL, steps INTEGER, activeKcal DOUBLE,
                basalKcal DOUBLE, vo2max DOUBLE, avgHr INTEGER, maxHr INTEGER,
                walkingHr INTEGER, weightKg DOUBLE, PRIMARY KEY(deviceId, day)
            )
            """)
        try db.execute(sql: """
            CREATE TABLE sleepSession(
                deviceId TEXT NOT NULL, startTs INTEGER NOT NULL, endTs INTEGER NOT NULL,
                efficiency DOUBLE, restingHr INTEGER, avgHrv DOUBLE, stagesJSON TEXT,
                PRIMARY KEY(deviceId, startTs)
            )
            """)
        try db.execute(sql: """
            CREATE TABLE workout(
                deviceId TEXT NOT NULL, startTs INTEGER NOT NULL, endTs INTEGER NOT NULL,
                sport TEXT NOT NULL, source TEXT NOT NULL, durationS DOUBLE, energyKcal DOUBLE,
                avgHr INTEGER, maxHr INTEGER, strain DOUBLE, distanceM DOUBLE, zonesJSON TEXT,
                notes TEXT, PRIMARY KEY(deviceId, startTs, sport)
            )
            """)
        try db.execute(sql: "CREATE TABLE hrSample(deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL, PRIMARY KEY(deviceId, ts))")
        try db.execute(sql: "CREATE TABLE ppgHrSample(deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm DOUBLE NOT NULL, conf DOUBLE NOT NULL, PRIMARY KEY(deviceId, ts))")
        try db.execute(sql: "CREATE TABLE rrInterval(deviceId TEXT NOT NULL, ts INTEGER NOT NULL, rrMs INTEGER NOT NULL, PRIMARY KEY(deviceId, ts, rrMs))")
        try db.execute(sql: "CREATE TABLE rawBatch(batchId TEXT PRIMARY KEY, deviceId TEXT NOT NULL, byteSize INTEGER NOT NULL)")
    }

    private static func seed(_ db: Database) throws {
        try db.execute(sql: """
            INSERT INTO dailyMetric(deviceId, day, totalSleepMin, efficiency, restingHr, avgHrv, recovery, strain)
            VALUES
                ('my-whoop', '2026-06-10', 420, 91, 48, 72, 67, 12.5),
                ('my-whoop-noop', '2026-06-11', 410, 88, 50, 66, 61, 10.0)
            """)
        try db.execute(sql: """
            INSERT INTO metricSeries(deviceId, day, key, value)
            VALUES
                ('my-whoop', '2026-06-10', 'hrv', 72),
                ('my-whoop-noop', '2026-06-11', 'hrv', 66),
                ('apple-health', '2026-06-11', 'hrv', 64)
            """)
        try db.execute(sql: """
            INSERT INTO appleDaily(deviceId, day, steps, activeKcal, vo2max, avgHr, maxHr, weightKg)
            VALUES ('apple-health', '2026-06-11', 8000, 420, 47.2, 69, 151, 82.5)
            """)
        try db.execute(sql: """
            INSERT INTO sleepSession(deviceId, startTs, endTs, efficiency, restingHr, avgHrv)
            VALUES ('my-whoop', 1000, 2000, 91, 48, 72)
            """)
        try db.execute(sql: """
            INSERT INTO workout(deviceId, startTs, endTs, sport, source, durationS, energyKcal, avgHr, maxHr, strain)
            VALUES ('my-whoop', 3000, 4800, 'run', 'whoop', 1800, 310, 140, 171, 8.5)
            """)
        try db.execute(sql: "INSERT INTO hrSample(deviceId, ts, bpm) VALUES ('my-whoop', 100, 70), ('my-whoop', 101, 72)")
        try db.execute(sql: "INSERT INTO ppgHrSample(deviceId, ts, bpm, conf) VALUES ('my-whoop', 102, 73.2, 0.8)")
        try db.execute(sql: "INSERT INTO rrInterval(deviceId, ts, rrMs) VALUES ('my-whoop', 101, 850)")
        try db.execute(sql: "INSERT INTO rawBatch(batchId, deviceId, byteSize) VALUES ('batch-1', 'my-whoop', 12)")
    }
}
