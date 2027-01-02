import Foundation
import GRDB

public enum LocalAccessError: Error, CustomStringConvertible, Equatable {
    case invalidParams(String)
    case methodNotFound(String)
    case toolNotFound(String)
    case resourceNotFound(String)
    case promptNotFound(String)
    case databaseUnavailable(String)

    public var description: String {
        switch self {
        case .invalidParams(let message),
             .databaseUnavailable(let message):
            return message
        case .methodNotFound(let method):
            return "Unsupported MCP method: \(method)"
        case .toolNotFound(let tool):
            return "Unknown NOOP tool: \(tool)"
        case .resourceNotFound(let uri):
            return "Unknown NOOP resource: \(uri)"
        case .promptNotFound(let name):
            return "Unknown NOOP prompt: \(name)"
        }
    }

    public var rpcCode: Int {
        switch self {
        case .methodNotFound:
            return -32601
        case .invalidParams, .toolNotFound, .resourceNotFound, .promptNotFound:
            return -32602
        case .databaseUnavailable:
            return -32603
        }
    }
}

public struct LocalAccessConfiguration: Equatable, Sendable {
    public var databasePath: String?
    public var biohackDatabasePath: String?
    public var bundleID: String?
    public var deviceID: String

    public init(
        databasePath: String? = nil,
        biohackDatabasePath: String? = nil,
        bundleID: String? = nil,
        deviceID: String = "my-whoop"
    ) {
        self.databasePath = databasePath
        self.biohackDatabasePath = biohackDatabasePath
        self.bundleID = bundleID
        self.deviceID = deviceID
    }

    public static func environment(_ env: [String: String] = ProcessInfo.processInfo.environment) -> LocalAccessConfiguration {
        LocalAccessConfiguration(
            databasePath: nonEmpty(env["NOOP_DB_PATH"]),
            biohackDatabasePath: nonEmpty(env["NOOP_BIOHACK_DB_PATH"]),
            bundleID: nonEmpty(env["NOOP_BUNDLE_ID"]),
            deviceID: nonEmpty(env["NOOP_DEVICE_ID"]) ?? "my-whoop"
        )
    }

    private static func nonEmpty(_ value: String?) -> String? {
        guard let value, !value.isEmpty else { return nil }
        return value
    }
}

public enum DatabasePathResolver {
    public static let productionBundleID = "com.noopapp.noop"

    public static func resolve(configuration: LocalAccessConfiguration) throws -> String {
        let fm = FileManager.default
        if let explicit = configuration.databasePath {
            let expanded = expandHome(explicit)
            guard fm.fileExists(atPath: expanded) else {
                throw LocalAccessError.databaseUnavailable("NOOP database not found at NOOP_DB_PATH.")
            }
            return expanded
        }

        for candidate in candidates(bundleID: configuration.bundleID) where fm.fileExists(atPath: candidate) {
            return candidate
        }

        throw LocalAccessError.databaseUnavailable(
            "No official NOOP database was found. Start NOOP once, or set NOOP_DB_PATH explicitly."
        )
    }

    public static func resolveOptionalBiohack(configuration: LocalAccessConfiguration) -> String? {
        guard let explicit = configuration.biohackDatabasePath, !explicit.isEmpty else { return nil }
        let expanded = expandHome(explicit)
        guard FileManager.default.fileExists(atPath: expanded) else { return nil }
        return expanded
    }

    public static func candidates(bundleID: String? = nil, home: String = FileManager.default.homeDirectoryForCurrentUser.path) -> [String] {
        var ids = [productionBundleID]
        if let bundleID, bundleID != productionBundleID {
            ids.insert(bundleID, at: 0)
        }

        var paths: [String] = ids.map {
            "\(home)/Library/Containers/\($0)/Data/Library/Application Support/OpenWhoop/whoop.sqlite"
        }
        paths.append("\(home)/Library/Application Support/OpenWhoop/whoop.sqlite")
        return orderedUnique(paths)
    }

    public static func expandHome(_ path: String, home: String = FileManager.default.homeDirectoryForCurrentUser.path) -> String {
        guard path == "~" || path.hasPrefix("~/") else { return path }
        return home + String(path.dropFirst())
    }
}

public struct DailyMetricRow: Equatable, Sendable {
    public let day: String
    public let totalSleepMin: Double?
    public let efficiency: Double?
    public let deepMin: Double?
    public let remMin: Double?
    public let lightMin: Double?
    public let disturbances: Int?
    public let restingHr: Int?
    public let avgHrv: Double?
    public let recovery: Double?
    public let strain: Double?
    public let exerciseCount: Int?
    public let spo2Pct: Double?
    public let skinTempDevC: Double?
    public let respRateBpm: Double?
    public let steps: Int?
    /// The retired whole-day estimate: Harris-Benedict plus Keytel, and a basal-inclusive TOTAL despite
    /// its name. Kept for continuity; `activeKcal` is the figure the app shows.
    public let activeKcalEst: Double?
    /// The day's active energy from the strap energy model (sum of its five-minute buckets, the device
    /// with the most buckets that day). Nil when the model has not priced the day.
    public var activeKcal: Double? = nil
}

public struct SleepSessionRow: Equatable, Sendable {
    public let startTs: Int
    public let endTs: Int
    public let efficiency: Double?
    public let restingHr: Int?
    public let avgHrv: Double?
    public let stagesJSON: String?
    // NOTE (#318): this local-access read intentionally does NOT surface the user's `startTsAdjusted`
    // onset correction — its SELECT must stay readable against pre-v14 / foreign sleepSession tables
    // (see the `tableNames` guard), so adding the column would regress those. The MCP read therefore
    // reports the DETECTED onset for a hand-edited night; the app's own screens use the corrected one.
}

public struct MetricPointRow: Equatable, Sendable {
    public let day: String
    public let key: String
    public let value: Double
}

public struct AppleDailyRow: Equatable, Sendable {
    public let day: String
    public let steps: Int?
    public let activeKcal: Double?
    public let basalKcal: Double?
    public let vo2max: Double?
    public let avgHr: Int?
    public let maxHr: Int?
    public let walkingHr: Int?
    public let weightKg: Double?
}

public struct WorkoutRow: Equatable, Sendable {
    public let startTs: Int
    public let endTs: Int
    public let sport: String
    public let source: String
    public let durationS: Double?
    public let energyKcal: Double?
    public let avgHr: Int?
    public let maxHr: Int?
    public let strain: Double?
    public let distanceM: Double?
    public let zonesJSON: String?
    public let notes: String?
}

public struct StorageStats: Equatable, Sendable {
    public let decodedRows: Int
    public let rawBatches: Int
    public let rawBytes: Int
}

public struct JournalEntryRow: Equatable, Sendable {
    public let deviceId: String
    public let day: String
    public let question: String
    public let answeredYes: Bool
    public let notes: String?
    public let numericValue: Double?
}

public struct LabMarkerRow: Equatable, Sendable {
    public let id: String
    public let deviceId: String
    public let markerKey: String
    public let category: String
    public let day: String
    public let takenAt: Int
    public let value: Double?
    public let valueText: String?
    public let unit: String
    public let source: String
    public let note: String?
    public let referenceText: String?
}

public struct BiohackBiomarkerReadingRow: Equatable, Sendable {
    public let panelId: String
    public let day: String
    public let markerKey: String
    public let displayName: String
    public let value: Double
    public let unit: String
    public let labName: String
    public let qualifier: String
}

public struct FoodLogEntryRow: Equatable, Sendable {
    public let id: String
    public let loggedAt: Int
    public let day: String
    public let meal: String?
    public let foodId: String?
    public let name: String
    public let brand: String?
    public let grams: Double?
    public let portionLabel: String?
    public let totalsJSON: String
    public let origin: String
}

public struct ProvenanceHRBreakdown: Equatable, Sendable {
    public let hasTable: Bool
    public let hasTsSourceColumn: Bool
    public let deviceTotalRows: Int
    public let allDevicesTotalRows: Int
    public let deviceByTsSource: [String: Int]
    public let allDevicesByTsSource: [String: Int]
    public let hasAltTable: Bool
    public let altByTsSource: [String: Int]
}

public struct V18AuxCoverage: Equatable, Sendable {
    public let present: Bool
    public let rowCount: Int
    public let deviceRowCount: Int
    public let firstTs: Int?
    public let lastTs: Int?
}

public final class ReadonlyBiohackStore {
    private let dbQueue: DatabaseQueue
    private let tableNames: Set<String>

    public init(path: String) throws {
        var config = Configuration()
        config.readonly = true
        config.busyMode = .timeout(5)
        dbQueue = try DatabaseQueue(path: path, configuration: config)
        tableNames = try dbQueue.read { db in
            try Set(String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table'"))
        }
    }

    public func biomarkerReadings(from: String, to: String) throws -> [BiohackBiomarkerReadingRow] {
        guard tableNames.contains("biomarker_panels") else { return [] }
        let rows: [(id: String, panelDate: String, payload: String)] = try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT id, panelDate, payload
                FROM biomarker_panels
                ORDER BY panelDate ASC, id ASC
                """)
                .map { ($0["id"], $0["panelDate"], $0["payload"]) }
        }
        var results: [BiohackBiomarkerReadingRow] = []
        for row in rows {
            guard let data = row.payload.data(using: .utf8),
                  let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
            else { continue }
            let panelId = (object["panelId"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? row.id
            let panelDate = (object["date"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? row.panelDate
            let panelLabName = (object["labName"] as? String) ?? ""
            guard let readings = object["readings"] as? [[String: Any]] else { continue }
            for item in readings {
                guard let markerKey = item["markerKey"] as? String, !markerKey.isEmpty,
                      let value = numericDouble(item["value"]), value.isFinite
                else { continue }
                let day = (item["date"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? panelDate
                guard day >= from, day <= to else { continue }
                let displayName = (item["displayName"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? markerKey
                let unit = (item["unit"] as? String) ?? ""
                let labName = (item["labName"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? panelLabName
                let qualifier = (item["qualifier"] as? String) ?? ""
                results.append(BiohackBiomarkerReadingRow(
                    panelId: panelId,
                    day: day,
                    markerKey: markerKey,
                    displayName: displayName,
                    value: value,
                    unit: unit,
                    labName: labName,
                    qualifier: qualifier
                ))
            }
        }
        return results.sorted {
            if $0.day != $1.day { return $0.day < $1.day }
            if $0.markerKey != $1.markerKey { return $0.markerKey < $1.markerKey }
            return $0.panelId < $1.panelId
        }
    }

    internal func writeProbeForTest() throws {
        try dbQueue.write { db in
            try db.execute(sql: "CREATE TABLE __noop_local_access_biohack_write_probe(id INTEGER)")
        }
    }

    internal func isReadOnlyForTest() throws -> Bool {
        try dbQueue.read { db in db.configuration.readonly }
    }
}

public final class ReadonlyNoopStore {
    private let dbQueue: DatabaseQueue
    private let tableNames: Set<String>

    public init(path: String) throws {
        var config = Configuration()
        config.readonly = true
        config.busyMode = .timeout(5)
        dbQueue = try DatabaseQueue(path: path, configuration: config)
        tableNames = try dbQueue.read { db in
            try Set(String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table'"))
        }
        try validateSchema()
    }

    public func dailyMetrics(deviceId: String, from: String, to: String) throws -> [DailyMetricRow] {
        guard tableNames.contains("dailyMetric") else { return [] }
        // The model's active energy, from the buckets of the device that priced the day most fully.
        let modelActive = tableNames.contains("whoopEnergyBucket") ? """
            (SELECT SUM(b.activeKcal) FROM whoopEnergyBucket b
             WHERE b.day = dailyMetric.day AND b.deviceId = (
                SELECT b2.deviceId FROM whoopEnergyBucket b2 WHERE b2.day = dailyMetric.day
                GROUP BY b2.deviceId ORDER BY COUNT(*) DESC LIMIT 1))
            """ : "NULL"
        return try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT day, totalSleepMin, efficiency, deepMin, remMin, lightMin, disturbances,
                       restingHr, avgHrv, recovery, strain, exerciseCount,
                       spo2Pct, skinTempDevC, respRateBpm, steps, activeKcalEst,
                       \(modelActive) AS activeKcal
                FROM dailyMetric
                WHERE deviceId = ? AND day >= ? AND day <= ?
                ORDER BY day ASC
                """, arguments: [deviceId, from, to])
                .map {
                    DailyMetricRow(day: $0["day"], totalSleepMin: $0["totalSleepMin"],
                                   efficiency: $0["efficiency"], deepMin: $0["deepMin"],
                                   remMin: $0["remMin"], lightMin: $0["lightMin"],
                                   disturbances: $0["disturbances"], restingHr: $0["restingHr"],
                                   avgHrv: $0["avgHrv"], recovery: $0["recovery"],
                                   strain: $0["strain"], exerciseCount: $0["exerciseCount"],
                                   spo2Pct: $0["spo2Pct"], skinTempDevC: $0["skinTempDevC"],
                                   respRateBpm: $0["respRateBpm"], steps: $0["steps"],
                                   activeKcalEst: $0["activeKcalEst"], activeKcal: $0["activeKcal"])
                }
        }
    }

    public func sleepSessions(deviceId: String, from: Int, to: Int, limit: Int) throws -> [SleepSessionRow] {
        guard tableNames.contains("sleepSession") else { return [] }
        return try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT startTs, endTs, efficiency, restingHr, avgHrv, stagesJSON
                FROM sleepSession
                WHERE deviceId = ? AND startTs >= ? AND startTs <= ?
                ORDER BY startTs ASC LIMIT ?
                """, arguments: [deviceId, from, to, limit])
                .map {
                    SleepSessionRow(startTs: $0["startTs"], endTs: $0["endTs"],
                                    efficiency: $0["efficiency"], restingHr: $0["restingHr"],
                                    avgHrv: $0["avgHrv"], stagesJSON: $0["stagesJSON"])
                }
        }
    }

    public func metricSeries(deviceId: String, key: String, from: String, to: String) throws -> [MetricPointRow] {
        guard tableNames.contains("metricSeries") else { return [] }
        return try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT day, key, value FROM metricSeries
                WHERE deviceId = ? AND key = ? AND day >= ? AND day <= ?
                ORDER BY day ASC
                """, arguments: [deviceId, key, from, to])
                .map { MetricPointRow(day: $0["day"], key: $0["key"], value: $0["value"]) }
        }
    }

    public func metricKeys(deviceId: String) throws -> [String] {
        guard tableNames.contains("metricSeries") else { return [] }
        return try dbQueue.read { db in
            try String.fetchAll(db, sql: """
                SELECT DISTINCT key FROM metricSeries
                WHERE deviceId = ?
                ORDER BY key ASC
                """, arguments: [deviceId])
        }
    }

    public func appleDaily(deviceId: String, from: String, to: String) throws -> [AppleDailyRow] {
        guard tableNames.contains("appleDaily") else { return [] }
        return try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT day, steps, activeKcal, basalKcal, vo2max, avgHr, maxHr, walkingHr, weightKg
                FROM appleDaily
                WHERE deviceId = ? AND day >= ? AND day <= ?
                ORDER BY day ASC
                """, arguments: [deviceId, from, to])
                .map {
                    AppleDailyRow(day: $0["day"], steps: $0["steps"], activeKcal: $0["activeKcal"],
                                  basalKcal: $0["basalKcal"], vo2max: $0["vo2max"],
                                  avgHr: $0["avgHr"], maxHr: $0["maxHr"],
                                  walkingHr: $0["walkingHr"], weightKg: $0["weightKg"])
                }
        }
    }

    public func workouts(deviceId: String, from: Int, to: Int, limit: Int) throws -> [WorkoutRow] {
        guard tableNames.contains("workout") else { return [] }
        return try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT startTs, endTs, sport, source, durationS, energyKcal, avgHr, maxHr,
                       strain, distanceM, zonesJSON, notes
                FROM workout
                WHERE deviceId = ? AND startTs >= ? AND startTs <= ?
                ORDER BY startTs ASC LIMIT ?
                """, arguments: [deviceId, from, to, limit])
                .map {
                    WorkoutRow(startTs: $0["startTs"], endTs: $0["endTs"], sport: $0["sport"],
                               source: $0["source"], durationS: $0["durationS"],
                               energyKcal: $0["energyKcal"], avgHr: $0["avgHr"],
                               maxHr: $0["maxHr"], strain: $0["strain"],
                               distanceM: $0["distanceM"], zonesJSON: $0["zonesJSON"],
                               notes: $0["notes"])
                }
        }
    }

    public func latestHRSampleTs(deviceId: String) throws -> Int? {
        let hasHr = tableNames.contains("hrSample")
        let hasPpg = tableNames.contains("ppgHrSample")
        guard hasHr || hasPpg else { return nil }

        return try dbQueue.read { db in
            switch (hasHr, hasPpg) {
            case (true, true):
                return try Int.fetchOne(db, sql: """
                    SELECT MAX(ts) FROM (
                        SELECT ts FROM hrSample WHERE deviceId = ?
                        UNION ALL
                        SELECT ts FROM ppgHrSample WHERE deviceId = ?
                    )
                    """, arguments: [deviceId, deviceId])
            case (true, false):
                return try Int.fetchOne(db, sql: "SELECT MAX(ts) FROM hrSample WHERE deviceId = ?", arguments: [deviceId])
            case (false, true):
                return try Int.fetchOne(db, sql: "SELECT MAX(ts) FROM ppgHrSample WHERE deviceId = ?", arguments: [deviceId])
            case (false, false):
                return nil
            }
        }
    }

    public func storageStats() throws -> StorageStats {
        try dbQueue.read { db in
            // Every durable decoded per-second table. The four below the first line were landed as
            // instrumentation and then left OUT of this count, which is how an unbounded, unpruned table
            // became invisible: `ppgWaveformSample` banks a ~48-byte BLOB per v26 strap-second, and until
            // it was counted it did not show up in the only readout a user has for "what is the store
            // spending space on". Growth that nothing reads still has to be growth somebody can SEE.
            //
            // BOTH blob tables are now bounded, and neither claim below is safe to let go stale, because
            // "which tables are already bounded" is the first thing a retention design reads off — getting
            // it wrong has such a design solving a problem twice, or trusting a bound that was never
            // there. `v18AuxSample`: rolling retention since `WhoopStore.v18AuxRetentionRows` /
            // `v18AuxPruneEveryRows` (Room migration v31, covered by `DeepCaptureChannelsTests`).
            // `ppgWaveformSample`: rolling retention since #1911 (`WhoopStore.ppgWaveformRetentionRows` /
            // `ppgWaveformPruneEveryRows`, covered by `PpgWaveformSampleTests`). Both keep ~604,800 NEWEST
            // rows per device — a row cap, NOT an age cutoff, so a sporadic wearer keeps a full working
            // set. Every other decoded per-second table listed here is still genuinely unpruned.
            //
            // This list is a DELIBERATE fourth copy, not drift. The other three (`WhoopStore.rawTableKeys`,
            // the footprint total and the timestamp heal) now share one list; this module cannot, because
            // NoopLocalAccess depends on GRDB alone and stays independent of WhoopStore on purpose — it is
            // the read-only access tool, and a dependency on the app's store package would defeat that.
            // Guarded by `tableNames.contains` so a store predating any of these migrations still reports.
            let decodedTables = [
                "hrSample", "rrInterval", "event", "battery", "spo2Sample",
                "skinTempSample", "respSample", "gravitySample", "ppgHrSample", "stepSample",
                "sleepStateSample", "ppgWaveformSample", "v18AuxSample",
            ]
            var decodedRows = 0
            for table in decodedTables where tableNames.contains(table) {
                decodedRows += try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(table)") ?? 0
            }
            let rawBatches = tableNames.contains("rawBatch")
                ? (try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM rawBatch") ?? 0)
                : 0
            let rawBytes = tableNames.contains("rawBatch")
                ? (try Int.fetchOne(db, sql: "SELECT COALESCE(SUM(byteSize), 0) FROM rawBatch") ?? 0)
                : 0
            return StorageStats(decodedRows: decodedRows, rawBatches: rawBatches, rawBytes: rawBytes)
        }
    }

    public func journalEntries(deviceIds: [String], from: String, to: String) throws -> [JournalEntryRow] {
        guard tableNames.contains("journal"), !deviceIds.isEmpty else { return [] }
        return try dbQueue.read { db in
            let cols = try columnNames(of: "journal", in: db)
            let hasNumeric = cols.contains("numericValue")
            let numericCol = hasNumeric ? "numericValue" : "NULL AS numericValue"
            let placeholders = Array(repeating: "?", count: deviceIds.count).joined(separator: ", ")
            var args: [DatabaseValueConvertible] = deviceIds
            args.append(from)
            args.append(to)
            return try Row.fetchAll(db, sql: """
                SELECT deviceId, day, question, answeredYes, notes, \(numericCol)
                FROM journal
                WHERE deviceId IN (\(placeholders)) AND day >= ? AND day <= ?
                ORDER BY day ASC, question ASC
                """, arguments: StatementArguments(args))
                .map {
                    let answeredRaw: Int = $0["answeredYes"] ?? 0
                    return JournalEntryRow(
                        deviceId: $0["deviceId"],
                        day: $0["day"],
                        question: $0["question"],
                        answeredYes: answeredRaw != 0,
                        notes: $0["notes"],
                        numericValue: $0["numericValue"]
                    )
                }
        }
    }

    public func labMarkers(from: String, to: String) throws -> [LabMarkerRow] {
        guard tableNames.contains("labMarker") else { return [] }
        return try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT id, deviceId, markerKey, category, day, takenAt,
                       value, valueText, unit, source, note, referenceText
                FROM labMarker
                WHERE day >= ? AND day <= ?
                ORDER BY day ASC, takenAt ASC, markerKey ASC
                """, arguments: [from, to])
                .map {
                    LabMarkerRow(
                        id: $0["id"],
                        deviceId: $0["deviceId"],
                        markerKey: $0["markerKey"],
                        category: $0["category"],
                        day: $0["day"],
                        takenAt: $0["takenAt"],
                        value: $0["value"],
                        valueText: $0["valueText"],
                        unit: $0["unit"],
                        source: $0["source"],
                        note: $0["note"],
                        referenceText: $0["referenceText"]
                    )
                }
        }
    }

    public func foodLogEntries(from: String, to: String) throws -> [FoodLogEntryRow] {
        guard tableNames.contains("foodLogEntry") else { return [] }
        return try dbQueue.read { db in
            try Row.fetchAll(db, sql: """
                SELECT id, loggedAt, day, meal, foodId, name, brand, grams, portionLabel, totals, origin
                FROM foodLogEntry
                WHERE day >= ? AND day <= ?
                ORDER BY day ASC, loggedAt ASC, id ASC
                """, arguments: [from, to])
                .map {
                    FoodLogEntryRow(
                        id: $0["id"],
                        loggedAt: $0["loggedAt"],
                        day: $0["day"],
                        meal: $0["meal"],
                        foodId: $0["foodId"],
                        name: $0["name"],
                        brand: $0["brand"],
                        grams: $0["grams"],
                        portionLabel: $0["portionLabel"],
                        totalsJSON: $0["totals"],
                        origin: $0["origin"]
                    )
                }
        }
    }

    public func coreHostStateVersions() throws -> (present: Bool, totalRows: Int, active: [String: String]) {
        guard tableNames.contains("coreHostState") else { return (false, 0, [:]) }
        return try dbQueue.read { db in
            let rows = try Row.fetchAll(db, sql: "SELECT key, value FROM coreHostState ORDER BY key ASC")
            var active: [String: String] = [:]
            let prefixes = ["charge.", "sleep.", "hrv.", "rhr.", "policy.", "model."]
            for row in rows {
                guard let key: String = row["key"], let value: String = row["value"] else { continue }
                if key.hasPrefix("sleep.epochs.") { continue }
                if prefixes.contains(where: { key.hasPrefix($0) }) ||
                   key.hasSuffix(".active") || key.hasSuffix(".schema") || key.hasSuffix(".version") {
                    active[key] = value
                }
            }
            return (true, rows.count, active)
        }
    }

    public func migrationSummary() throws -> (present: Bool, count: Int, latest: String?) {
        guard tableNames.contains("grdb_migrations") else { return (false, 0, nil) }
        return try dbQueue.read { db in
            let ids = try String.fetchAll(db, sql: "SELECT identifier FROM grdb_migrations ORDER BY rowid ASC")
            return (true, ids.count, ids.last)
        }
    }

    public func hrProvenance(deviceId: String) throws -> ProvenanceHRBreakdown {
        let hasHr = tableNames.contains("hrSample")
        let hasAlt = tableNames.contains("hrSampleAlt")
        guard hasHr || hasAlt else {
            return ProvenanceHRBreakdown(
                hasTable: false,
                hasTsSourceColumn: false,
                deviceTotalRows: 0,
                allDevicesTotalRows: 0,
                deviceByTsSource: [:],
                allDevicesByTsSource: [:],
                hasAltTable: false,
                altByTsSource: [:]
            )
        }

        return try dbQueue.read { db in
            var hasTsSource = false
            var deviceTotal = 0
            var allTotal = 0
            var deviceMap: [String: Int] = [:]
            var allMap: [String: Int] = [:]
            if hasHr {
                let cols = try columnNames(of: "hrSample", in: db)
                hasTsSource = cols.contains("ts_source")
                deviceTotal = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM hrSample WHERE deviceId = ?", arguments: [deviceId]) ?? 0
                allTotal = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM hrSample") ?? 0
                if hasTsSource {
                    for row in try Row.fetchAll(
                        db,
                        sql: "SELECT COALESCE(ts_source, 'unknown-legacy') AS src, COUNT(*) AS cnt FROM hrSample WHERE deviceId = ? GROUP BY src ORDER BY src ASC",
                        arguments: [deviceId]
                    ) {
                        let src: String = row["src"] ?? "unknown-legacy"
                        let cnt: Int = row["cnt"] ?? 0
                        deviceMap[src] = cnt
                    }
                    for row in try Row.fetchAll(
                        db,
                        sql: "SELECT COALESCE(ts_source, 'unknown-legacy') AS src, COUNT(*) AS cnt FROM hrSample GROUP BY src ORDER BY src ASC"
                    ) {
                        let src: String = row["src"] ?? "unknown-legacy"
                        let cnt: Int = row["cnt"] ?? 0
                        allMap[src] = cnt
                    }
                }
            }

            var altMap: [String: Int] = [:]
            if hasAlt {
                let altCols = try columnNames(of: "hrSampleAlt", in: db)
                if altCols.contains("ts_source") {
                    for row in try Row.fetchAll(
                        db,
                        sql: "SELECT COALESCE(ts_source, 'unknown-legacy') AS src, COUNT(*) AS cnt FROM hrSampleAlt GROUP BY src ORDER BY src ASC"
                    ) {
                        let src: String = row["src"] ?? "unknown-legacy"
                        let cnt: Int = row["cnt"] ?? 0
                        altMap[src] = cnt
                    }
                }
            }

            return ProvenanceHRBreakdown(
                hasTable: hasHr,
                hasTsSourceColumn: hasTsSource,
                deviceTotalRows: deviceTotal,
                allDevicesTotalRows: allTotal,
                deviceByTsSource: deviceMap,
                allDevicesByTsSource: allMap,
                hasAltTable: hasAlt,
                altByTsSource: altMap
            )
        }
    }

    public func v18AuxCoverage(deviceId: String) throws -> V18AuxCoverage {
        guard tableNames.contains("v18AuxSample") else {
            return V18AuxCoverage(present: false, rowCount: 0, deviceRowCount: 0, firstTs: nil, lastTs: nil)
        }
        return try dbQueue.read { db in
            let row = try Row.fetchOne(db, sql: "SELECT COUNT(*) AS cnt, MIN(ts) AS minTs, MAX(ts) AS maxTs FROM v18AuxSample")
            let count: Int = row?["cnt"] ?? 0
            let firstTs: Int? = row?["minTs"]
            let lastTs: Int? = row?["maxTs"]
            let deviceCount = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM v18AuxSample WHERE deviceId = ?", arguments: [deviceId]) ?? 0
            return V18AuxCoverage(
                present: true,
                rowCount: count,
                deviceRowCount: deviceCount,
                firstTs: firstTs,
                lastTs: lastTs
            )
        }
    }

    public func provenanceMetricCoverage(deviceId: String) throws -> [String: (keys: Int, days: Int)] {
        guard tableNames.contains("metricSeries") else { return [:] }
        return try dbQueue.read { db in
            let rows = try Row.fetchAll(db, sql: """
                SELECT
                    CASE
                        WHEN key LIKE 'hrv\\_%' ESCAPE '\\' OR key LIKE 'rhr\\_%' ESCAPE '\\' OR key LIKE 'rr\\_gap\\_%' ESCAPE '\\' THEN 'w5_2'
                        WHEN key LIKE 'slp\\_%' ESCAPE '\\' THEN 'w5_3'
                        WHEN key LIKE 'charge\\_%' ESCAPE '\\' OR key LIKE 'challenger\\_%' ESCAPE '\\' THEN 'w5_4'
                        ELSE 'other'
                    END AS family,
                    COUNT(DISTINCT key) AS keyCount,
                    COUNT(DISTINCT day) AS dayCount
                FROM metricSeries
                WHERE deviceId = ?
                GROUP BY family
                """, arguments: [deviceId])
            var out: [String: (keys: Int, days: Int)] = [:]
            for row in rows {
                guard let family: String = row["family"] else { continue }
                out[family] = (row["keyCount"] ?? 0, row["dayCount"] ?? 0)
            }
            return out
        }
    }

    private func columnNames(of table: String, in db: Database) throws -> Set<String> {
        let rows = try Row.fetchAll(db, sql: "PRAGMA table_info(\(table))")
        return Set(rows.compactMap { $0["name"] as String? })
    }

    internal func writeProbeForTest() throws {
        try dbQueue.write { db in
            try db.execute(sql: "CREATE TABLE __noop_local_access_write_probe(id INTEGER)")
        }
    }

    internal func isReadOnlyForTest() throws -> Bool {
        try dbQueue.read { db in db.configuration.readonly }
    }

    private func validateSchema() throws {
        if !tableNames.contains("grdb_migrations"),
           tableNames.contains("device") || tableNames.contains("hrSample") {
            throw LocalAccessError.databaseUnavailable(
                "This looks like a NOOP-like SQLite file without GRDB migration metadata. Open NOOP to repair it before using local access."
            )
        }
    }
}

public final class NoopDataAccess {
    private let store: ReadonlyNoopStore
    private let biohackStore: ReadonlyBiohackStore?
    private let deviceId: String
    private var computedDeviceId: String { deviceId + "-noop" }

    public init(store: ReadonlyNoopStore, biohackStore: ReadonlyBiohackStore? = nil, deviceId: String = "my-whoop") {
        self.store = store
        self.biohackStore = biohackStore
        self.deviceId = deviceId
    }

    public static func open(configuration: LocalAccessConfiguration = .environment()) throws -> NoopDataAccess {
        let path = try DatabasePathResolver.resolve(configuration: configuration)
        let coreStore = try ReadonlyNoopStore(path: path)
        let biohackStore: ReadonlyBiohackStore?
        if let biohackPath = DatabasePathResolver.resolveOptionalBiohack(configuration: configuration) {
            biohackStore = try ReadonlyBiohackStore(path: biohackPath)
        } else {
            biohackStore = nil
        }
        return NoopDataAccess(store: coreStore, biohackStore: biohackStore, deviceId: configuration.deviceID)
    }

    public func healthSnapshot(days: Int) throws -> JSONValue {
        let (fromDay, toDay) = dayRange(days: days)
        let daily = try mergedDaily(from: fromDay, to: toDay)
        let apple = try store.appleDaily(deviceId: "apple-health", from: fromDay, to: toDay)
        let healthConnect = try store.appleDaily(deviceId: "health-connect", from: fromDay, to: toDay)
        let latestHR = try store.latestHRSampleTs(deviceId: deviceId)

        let logical = logicalDayKey(Date())
        let displayed = daily.last(where: { $0.row.day == logical }) ?? daily.last

        return .object([
            "generatedAt": .string(iso(Date())),
            "logicalToday": .string(logical),
            "sources": Self.sources(),
            "freshness": freshnessPayload(latestHR: latestHR, apple: apple, healthConnect: healthConnect, daily: daily),
            "today": displayed.map { dailyJSON($0.row, source: $0.source) } ?? .null,
            "recentDays": .array(daily.suffix(days).map { dailyJSON($0.row, source: $0.source) }),
            "appleDaily": .array(apple.map(appleDailyJSON)),
            "healthConnectDaily": .array(healthConnect.map(appleDailyJSON)),
        ])
    }

    public func metricSeries(
        key: String,
        source: String,
        days: Int,
        fromDay explicitFrom: String?,
        toDay explicitTo: String?,
        limit: Int
    ) throws -> JSONValue {
        let defaultRange = dayRange(days: days)
        let fromDay = explicitFrom ?? defaultRange.from
        let toDay = explicitTo ?? defaultRange.to
        let candidates = Self.sourceCandidates(forKey: key, preferredSource: source, actualWhoopSource: deviceId)
        var mergedByDay: [String: JSONValue] = [:]
        var usedSources: [String] = []

        for candidate in candidates {
            let rows = try store.metricSeries(deviceId: candidate.source, key: candidate.key, from: fromDay, to: toDay)
            if !rows.isEmpty { usedSources.append(candidate.source) }
            for row in rows where mergedByDay[row.day] == nil {
                mergedByDay[row.day] = .object([
                    "day": .string(row.day),
                    "key": .string(row.key),
                    "value": .double(row.value),
                    "source": .string(candidate.source),
                    "sourceKey": .string(candidate.key),
                ])
            }
        }

        let points = mergedByDay.keys.sorted().compactMap { mergedByDay[$0] }
        let boundedPoints = Array(points.suffix(limit))
        return .object([
            "key": .string(key),
            "requestedSource": .string(source),
            "range": .object(["from": .string(fromDay), "to": .string(toDay)]),
            "resolution": .object([
                "candidates": .array(candidates.map { .object(["source": .string($0.source), "key": .string($0.key)]) }),
                "usedSources": .array(orderedUnique(usedSources).map { .string($0) }),
            ]),
            "returned": .int(boundedPoints.count),
            "points": .array(boundedPoints),
        ])
    }

    public func freshness() throws -> JSONValue {
        let latestHR = try store.latestHRSampleTs(deviceId: deviceId)
        let stats = try store.storageStats()
        let now = Date()
        let (fromDay, toDay) = dayRange(days: 4000)
        let importedDaily = try store.dailyMetrics(deviceId: deviceId, from: fromDay, to: toDay)
        let computedDaily = try store.dailyMetrics(deviceId: computedDeviceId, from: fromDay, to: toDay)
        let appleDaily = try store.appleDaily(deviceId: "apple-health", from: fromDay, to: toDay)
        let healthConnectDaily = try store.appleDaily(deviceId: "health-connect", from: fromDay, to: toDay)
        let importedKeys = try store.metricKeys(deviceId: deviceId)
        let computedKeys = try store.metricKeys(deviceId: computedDeviceId)
        let appleKeys = try store.metricKeys(deviceId: "apple-health")
        let healthConnectKeys = try store.metricKeys(deviceId: "health-connect")
        let foodLogKeys = try store.metricKeys(deviceId: "food-log")
        let labBookKeys = try store.metricKeys(deviceId: "lab-book")

        return .object([
            "generatedAt": .string(iso(now)),
            "deviceId": .string(deviceId),
            "computedDeviceId": .string(computedDeviceId),
            "biohackDbAttached": .bool(biohackStore != nil),
            "latestHeartRateSample": timestampJSON(latestHR, now: now),
            "storage": .object([
                "decodedRows": .int(stats.decodedRows),
                "rawBatches": .int(stats.rawBatches),
                "rawBytes": .int(stats.rawBytes),
            ]),
            "coverage": .object([
                "dailyImported": coverageJSON(importedDaily.map(\.day)),
                "dailyComputed": coverageJSON(computedDaily.map(\.day)),
                "appleDaily": coverageJSON(appleDaily.map(\.day)),
                "healthConnectDaily": coverageJSON(healthConnectDaily.map(\.day)),
            ]),
            "metricKeys": .object([
                deviceId: .array(importedKeys.map { .string($0) }),
                computedDeviceId: .array(computedKeys.map { .string($0) }),
                "apple-health": .array(appleKeys.map { .string($0) }),
                "health-connect": .array(healthConnectKeys.map { .string($0) }),
                "food-log": .array(foodLogKeys.map { .string($0) }),
                "lab-book": .array(labBookKeys.map { .string($0) }),
            ]),
        ])
    }

    public func sleepSummary(days: Int) throws -> JSONValue {
        let (fromTs, toTs) = timestampRange(days: days)
        let imported = try store.sleepSessions(deviceId: deviceId, from: fromTs, to: toTs, limit: 5000)
        let computed = try store.sleepSessions(deviceId: computedDeviceId, from: fromTs, to: toTs, limit: 5000)
        let merged = mergeSleep(imported: imported, computed: computed)
        let durations = merged.map { Double(max(0, $0.endTs - $0.startTs)) / 60.0 }
        let efficiencies = merged.compactMap(\.efficiency)

        return .object([
            "range": .object(["fromTs": .int(fromTs), "toTs": .int(toTs), "days": .int(days)]),
            "count": .int(merged.count),
            "averageDurationMin": optionalDouble(mean(durations)),
            "averageEfficiency": optionalDouble(mean(efficiencies)),
            "sessions": .array(merged.suffix(200).map(sleepJSON)),
        ])
    }

    public func workoutSummary(days: Int) throws -> JSONValue {
        let (fromTs, toTs) = timestampRange(days: days)
        let imported = try store.workouts(deviceId: deviceId, from: fromTs, to: toTs, limit: 5000)
        let apple = try store.workouts(deviceId: "apple-health", from: fromTs, to: toTs, limit: 5000)
        let healthConnect = try store.workouts(deviceId: "health-connect", from: fromTs, to: toTs, limit: 5000)
        let computed = try store.workouts(deviceId: computedDeviceId, from: fromTs, to: toTs, limit: 5000)
        let rows = (imported + apple + healthConnect + computed).sorted { $0.startTs < $1.startTs }
        let durationMin = rows.reduce(0.0) { total, row in
            total + ((row.durationS ?? Double(max(0, row.endTs - row.startTs))) / 60.0)
        }
        let calories = rows.compactMap(\.energyKcal).reduce(0, +)
        let strain = rows.compactMap(\.strain).reduce(0, +)

        return .object([
            "range": .object(["fromTs": .int(fromTs), "toTs": .int(toTs), "days": .int(days)]),
            "count": .int(rows.count),
            "totalDurationMin": .double(durationMin),
            "totalEnergyKcal": .double(calories),
            "totalStrain": .double(strain),
            "workouts": .array(rows.suffix(300).map(workoutJSON)),
        ])
    }

    public func journalEntries(days: Int, limit: Int) throws -> JSONValue {
        let (fromDay, toDay) = dayRange(days: days)
        let candidateSources = orderedUnique(["noop-journal", deviceId, computedDeviceId])
        let rawRows = try store.journalEntries(deviceIds: candidateSources, from: fromDay, to: toDay)

        let priority: [String: Int] = Dictionary(uniqueKeysWithValues: candidateSources.enumerated().map { ($0.element, $0.offset) })
        struct JournalKey: Hashable {
            let day: String
            let question: String
        }
        var merged: [JournalKey: JournalEntryRow] = [:]
        for row in rawRows {
            let key = JournalKey(day: row.day, question: row.question)
            if let existing = merged[key] {
                let existingRank = priority[existing.deviceId] ?? Int.max
                let incomingRank = priority[row.deviceId] ?? Int.max
                if incomingRank < existingRank {
                    merged[key] = row
                }
            } else {
                merged[key] = row
            }
        }

        let sorted = merged.values.sorted {
            if $0.day != $1.day { return $0.day < $1.day }
            return $0.question < $1.question
        }
        let bounded = Array(sorted.suffix(limit))
        let usedSources = orderedUnique(sorted.map(\.deviceId))

        return .object([
            "range": .object(["from": .string(fromDay), "to": .string(toDay), "days": .int(days)]),
            "totalCount": .int(sorted.count),
            "returned": .int(bounded.count),
            "usedSources": .array(usedSources.map { .string($0) }),
            "entries": .array(bounded.map(journalJSON)),
        ])
    }

    public func biomarkerReadings(days: Int, limit: Int) throws -> JSONValue {
        let (fromDay, toDay) = dayRange(days: days)
        let coreRows = try store.labMarkers(from: fromDay, to: toDay)
        let biohackRows = try biohackStore?.biomarkerReadings(from: fromDay, to: toDay) ?? []

        struct UnifiedReading {
            let day: String
            let markerKey: String
            let store: String
            let sortId: String
            let json: JSONValue
        }

        var unified: [UnifiedReading] = coreRows.map { row in
            UnifiedReading(
                day: row.day,
                markerKey: row.markerKey,
                store: "noop-core",
                sortId: row.id,
                json: labMarkerJSON(row)
            )
        }
        unified.append(contentsOf: biohackRows.map { row in
            UnifiedReading(
                day: row.day,
                markerKey: row.markerKey,
                store: "goose-biohack",
                sortId: row.panelId,
                json: biohackBiomarkerJSON(row)
            )
        })

        let sorted = unified.sorted {
            if $0.day != $1.day { return $0.day < $1.day }
            if $0.markerKey != $1.markerKey { return $0.markerKey < $1.markerKey }
            if $0.store != $1.store { return $0.store < $1.store }
            return $0.sortId < $1.sortId
        }
        let bounded = Array(sorted.suffix(limit))
        var storesQueried = ["noop-core"]
        if biohackStore != nil {
            storesQueried.append("goose-biohack")
        }

        return .object([
            "range": .object(["from": .string(fromDay), "to": .string(toDay), "days": .int(days)]),
            "biohackDbAttached": .bool(biohackStore != nil),
            "storesQueried": .array(storesQueried.map { .string($0) }),
            "coreCount": .int(coreRows.count),
            "biohackCount": .int(biohackRows.count),
            "totalCount": .int(sorted.count),
            "returned": .int(bounded.count),
            "readings": .array(bounded.map(\.json)),
        ])
    }

    public func nutritionSummary(days: Int) throws -> JSONValue {
        let (fromDay, toDay) = dayRange(days: days)
        let entries = try store.foodLogEntries(from: fromDay, to: toDay)
        let nutrientKeys = ["calories_in", "protein_g", "carbs_g", "fat_g"]

        struct DayAccum {
            var caloriesIn: Double?
            var proteinG: Double?
            var carbsG: Double?
            var fatG: Double?
            var entryCount: Int = 0
            var firstMealLoggedAt: Int?
            var lastMealLoggedAt: Int?
            var sources: [String] = []
            var entryCaloriesSum: Double = 0
            var entryProteinSum: Double = 0
            var entryCarbsSum: Double = 0
            var entryFatSum: Double = 0
            var hasEntryCalories = false
            var hasEntryProtein = false
            var hasEntryCarbs = false
            var hasEntryFat = false
        }

        var byDay: [String: DayAccum] = [:]
        var usedSources: [String] = []

        if !entries.isEmpty {
            usedSources.append("food-log")
        }
        for entry in entries {
            var acc = byDay[entry.day] ?? DayAccum()
            acc.entryCount += 1
            if let existingFirst = acc.firstMealLoggedAt {
                acc.firstMealLoggedAt = min(existingFirst, entry.loggedAt)
            } else {
                acc.firstMealLoggedAt = entry.loggedAt
            }
            if let existingLast = acc.lastMealLoggedAt {
                acc.lastMealLoggedAt = max(existingLast, entry.loggedAt)
            } else {
                acc.lastMealLoggedAt = entry.loggedAt
            }
            let totals = parseNutrientTotals(entry.totalsJSON)
            if let cal = totals["energy_kcal"] ?? totals["calories_in"] {
                acc.entryCaloriesSum += cal
                acc.hasEntryCalories = true
            }
            if let pro = totals["protein_g"] {
                acc.entryProteinSum += pro
                acc.hasEntryProtein = true
            }
            if let carb = totals["carbs_g"] {
                acc.entryCarbsSum += carb
                acc.hasEntryCarbs = true
            }
            if let fat = totals["fat_g"] {
                acc.entryFatSum += fat
                acc.hasEntryFat = true
            }
            acc.sources.append("food-log")
            byDay[entry.day] = acc
        }

        // Priority: "food-log" metricSeries overrides "nutrition-csv" metricSeries.
        for source in ["food-log", "nutrition-csv"] {
            for key in nutrientKeys {
                let rows = try store.metricSeries(deviceId: source, key: key, from: fromDay, to: toDay)
                if !rows.isEmpty { usedSources.append(source) }
                for row in rows {
                    var acc = byDay[row.day] ?? DayAccum()
                    switch key {
                    case "calories_in":
                        if acc.caloriesIn == nil { acc.caloriesIn = row.value }
                    case "protein_g":
                        if acc.proteinG == nil { acc.proteinG = row.value }
                    case "carbs_g":
                        if acc.carbsG == nil { acc.carbsG = row.value }
                    case "fat_g":
                        if acc.fatG == nil { acc.fatG = row.value }
                    default:
                        break
                    }
                    acc.sources.append(source)
                    byDay[row.day] = acc
                }
            }
        }

        var dayPayloads: [JSONValue] = []
        var calValues: [Double] = []
        var proValues: [Double] = []
        var carbValues: [Double] = []
        var fatValues: [Double] = []

        for day in byDay.keys.sorted() {
            guard let acc = byDay[day] else { continue }
            let cal = acc.caloriesIn ?? (acc.hasEntryCalories ? acc.entryCaloriesSum : nil)
            let pro = acc.proteinG ?? (acc.hasEntryProtein ? acc.entryProteinSum : nil)
            let carb = acc.carbsG ?? (acc.hasEntryCarbs ? acc.entryCarbsSum : nil)
            let fat = acc.fatG ?? (acc.hasEntryFat ? acc.entryFatSum : nil)
            if let cal { calValues.append(cal) }
            if let pro { proValues.append(pro) }
            if let carb { carbValues.append(carb) }
            if let fat { fatValues.append(fat) }

            dayPayloads.append(.object([
                "day": .string(day),
                "caloriesIn": optionalDouble(cal),
                "proteinG": optionalDouble(pro),
                "carbsG": optionalDouble(carb),
                "fatG": optionalDouble(fat),
                "entryCount": .int(acc.entryCount),
                "firstMealLoggedAt": optionalInt(acc.firstMealLoggedAt),
                "lastMealLoggedAt": optionalInt(acc.lastMealLoggedAt),
                "sources": .array(orderedUnique(acc.sources).map { .string($0) }),
            ]))
        }

        return .object([
            "range": .object(["from": .string(fromDay), "to": .string(toDay), "days": .int(days)]),
            "usedSources": .array(orderedUnique(usedSources).map { .string($0) }),
            "dayCount": .int(dayPayloads.count),
            "entryCount": .int(entries.count),
            "averages": .object([
                "caloriesIn": optionalDouble(mean(calValues)),
                "proteinG": optionalDouble(mean(proValues)),
                "carbsG": optionalDouble(mean(carbValues)),
                "fatG": optionalDouble(mean(fatValues)),
            ]),
            "days": .array(dayPayloads),
            "recentEntries": .array(entries.suffix(500).map(foodLogEntryJSON)),
        ])
    }

    public func provenanceSummary() throws -> JSONValue {
        let hostState = try store.coreHostStateVersions()
        let migrations = try store.migrationSummary()
        let hr = try store.hrProvenance(deviceId: deviceId)
        let v18 = try store.v18AuxCoverage(deviceId: deviceId)
        let metricFamilies = try store.provenanceMetricCoverage(deviceId: computedDeviceId)
        let now = Date()

        func intMapJSON(_ map: [String: Int]) -> JSONValue {
            .object(Dictionary(uniqueKeysWithValues: map.map { ($0.key, .int($0.value)) }))
        }
        func familyJSON(_ name: String) -> JSONValue {
            let entry = metricFamilies[name] ?? (0, 0)
            return .object(["keys": .int(entry.keys), "days": .int(entry.days)])
        }

        return .object([
            "generatedAt": .string(iso(now)),
            "deviceId": .string(deviceId),
            "computedDeviceId": .string(computedDeviceId),
            "biohackDbAttached": .bool(biohackStore != nil),
            "migrations": .object([
                "present": .bool(migrations.present),
                "count": .int(migrations.count),
                "latest": migrations.latest.map { .string($0) } ?? .null,
            ]),
            "coreHostState": .object([
                "present": .bool(hostState.present),
                "totalRows": .int(hostState.totalRows),
                "activeVersions": .object(Dictionary(uniqueKeysWithValues: hostState.active.map { ($0.key, .string($0.value)) })),
            ]),
            "hrSample": .object([
                "present": .bool(hr.hasTable),
                "hasTsSourceColumn": .bool(hr.hasTsSourceColumn),
                "deviceTotalRows": .int(hr.deviceTotalRows),
                "allDevicesTotalRows": .int(hr.allDevicesTotalRows),
                "deviceByTsSource": intMapJSON(hr.deviceByTsSource),
                "allDevicesByTsSource": intMapJSON(hr.allDevicesByTsSource),
                "hrSampleAltPresent": .bool(hr.hasAltTable),
                "hrSampleAltByTsSource": intMapJSON(hr.altByTsSource),
            ]),
            "v18AuxSample": .object([
                "present": .bool(v18.present),
                "rowCount": .int(v18.rowCount),
                "deviceRowCount": .int(v18.deviceRowCount),
                "firstSample": timestampJSON(v18.firstTs, now: now),
                "lastSample": timestampJSON(v18.lastTs, now: now),
            ]),
            "metricFamilies": .object([
                "w5_2": familyJSON("w5_2"),
                "w5_3": familyJSON("w5_3"),
                "w5_4": familyJSON("w5_4"),
            ]),
        ])
    }

    public static func metricCatalog() -> JSONValue {
        .object([
            "sources": sources(),
            "keys": .array([
                // Core daily & health metrics
                "avg_hr", "max_hr", "energy_kcal", "recovery", "hrv", "rhr", "resp_rate",
                "spo2", "skin_temp", "sleep_performance", "sleep_total_min", "sleep_efficiency",
                "sleep_deep_min", "sleep_rem_min", "sleep_light_min", "sleep_need_min",
                "sleep_debt_min", "strain", "steps", "active_kcal", "weight", "vo2max",
                "body_fat", "lean_mass", "bmi", "stress", "mood", "calories_in",
                "protein_g", "carbs_g", "fat_g",
                // W5.2 nightly HRV / RHR provenance keys
                "hrv_lt_rmssd", "hrv_lt_mean_rr", "hrv_lt_reason", "hrv_lt_rule",
                "hrv_lt_artefact_frac", "hrv_lt_beats_in", "hrv_lt_beats_used",
                "hrv_lt_windows_valid", "hrv_lt_windows_total", "hrv_lt_gated_s",
                "hrv_lt_mask_coverage", "hrv_lt_jitter_r1", "hrv_rr_scale", "hrv_rr_hr_ratio",
                "rhr_low5", "rhr_low30", "rhr_reason", "rhr_lt_low5", "rhr_lt_low30",
                // W5.3 sleep staging provenance keys
                "slp_schema", "slp_state", "slp_method", "slp_engine",
                "slp_start_ts", "slp_end_ts", "slp_fragments",
                "slp_cov_exp_s", "slp_cov_hr_s", "slp_cov_grav_s", "slp_cov_rr_s",
                "slp_cov_skin_s", "slp_cov_band_s", "slp_flags",
                "slp_ep_unscored", "slp_ep_scored", "slp_ep_unsure",
                "slp_conf_mean_q", "slp_clock", "slp_clock_off_s", "slp_band_veto",
                "slp_sri_q", "slp_sri_days", "slp_mid_min",
                "slp_ch_id", "slp_ch_tst", "slp_ch_deep", "slp_ch_rem", "slp_ch_light", "slp_ch_wake",
                // W5.4 charge & challenger provenance keys
                "charge_model", "charge_reason", "charge_conf", "charge_low_causes",
                "charge_flags", "charge_score_raw", "charge_pre_cap_raw", "charge_composite_z",
                "charge_hrv_x", "charge_hrv_q", "charge_hrv_z", "charge_hrv_w",
                "charge_rhr_x", "charge_rhr_q", "charge_rhr_z", "charge_rhr_w",
                "charge_rest_x", "charge_rest_q", "charge_rest_z", "charge_rest_w",
                "charge_resp_x", "charge_resp_q", "charge_resp_z", "charge_resp_w",
                "charge_skin_x", "charge_skin_q", "charge_skin_z", "charge_skin_w",
                "challenger_lnrmssd_7v60_z", "challenger_lnrmssd_7v60_band",
                "challenger_mad_dz_z", "challenger_mad_dz_score",
            ].map { .string($0) }),
            "provenancePrefixes": .array(["hrv_lt_", "rhr_lt_", "rhr_", "slp_", "charge_", "challenger_"].map { .string($0) }),
            "resolutionRule": .string("my-whoop resolves imported my-whoop first, then my-whoop-noop computed rows, then compatible Apple Health and Health Connect fill-ins for rhr/hrv/spo2/resp_rate."),
        ])
    }

    public static func sources() -> JSONValue {
        .object([
            "whoopImported": .string("my-whoop"),
            "noopComputed": .string("my-whoop-noop"),
            "appleHealth": .string("apple-health"),
            "healthConnect": .string("health-connect"),
            "foodLog": .string("food-log"),
            "labBook": .string("lab-book"),
            "nutrition": .string("nutrition-csv"),
            "mood": .string("noop-mood"),
            "journal": .string("noop-journal"),
        ])
    }

    private func mergedDaily(from: String, to: String) throws -> [(row: DailyMetricRow, source: String)] {
        var byDay: [String: (DailyMetricRow, String)] = [:]
        for row in try store.dailyMetrics(deviceId: computedDeviceId, from: from, to: to) {
            byDay[row.day] = (row, computedDeviceId)
        }
        for row in try store.dailyMetrics(deviceId: deviceId, from: from, to: to) {
            byDay[row.day] = (row, deviceId)
        }
        return byDay.values.sorted { $0.0.day < $1.0.day }
    }

    private func mergeSleep(imported: [SleepSessionRow], computed: [SleepSessionRow]) -> [SleepSessionRow] {
        var importedDays = Set<String>()
        for session in imported {
            importedDays.insert(dayString(Date(timeIntervalSince1970: TimeInterval(session.endTs))))
        }
        let computedKept = computed.filter {
            !importedDays.contains(dayString(Date(timeIntervalSince1970: TimeInterval($0.endTs))))
        }
        return (imported + computedKept).sorted { $0.startTs < $1.startTs }
    }

    private func freshnessPayload(
        latestHR: Int?,
        apple: [AppleDailyRow],
        healthConnect: [AppleDailyRow],
        daily: [(row: DailyMetricRow, source: String)]
    ) -> JSONValue {
        .object([
            "latestHeartRateSample": timestampJSON(latestHR, now: Date()),
            "latestDailyMetricDay": daily.last.map { .string($0.row.day) } ?? .null,
            "latestAppleHealthDay": apple.last.map { .string($0.day) } ?? .null,
            "latestHealthConnectDay": healthConnect.last.map { .string($0.day) } ?? .null,
            "dailyRows": .int(daily.count),
            "appleDailyRows": .int(apple.count),
            "healthConnectDailyRows": .int(healthConnect.count),
        ])
    }

    private static func sourceCandidates(forKey key: String, preferredSource: String, actualWhoopSource: String) -> [MetricSourceCandidate] {
        if preferredSource == "my-whoop" || preferredSource == actualWhoopSource {
            var candidates = [
                MetricSourceCandidate(source: actualWhoopSource, key: key),
                MetricSourceCandidate(source: actualWhoopSource + "-noop", key: key),
            ]
            if let platformKey = platformHealthCompatibleKey(forWhoopKey: key) {
                // Apple Health's `hrv` is a watch's SDNN, and the strap's and Health Connect's are RMSSD (`AppleHealthDay`).
                if key != "hrv" { candidates.append(MetricSourceCandidate(source: "apple-health", key: platformKey)) }
                candidates.append(MetricSourceCandidate(source: "health-connect", key: platformKey))
                if platformKey != key {
                    candidates.append(MetricSourceCandidate(source: "health-connect", key: key))
                }
            }
            return orderedUnique(candidates)
        }
        return [MetricSourceCandidate(source: preferredSource, key: key)]
    }

    private static func platformHealthCompatibleKey(forWhoopKey key: String) -> String? {
        switch key {
        case "rhr":
            return "resting_hr"
        case "hrv", "spo2", "resp_rate":
            return key
        default:
            return nil
        }
    }
}

private struct MetricSourceCandidate: Hashable {
    let source: String
    let key: String
}

private func dailyJSON(_ row: DailyMetricRow, source: String) -> JSONValue {
    .object([
        "day": .string(row.day),
        "source": .string(source),
        "totalSleepMin": optionalDouble(row.totalSleepMin),
        "efficiency": optionalDouble(row.efficiency),
        "deepMin": optionalDouble(row.deepMin),
        "remMin": optionalDouble(row.remMin),
        "lightMin": optionalDouble(row.lightMin),
        "disturbances": optionalInt(row.disturbances),
        "restingHr": optionalInt(row.restingHr),
        "avgHrv": optionalDouble(row.avgHrv),
        "recovery": optionalDouble(row.recovery),
        "strain": optionalDouble(row.strain),
        "exerciseCount": optionalInt(row.exerciseCount),
        "spo2Pct": optionalDouble(row.spo2Pct),
        "skinTempDevC": optionalDouble(row.skinTempDevC),
        "respRateBpm": optionalDouble(row.respRateBpm),
        "steps": optionalInt(row.steps),
        "activeKcalEst": optionalDouble(row.activeKcalEst),
        "activeKcal": optionalDouble(row.activeKcal),
    ])
}

private func appleDailyJSON(_ row: AppleDailyRow) -> JSONValue {
    .object([
        "day": .string(row.day),
        "steps": optionalInt(row.steps),
        "activeKcal": optionalDouble(row.activeKcal),
        "basalKcal": optionalDouble(row.basalKcal),
        "vo2max": optionalDouble(row.vo2max),
        "avgHr": optionalInt(row.avgHr),
        "maxHr": optionalInt(row.maxHr),
        "walkingHr": optionalInt(row.walkingHr),
        "weightKg": optionalDouble(row.weightKg),
    ])
}

private func sleepJSON(_ row: SleepSessionRow) -> JSONValue {
    .object([
        "startTs": .int(row.startTs),
        "endTs": .int(row.endTs),
        "start": .string(iso(Date(timeIntervalSince1970: TimeInterval(row.startTs)))),
        "end": .string(iso(Date(timeIntervalSince1970: TimeInterval(row.endTs)))),
        "durationMin": .double(Double(max(0, row.endTs - row.startTs)) / 60.0),
        "efficiency": optionalDouble(row.efficiency),
        "restingHr": optionalInt(row.restingHr),
        "avgHrv": optionalDouble(row.avgHrv),
        "hasStages": .bool(row.stagesJSON != nil),
    ])
}

private func workoutJSON(_ row: WorkoutRow) -> JSONValue {
    .object([
        "startTs": .int(row.startTs),
        "endTs": .int(row.endTs),
        "start": .string(iso(Date(timeIntervalSince1970: TimeInterval(row.startTs)))),
        "end": .string(iso(Date(timeIntervalSince1970: TimeInterval(row.endTs)))),
        "sport": .string(row.sport),
        "source": .string(row.source),
        "durationS": optionalDouble(row.durationS),
        "energyKcal": optionalDouble(row.energyKcal),
        "avgHr": optionalInt(row.avgHr),
        "maxHr": optionalInt(row.maxHr),
        "strain": optionalDouble(row.strain),
        "distanceM": optionalDouble(row.distanceM),
        "hasZones": .bool(row.zonesJSON != nil),
        "hasNotes": .bool(row.notes != nil),
    ])
}

private func journalJSON(_ row: JournalEntryRow) -> JSONValue {
    .object([
        "day": .string(row.day),
        "question": .string(row.question),
        "answeredYes": .bool(row.answeredYes),
        "numericValue": optionalDouble(row.numericValue),
        "notes": optionalString(row.notes),
        "source": .string(row.deviceId),
    ])
}

private func labMarkerJSON(_ row: LabMarkerRow) -> JSONValue {
    .object([
        "id": .string(row.id),
        "day": .string(row.day),
        "markerKey": .string(row.markerKey),
        "displayName": .string(row.markerKey),
        "category": .string(row.category),
        "value": optionalDouble(row.value),
        "valueText": optionalString(row.valueText),
        "unit": .string(row.unit),
        "takenAt": .int(row.takenAt),
        "source": .string(row.source),
        "deviceId": .string(row.deviceId),
        "store": .string("noop-core"),
        "panelId": .null,
        "qualifier": .null,
        "note": optionalString(row.note),
        "referenceText": optionalString(row.referenceText),
    ])
}

private func biohackBiomarkerJSON(_ row: BiohackBiomarkerReadingRow) -> JSONValue {
    .object([
        "id": .string("\(row.panelId):\(row.markerKey)"),
        "day": .string(row.day),
        "markerKey": .string(row.markerKey),
        "displayName": .string(row.displayName),
        "category": .null,
        "value": .double(row.value),
        "valueText": .null,
        "unit": .string(row.unit),
        "takenAt": .null,
        "source": .string(row.labName.isEmpty ? "goose-biohack" : row.labName),
        "deviceId": .null,
        "store": .string("goose-biohack"),
        "panelId": .string(row.panelId),
        "qualifier": .string(row.qualifier),
        "note": .null,
        "referenceText": .null,
    ])
}

private func foodLogEntryJSON(_ row: FoodLogEntryRow) -> JSONValue {
    let totals = parseNutrientTotals(row.totalsJSON)
    return .object([
        "id": .string(row.id),
        "day": .string(row.day),
        "loggedAt": .int(row.loggedAt),
        "loggedAtIso": .string(iso(Date(timeIntervalSince1970: TimeInterval(row.loggedAt)))),
        "meal": optionalString(row.meal),
        "foodId": optionalString(row.foodId),
        "name": .string(row.name),
        "brand": optionalString(row.brand),
        "grams": optionalDouble(row.grams),
        "portionLabel": optionalString(row.portionLabel),
        "origin": .string(row.origin),
        "caloriesIn": optionalDouble(totals["energy_kcal"] ?? totals["calories_in"]),
        "proteinG": optionalDouble(totals["protein_g"]),
        "carbsG": optionalDouble(totals["carbs_g"]),
        "fatG": optionalDouble(totals["fat_g"]),
    ])
}

private func parseNutrientTotals(_ json: String) -> [String: Double] {
    guard let data = json.data(using: .utf8),
          let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
    else { return [:] }
    var out: [String: Double] = [:]
    for (k, v) in raw {
        if let d = numericDouble(v), d.isFinite {
            out[k] = d
        }
    }
    return out
}

private func numericDouble(_ raw: Any?) -> Double? {
    guard let raw else { return nil }
    if let number = raw as? NSNumber {
        if CFGetTypeID(number) == CFBooleanGetTypeID() { return nil }
        return number.doubleValue
    }
    if let value = raw as? Double { return value }
    if let value = raw as? Int { return Double(value) }
    return nil
}

private func optionalString(_ value: String?) -> JSONValue {
    value.map { .string($0) } ?? .null
}

private func timestampJSON(_ ts: Int?, now: Date) -> JSONValue {
    guard let ts else { return .null }
    let date = Date(timeIntervalSince1970: TimeInterval(ts))
    return .object([
        "ts": .int(ts),
        "iso": .string(iso(date)),
        "ageSeconds": .int(max(0, Int(now.timeIntervalSince(date)))),
    ])
}

private func coverageJSON(_ days: [String]) -> JSONValue {
    .object([
        "count": .int(days.count),
        "firstDay": days.min().map { .string($0) } ?? .null,
        "lastDay": days.max().map { .string($0) } ?? .null,
    ])
}

private func optionalDouble(_ value: Double?) -> JSONValue {
    value.map { .double($0) } ?? .null
}

private func optionalInt(_ value: Int?) -> JSONValue {
    value.map { .int($0) } ?? .null
}

func boundedDays(_ value: JSONValue?, default defaultValue: Int, max maxValue: Int) -> Int {
    guard let raw = value?.intValue else { return defaultValue }
    return min(max(raw, 1), maxValue)
}

func boundedLimit(_ value: JSONValue?, default defaultValue: Int, max maxValue: Int) -> Int {
    guard let raw = value?.intValue else { return defaultValue }
    return min(max(raw, 1), maxValue)
}

func orderedUnique<T: Hashable>(_ values: [T]) -> [T] {
    var seen = Set<T>()
    var result: [T] = []
    for value in values where !seen.contains(value) {
        seen.insert(value)
        result.append(value)
    }
    return result
}

private func mean(_ values: [Double]) -> Double? {
    guard !values.isEmpty else { return nil }
    return values.reduce(0, +) / Double(values.count)
}

private func dayRange(days: Int) -> (from: String, to: String) {
    let now = Date()
    return (
        from: dayString(now.addingTimeInterval(-Double(max(1, days) - 1) * 86_400)),
        to: dayString(now.addingTimeInterval(86_400))
    )
}

private func timestampRange(days: Int) -> (from: Int, to: Int) {
    let now = Int(Date().timeIntervalSince1970)
    return (now - max(1, days) * 86_400, now + 86_400)
}

private func dayString(_ date: Date) -> String {
    Date.ISO8601FormatStyle(timeZone: .current)
        .year()
        .month()
        .day()
        .dateSeparator(.dash)
        .format(date)
}

private func logicalDayKey(_ now: Date) -> String {
    dayString(now.addingTimeInterval(-4 * 3_600))
}

private func iso(_ date: Date) -> String {
    date.formatted(.iso8601)
}
