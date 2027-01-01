import Foundation
import GRDB
import WhoopProtocol

// MARK: - Domain-Scoped Sleep/Undo Transaction Contexts & Snapshot Queries

extension WhoopStore {

    /// Narrow read-only view over one SQLite snapshot for sleep projection, sleep edits, and Undo checks.
    /// Keeps the underlying GRDB `Database` handle `private` inside `WhoopStore` so no GRDB types cross module boundaries.
    package struct SleepUndoReadContext {
        fileprivate let db: Database

        init(db: Database) {
            self.db = db
        }

        fileprivate static func whoopScopeClause(_ count: Int) -> String {
            """
            (deviceId IN (\(Array(repeating: "?", count: count).joined(separator: ",")))
                OR deviceId GLOB 'whoop-*'
                OR deviceId IN (SELECT id FROM pairedDevice WHERE upper(brand) = 'WHOOP')
                OR deviceId IN (SELECT id || '-noop' FROM pairedDevice WHERE upper(brand) = 'WHOOP'))
            """
        }

        package func hostStateValue(forKey key: String) throws -> String? {
            try WhoopStore.get(db: db, key: key)
        }

        package func registeredWhoopDeviceIds() throws -> [String] {
            try String.fetchAll(db, sql: "SELECT id FROM pairedDevice WHERE upper(brand) = 'WHOOP' ORDER BY addedAt, id")
        }

        package func sleepSessions(deviceId: String, from: Int, to: Int, limit: Int) throws -> [CachedSleepSession] {
            try WhoopStore.sleepSessions(db: db, deviceId: deviceId, from: from, to: to, limit: limit)
        }

        package func sleepSessionsInEndHalfOpenRange(
            owner: String,
            endFrom: Int,
            endToExclusive: Int
        ) throws -> [CachedSleepSession] {
            try Row.fetchAll(db, sql: """
                SELECT startTs, endTs, startTsAdjusted, stagesJSON, efficiency, restingHr, avgHrv, userEdited, stagingSparse
                FROM sleepSession WHERE deviceId = ? AND endTs >= ? AND endTs < ?
                ORDER BY COALESCE(startTsAdjusted, startTs), startTs
                """, arguments: [owner, endFrom, endToExclusive]).map { row in
                CachedSleepSession(
                    startTs: row["startTs"], endTs: row["endTs"], efficiency: row["efficiency"],
                    restingHr: row["restingHr"], avgHrv: row["avgHrv"], stagesJSON: row["stagesJSON"],
                    userEdited: row["userEdited"], startTsAdjusted: row["startTsAdjusted"],
                    stagingSparse: row["stagingSparse"], deviceId: owner
                )
            }
        }

        package func sleepSessionsInEndClosedRange(
            owner: String,
            endFrom: Int,
            endToInclusive: Int
        ) throws -> [CachedSleepSession] {
            try Row.fetchAll(db, sql: """
                SELECT startTs, endTs, efficiency, restingHr, avgHrv, stagesJSON, userEdited,
                       startTsAdjusted, stagingSparse
                FROM sleepSession
                WHERE deviceId = ? AND endTs >= ? AND endTs <= ?
                ORDER BY startTs ASC
                """, arguments: [owner, endFrom, endToInclusive]).map { row in
                CachedSleepSession(
                    startTs: row["startTs"], endTs: row["endTs"], efficiency: row["efficiency"],
                    restingHr: row["restingHr"], avgHrv: row["avgHrv"], stagesJSON: row["stagesJSON"],
                    userEdited: row["userEdited"], startTsAdjusted: row["startTsAdjusted"],
                    stagingSparse: row["stagingSparse"], deviceId: owner
                )
            }
        }

        package func sleepSessionTracks(
            owner: String,
            startTs: Int
        ) throws -> (motionJSON: String?, sleepStateJSON: String?)? {
            guard let row = try Row.fetchOne(db, sql: """
                SELECT motionJSON, sleepStateJSON FROM sleepSession WHERE deviceId = ? AND startTs = ?
                """, arguments: [owner, startTs]) else { return nil }
            return (motionJSON: row["motionJSON"], sleepStateJSON: row["sleepStateJSON"])
        }

        package func sleepSessionRowId(owner: String, startTs: Int) throws -> Int64? {
            try Int64.fetchOne(
                db,
                sql: "SELECT rowid FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                arguments: [owner, startTs]
            )
        }

        package func storedSleepDismissals(whoopScopeIds: [String]) throws -> [(id: String, start: Int, end: Int)] {
            guard !whoopScopeIds.isEmpty else { return [] }
            return try Row.fetchAll(db, sql: """
                SELECT deviceId, startTs, endTs FROM dismissedSleep
                WHERE \(Self.whoopScopeClause(whoopScopeIds.count)) AND startTs < endTs ORDER BY deviceId, startTs
                """, arguments: StatementArguments(whoopScopeIds)).map { ($0["deviceId"], $0["startTs"], $0["endTs"]) }
        }

        package func laneStoredSleepDismissals(
            owner: String,
            secondaryOwner: String
        ) throws -> [(id: String, start: Int, end: Int)] {
            try Row.fetchAll(db, sql: """
                SELECT deviceId, startTs, endTs FROM dismissedSleep
                WHERE deviceId IN (?, ?) AND startTs < endTs ORDER BY deviceId, startTs
                """, arguments: [owner, secondaryOwner]).map { ($0["deviceId"], $0["startTs"], $0["endTs"]) }
        }

        package func userEditedSleepSpans(
            whoopScopeIds: [String],
            overlappingFrom from: Int,
            to: Int
        ) throws -> [(start: Int, end: Int)] {
            guard !whoopScopeIds.isEmpty else { return [] }
            return try Row.fetchAll(db, sql: """
                SELECT COALESCE(startTsAdjusted, startTs) AS fromTs, endTs FROM sleepSession
                WHERE userEdited = 1 AND \(Self.whoopScopeClause(whoopScopeIds.count))
                  AND COALESCE(startTsAdjusted, startTs) < ? AND endTs > ?
                ORDER BY fromTs
                """, arguments: StatementArguments(whoopScopeIds) + [to, from])
                .map { (start: $0["fromTs"] as Int, end: $0["endTs"] as Int) }
        }

        package func dismissedSleepEndTs(owner: String, startTs: Int) throws -> Int? {
            try Int.fetchOne(
                db,
                sql: "SELECT endTs FROM dismissedSleep WHERE deviceId = ? AND startTs = ?",
                arguments: [owner, startTs]
            )
        }

        package func dismissedSleepManagementVisible(owner: String, startTs: Int) throws -> Bool? {
            try Bool.fetchOne(
                db,
                sql: "SELECT managementVisible FROM dismissedSleep WHERE deviceId = ? AND startTs = ?",
                arguments: [owner, startTs]
            )
        }

        package func overlappingWorkoutsAndDismissals(
            namespaces: [String],
            from: Int,
            to: Int
        ) throws -> (workouts: [(deviceId: String, row: WorkoutRow)], dismissed: [(start: Int, end: Int)]) {
            let deleted = try Row.fetchAll(
                db,
                sql: "SELECT startTs, endTs FROM dismissedWorkout WHERE startTs < ? AND endTs > ?",
                arguments: [to, from]
            ).map { (start: $0["startTs"] as Int, end: $0["endTs"] as Int) }
            guard !namespaces.isEmpty else { return ([], deleted) }
            let workouts = try Row.fetchAll(db, sql: """
                SELECT deviceId, startTs, endTs, sport, source FROM workout WHERE startTs < ? AND endTs > ?
                    AND deviceId IN (\(Array(repeating: "?", count: namespaces.count).joined(separator: ",")))
                """, arguments: [to, from] + StatementArguments(namespaces)).map { row in
                (
                    deviceId: row["deviceId"] as String,
                    row: WorkoutRow(
                        startTs: row["startTs"], endTs: row["endTs"], sport: row["sport"], source: row["source"],
                        durationS: nil, energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil,
                        distanceM: nil, zonesJSON: nil, notes: nil, steps: nil
                    )
                )
            }
            return (workouts, deleted)
        }

        package func undoableTaps(nowMs: Int64) throws -> [UndoTap] {
            try UndoCopies.list(db, nowMs: nowMs)
        }

        package func undoKept(id: String) throws -> UndoCopies.Kept? {
            try UndoCopies.kept(db, id)
        }

        package func undoInTheWay(of kept: UndoCopies.Kept, nowMs: Int64) throws -> UndoCopies.Answer? {
            try UndoCopies.inTheWay(db, of: kept, nowMs: nowMs)
        }

        package func whoTookAwaySleepSession(owner: String, startTs: Int) throws -> [UndoCopies.Kept] {
            let key = UndoCopies.key(["deviceId": owner.databaseValue, "startTs": startTs.databaseValue])
            return try UndoCopies.whoTookAway(db, "sleepSession", key)
        }

        package func laterTapOnSleepSession(
            deviceId: String,
            startTs: Int,
            than kept: UndoCopies.Kept
        ) throws -> UndoTap? {
            let key = UndoCopies.key(["deviceId": deviceId.databaseValue, "startTs": startTs.databaseValue])
            return try UndoCopies.laterTap(db, "sleepSession", key, than: kept)
        }

        package func laterTapOnDismissedSleep(
            deviceId: String,
            startTs: Int,
            than kept: UndoCopies.Kept
        ) throws -> UndoTap? {
            let key = UndoCopies.key(["deviceId": deviceId.databaseValue, "startTs": startTs.databaseValue])
            return try UndoCopies.laterTap(db, "dismissedSleep", key, than: kept)
        }

        package func laterWorkoutTapSameStartAndSport(since kept: UndoCopies.Kept) throws -> UndoTap? {
            for copy in kept.copies where copy.table == "workout" && copy.before != nil && copy.after == nil {
                guard let start = Int.fromDatabaseValue(UndoCopies.value(copy.key["startTs"] ?? "n")),
                      let sport = String.fromDatabaseValue(UndoCopies.value(copy.key["sport"] ?? "n")) else { continue }
                let ids = try String.fetchAll(
                    db,
                    sql: "SELECT deviceId FROM workout WHERE startTs = ? AND sport = ?",
                    arguments: [start, sport]
                )
                for id in ids {
                    let key = UndoCopies.key([
                        "deviceId": id.databaseValue,
                        "startTs": start.databaseValue,
                        "sport": sport.databaseValue,
                    ])
                    if key != copy.key, let later = try UndoCopies.laterTap(db, "workout", key, than: kept) {
                        return later
                    }
                }
            }
            return nil
        }

        package func hasImportedSleepSummaryConflict(
            of kept: UndoCopies.Kept,
            dailyColumns: [String],
            metricKeys: [String]
        ) throws -> Bool {
            var clearedDays = Set<[String]>()
            for copy in kept.copies where !copy.isFigure && (copy.table == "dailyMetric" || copy.table == "metricSeries") {
                guard let owner = String.fromDatabaseValue(UndoCopies.value(copy.key["deviceId"] ?? "n")),
                      let day = String.fromDatabaseValue(UndoCopies.value(copy.key["day"] ?? "n")) else { continue }
                clearedDays.insert([owner, day])
            }
            guard !clearedDays.isEmpty else { return false }
            let marks = metricKeys.map { _ in "?" }.joined(separator: ",")
            for pair in clearedDays.sorted(by: { ($0[0], $0[1]) < ($1[0], $1[1]) }) {
                let owner = pair[0], day = pair[1]
                let dailyKey = UndoCopies.key(["deviceId": owner.databaseValue, "day": day.databaseValue])
                if let nowDaily = try UndoCopies.row(db, "dailyMetric", dailyKey) {
                    for column in dailyColumns where (nowDaily[column] ?? "n") != "n" {
                        return true
                    }
                }
                if !metricKeys.isEmpty {
                    let hasNewSeries = try Bool.fetchOne(
                        db,
                        sql: "SELECT EXISTS (SELECT 1 FROM metricSeries WHERE deviceId = ? AND day = ? AND key IN (\(marks)))",
                        arguments: [owner, day] + StatementArguments(metricKeys)
                    ) == true
                    if hasNewSeries {
                        return true
                    }
                }
            }
            return false
        }

        package static func decodeKeptSleepSession(_ cells: UndoCopies.Cells) -> CachedSleepSession {
            func value<T: DatabaseValueConvertible>(_ column: String) -> T? {
                T.fromDatabaseValue(UndoCopies.value(cells[column] ?? "n"))
            }
            return CachedSleepSession(
                startTs: value("startTs") ?? 0,
                endTs: value("endTs") ?? 0,
                efficiency: value("efficiency"),
                restingHr: value("restingHr"),
                avgHrv: value("avgHrv"),
                stagesJSON: value("stagesJSON"),
                userEdited: value("userEdited") ?? false,
                startTsAdjusted: value("startTsAdjusted"),
                stagingSparse: value("stagingSparse"),
                deviceId: value("deviceId")
            )
        }
    }

    /// Narrow mutating transaction context for sleep actions and Undo replay.
    /// Runs strictly inside one `WhoopStore.syncWrite` transaction while keeping `Database` private inside `WhoopStore`.
    package struct SleepUndoWriteContext {
        fileprivate let db: Database

        init(db: Database) {
            self.db = db
        }

        package var read: SleepUndoReadContext {
            SleepUndoReadContext(db: db)
        }

        package func setHostStateValue(_ value: String, forKey key: String) throws {
            try WhoopStore.set(db: db, key: key, value: value)
        }

        @discardableResult
        package func deleteHostStateValue(forKey key: String) throws -> Int {
            try WhoopStore.delete(db: db, key: key)
        }

        package func markAnalysisInputsChanged(deviceId: String, timestamps: some Sequence<Int>) throws {
            try WhoopStore.markAnalysisInputsChanged(db, deviceId: deviceId, timestamps: timestamps)
        }

        package struct UneditedSleepSessionWriteRow: Sendable {
            package let deviceId: String
            package let startTs: Int
            package let endTs: Int
            package let userEdited: Bool
            package let startTsAdjusted: Int?
            package let restingHr: Int?
            package let efficiency: Double?
            package let avgHrv: Double?
            package let stagesJSON: String?
            package let motionJSON: String?
            package let sleepStateJSON: String?
            package let stagingSparse: Bool?

            package init(
                deviceId: String, startTs: Int, endTs: Int, userEdited: Bool,
                startTsAdjusted: Int?, restingHr: Int?, efficiency: Double?, avgHrv: Double?,
                stagesJSON: String?, motionJSON: String?, sleepStateJSON: String?, stagingSparse: Bool?
            ) {
                self.deviceId = deviceId; self.startTs = startTs; self.endTs = endTs; self.userEdited = userEdited
                self.startTsAdjusted = startTsAdjusted; self.restingHr = restingHr; self.efficiency = efficiency
                self.avgHrv = avgHrv; self.stagesJSON = stagesJSON; self.motionJSON = motionJSON
                self.sleepStateJSON = sleepStateJSON; self.stagingSparse = stagingSparse
            }
        }

        package func writeUneditedSleepSessionBatch(
            _ rows: [UneditedSleepSessionWriteRow],
            insertOnly: Bool
        ) throws -> (changes: Int, lastRowId: Int64) {
            let insert = """
                INSERT INTO sleepSession (deviceId, startTs, endTs, userEdited, startTsAdjusted, restingHr,
                    efficiency, avgHrv, stagesJSON, motionJSON, sleepStateJSON, stagingSparse)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(deviceId, startTs)
                """
            let update = """
                DO UPDATE SET endTs = excluded.endTs,
                    startTsAdjusted = excluded.startTsAdjusted, restingHr = excluded.restingHr,
                    efficiency = excluded.efficiency, avgHrv = excluded.avgHrv, stagesJSON = excluded.stagesJSON,
                    motionJSON = excluded.motionJSON, sleepStateJSON = excluded.sleepStateJSON,
                    stagingSparse = excluded.stagingSparse
                WHERE sleepSession.userEdited = 0
                """
            let statement = try db.cachedStatement(sql: insert + (insertOnly ? " DO NOTHING" : " " + update))
            var totalChanges = 0
            var lastRowId: Int64 = -1
            for row in rows {
                try statement.execute(arguments: [
                    row.deviceId, row.startTs, row.endTs, row.userEdited,
                    row.startTsAdjusted, row.restingHr, row.efficiency, row.avgHrv, row.stagesJSON,
                    row.motionJSON, row.sleepStateJSON, row.stagingSparse,
                ])
                if db.changesCount > 0 {
                    totalChanges += db.changesCount
                    lastRowId = db.lastInsertedRowID
                }
            }
            return (changes: totalChanges, lastRowId: lastRowId)
        }

        package func insertDismissedSleepBatch(
            _ rows: [(deviceId: String, startTs: Int, endTs: Int, managementVisible: Bool)]
        ) throws -> Int {
            let statement = try db.cachedStatement(sql: """
                INSERT OR IGNORE INTO dismissedSleep (deviceId, startTs, endTs, managementVisible)
                VALUES (?, ?, ?, ?)
                """)
            var count = 0
            for row in rows {
                try statement.execute(arguments: [row.deviceId, row.startTs, row.endTs, row.managementVisible])
                count += db.changesCount
            }
            return count
        }

        @discardableResult
        package func deleteSleepSessionRow(deviceId: String, startTs: Int) throws -> Int {
            try db.execute(
                sql: "DELETE FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                arguments: [deviceId, startTs]
            )
            return db.changesCount
        }

        @discardableResult
        package func deleteDismissedSleepRow(deviceId: String, startTs: Int) throws -> Int {
            try db.execute(
                sql: "DELETE FROM dismissedSleep WHERE deviceId = ? AND startTs = ?",
                arguments: [deviceId, startTs]
            )
            return db.changesCount
        }

        @discardableResult
        package func insertManualSleepSession(
            deviceId: String,
            startTs: Int,
            endTs: Int,
            efficiency: Double?,
            stagesJSON: String?
        ) throws -> Int {
            try WhoopStore.insertManualSleepSession(
                db, deviceId: deviceId, startTs: startTs, endTs: endTs,
                efficiency: efficiency, stagesJSON: stagesJSON
            )
        }

        package func updateSleepSessionEditedStages(
            deviceId: String,
            startTs: Int,
            stagesJSON: String?
        ) throws {
            try db.execute(
                sql: "UPDATE sleepSession SET stagesJSON = ?, userEdited = 1 WHERE deviceId = ? AND startTs = ?",
                arguments: [stagesJSON, deviceId, startTs]
            )
        }

        package func updateSleepSessionWindowAndStages(
            deviceId: String,
            startTs: Int,
            startTsAdjusted: Int?,
            endTs: Int,
            userEdited: Bool,
            stagesJSON: String?
        ) throws {
            try db.execute(
                sql: """
                    UPDATE sleepSession SET startTsAdjusted = ?, endTs = ?, userEdited = ?, stagesJSON = ?
                    WHERE deviceId = ? AND startTs = ?
                    """,
                arguments: [startTsAdjusted, endTs, userEdited, stagesJSON, deviceId, startTs]
            )
        }

        package func upsertFullSleepSession(
            owner: String,
            row: CachedSleepSession,
            motionJSON: String?,
            sleepStateJSON: String?
        ) throws -> Int64 {
            try db.execute(sql: """
                INSERT INTO sleepSession (deviceId, startTs, endTs, userEdited, startTsAdjusted, restingHr,
                    efficiency, avgHrv, stagesJSON, motionJSON, sleepStateJSON, stagingSparse)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(deviceId, startTs)
                DO UPDATE SET endTs = excluded.endTs, userEdited = excluded.userEdited,
                    startTsAdjusted = excluded.startTsAdjusted, restingHr = excluded.restingHr,
                    efficiency = excluded.efficiency, avgHrv = excluded.avgHrv, stagesJSON = excluded.stagesJSON,
                    motionJSON = excluded.motionJSON, sleepStateJSON = excluded.sleepStateJSON,
                    stagingSparse = excluded.stagingSparse
                """, arguments: [
                    owner, row.startTs, row.endTs, row.userEdited, row.startTsAdjusted, row.restingHr,
                    row.efficiency, row.avgHrv, row.stagesJSON, motionJSON, sleepStateJSON,
                    row.stagingSparse,
                ])
            return db.lastInsertedRowID
        }

        package func upsertDismissedSleepMarker(owner: String, start: Int, end: Int, visible: Bool) throws {
            try db.execute(sql: """
                INSERT INTO dismissedSleep (deviceId, startTs, endTs, managementVisible) VALUES (?, ?, ?, ?)
                ON CONFLICT(deviceId, startTs) DO UPDATE SET endTs = MAX(endTs, excluded.endTs),
                    managementVisible = MAX(managementVisible, excluded.managementVisible)
                """, arguments: [owner, start, end, visible])
        }

        @discardableResult
        package func deleteLatestMatchingDismissedSleepMarker(
            owner: String,
            end: Int,
            startWindow: ClosedRange<Int>
        ) throws -> Int {
            try db.execute(sql: """
                DELETE FROM dismissedSleep WHERE deviceId = ? AND endTs = ? AND startTs = (
                    SELECT MAX(startTs) FROM dismissedSleep WHERE deviceId = ? AND endTs = ? AND startTs BETWEEN ? AND ?)
                """, arguments: [owner, end, owner, end, startWindow.lowerBound, startWindow.upperBound])
            return db.changesCount
        }

        package func recordSleepUndoChanges<T>(
            tap: UndoTap?,
            owner: String,
            sessionStarts: [Int],
            editBaseKeys: [String],
            dismissalWindow: (start: Int, end: Int),
            figureDays: [String],
            nightMetricKeys: [String],
            _ write: ((UndoCopies.Copy) -> Void) throws -> T
        ) throws -> T {
            guard !sessionStarts.isEmpty else { return try write { _ in } }
            let marks = Array(repeating: "?", count: sessionStarts.count).joined(separator: ",")
            let keyMarks = Array(repeating: "?", count: editBaseKeys.count).joined(separator: ",")
            var figures: [UndoRows] = []
            if !figureDays.isEmpty {
                let dayMarks = Array(repeating: "?", count: figureDays.count).joined(separator: ",")
                let mine = "deviceId LIKE '%\(DeviceRegistryStore.computedSuffix)' AND day IN (\(dayMarks))"
                figures.append(UndoRows("dailyMetric", where: mine, StatementArguments(figureDays)))
                if !nightMetricKeys.isEmpty {
                    let metricMarks = Array(repeating: "?", count: nightMetricKeys.count).joined(separator: ",")
                    figures.append(UndoRows(
                        "metricSeries",
                        where: "\(mine) AND key IN (\(metricMarks))",
                        StatementArguments(figureDays + nightMetricKeys)
                    ))
                }
                figures.append(UndoRows("scoreInputProvenance", where: mine, StatementArguments(figureDays)))
            }
            var trackedRows: [UndoRows] = [
                UndoRows("sleepSession", where: "deviceId = ? AND startTs IN (\(marks))", [owner] + StatementArguments(sessionStarts)),
                UndoRows("dismissedSleep", where: "startTs < ? AND endTs > ?", [dismissalWindow.end + 1, dismissalWindow.start - 60]),
            ]
            if !editBaseKeys.isEmpty {
                trackedRows.insert(
                    UndoRows("coreHostState", where: "key IN (\(keyMarks))", StatementArguments(editBaseKeys)),
                    at: 1
                )
            }
            return try UndoCopies.changeWithCopies(db, tap, trackedRows, figures: figures, write)
        }

        package func clearImportedSleepSummary(
            owner: String,
            day: String,
            dailyColumns: [String],
            metricKeys: [String],
            recordCopy: (UndoCopies.Copy) -> Void
        ) throws {
            let dailyKey = UndoCopies.key(["deviceId": owner.databaseValue, "day": day.databaseValue])
            if let existingDaily = try UndoCopies.row(db, "dailyMetric", dailyKey) {
                var clearedBefore: UndoCopies.Cells = [:]
                for column in dailyColumns {
                    if let cell = existingDaily[column], cell != "n" {
                        clearedBefore[column] = cell
                    }
                }
                if !clearedBefore.isEmpty {
                    let expectedAfter = Dictionary(uniqueKeysWithValues: dailyColumns.map { ($0, "n") })
                    let assignments = clearedBefore.keys.sorted()
                        .map { "\($0.quotedDatabaseIdentifier) = NULL" }
                        .joined(separator: ", ")
                    try db.execute(
                        sql: "UPDATE dailyMetric SET \(assignments) WHERE deviceId = ? AND day = ?",
                        arguments: [owner, day]
                    )
                    recordCopy(UndoCopies.Copy(
                        table: "dailyMetric",
                        key: dailyKey,
                        before: clearedBefore,
                        after: expectedAfter,
                        isFigure: false
                    ))
                }
            }

            guard !metricKeys.isEmpty else { return }
            let marks = metricKeys.map { _ in "?" }.joined(separator: ",")
            let existingSeries = try Row.fetchAll(
                db,
                sql: "SELECT * FROM metricSeries WHERE deviceId = ? AND day = ? AND key IN (\(marks)) ORDER BY key ASC",
                arguments: [owner, day] + StatementArguments(metricKeys)
            )
            if !existingSeries.isEmpty {
                var deletedKeys: [String] = []
                for seriesRow in existingSeries {
                    let metricKey: String = seriesRow["key"]
                    deletedKeys.append(metricKey)
                    let rowKey = UndoCopies.key([
                        "deviceId": owner.databaseValue,
                        "day": day.databaseValue,
                        "key": metricKey.databaseValue,
                    ])
                    recordCopy(UndoCopies.Copy(
                        table: "metricSeries",
                        key: rowKey,
                        before: UndoCopies.cells(seriesRow),
                        after: nil,
                        isFigure: false
                    ))
                }
                let deleteMarks = deletedKeys.map { _ in "?" }.joined(separator: ",")
                try db.execute(
                    sql: "DELETE FROM metricSeries WHERE deviceId = ? AND day = ? AND key IN (\(deleteMarks))",
                    arguments: [owner, day] + StatementArguments(deletedKeys)
                )
            }
        }

        package func putBackUndoCopyRow(table: String, key: UndoCopies.Cells, before: UndoCopies.Cells) throws {
            try UndoCopies.put(db, table, key, before)
        }

        package func putBackUndoKept(_ kept: UndoCopies.Kept) throws {
            try UndoCopies.putBack(db, kept)
        }

        package func putBackNightFigures(
            _ kept: UndoCopies.Kept,
            awakeColumns: Set<String>,
            nightMetricKeys: [String]
        ) throws {
            let figures = kept.copies.filter(\.isFigure)
            func ofTheNight(_ row: UndoCopies.Cells) -> UndoCopies.Cells {
                row.filter { !awakeColumns.contains($0.key) }
            }
            let strainKeyCell = UndoCopies.key(["key": "strain".databaseValue])["key"]
            for day in figures where day.table == "dailyMetric" {
                guard var row = day.before else { continue }
                let now = try UndoCopies.row(db, day.table, day.key)
                if let now, ofTheNight(now) == ofTheNight(row) { continue }
                for column in awakeColumns {
                    if let since = now?[column], since != "n" { row[column] = since }
                }
                try UndoCopies.put(db, day.table, day.key, row)
                if !nightMetricKeys.isEmpty {
                    let place = ["deviceId", "day"].map { UndoCopies.value(day.key[$0] ?? "n") }
                    try db.execute(
                        sql: "DELETE FROM metricSeries WHERE deviceId = ? AND day = ? AND key IN (\(nightMetricKeys.map { _ in "?" }.joined(separator: ",")))",
                        arguments: StatementArguments(place) + StatementArguments(nightMetricKeys)
                    )
                }
                for other in figures where other.table != day.table
                    && other.key["deviceId"] == day.key["deviceId"]
                    && other.key["day"] == day.key["day"] {
                    guard let otherRow = other.before else { continue }
                    if other.key["key"] == strainKeyCell,
                       try UndoCopies.row(db, other.table, other.key) != nil {
                        continue
                    }
                    try UndoCopies.put(db, other.table, other.key, otherRow)
                }
            }
        }

        package func forgetUndoTap(_ id: String) throws {
            try UndoCopies.forget(db, id)
        }
    }

    /// Executes `body` inside one WAL read snapshot with a domain-scoped `SleepUndoReadContext` (never blocking the actor).
    package nonisolated func withSleepUndoRead<T: Sendable>(
        _ body: @escaping @Sendable (SleepUndoReadContext) throws -> T
    ) async throws -> T {
        try await asyncRead { db in
            try body(SleepUndoReadContext(db: db))
        }
    }

    /// Package test/reconcile bridge wrapping an existing GRDB `Database` snapshot without exposing `Database` on `SleepUndoReadContext`.
    package static func makeSleepUndoReadContext(_ db: Database) -> SleepUndoReadContext {
        SleepUndoReadContext(db: db)
    }

    /// Executes `body` atomically inside one `WhoopStore` write transaction with a domain-scoped `SleepUndoWriteContext`.
    package func withSleepUndoWrite<T: Sendable>(
        _ body: @Sendable (SleepUndoWriteContext) throws -> T
    ) async throws -> T {
        try syncWrite { db in
            try body(SleepUndoWriteContext(db: db))
        }
    }

    // MARK: Typed Snapshot Queries for StrandCore (AnalysisRecipe, StoreReader, CoreRead & DailyAnalysis)

    package nonisolated func hasComputedDailyMetrics() async throws -> Bool {
        try await asyncRead { db in
            try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM dailyMetric WHERE deviceId LIKE '%-noop')") ?? false
        }
    }

    package nonisolated func workoutOwnerDeviceId(startTs: Int, sport: String, source: String) async throws -> String? {
        try await asyncRead { db in
            try String.fetchOne(
                db,
                sql: "SELECT deviceId FROM workout WHERE startTs = ? AND sport = ? AND source = ? LIMIT 1",
                arguments: [startTs, sport, source]
            )
        }
    }

    package nonisolated func distinctDailyMetricDeviceIds() async throws -> [String] {
        try await asyncRead { db in
            try String.fetchAll(db, sql: "SELECT DISTINCT deviceId FROM dailyMetric ORDER BY deviceId")
        }
    }

    package nonisolated func workoutDismissalSpans(whoopScopeIds: [String]) async throws -> [String] {
        guard !whoopScopeIds.isEmpty else { return [] }
        return try await asyncRead { db in
            try String.fetchAll(db, sql: """
                SELECT startTs || ':' || endTs FROM dismissedWorkout
                WHERE \(SleepUndoReadContext.whoopScopeClause(whoopScopeIds.count)) AND startTs < endTs
                """, arguments: StatementArguments(whoopScopeIds))
        }
    }

    package nonisolated func sleepAnalysisInputSnapshot(
        whoopScopeIds: [String],
        from: Int,
        to: Int
    ) async throws -> (
        sessions: [(lo: Int, hi: Int, sigJSON: String)],
        storedDismissals: [(id: String, start: Int, end: Int)],
        overrides: [(day: String, sig: String)],
        editedSpansForDismissalWindow: [(start: Int, end: Int)]
    ) {
        try await asyncRead { db in
            let ctx = SleepUndoReadContext(db: db)
            let sessions = try Row.fetchAll(db, sql: """
                SELECT min(startTs, coalesce(startTsAdjusted, startTs), endTs) AS lo,
                       max(startTs, coalesce(startTsAdjusted, startTs), endTs) AS hi,
                       json_array(deviceId, startTs, startTsAdjusted, endTs, stagesJSON, userEdited,
                                  efficiency, restingHr, avgHrv, stagingSparse, motionJSON, sleepStateJSON) AS sig
                FROM sleepSession WHERE (userEdited = 1 OR deviceId NOT GLOB '*-noop')
                    AND lo <= ? AND hi > ? ORDER BY deviceId, startTs
                """, arguments: [to, from]).map {
                (lo: $0["lo"] as Int, hi: $0["hi"] as Int, sigJSON: $0["sig"] as String)
            }
            let stored = try ctx.storedSleepDismissals(whoopScopeIds: whoopScopeIds)
            let overrides = try db.tableExists("coreHostState")
                ? Row.fetchAll(db, sql: """
                    SELECT substr(key, -10) AS day, hex(key) || ':' || typeof(value) || ':' || hex(value) AS sig
                    FROM coreHostState
                    WHERE key GLOB 'goose.sleep.splitMerge.v1:*' OR key GLOB 'goose.sleep.wakeConfirm.v1:*'
                    ORDER BY key
                    """).map { (day: $0["day"] as String, sig: $0["sig"] as String) }
                : []
            let edited: [(start: Int, end: Int)]
            if let minStart = stored.map(\.start).min(), let maxEnd = stored.map(\.end).max() {
                edited = try ctx.userEditedSleepSpans(whoopScopeIds: whoopScopeIds, overlappingFrom: minStart, to: maxEnd)
            } else {
                edited = []
            }
            return (sessions, stored, overrides, edited)
        }
    }

    package nonisolated func sleepAnalysisInputSnapshotWithSettings(
        whoopScopeIds: [String],
        from: Int,
        to: Int,
        settingsBounds: (minStart: Int, maxEnd: Int)?
    ) async throws -> (
        sessions: [(lo: Int, hi: Int, sigJSON: String)],
        storedDismissals: [(id: String, start: Int, end: Int)],
        overrides: [(day: String, sig: String)],
        editedSpans: [(start: Int, end: Int)]
    ) {
        try await asyncRead { db in
            let ctx = SleepUndoReadContext(db: db)
            let sessions = try Row.fetchAll(db, sql: """
                SELECT min(startTs, coalesce(startTsAdjusted, startTs), endTs) AS lo,
                       max(startTs, coalesce(startTsAdjusted, startTs), endTs) AS hi,
                       json_array(deviceId, startTs, startTsAdjusted, endTs, stagesJSON, userEdited,
                                  efficiency, restingHr, avgHrv, stagingSparse, motionJSON, sleepStateJSON) AS sig
                FROM sleepSession WHERE (userEdited = 1 OR deviceId NOT GLOB '*-noop')
                    AND lo <= ? AND hi > ? ORDER BY deviceId, startTs
                """, arguments: [to, from]).map {
                (lo: $0["lo"] as Int, hi: $0["hi"] as Int, sigJSON: $0["sig"] as String)
            }
            let stored = try ctx.storedSleepDismissals(whoopScopeIds: whoopScopeIds)
            let overrides = try db.tableExists("coreHostState")
                ? Row.fetchAll(db, sql: """
                    SELECT substr(key, -10) AS day, hex(key) || ':' || typeof(value) || ':' || hex(value) AS sig
                    FROM coreHostState
                    WHERE key GLOB 'goose.sleep.splitMerge.v1:*' OR key GLOB 'goose.sleep.wakeConfirm.v1:*'
                    ORDER BY key
                    """).map { (day: $0["day"] as String, sig: $0["sig"] as String) }
                : []
            let allStarts = stored.map(\.start) + (settingsBounds.map { [$0.minStart] } ?? [])
            let allEnds = stored.map(\.end) + (settingsBounds.map { [$0.maxEnd] } ?? [])
            let edited: [(start: Int, end: Int)]
            if let minStart = allStarts.min(), let maxEnd = allEnds.max() {
                edited = try ctx.userEditedSleepSpans(whoopScopeIds: whoopScopeIds, overlappingFrom: minStart, to: maxEnd)
            } else {
                edited = []
            }
            return (sessions, stored, overrides, edited)
        }
    }

    package enum CoreReadableTable: String, Sendable {
        case metricSeries
        case dailyMetric
        case appleDaily
    }

    package nonisolated func verifyCoreTablesReadable(_ tables: [CoreReadableTable]) async throws {
        try await asyncRead { db in
            for table in tables {
                _ = try Row.fetchOne(db, sql: "SELECT 1 FROM \(table.rawValue) LIMIT 1")
            }
        }
    }

    package nonisolated func scoreProvidersByDay(
        deviceIds: [String],
        key: String,
        from: String,
        to: String
    ) async throws -> [String: String] {
        try await asyncRead { db in
            var byDay: [String: String] = [:]
            for id in deviceIds {
                for row in try Row.fetchAll(db, sql: """
                    SELECT day, sourceId FROM scoreInputProvenance WHERE deviceId = ? AND key = ? AND day BETWEEN ? AND ?
                    """, arguments: [id, key, from, to]) {
                    let day: String = row["day"], source: String = row["sourceId"]
                    if byDay[day] == nil { byDay[day] = source }
                }
            }
            return byDay
        }
    }

    package nonisolated func firstWinningMetricSeriesByDay(
        deviceIds: [String],
        keys: [String],
        requiredAnyKeys: Set<String>,
        from: String,
        to: String
    ) async throws -> [String: [String: Double]] {
        guard !deviceIds.isEmpty, !keys.isEmpty else { return [:] }
        let placeholders = Array(repeating: "?", count: keys.count).joined(separator: ",")
        return try await asyncRead { db -> [String: [String: Double]] in
            var selected: [String: [String: Double]] = [:]
            for id in deviceIds {
                var lane: [String: [String: Double]] = [:]
                var args: [DatabaseValueConvertible?] = [id, from, to]
                args.append(contentsOf: keys)
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT day, key, value FROM metricSeries
                    WHERE deviceId = ? AND day BETWEEN ? AND ? AND key IN (\(placeholders))
                    """, arguments: StatementArguments(args))
                while let row = try rows.next() {
                    let day: String = row["day"]
                    let value: Double = row["value"]
                    guard selected[day] == nil, value.isFinite else { continue }
                    let key: String = row["key"]
                    lane[day, default: [:]][key] = value
                }
                for (day, values) in lane where requiredAnyKeys.contains(where: { values[$0] != nil }) {
                    selected[day] = values
                }
            }
            return selected
        }
    }

    package nonisolated func metricSeriesByDayAndDevice(
        deviceIds: [String],
        keys: [String],
        requiredKey: String,
        from: String,
        to: String
    ) async throws -> [String: [String: [String: Double]]] {
        guard !deviceIds.isEmpty, !keys.isEmpty else { return [:] }
        let placeholders = Array(repeating: "?", count: keys.count).joined(separator: ",")
        return try await asyncRead { db -> [String: [String: [String: Double]]] in
            var selected: [String: [String: [String: Double]]] = [:]
            for id in deviceIds {
                var lane: [String: [String: Double]] = [:]
                var args: [DatabaseValueConvertible?] = [id, from, to]
                args.append(contentsOf: keys)
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT day, key, value FROM metricSeries
                    WHERE deviceId = ? AND day BETWEEN ? AND ? AND key IN (\(placeholders))
                    """, arguments: StatementArguments(args))
                while let row = try rows.next() {
                    let day: String = row["day"]
                    let val: Double = row["value"]
                    guard val.isFinite else { continue }
                    let key: String = row["key"]
                    lane[day, default: [:]][key] = val
                }
                for (day, vals) in lane where vals[requiredKey] != nil {
                    selected[day, default: [:]][id] = vals
                }
            }
            return selected
        }
    }

    package nonisolated func daysWithNonNullAvgHrv(
        deviceIds: [String],
        from: String,
        to: String
    ) async throws -> Set<String> {
        guard !deviceIds.isEmpty else { return [] }
        let placeholders = deviceIds.map { _ in "?" }.joined(separator: ",")
        return try await asyncRead { db in
            try String.fetchSet(db, sql: """
                SELECT day FROM dailyMetric WHERE avgHrv IS NOT NULL AND day BETWEEN ? AND ?
                    AND deviceId IN (\(placeholders))
                """, arguments: StatementArguments([from, to] + deviceIds))
        }
    }

    package nonisolated func matchedNightHrvAndMeanRr(
        deviceIds: [String],
        from: String,
        to: String,
        trailingLimit: Int = 60
    ) async throws -> [(deviceId: String, rows: [(day: String, rmssd: Double, rr: Double)])] {
        try await asyncRead { db in
            try deviceIds.map { id in
                let rows = try Row.fetchAll(db, sql: """
                    SELECT a.day, a.value AS rmssd, b.value AS rr FROM metricSeries a
                    JOIN metricSeries b ON b.deviceId = a.deviceId AND b.day = a.day AND b.key = 'hrv_lt_mean_rr'
                    WHERE a.deviceId = ? AND a.key = 'hrv_lt_rmssd' AND a.day <= ?
                    AND (a.day >= ? OR a.day IN (
                        SELECT day FROM metricSeries WHERE deviceId = ? AND key = 'hrv_lt_mean_rr' AND day < ?
                        ORDER BY day DESC LIMIT ?))
                    ORDER BY a.day
                    """, arguments: [id, to, from, id, from, trailingLimit]).map { row in
                    (day: row["day"] as String, rmssd: row["rmssd"] as Double, rr: row["rr"] as Double)
                }
                return (deviceId: id, rows: rows)
            }
        }
    }

    package nonisolated func positiveSleepDaysAndSessionEnds(
        dailyDeviceIds: [String],
        sleepDeviceIds: [String],
        throughDay: String
    ) async throws -> (daysWithPositiveSleep: Set<String>, sessionEndTimestamps: [Int]) {
        try await asyncRead { db in
            var totals: Set<String> = []
            var ends: [Int] = []
            for id in Set(dailyDeviceIds) {
                totals.formUnion(try String.fetchAll(db, sql: """
                    SELECT day FROM dailyMetric WHERE deviceId = ? AND day <= ? AND totalSleepMin > 0
                    """, arguments: [id, throughDay]))
            }
            for id in Set(sleepDeviceIds) {
                ends += try Int.fetchAll(db, sql: "SELECT endTs FROM sleepSession WHERE deviceId = ?", arguments: [id])
            }
            return (totals, ends)
        }
    }

    /// Streams raw effort-trace rows and off-wrist contact events for `deviceIds` inside one WAL read snapshot,
    /// preserving both `ColdBlockCodec.hydrateEffortTraceRows` and the `Q14_sw_effort_trace_join` SQL fast path.
    package nonisolated func scanEffortTraceSnapshot<Result: Sendable>(
        deviceIds: [String],
        from: Int,
        to: Int,
        initial: Result,
        resolveOffWrist: @escaping @Sendable (
            _ events: [WhoopEvent],
            _ fetchStrapHeartRates: (_ lo: Int, _ hi: Int) throws -> [HRSample]
        ) throws -> [(start: Int, end: Int)],
        appendRow: @escaping @Sendable (
            _ acc: inout Result,
            _ ts: Int,
            _ bpm: Int,
            _ tsSource: String?,
            _ auxFields: Data?,
            _ sleepRawByte: Int?,
            _ hasAlt: Bool,
            _ offWrist: [(start: Int, end: Int)]
        ) -> Void
    ) async throws -> Result {
        try await asyncRead { db in
            var acc = initial
            func strapHeartRates(for id: String, from lo: Int, to hi: Int) throws -> [HRSample] {
                if let hydrated = try Self.hydrateEffortTraceRows(db, deviceId: id, from: lo, to: hi) {
                    return hydrated.compactMap { row in
                        guard row.tsSource == TimestampSource.strapClockRaw.rawValue
                            || row.tsSource == TimestampSource.strapClockCorrected.rawValue else { return nil }
                        if let blob = row.auxFields, let aux = V18AuxCodec.unpackStrict(blob, ts: row.ts),
                           !SkinContact(aux).hasHeart { return nil }
                        return HRSample(ts: row.ts, bpm: row.bpm)
                    }
                }
                let cursor = try Row.fetchCursor(db, sql: """
                    SELECT h.ts, h.bpm, a.fields
                    FROM hrSample h
                    LEFT JOIN v18AuxSample a ON a.deviceId = h.deviceId AND a.ts = h.ts
                    WHERE h.deviceId = ? AND h.ts BETWEEN ? AND ?
                      AND h.ts_source IN (?, ?)
                    ORDER BY h.ts
                    """, arguments: [
                        id, lo, hi,
                        TimestampSource.strapClockRaw.rawValue,
                        TimestampSource.strapClockCorrected.rawValue,
                    ])
                var out: [HRSample] = []
                while let row = try cursor.next() {
                    let ts: Int = row["ts"]
                    if let blob = row["fields"] as Data?, let aux = V18AuxCodec.unpackStrict(blob, ts: ts),
                       !SkinContact(aux).hasHeart { continue }
                    out.append(HRSample(ts: ts, bpm: row["bpm"]))
                }
                return out
            }

            func offWristEvents(for id: String) throws -> [WhoopEvent] {
                let eventRows = try Row.fetchAll(db, sql: """
                    SELECT ts, kind, payloadJSON FROM event
                    WHERE deviceId = ? AND ts <= ?
                      AND (kind = ? OR kind LIKE 'WRIST_O%')
                      AND ts >= COALESCE((
                          SELECT MAX(ts) FROM event
                          WHERE deviceId = ? AND (kind = ? OR kind LIKE 'WRIST_O%') AND ts <= ?
                      ), ?)
                    ORDER BY ts ASC, kind ASC
                    """, arguments: [
                        id, to, StandardHRMapping.contactEventKind,
                        id, StandardHRMapping.contactEventKind, from, from,
                    ])
                guard !eventRows.isEmpty else { return [] }
                return try eventRows.map { row in
                    let ts: Int = row["ts"]
                    let kind: String = row["kind"]
                    let json: String = row["payloadJSON"]
                    if kind == StandardHRMapping.contactEventKind {
                        let sample = try StandardHRMapping.contactSample(ts: ts, payloadJSON: json)
                        return WhoopEvent(ts: ts, kind: kind, payload: ["contact": .string(sample.contact.rawValue)])
                    }
                    return WhoopEvent(ts: ts, kind: kind, payload: [:])
                }
            }

            for id in deviceIds {
                let events = try offWristEvents(for: id)
                let offWrist = events.isEmpty
                    ? []
                    : try resolveOffWrist(events) { lo, hi in try strapHeartRates(for: id, from: lo, to: hi) }
                if let hydrated = try Self.hydrateEffortTraceRows(db, deviceId: id, from: from, to: to) {
                    for row in hydrated {
                        appendRow(&acc, row.ts, row.bpm, row.tsSource, row.auxFields, row.sleepRawByte, row.hasAlt, offWrist)
                    }
                    continue
                }
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT h.ts, h.bpm, h.ts_source, a.fields, s.rawByte,
                        EXISTS(SELECT 1 FROM hrSampleAlt x WHERE x.deviceId = h.deviceId AND x.ts = h.ts) AS hasAlt
                    FROM hrSample h
                    LEFT JOIN v18AuxSample a ON a.deviceId = h.deviceId AND a.ts = h.ts
                    LEFT JOIN sleepStateSample s ON s.deviceId = h.deviceId AND s.ts = h.ts
                    WHERE h.deviceId = ? AND h.ts BETWEEN ? AND ?
                    ORDER BY h.ts
                    """, arguments: [id, from, to])
                while let row = try rows.next() {
                    appendRow(&acc, row["ts"], row["bpm"], row["ts_source"], row["fields"], row["rawByte"], row["hasAlt"], offWrist)
                }
            }
            return acc
        }
    }

    /// Reads phone-receipt HR samples and contact/interruption events for post-workout HRR-60s assessment in one snapshot.
    package nonisolated func recoveryTraceSnapshot(
        deviceId: String,
        hrFrom: Int,
        hrTo: Int,
        stop: Int,
        maximumContinuousGapSeconds: Int,
        measurementEnd: Int
    ) async throws -> (hr: [HRSample], contact: Bool)? {
        try await asyncRead { db -> (hr: [HRSample], contact: Bool)? in
            var hr: [HRSample] = []
            if let hydrated = try Self.hydrateRecoveryTraceHr(db, deviceId: deviceId, from: hrFrom, to: hrTo) {
                hr = hydrated
            } else {
                let raw = try Row.fetchCursor(db, sql: """
                    SELECT ts, bpm FROM hrSample
                    WHERE deviceId = ? AND ts BETWEEN ? AND ? AND ts_source = 'phone-receipt' AND recv_ms / 1000 = ts
                    ORDER BY ts
                    """, arguments: [deviceId, hrFrom, hrTo])
                while let row = try raw.next() {
                    hr.append(HRSample(ts: row["ts"], bpm: row["bpm"]))
                }
            }
            guard let endpoint = hr.first(where: { $0.ts >= measurementEnd }) else { return nil }
            let from = hr.first {
                $0.ts >= stop - maximumContinuousGapSeconds && $0.ts < stop && (30...250).contains($0.bpm)
            }?.ts ?? stop
            let interrupted = try Bool.fetchOne(db, sql: """
                SELECT EXISTS (
                    SELECT 1 FROM event WHERE deviceId = ? AND ts BETWEEN ? AND ?
                      AND kind IN ('WRIST_OFF', 'WRIST_OFF(10)', 'BLE_CONNECTION_UP', 'BLE_CONNECTION_UP(11)',
                                   'BLE_CONNECTION_DOWN', 'BLE_CONNECTION_DOWN(12)')
                )
                """, arguments: [deviceId, from, endpoint.ts])
            if interrupted == true { return (hr, false) }
            let rows = try Row.fetchCursor(db, sql: """
                SELECT ts, payloadJSON FROM event
                WHERE deviceId = ? AND kind = ? AND ts <= ? AND ts >= COALESCE((
                    SELECT MAX(ts) FROM event WHERE deviceId = ? AND kind = ? AND ts <= ?
                ), ?)
                ORDER BY ts
                """, arguments: [
                    deviceId, StandardHRMapping.contactEventKind, endpoint.ts,
                    deviceId, StandardHRMapping.contactEventKind, from, from,
                ])
            var hasAnchor = false
            while let row = try rows.next() {
                let sample = try StandardHRMapping.contactSample(ts: row["ts"], payloadJSON: row["payloadJSON"])
                guard SkinContact(sample.contact) == .present else { return (hr, false) }
                if sample.ts <= from { hasAnchor = true }
            }
            return (hr, hasAnchor)
        }
    }

    package nonisolated func earliestOverlappingWorkoutStart(
        deviceIds: [String],
        initialStart: Int,
        windowStart: Int
    ) async throws -> Int {
        try await asyncRead { db in
            var start = initialStart
            for id in deviceIds {
                if let older = try Int.fetchOne(db, sql: """
                    SELECT MIN(startTs) FROM workout
                    WHERE deviceId = ? AND startTs < ? AND endTs > ?
                    """, arguments: [id, start, windowStart]) {
                    start = older
                }
            }
            if let older = try Int.fetchOne(db, sql: """
                SELECT MIN(startedAtTs) FROM trainingWorkoutNative
                WHERE startedAtTs < ? AND endedAtTs > ?
                """, arguments: [start, windowStart]) {
                start = older
            }
            return start
        }
    }

    package nonisolated func hasAnyDailyMetricRow(
        scopedDeviceIds: [String],
        positiveStepsDeviceId: String
    ) async throws -> Bool {
        try await asyncRead { db in
            for id in scopedDeviceIds {
                if try Bool.fetchOne(
                    db,
                    sql: "SELECT EXISTS(SELECT 1 FROM dailyMetric WHERE deviceId = ? LIMIT 1)",
                    arguments: [id]
                ) == true {
                    return true
                }
            }
            return try Bool.fetchOne(
                db,
                sql: "SELECT EXISTS(SELECT 1 FROM dailyMetric WHERE deviceId = ? AND steps > 0 LIMIT 1)",
                arguments: [positiveStepsDeviceId]
            ) ?? false
        }
    }

    /// Streams `v18AuxSample` and `sleepStateSample` (or cold-hydrated sleep states) over `[from, toExclusive)` in one
    /// WAL snapshot to compute 30-second worn awake epoch votes for `CoreRead.sleepRegularityChecked`.
    package nonisolated func wornAwakeEpochVotes(
        deviceId: String,
        from: Int,
        toExclusive: Int
    ) async throws -> [Int: (awake: Int, asleep: Int, absent: Bool)] {
        try await asyncRead { db in
            var votes: [Int: (awake: Int, asleep: Int, absent: Bool)] = [:]
            if let hydratedSleepStates = try Self.hydrateSleepStateMap(
                db, deviceId: deviceId, from: from, toExclusive: toExclusive
            ) {
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT ts, fields FROM v18AuxSample
                    WHERE deviceId = ? AND ts >= ? AND ts < ?
                    """, arguments: [deviceId, from, toExclusive])
                while let row = try rows.next() {
                    let ts: Int = row["ts"]
                    let state: Int? = hydratedSleepStates[ts]
                    let epoch = ts / 30 * 30
                    switch SkinContact(V18AuxCodec.unpack(row["fields"], ts: ts)) {
                    case .absent: votes[epoch, default: (0, 0, false)].absent = true
                    case .present:
                        if state == 0 || state == 3 { votes[epoch, default: (0, 0, false)].awake += 1 }
                        if state == 2 { votes[epoch, default: (0, 0, false)].asleep += 1 }
                    case .unknown: break
                    }
                }
            } else {
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT a.ts, s.state, a.fields FROM v18AuxSample a
                    LEFT JOIN sleepStateSample s ON s.deviceId = a.deviceId AND s.ts = a.ts
                    WHERE a.deviceId = ? AND a.ts >= ? AND a.ts < ?
                    """, arguments: [deviceId, from, toExclusive])
                while let row = try rows.next() {
                    let ts: Int = row["ts"], state: Int? = row["state"]
                    let epoch = ts / 30 * 30
                    switch SkinContact(V18AuxCodec.unpack(row["fields"], ts: ts)) {
                    case .absent: votes[epoch, default: (0, 0, false)].absent = true
                    case .present:
                        if state == 0 || state == 3 { votes[epoch, default: (0, 0, false)].awake += 1 }
                        if state == 2 { votes[epoch, default: (0, 0, false)].asleep += 1 }
                    case .unknown: break
                    }
                }
            }
            return votes
        }
    }

    package nonisolated func bodyFatRowsForFingerprint(
        categoryRawValue: String,
        activeDeviceId: String,
        healthStores: [String]
    ) async throws -> (
        labMarkers: [(id: String, deviceId: String, day: String, takenAt: Int, value: Double, source: String)],
        metricSeries: [(day: String, value: Double)]
    ) {
        try await asyncRead { db in
            let lmDevices = [activeDeviceId] + healthStores
            let lmPlaceholders = Array(repeating: "?", count: lmDevices.count).joined(separator: ",")
            let lmRows = try Row.fetchAll(db, sql: """
                SELECT id, deviceId, day, takenAt, value, source
                FROM labMarker
                WHERE category = ? AND markerKey = 'body_fat' AND value IS NOT NULL
                  AND deviceId IN (\(lmPlaceholders))
                ORDER BY deviceId ASC, day ASC, takenAt ASC, id ASC
                """, arguments: StatementArguments([categoryRawValue] + lmDevices)).map { r in
                (
                    id: r["id"] as String,
                    deviceId: r["deviceId"] as String,
                    day: r["day"] as String,
                    takenAt: r["takenAt"] as Int,
                    value: r["value"] as Double,
                    source: r["source"] as String
                )
            }
            let msRows: [(day: String, value: Double)]
            if healthStores.isEmpty {
                msRows = []
            } else {
                let msPlaceholders = Array(repeating: "?", count: healthStores.count).joined(separator: ",")
                msRows = try Row.fetchAll(db, sql: """
                    SELECT day, value
                    FROM metricSeries
                    WHERE deviceId IN (\(msPlaceholders)) AND key = 'body_fat'
                    ORDER BY deviceId ASC, day ASC
                    """, arguments: StatementArguments(healthStores)).map { r in
                    (day: r["day"] as String, value: r["value"] as Double)
                }
            }
            return (lmRows, msRows)
        }
    }

    package nonisolated func v18AuxMinTimestampByKnownSource(includingDeviceId deviceId: String) async throws -> [Int] {
        try await asyncRead { db in
            try Int.fetchAll(db, sql: """
                SELECT COALESCE((SELECT MIN(ts) FROM v18AuxSample WHERE deviceId = sources.id), -1)
                FROM (SELECT id FROM pairedDevice UNION SELECT id FROM device UNION SELECT ?) AS sources
                ORDER BY sources.id
                """, arguments: [deviceId])
        }
    }

    package nonisolated func minV18AuxTimestamp(deviceId: String, from: Int, to: Int) async throws -> Int {
        try await asyncRead { db in
            try Int.fetchOne(db, sql: """
                SELECT COALESCE(MIN(ts), -1) FROM v18AuxSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                """, arguments: [deviceId, from, to]) ?? -1
        }
    }

    package nonisolated func suspectRrTimestamps(deviceId: String, from: Int, to: Int) async throws -> [Int] {
        try await asyncRead { db in
            try Int.fetchAll(db, sql: """
                SELECT DISTINCT ts FROM rrInterval
                WHERE deviceId = ? AND ts >= ? AND ts <= ? AND tsSuspect = 1
                """, arguments: [deviceId, from, to])
        }
    }

    package nonisolated func distinctHrTimestampSources(
        deviceId: String,
        from: Int,
        toExclusive: Int
    ) async throws -> Set<String> {
        try await asyncRead { db in
            Set(try String.fetchAll(db, sql: """
                SELECT DISTINCT ts_source FROM hrSample
                WHERE deviceId = ? AND ts >= ? AND ts < ?
                """, arguments: [deviceId, from, toExclusive]))
        }
    }

    package nonisolated func metricPointsByDay(
        deviceId: String,
        keys: [String],
        from: String,
        to: String
    ) async throws -> [String: [MetricPoint]] {
        guard !keys.isEmpty else { return [:] }
        let ph = Array(repeating: "?", count: keys.count).joined(separator: ",")
        return try await asyncRead { db in
            var args: [DatabaseValueConvertible?] = [deviceId, from, to]
            args.append(contentsOf: keys)
            let rows = try Row.fetchAll(db, sql: """
                SELECT day, key, value FROM metricSeries
                WHERE deviceId = ? AND day BETWEEN ? AND ? AND key IN (\(ph))
                """, arguments: StatementArguments(args))
            var byDay: [String: [MetricPoint]] = [:]
            for r in rows {
                let d: String = r["day"], k: String = r["key"], v: Double = r["value"]
                byDay[d, default: []].append(MetricPoint(day: d, key: k, value: v))
            }
            return byDay
        }
    }

    package nonisolated func daysWithRecoveryProvenance(
        deviceId: String,
        sourceIds: [String]
    ) async throws -> Set<String> {
        guard !sourceIds.isEmpty else { return [] }
        let ph = sourceIds.map { _ in "?" }.joined(separator: ",")
        return try await asyncRead { db in
            try String.fetchSet(db, sql: """
                SELECT day FROM scoreInputProvenance WHERE deviceId = ? AND key = 'recovery'
                    AND sourceId IN (\(ph))
                """, arguments: StatementArguments([deviceId] + sourceIds))
        }
    }

    package nonisolated func scoreProvenanceRows(
        deviceId: String,
        from: String,
        to: String,
        keys: [String]
    ) async throws -> [ScoreInputProvenanceRow] {
        guard !keys.isEmpty else { return [] }
        let ph = keys.map { _ in "?" }.joined(separator: ",")
        return try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT day, key, sourceId FROM scoreInputProvenance
                WHERE deviceId = ? AND day BETWEEN ? AND ? AND key IN (\(ph))
                """, arguments: StatementArguments([deviceId, from, to] + keys)).map {
                ScoreInputProvenanceRow(day: $0["day"], key: $0["key"], sourceId: $0["sourceId"])
            }
        }
    }

    package nonisolated func cursorRows(withPrefix prefix: String) async throws -> [(name: String, value: Int)] {
        try await asyncRead { db in
            try Row.fetchAll(
                db,
                sql: "SELECT name, value FROM cursors WHERE name >= ? AND name < ?",
                arguments: [prefix, prefix + "\u{FFFF}"]
            ).map { (name: $0["name"] as String, value: $0["value"] as Int) }
        }
    }

    package nonisolated func verifiedContiguousRebuildDaysSnapshot(
        dayPublishedCursorPrefix: String,
        computedId: String?,
        preferredComputedId: String?,
        resolveComputedIdForActive: @escaping @Sendable (String) -> String?,
        target: Int,
        today: String,
        maxDays: Int,
        oldestCandidate: String,
        dayAtOffset: @escaping @Sendable (Int) -> String,
        decodePublication: @escaping @Sendable (Int) -> (recipe: Int, kindRaw: Int, inputRevision: Int)?
    ) async throws -> Int {
        try await asyncRead { db in
            if let computedId {
                return try Self.verifiedContiguousRebuildDaysInDB(
                    db,
                    dayPublishedCursorPrefix: dayPublishedCursorPrefix,
                    computedId: computedId,
                    target: target,
                    today: today,
                    maxDays: maxDays,
                    oldestCandidate: oldestCandidate,
                    dayAtOffset: dayAtOffset,
                    decodePublication: decodePublication
                )
            }
            let names = try String.fetchAll(
                db,
                sql: "SELECT name FROM cursors WHERE name >= ? AND name < ?",
                arguments: [dayPublishedCursorPrefix, dayPublishedCursorPrefix + "\u{FFFF}"]
            )
            var candidateIds: Set<String> = []
            for name in names where name.hasPrefix(dayPublishedCursorPrefix) {
                let rest = name.dropFirst(dayPublishedCursorPrefix.count)
                if let colon = rest.lastIndex(of: ":") {
                    candidateIds.insert(String(rest[..<colon]))
                }
            }
            let activeComputedId: String?
            if let preferredComputedId {
                activeComputedId = preferredComputedId
            } else if let active = try String.fetchOne(db, sql: DeviceRegistryStore.activeDeviceIdSQL) {
                activeComputedId = resolveComputedIdForActive(active)
            } else {
                activeComputedId = nil
            }
            if let activeComputedId {
                let activeCount = try Self.verifiedContiguousRebuildDaysInDB(
                    db,
                    dayPublishedCursorPrefix: dayPublishedCursorPrefix,
                    computedId: activeComputedId,
                    target: target,
                    today: today,
                    maxDays: maxDays,
                    oldestCandidate: oldestCandidate,
                    dayAtOffset: dayAtOffset,
                    decodePublication: decodePublication
                )
                if activeCount > 0 || candidateIds.isEmpty {
                    return activeCount
                }
                let activeHoldsMetrics = try Bool.fetchOne(
                    db,
                    sql: "SELECT 1 FROM dailyMetric WHERE deviceId = ? LIMIT 1",
                    arguments: [activeComputedId]
                ) ?? false
                if activeHoldsMetrics {
                    return activeCount
                }
            }
            var best = 0
            for id in candidateIds.sorted() {
                let count = try Self.verifiedContiguousRebuildDaysInDB(
                    db,
                    dayPublishedCursorPrefix: dayPublishedCursorPrefix,
                    computedId: id,
                    target: target,
                    today: today,
                    maxDays: maxDays,
                    oldestCandidate: oldestCandidate,
                    dayAtOffset: dayAtOffset,
                    decodePublication: decodePublication
                )
                if count > best { best = count }
            }
            return best
        }
    }
}
