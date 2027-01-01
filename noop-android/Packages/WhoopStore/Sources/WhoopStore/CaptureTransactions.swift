import Foundation
import GRDB

// MARK: - Narrow Typed Capture Snapshots & Transactions (Food + Native Default-No Journal)

extension WhoopStore {

    package enum CaptureStoreFailure: Error, Equatable, Sendable {
        case invalidArguments
        case journalAlreadyAnswered
        case storeFailed
    }

    package enum CaptureMealFieldValue: Codable, Equatable, Sendable {
        case null
        case integer(Int64)
        case real(Double)
        case text(String)

        fileprivate init(_ value: DatabaseValue) throws {
            switch value.storage {
            case .null: self = .null
            case .int64(let v): self = .integer(v)
            case .double(let v): self = .real(v)
            case .string(let v): self = .text(v)
            case .blob: throw CaptureStoreFailure.storeFailed
            }
        }

        fileprivate var databaseArgument: (any DatabaseValueConvertible)? {
            switch self {
            case .null: return nil
            case .integer(let v): return v
            case .real(let v): return v
            case .text(let v): return v
            }
        }
    }

    /// Immutable snapshot of one `foodLogEntry` row, carrying the exact `DatabaseValue` descriptions in column
    /// order so `RecordRef` SHA-256 versioning and `MealUndo` before-images remain byte-identical without
    /// exposing GRDB `Row` or `DatabaseValue` outside `WhoopStore`.
    package struct CaptureFoodRowImage: Equatable, Sendable {
        package let id: String
        package let loggedAt: Int
        package let day: String
        package let grams: Double?
        package let portionLabel: String?
        package let per100g: String?
        package let totals: String
        package let updatedAt: Int
        package let columnDescriptions: [String]
        private let allColumns: [String]
        private let allValues: [CaptureMealFieldValue]

        fileprivate init(row: Row) throws {
            self.id = row["id"]
            self.loggedAt = row["loggedAt"]
            self.day = row["day"]
            self.grams = row["grams"]
            self.portionLabel = row["portionLabel"]
            self.per100g = row["per100g"]
            self.totals = row["totals"]
            self.updatedAt = row["updatedAt"]
            self.columnDescriptions = row.map { String(describing: $0.1) }
            var cols: [String] = []
            var vals: [CaptureMealFieldValue] = []
            cols.reserveCapacity(row.count)
            vals.reserveCapacity(row.count)
            for (col, dbVal) in row {
                cols.append(col)
                vals.append(try CaptureMealFieldValue(dbVal))
            }
            self.allColumns = cols
            self.allValues = vals
        }

        package func undoFields(deleted: Bool) -> (columns: [String], values: [CaptureMealFieldValue]) {
            if deleted {
                return (allColumns, allValues)
            }
            let mutable = Set(["loggedAt", "day", "grams", "portionLabel", "totals", "updatedAt"])
            var cols: [String] = []
            var vals: [CaptureMealFieldValue] = []
            for (col, val) in zip(allColumns, allValues) where mutable.contains(col) {
                cols.append(col)
                vals.append(val)
            }
            return (cols, vals)
        }
    }

    package struct CaptureFoodHistoryRow: Equatable, Sendable {
        package let loggedAt: Int
        package let foodId: String?
        package let name: String
        package let grams: Double?
        package let portionLabel: String?
        package let per100gJSON: String?
        package let totalsJSON: String

        package init(
            loggedAt: Int,
            foodId: String?,
            name: String,
            grams: Double?,
            portionLabel: String?,
            per100gJSON: String?,
            totalsJSON: String
        ) {
            self.loggedAt = loggedAt
            self.foodId = foodId
            self.name = name
            self.grams = grams
            self.portionLabel = portionLabel
            self.per100gJSON = per100gJSON
            self.totalsJSON = totalsJSON
        }
    }

    package struct CaptureMealWrite: Equatable, Sendable {
        package let loggedAt: Int
        package let dayIso: String
        package let foodId: String?
        package let name: String
        package let grams: Double?
        package let portionLabel: String?
        package let per100gJSON: String?
        package let totalsJSON: String
        package let origin: String

        package init(
            loggedAt: Int,
            dayIso: String,
            foodId: String?,
            name: String,
            grams: Double?,
            portionLabel: String?,
            per100gJSON: String?,
            totalsJSON: String,
            origin: String
        ) {
            self.loggedAt = loggedAt
            self.dayIso = dayIso
            self.foodId = foodId
            self.name = name
            self.grams = grams
            self.portionLabel = portionLabel
            self.per100gJSON = per100gJSON
            self.totalsJSON = totalsJSON
            self.origin = origin
        }
    }

    package enum QuickCaptureOperation<Receipt: Sendable>: Sendable {
        case journal(
            dayIso: String,
            dayUtcMidnightEpochSeconds: Int,
            question: String,
            importedSources: [String],
            nativeSource: String,
            isAlreadyAnswered: @Sendable (_ imported: [JournalEntry], _ native: [JournalEntry]) -> Bool,
            mintReceipt: @Sendable (_ rowid: Int64) -> (receipt: Receipt, key: String, encodedJSON: String)
        )
        case meals(
            historyWindow: (fromDayIso: String, toDayIso: String)?,
            resolveBatch: @Sendable ([CaptureFoodHistoryRow]) throws -> [CaptureMealWrite],
            mintReceipt: @Sendable ([CaptureFoodRowImage]) -> (receipt: Receipt, key: String, encodedJSON: String)
        )
    }

    package enum CaptureUndoTarget: Sendable {
        case meal(
            mealId: String,
            timestamp: Int,
            matchesExpectedRef: @Sendable (CaptureFoodRowImage) -> Bool
        )
        case journal(
            rowid: Int64,
            ownerId: String,
            timestamp: Int,
            matchesDayTimestamp: @Sendable (String) -> Bool
        )
    }

    package struct CaptureDecodedMealUndo: Sendable {
        package let mealId: String
        package let deleted: Bool
        package let expectedTimestamp: Int
        package let matchesExpectedCurrentRef: @Sendable (CaptureFoodRowImage) -> Bool
        package let columns: [String]
        package let values: [CaptureMealFieldValue]

        package init(
            mealId: String,
            deleted: Bool,
            expectedTimestamp: Int,
            matchesExpectedCurrentRef: @escaping @Sendable (CaptureFoodRowImage) -> Bool,
            columns: [String],
            values: [CaptureMealFieldValue]
        ) {
            self.mealId = mealId
            self.deleted = deleted
            self.expectedTimestamp = expectedTimestamp
            self.matchesExpectedCurrentRef = matchesExpectedCurrentRef
            self.columns = columns
            self.values = values
        }
    }

    package enum CaptureMealNudgeAction<Receipt: Sendable>: Sendable {
        case delete(
            mintUndo: @Sendable (_ previous: CaptureFoodRowImage) -> (
                receipt: Receipt,
                tokenKey: String,
                tokenJSON: String,
                mealUndoKey: String,
                mealUndoJSON: String
            )
        )
        case update(
            newTimestamp: Int,
            newDayIso: String,
            prepareUpdate: @Sendable (_ current: CaptureFoodRowImage) throws -> (
                grams: Double?,
                portionLabel: String?,
                totalsJSON: String
            )?,
            mintUndo: @Sendable (_ previous: CaptureFoodRowImage, _ updated: CaptureFoodRowImage) -> (
                receipt: Receipt,
                tokenKey: String,
                tokenJSON: String,
                mealUndoKey: String,
                mealUndoJSON: String
            )
        )
    }

    // MARK: - Reads

    /// Single-snapshot read of all `foodLogEntry` row images for `dayIso` (`capture.dayHandles`).
    ///
    /// CONTRACT: captureDayFoodHandles(dayIso:)
    ///   Requires: store writer is admissible (`checkAdmissible()`), task is not cancelled.
    ///   Ensures:  returns every `foodLogEntry` row on `dayIso` from one consistent SQLite snapshot with zero writes.
    ///   On violation: throws `CancellationError`, `CoreStoreError.unavailable`, or SQLite read error.
    package nonisolated func captureDayFoodHandles(dayIso: String) async throws -> [CaptureFoodRowImage] {
        try Task.checkCancellation()
        return try await asyncRead { db in
            try Task.checkCancellation()
            let cursor = try Row.fetchCursor(db, sql: "SELECT * FROM foodLogEntry WHERE day = ?", arguments: [dayIso])
            var out: [CaptureFoodRowImage] = []
            while let row = try cursor.next() {
                out.append(try CaptureFoodRowImage(row: row))
            }
            return out
        }
    }

    /// Single-snapshot read of `[foodFromDayIso, foodToDayIso]` meal history alongside `journalDayIso` imported
    /// and native journal entries (`capture.suggestions`).
    ///
    /// CONTRACT: captureSuggestionsSnapshot(...)
    ///   Requires: store writer is admissible (`checkAdmissible()`), task is not cancelled.
    ///   Ensures:  reads meal history and day journal entries from one WAL read snapshot without advancing
    ///             `sensorWriteSeq` or mutating `coreHostState`.
    ///   On violation: throws `CancellationError`, `CoreStoreError.unavailable`, or SQLite read error.
    package nonisolated func captureSuggestionsSnapshot(
        foodFromDayIso: String,
        foodToDayIso: String,
        journalDayIso: String,
        importedJournalSources: [String],
        nativeJournalSource: String
    ) async throws -> (
        foodHistory: [CaptureFoodHistoryRow],
        importedJournal: [JournalEntry],
        nativeJournal: [JournalEntry]
    ) {
        try Task.checkCancellation()
        return try await asyncRead { db in
            try Task.checkCancellation()
            let food = try Self.fetchCaptureFoodHistory(db, fromDayIso: foodFromDayIso, toDayIso: foodToDayIso)
            let imported = try importedJournalSources
                .filter { $0 != nativeJournalSource }
                .flatMap { try Self.journalEntries(in: db, deviceId: $0, from: journalDayIso, to: journalDayIso) }
            let native = try Self.journalEntries(in: db, deviceId: nativeJournalSource, from: journalDayIso, to: journalDayIso)
            return (foodHistory: food, importedJournal: imported, nativeJournal: native)
        }
    }

    // MARK: - Transactional Writes

    /// Commits a quick-capture journal answer or meal/stack/copyYesterday batch, receipt persistence, expired
    /// receipt pruning, `foodLogEntry` day re-banking, and `analysisInputRevision` invalidation in one atomic
    /// SQLite write transaction (`capture.quickLog`).
    ///
    /// CONTRACT: commitQuickCaptureTransaction(...)
    ///   Requires: writer admissible, store not opened read-only, task not cancelled, question unanswered (for `.journal`).
    ///   Ensures:  either all rows, day `metricSeries` totals, `coreHostState` receipt, and `analysisInputRevision`
    ///             commit together, or `nil` is returned with 0 writes when the resolved meal batch is empty.
    ///   On violation: rolls back all statements and throws `CaptureStoreFailure`, `CancellationError`,
    ///                 `CoreStoreError.unavailable`, or SQLite error (including `SQLITE_READONLY`).
    package func commitQuickCaptureTransaction<Receipt: Sendable>(
        operation: QuickCaptureOperation<Receipt>,
        nowEpochSeconds: Int,
        receiptPrefix: String,
        pruneBeforeKey: String,
        activeAnalysisOwner: String
    ) async throws -> Receipt? {
        try Task.checkCancellation()
        return try syncWrite { db in
            try Task.checkCancellation()
            switch operation {
            case let .journal(
                dayIso,
                dayUtcMidnightEpochSeconds,
                question,
                importedSources,
                nativeSource,
                isAlreadyAnswered,
                mintReceipt
            ):
                let imported = try importedSources
                    .filter { $0 != nativeSource }
                    .flatMap { try Self.journalEntries(in: db, deviceId: $0, from: dayIso, to: dayIso) }
                let native = try Self.journalEntries(in: db, deviceId: nativeSource, from: dayIso, to: dayIso)
                guard !isAlreadyAnswered(imported, native) else {
                    throw CaptureStoreFailure.journalAlreadyAnswered
                }
                // Nonce negative rowid keeps quick-capture receipts distinct from positive auto-rowid natural-key replacements.
                let id = Int64.random(in: Int64.min / 2 ... Int64.min / 4)
                try db.execute(
                    sql: "INSERT INTO journal (rowid, deviceId, day, question, answeredYes) VALUES (?, ?, ?, ?, 1)",
                    arguments: [id, nativeSource, dayIso, question]
                )
                let minted = mintReceipt(id)
                try Self.set(db: db, key: minted.key, value: minted.encodedJSON)
                try db.execute(
                    sql: "DELETE FROM coreHostState WHERE key >= ? AND key < ?",
                    arguments: [receiptPrefix, pruneBeforeKey]
                )
                try Self.markAnalysisInputsChanged(
                    db,
                    deviceId: activeAnalysisOwner,
                    timestamps: [dayUtcMidnightEpochSeconds]
                )
                try Task.checkCancellation()
                return minted.receipt

            case let .meals(historyWindow, resolveBatch, mintReceipt):
                let history: [CaptureFoodHistoryRow]
                if let window = historyWindow {
                    history = try Self.fetchCaptureFoodHistory(
                        db,
                        fromDayIso: window.fromDayIso,
                        toDayIso: window.toDayIso
                    )
                } else {
                    history = []
                }
                let batch = try resolveBatch(history)
                guard !batch.isEmpty else { return nil }

                var inserted: [CaptureFoodRowImage] = []
                inserted.reserveCapacity(batch.count)
                var days: Set<String> = []
                var timestamps: [Int] = []
                timestamps.reserveCapacity(batch.count)

                for meal in batch {
                    let id = UUID().uuidString
                    try db.execute(
                        sql: """
                            INSERT INTO foodLogEntry
                                (id, loggedAt, day, foodId, name, grams, portionLabel, per100g, totals, origin, createdAt, updatedAt)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """,
                        arguments: [
                            id, meal.loggedAt, meal.dayIso, meal.foodId, meal.name,
                            meal.grams, meal.portionLabel, meal.per100gJSON, meal.totalsJSON,
                            meal.origin, nowEpochSeconds, nowEpochSeconds,
                        ]
                    )
                    guard let image = try Self.fetchCaptureFoodRowImage(db, id: id) else {
                        throw CaptureStoreFailure.storeFailed
                    }
                    inserted.append(image)
                    days.insert(meal.dayIso)
                    timestamps.append(image.loggedAt)
                }

                let minted = mintReceipt(inserted)
                try Self.set(db: db, key: minted.key, value: minted.encodedJSON)
                try db.execute(
                    sql: "DELETE FROM coreHostState WHERE key >= ? AND key < ?",
                    arguments: [receiptPrefix, pruneBeforeKey]
                )
                for day in days {
                    try Self.rebankCaptureFoodDay(db, day: day)
                }
                try Self.markAnalysisInputsChanged(
                    db,
                    deviceId: activeAnalysisOwner,
                    timestamps: timestamps
                )
                try Task.checkCancellation()
                return minted.receipt
            }
        }
    }

    /// Atomically verifies and consumes a capture undo receipt, either restoring a nudged/deleted meal from its
    /// stored before-image or deleting quick-logged meal/journal rows when every target still matches its issued
    /// handle (`capture.undo`).
    package func undoCaptureReceiptTransaction(
        receiptKey: String,
        expectedReceiptJSON: String,
        mealUndoKey: String,
        decodeMealUndo: @Sendable (String) throws -> CaptureDecodedMealUndo?,
        targets: [CaptureUndoTarget],
        nowEpochSeconds: Int,
        activeAnalysisOwner: String
    ) async throws -> (undone: Bool, deletedCount: Int) {
        try Task.checkCancellation()
        return try syncWrite { db in
            try Task.checkCancellation()
            guard try Self.get(db: db, key: receiptKey) == expectedReceiptJSON else {
                return (false, 0)
            }
            if let rawMealUndo = try Self.get(db: db, key: mealUndoKey) {
                guard let before = try decodeMealUndo(rawMealUndo) else {
                    return (false, 0)
                }
                let current = try Self.fetchCaptureFoodRowImage(db, id: before.mealId)
                if before.deleted {
                    guard current == nil else { return (false, 0) }
                } else {
                    guard let current, before.matchesExpectedCurrentRef(current) else { return (false, 0) }
                }
                var arguments = before.values.map(\.databaseArgument)
                guard let versionColumn = before.columns.firstIndex(of: "updatedAt"),
                      versionColumn < before.values.count,
                      case .integer(let oldVersion) = before.values[versionColumn] else {
                    throw CaptureStoreFailure.storeFailed
                }
                let currentVersion: Int64? = current.map { Int64($0.updatedAt) }
                arguments[versionColumn] = max(Int64(nowEpochSeconds), (currentVersion ?? oldVersion) + 1)
                let quotedColumns = before.columns.map { "\"\($0.replacingOccurrences(of: "\"", with: "\"\""))\"" }
                if before.deleted {
                    let placeholders = Array(repeating: "?", count: quotedColumns.count).joined(separator: ", ")
                    try db.execute(
                        sql: "INSERT INTO foodLogEntry (\(quotedColumns.joined(separator: ", "))) VALUES (\(placeholders))",
                        arguments: StatementArguments(arguments)
                    )
                } else {
                    let assignments = quotedColumns.map { "\($0) = ?" }.joined(separator: ", ")
                    try db.execute(
                        sql: "UPDATE foodLogEntry SET \(assignments) WHERE id = ?",
                        arguments: StatementArguments(arguments + [before.mealId])
                    )
                }
                guard let restored = try Self.fetchCaptureFoodRowImage(db, id: before.mealId) else {
                    throw CaptureStoreFailure.storeFailed
                }
                _ = try Self.delete(db: db, key: mealUndoKey)
                _ = try Self.delete(db: db, key: receiptKey)
                for day in Set([current?.day ?? restored.day, restored.day]) {
                    try Self.rebankCaptureFoodDay(db, day: day)
                }
                try Self.markAnalysisInputsChanged(
                    db,
                    deviceId: activeAnalysisOwner,
                    timestamps: [before.expectedTimestamp, restored.loggedAt]
                )
                try Task.checkCancellation()
                return (true, before.deleted ? 0 : 1)
            }

            var foodIds: [String] = []
            var journalRows: [(rowid: Int64, ownerId: String)] = []
            var days: Set<String> = []
            var timestamps: [Int] = []

            for target in targets {
                switch target {
                case let .meal(mealId, timestamp, matchesExpectedRef):
                    guard let current = try Self.fetchCaptureFoodRowImage(db, id: mealId),
                          matchesExpectedRef(current) else {
                        return (false, 0)
                    }
                    foodIds.append(current.id)
                    days.insert(current.day)
                    timestamps.append(timestamp)

                case let .journal(rowid, ownerId, timestamp, matchesDayTimestamp):
                    guard let row = try Row.fetchOne(
                        db,
                        sql: "SELECT day, answeredYes, notes, numericValue FROM journal WHERE rowid = ? AND deviceId = ?",
                        arguments: [rowid, ownerId]
                    ),
                          matchesDayTimestamp(row["day"] as String),
                          row["answeredYes"] as Bool,
                          (row["notes"] as String?) == nil,
                          (row["numericValue"] as Double?) == nil else {
                        return (false, 0)
                    }
                    journalRows.append((rowid, ownerId))
                    timestamps.append(timestamp)
                }
            }

            for id in foodIds {
                try db.execute(sql: "DELETE FROM foodLogEntry WHERE id = ?", arguments: [id])
            }
            for item in journalRows {
                try db.execute(
                    sql: "DELETE FROM journal WHERE rowid = ? AND deviceId = ?",
                    arguments: [item.rowid, item.ownerId]
                )
            }
            _ = try Self.delete(db: db, key: receiptKey)
            for day in days {
                try Self.rebankCaptureFoodDay(db, day: day)
            }
            try Self.markAnalysisInputsChanged(
                db,
                deviceId: activeAnalysisOwner,
                timestamps: timestamps
            )
            try Task.checkCancellation()
            return (true, targets.count)
        }
    }

    /// Atomically nudges or deletes a `foodLogEntry` row when its current stored image matches the caller's
    /// `RecordRef`, persists the server-side `MealUndo` before-image and `UndoToken` receipt, rebanks affected
    /// days, and marks `analysisInputRevision` (`capture.nudgeTime`). Returns `nil` without mutating when the
    /// handle is stale or the requested edit is a no-op.
    package func nudgeCaptureMealTransaction<Receipt: Sendable>(
        mealId: String,
        refTimestamp: Int,
        matchesExpectedRef: @Sendable (CaptureFoodRowImage) -> Bool,
        action: CaptureMealNudgeAction<Receipt>,
        nowEpochSeconds: Int,
        receiptPrefix: String,
        pruneBeforeKey: String,
        activeAnalysisOwner: String
    ) async throws -> Receipt? {
        try Task.checkCancellation()
        return try syncWrite { db in
            try Task.checkCancellation()
            guard let current = try Self.fetchCaptureFoodRowImage(db, id: mealId),
                  matchesExpectedRef(current) else {
                return nil
            }
            switch action {
            case .delete(let mintUndo):
                let minted = mintUndo(current)
                try Self.set(db: db, key: minted.tokenKey, value: minted.tokenJSON)
                try Self.set(db: db, key: minted.mealUndoKey, value: minted.mealUndoJSON)
                try db.execute(
                    sql: "DELETE FROM coreHostState WHERE key >= ? AND key < ?",
                    arguments: [receiptPrefix, pruneBeforeKey]
                )
                try db.execute(sql: "DELETE FROM foodLogEntry WHERE id = ?", arguments: [current.id])
                try Self.rebankCaptureFoodDay(db, day: current.day)
                try Self.markAnalysisInputsChanged(
                    db,
                    deviceId: activeAnalysisOwner,
                    timestamps: [refTimestamp]
                )
                try Task.checkCancellation()
                return minted.receipt

            case let .update(newTimestamp, newDayIso, prepareUpdate, mintUndo):
                guard let prepared = try prepareUpdate(current) else {
                    return nil
                }
                try db.execute(
                    sql: """
                        UPDATE foodLogEntry
                        SET loggedAt = ?, day = ?, grams = ?, portionLabel = ?, totals = ?, updatedAt = ?
                        WHERE id = ?
                        """,
                    arguments: [
                        newTimestamp, newDayIso, prepared.grams, prepared.portionLabel,
                        prepared.totalsJSON, max(nowEpochSeconds, current.updatedAt + 1), current.id,
                    ]
                )
                guard let updated = try Self.fetchCaptureFoodRowImage(db, id: current.id) else {
                    throw CaptureStoreFailure.storeFailed
                }
                let minted = mintUndo(current, updated)
                try Self.set(db: db, key: minted.tokenKey, value: minted.tokenJSON)
                try Self.set(db: db, key: minted.mealUndoKey, value: minted.mealUndoJSON)
                try db.execute(
                    sql: "DELETE FROM coreHostState WHERE key >= ? AND key < ?",
                    arguments: [receiptPrefix, pruneBeforeKey]
                )
                for day in Set([current.day, newDayIso]) {
                    try Self.rebankCaptureFoodDay(db, day: day)
                }
                try Self.markAnalysisInputsChanged(
                    db,
                    deviceId: activeAnalysisOwner,
                    timestamps: [refTimestamp, newTimestamp]
                )
                try Task.checkCancellation()
                return minted.receipt
            }
        }
    }

    // MARK: - Private Helpers

    private static func fetchCaptureFoodRowImage(_ db: Database, id: String) throws -> CaptureFoodRowImage? {
        try Row.fetchOne(db, sql: "SELECT * FROM foodLogEntry WHERE id = ?", arguments: [id])
            .map(CaptureFoodRowImage.init(row:))
    }

    private static func fetchCaptureFoodHistory(
        _ db: Database,
        fromDayIso: String,
        toDayIso: String
    ) throws -> [CaptureFoodHistoryRow] {
        let cursor = try Row.fetchCursor(
            db,
            sql: """
                SELECT loggedAt, foodId, name, grams, portionLabel, per100g, totals
                FROM foodLogEntry
                WHERE day BETWEEN ? AND ?
                ORDER BY day, loggedAt, id
                """,
            arguments: [fromDayIso, toDayIso]
        )
        var rows: [CaptureFoodHistoryRow] = []
        while let row = try cursor.next() {
            rows.append(CaptureFoodHistoryRow(
                loggedAt: row["loggedAt"],
                foodId: row["foodId"],
                name: row["name"],
                grams: row["grams"],
                portionLabel: row["portionLabel"],
                per100gJSON: row["per100g"],
                totalsJSON: row["totals"]
            ))
        }
        return rows
    }

    private static func rebankCaptureFoodDay(_ db: Database, day: String) throws {
        let keys = Self.foodLogDayKeys
        let placeholders = keys.map { _ in "?" }.joined(separator: ",")
        try db.execute(
            sql: "DELETE FROM metricSeries WHERE deviceId = ? AND day = ? AND key IN (\(placeholders))",
            arguments: StatementArguments([Self.foodLogSourceId, day] + keys.map(\.key))
        )
        let entries = try String.fetchCursor(
            db,
            sql: "SELECT totals FROM foodLogEntry WHERE day = ?",
            arguments: [day]
        )
        let decoder = JSONDecoder()
        var sums: [String: Double] = [:]
        var present = false
        while let totals = try entries.next() {
            present = true
            if totals != "{}",
               let parsed = try? decoder.decode([String: Double].self, from: Data(totals.utf8)) {
                for (key, value) in parsed {
                    sums[key, default: 0] += value
                }
            }
        }
        guard present else { return }
        for pair in keys {
            guard let value = sums[pair.nutrient] ?? (pair.nutrient == "energy_kcal" ? 0 : nil) else { continue }
            try db.execute(
                sql: "INSERT INTO metricSeries (deviceId, day, key, value) VALUES (?, ?, ?, ?)",
                arguments: [Self.foodLogSourceId, day, pair.key, value]
            )
        }
    }
}
