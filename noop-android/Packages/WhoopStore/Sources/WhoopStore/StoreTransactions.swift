import Foundation
import GRDB
import WhoopProtocol

/// Thread-safe, single-use commit permit checked INSIDE SQLite write transactions right before commit.
/// Invalidated immediately on bridge timeout or handle retirement so an in-flight timed-out or retired
/// Phase 2 confirmation can NEVER advance `strap_trim` or clear a persisted hold.
public final class HistoryCommitPermit: @unchecked Sendable {
    private let lock = NSLock()
    private var active = true
    private var consumed = false

    public init() {}

    /// True while not yet invalidated and not yet consumed.
    public var isValid: Bool {
        lock.withLock { active && !consumed }
    }

    /// True while not invalidated (even after `consumeIfValid()` succeeded on the owning transaction).
    public var isActive: Bool {
        lock.withLock { active }
    }

    /// Permanently invalidates this permit. Safe to call from any thread at any time.
    public func invalidate() {
        lock.withLock { active = false }
    }

    /// Atomically verifies the permit is active and unused, marking it consumed on success.
    public func consumeIfValid() -> Bool {
        lock.withLock {
            guard active, !consumed else { return false }
            consumed = true
            return true
        }
    }
}

/// Atomic state mutation for `coreHostState` inside a strap-hold SQLite transaction.
public enum HistoryStateMutation: Equatable, Sendable {
    case unchanged
    case set(String)
    case delete
}

/// One `(name, value)` cursor row to persist inside an atomic strap-hold transaction.
public struct StrapHoldWriteEntry: Equatable, Sendable {
    public let name: String
    public let value: Int

    public init(name: String, value: Int) {
        self.name = name
        self.value = value
    }
}

/// Exact prior durable receipt (and optional candidate state) assertion verified INSIDE Transaction 2
/// right before committing successor block `B` and clearing a covered-candidate hold.
public struct ExpectedPriorReceiptCheck: Equatable, Sendable {
    public let revisionKey: String
    public let revision: Int
    public let digest: String
    public let endHex: String
    public let stateKey: String?
    public let expectedStateValue: String?

    public init(
        revisionKey: String,
        revision: Int,
        digest: String,
        endHex: String,
        stateKey: String? = nil,
        expectedStateValue: String? = nil
    ) {
        self.revisionKey = revisionKey
        self.revision = revision
        self.digest = digest
        self.endHex = endHex
        self.stateKey = stateKey
        self.expectedStateValue = expectedStateValue
    }
}

// MARK: - Typed Atomic Store Transactions & Host Operations

extension WhoopStore {

    // MARK: External Host & Import Operations

    /// Identifiers recorded in `grdb_migrations` (`[]` if the table is absent).
    ///
    /// CONTRACT: appliedMigrationIdentifiers()
    ///   Requires: store writer connection is not isolated (`checkAdmissible()`).
    ///   Ensures:  returns all applied migration identifiers from one read snapshot without mutating schema or rows.
    ///   On violation: throws `CoreStoreError.unavailable` when isolated or underlying SQLite read error.
    public nonisolated func appliedMigrationIdentifiers() throws -> Set<String> {
        try checkAdmissible()
        return try dbWriter.read { db in
            guard try db.tableExists("grdb_migrations") else { return [] }
            return try Set(String.fetchAll(db, sql: "SELECT identifier FROM grdb_migrations"))
        }
    }

    /// True when any physiology, sleep, workout, food, raw-outbox, or cold-archive table holds at least one row.
    public nonisolated func hasStoredPhysiologyOrFood() async throws -> Bool {
        try await asyncRead { db in
            let tables = [
                "dailyMetric", "sleepSession", "foodLogEntry", "hrSample", "rrInterval",
                "gravitySample", "skinTempSample", "respSample", "spo2Sample", "rawBatch",
                "coldHourBlock", "appleDaily", "workout",
            ]
            for table in tables where try db.tableExists(table) {
                if try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM \(table))") == true {
                    return true
                }
            }
            return false
        }
    }

    /// Removes a single past-day rest-mode entry for `(owner, dayIso)` and refreshes `owner`'s rest-mode ownership
    /// marker atomically in one write transaction.
    @discardableResult
    public func removeRestModeWindow(owner: SleepOverrideDevice, dayIso: String) async throws -> Bool {
        try syncWrite { db in
            let removed = try Self.delete(db: db, key: owner.prefix(.restMode) + dayIso) > 0
            try owner.refreshRestModeMarker(in: db)
            return removed
        }
    }

    /// Re-encodes `sleepSession.stagesJSON` and `workout.zonesJSON` with sorted JSON keys inside one write transaction
    /// so repeated imports compare deterministically by column equality.
    public func canonicalizeImportedWorkoutAndSleepJSON() async throws {
        try syncWrite { db in
            for (table, column) in [("sleepSession", "stagesJSON"), ("workout", "zonesJSON")] {
                let pending = try Row.fetchAll(db, sql: "SELECT rowid, \(column) FROM \(table) WHERE \(column) IS NOT NULL")
                for row in pending {
                    let id: Int64 = row[0]
                    let raw: String = row[1]
                    let object = try JSONSerialization.jsonObject(with: Data(raw.utf8))
                    let canonical = try JSONSerialization.data(withJSONObject: object, options: .sortedKeys)
                    try db.execute(
                        sql: "UPDATE \(table) SET \(column) = ? WHERE rowid = ?",
                        arguments: [String(decoding: canonical, as: UTF8.self), id]
                    )
                }
            }
        }
    }

    @inline(__always)
    private func syncWriteWithoutTransaction<T>(_ block: (Database) throws -> T) throws -> T {
        try checkAdmissible()
        return try dbWriter.writeWithoutTransaction(block)
    }

    /// Attaches a prepared scratch import SQLite file outside the transaction, merges imported rows across the six
    /// natural-keyed import tables (`dailyMetric`, `appleDaily`, `sleepSession`, `workout`, `journal`, `metricSeries`)
    /// inside one atomic SQLite transaction while enforcing DATA-012 user-edit and dismissal replay guards, stamps
    /// `analysisInputRevision` only for devices/windows whose rows actually mutated, and detaches `goose_import`
    /// unconditionally even on rollback or cancellation.
    ///
    /// CONTRACT: mergePreparedImportDatabase(at:)
    ///   Requires: `prepared` points to a readable SQLite database carrying the 6 import tables; writer is admissible.
    ///   Ensures:  - manually entered/confirmed workouts (`manual`, `detected-confirmed`, `native-training*`) and their
    ///               notes/children are never overwritten by conflicting imported workouts;
    ///             - `userEdited != 0` sleep sessions keep their bounds, `startTsAdjusted`, `stagesJSON`, `efficiency`,
    ///               and `userEdited = 1` flag (refreshing only non-null vitals if supplied);
    ///             - `dismissedWorkout` and `dismissedSleep` removal markers suppress re-insertion on replay;
    ///             - either all 6 table merges and `markAnalysisInputsChanged` commit atomically and `goose_import` is
    ///               detached, or 0 target rows/revisions change and `goose_import` is detached.
    ///   On violation: throws `CancellationError`, `CoreStoreError.unavailable` (if isolated), or SQLite error.
    @discardableResult
    public func mergePreparedImportDatabase(at prepared: URL) async throws -> Int {
        try Task.checkCancellation()
        return try syncWriteWithoutTransaction { db in
            try db.execute(sql: "ATTACH DATABASE ? AS goose_import", arguments: [prepared.path])
            defer { try? db.execute(sql: "DETACH DATABASE goose_import") }
            var changes = 0
            var timestampsByDevice: [String: Set<Int>] = [:]
            try db.inTransaction(.immediate) {
                for table in ["dailyMetric", "appleDaily", "sleepSession", "workout", "journal", "metricSeries"] {
                    try Task.checkCancellation()
                    let key = try db.primaryKey(table, in: "main").columns
                    let columns = try db.columns(in: table, in: "main").map(\.name)
                    func quote(_ identifier: String) -> String {
                        "\"" + identifier.replacingOccurrences(of: "\"", with: "\"\"") + "\""
                    }
                    func wearerSourceSQL(_ expr: String) -> String {
                        "(LOWER(TRIM(\(expr))) IN ('manual', 'detected-confirmed') OR LOWER(TRIM(\(expr))) LIKE 'native-training%')"
                    }
                    let qTable = quote(table)
                    let names = columns.map(quote).joined(separator: ", ")
                    let qualifiedNames = columns.map { "src.\(quote($0))" }.joined(separator: ", ")
                    let primaryKey = key.map(quote).joined(separator: ", ")
                    let nonKeyColumns = columns.filter { !key.contains($0) }

                    let sleepProtectedColumns: Set<String> = [
                        "endTs", "efficiency", "stagesJSON", "startTsAdjusted", "userEdited", "stagingSparse",
                    ]
                    func effectiveUpdateExpr(for column: String) -> String {
                        let name = quote(column)
                        // The date belongs to this imported answer. Never inherit an earlier import's evidence.
                        if table == "journal", column == "impactDay" { return "excluded.\(name)" }
                        if table == "sleepSession", sleepProtectedColumns.contains(column) {
                            if column == "userEdited" {
                                return "CASE WHEN \(qTable).\"userEdited\" != 0 THEN 1 ELSE coalesce(excluded.\(name), \(qTable).\(name)) END"
                            }
                            return "CASE WHEN \(qTable).\"userEdited\" != 0 AND coalesce(excluded.\"userEdited\", 0) = 0 THEN \(qTable).\(name) ELSE coalesce(excluded.\(name), \(qTable).\(name)) END"
                        }
                        return "coalesce(excluded.\(name), \(qTable).\(name))"
                    }

                    let assignments = nonKeyColumns.map { column -> String in
                        "\(quote(column)) = \(effectiveUpdateExpr(for: column))"
                    }.joined(separator: ", ")
                    let changed = nonKeyColumns.map { column -> String in
                        "(\(effectiveUpdateExpr(for: column)) IS NOT \(qTable).\(quote(column)))"
                    }.joined(separator: " OR ")

                    let selectFilter: String
                    let conflictGuard: String
                    switch table {
                    case "workout":
                        selectFilter = """
                            \(wearerSourceSQL("src.\"source\""))
                            OR NOT EXISTS (
                                SELECT 1 FROM main."dismissedWorkout" AS d
                                WHERE d."deviceId" = src."deviceId"
                                  AND ((d."startTs" < src."endTs" AND src."startTs" < d."endTs") OR d."startTs" = src."startTs")
                            )
                            """
                        conflictGuard = "(\(wearerSourceSQL("excluded.\"source\"")) OR NOT \(wearerSourceSQL("\(qTable).\"source\""))) AND (\(changed))"
                    case "sleepSession":
                        selectFilter = """
                            coalesce(src."userEdited", 0) != 0
                            OR EXISTS (
                                SELECT 1 FROM main."sleepSession" AS s
                                WHERE s."deviceId" = src."deviceId" AND s."startTs" = src."startTs" AND s."userEdited" != 0
                            )
                            OR NOT EXISTS (
                                SELECT 1 FROM main."dismissedSleep" AS d
                                WHERE d."deviceId" = src."deviceId"
                                  AND ((d."startTs" < src."endTs" AND coalesce(src."startTsAdjusted", src."startTs") < d."endTs") OR d."startTs" = src."startTs")
                            )
                            """
                        conflictGuard = changed
                    default:
                        selectFilter = "1"
                        conflictGuard = changed
                    }

                    let returningCols = (table == "sleepSession" || table == "workout")
                        ? "\"deviceId\", \"startTs\", \"endTs\""
                        : "\"deviceId\", \"day\""
                    let mutatedRows = try Row.fetchAll(
                        db,
                        sql: """
                            INSERT INTO main.\(qTable) (\(names))
                            SELECT \(qualifiedNames) FROM goose_import.\(qTable) AS src
                            WHERE \(selectFilter)
                            ON CONFLICT (\(primaryKey)) DO UPDATE SET \(assignments)
                            WHERE \(conflictGuard)
                            RETURNING \(returningCols)
                            """
                    )
                    changes += mutatedRows.count
                    Self.recordMutatedImportTimestamps(table: table, rows: mutatedRows, into: &timestampsByDevice)
                }
                for (deviceId, timestamps) in timestampsByDevice where !timestamps.isEmpty {
                    try Self.markAnalysisInputsChanged(db, deviceId: deviceId, timestamps: timestamps)
                }
                try Task.checkCancellation()
                return .commit
            }
            return changes
        }
    }

    private static func recordMutatedImportTimestamps(
        table: String,
        rows: [Row],
        into out: inout [String: Set<Int>]
    ) {
        switch table {
        case "sleepSession", "workout":
            for row in rows {
                guard let deviceId: String = row["deviceId"], !deviceId.isEmpty,
                      let startTs: Int = row["startTs"] else { continue }
                let endTs: Int = row["endTs"] ?? startTs
                out[deviceId, default: []].formUnion([startTs, endTs])
            }
        case "dailyMetric", "appleDaily", "journal", "metricSeries":
            for row in rows {
                guard let deviceId: String = row["deviceId"], !deviceId.isEmpty,
                      let day: String = row["day"], let noon = Self.utcNoonEpoch(forIsoDay: day) else { continue }
                out[deviceId, default: []].formUnion([noon - 86_400, noon, noon + 86_400])
            }
        default:
            break
        }
    }

    private static func utcNoonEpoch(forIsoDay day: String) -> Int? {
        let parts = day.split(separator: "-")
        guard parts.count == 3,
              let y = Int(parts[0]), let m = Int(parts[1]), let d = Int(parts[2]) else { return nil }
        var comps = DateComponents()
        comps.year = y; comps.month = m; comps.day = d
        comps.hour = 12; comps.minute = 0; comps.second = 0
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0) ?? .gmt
        return cal.date(from: comps).map { Int($0.timeIntervalSince1970) }
    }

    // MARK: WHOOP Canonical Row Fold

    package nonisolated func bindWhoopFold(identityFrom: String?) throws {
        try checkAdmissible()
        try WhoopRowFold.bind(writer: dbWriter, identityFrom: identityFrom)
    }

    @discardableResult
    package nonisolated func foldWhoopRows(
        identityFrom: String?,
        chunkSize: Int = WhoopRowFold.defaultChunkSize,
        progress: ((Int) -> Void)? = nil
    ) throws -> [String] {
        try checkAdmissible()
        return try WhoopRowFold.fold(writer: dbWriter, identityFrom: identityFrom, chunkSize: chunkSize, progress: progress)
    }

    package nonisolated func foldWhoopStep(
        identityFrom: String?,
        chunkSize: Int = WhoopRowFold.defaultChunkSize
    ) throws -> WhoopRowFold.Step {
        try checkAdmissible()
        return try WhoopRowFold.foldStep(writer: dbWriter, identityFrom: identityFrom, chunkSize: chunkSize)
    }

    @discardableResult
    package nonisolated func takeOverWhoopEntry(
        peripheralId: String,
        model: String,
        nickname: String?,
        makeActive: Bool
    ) throws -> WhoopRowFold.TakeOver {
        try checkAdmissible()
        return try WhoopRowFold.takeOver(
            writer: dbWriter,
            peripheralId: peripheralId,
            model: model,
            nickname: nickname,
            makeActive: makeActive
        )
    }

    // MARK: Durable History Receipt

    /// Allocates the monotone history revision for `key` and journals `pendingToken` (when present) in one durable
    /// (`PRAGMA fullfsync = ON; PRAGMA synchronous = FULL`) transaction. Never advances any strap trim cursor.
    ///
    /// CONTRACT: recordDurableHistoryReceipt(key:pendingToken:)
    ///   Requires: `!key.isEmpty`, `pendingToken?.isEmpty != true`, stored cursor value in `0 ..< Int.max`, writer admissible.
    ///   Ensures:  returns `revision == previous + 1 > 0`, persists `cursors[key] = revision` and `cursors[pendingToken] = revision`
    ///             atomically under `durableWrite`, and restores `synchronous = NORMAL` / `fullfsync = OFF`.
    ///   On violation: throws `CoreStoreError` (or `CancellationError`), leaving `cursors` untouched on rollback;
    ///                 isolates writer if PRAGMA restoration fails after commit/rollback.
    package func recordDurableHistoryReceipt(key: String, pendingToken: String?) async throws -> Int {
        guard !key.isEmpty, pendingToken?.isEmpty != true else {
            throw CoreStoreError.invalidArgument("Invalid history receipt key")
        }
        return try syncWriteResult(durably: true) { db in
            let previous = try Int.fetchOne(db, sql: "SELECT value FROM cursors WHERE name = ?", arguments: [key]) ?? 0
            guard previous >= 0, previous < Int.max else {
                throw CoreStoreError.invalidArgument("History receipt revision out of bounds: \(previous)")
            }
            let revision = previous + 1
            let write = "INSERT OR REPLACE INTO cursors (name, value) VALUES (?, ?)"
            try db.execute(sql: write, arguments: [key, revision])
            if let pendingToken {
                try db.execute(sql: write, arguments: [pendingToken, revision])
            }
            return revision
        }.get()
    }

    private static func verifyLatestDurableHistoryReceipt(
        db: Database,
        key: String,
        revision: Int,
        digest: String,
        endHex: String
    ) throws -> Bool {
        guard !key.isEmpty, revision > 0, !digest.isEmpty, endHex.count == 16 else { return false }
        guard let latest = try Int.fetchOne(
            db,
            sql: "SELECT value FROM cursors WHERE name = ?",
            arguments: [key]
        ), latest == revision else {
            return false
        }
        let prefix = "\(key)."
        let rows = try String.fetchAll(
            db,
            sql: "SELECT name FROM cursors WHERE value = ? AND substr(name, 1, ?) = ?",
            arguments: [revision, prefix.count, prefix]
        )
        return rows.contains { name in
            guard name.hasPrefix(prefix) else { return false }
            let parts = name.dropFirst(prefix.count).split(separator: ".", omittingEmptySubsequences: false)
            guard parts.count == 5,
                  UUID(uuidString: String(parts[0])) != nil,
                  Int(parts[1]) != nil,
                  let seq = Int(parts[2]), seq > 0 else {
                return false
            }
            return String(parts[3]) == digest && String(parts[4]) == endHex
        }
    }

    /// Verifies in one read snapshot that `key` is STILL at `revision` (> 0) and that `cursors`
    /// holds a matching durable pending-receipt row `<key>.<uuid>.<gen>.<seq>.<digest>.<endHex>`
    /// at that exact `revision`. Fails closed (`false`) on any mismatch or newer revision.
    ///
    /// CONTRACT: verifyLatestDurableHistoryReceipt(key:revision:digest:endHex:)
    ///   Requires: `!key.isEmpty`, `revision > 0`, `!digest.isEmpty`, `endHex.count == 16`, writer admissible.
    ///   Ensures:  returns `true` iff `cursors[key] == revision` AND an exact 5-segment receipt row for
    ///             `(digest, endHex)` exists at `value == revision`, with zero mutations.
    ///   On violation: returns `false` for invalid arguments; throws `CoreStoreError.unavailable` if isolated.
    package func verifyLatestDurableHistoryReceipt(
        key: String,
        revision: Int,
        digest: String,
        endHex: String
    ) async throws -> Bool {
        guard !key.isEmpty, revision > 0, !digest.isEmpty, endHex.count == 16 else { return false }
        return try syncRead { db in
            try Self.verifyLatestDurableHistoryReceipt(
                db: db,
                key: key,
                revision: revision,
                digest: digest,
                endHex: endHex
            )
        }
    }

    /// Transaction 1 (Atomic Hold + Candidate Write): persists ALL `strap_asked_*` hold cursor rows
    /// AND the `strap_asked_covered_candidate.v1:*` state mutation inside ONE `durableWrite`
    /// (`PRAGMA fullfsync = ON; PRAGMA synchronous = FULL`) transaction.
    /// Zero crash window where a candidate marker exists without its hold or a hold exists without its marker.
    public func persistStrapHoldAtomically(
        cursors: [StrapHoldWriteEntry],
        stateKey: String,
        stateMutation: HistoryStateMutation
    ) async throws {
        guard !stateKey.isEmpty else {
            throw CoreStoreError.invalidArgument("Invalid strap hold state key")
        }
        try syncWriteResult(durably: true) { db in
            switch stateMutation {
            case .unchanged:
                break
            case .set(let value):
                try Self.set(db: db, key: stateKey, value: value)
            case .delete:
                _ = try Self.delete(db: db, key: stateKey)
            }
            for entry in cursors {
                guard !entry.name.isEmpty else {
                    throw CoreStoreError.invalidArgument("Invalid strap hold cursor key")
                }
                try db.execute(
                    sql: "INSERT OR REPLACE INTO cursors (name, value) VALUES (?, ?)",
                    arguments: [entry.name, entry.value]
                )
            }
        }.get()
    }

    /// Transaction 2 (Atomic Hold Clearance + Block Commit): inside ONE `durableWrite` transaction:
    ///  1. Consumes & validates `permit` (when provided — Blocker 7),
    ///  2. Re-verifies `expectedPriorReceipt` (and optional unchanged candidate JSON) when provided,
    ///  3. Allocates & persists the new `HistoryBlockReceipt` cursor rows (`revisionKey` + `pendingToken`),
    ///  4. Updates `WhoopStore.strapTrimCursor = trimCursor`,
    ///  5. Deletes `clearStateKey` (when provided) and zeroes every cursor in `clearHoldCursors`,
    ///  6. Re-checks `permit.isActive` right before commit so concurrent invalidation rolls back everything.
    /// Any failure rolls back the ENTIRE SQLite transaction atomically.
    package func commitDurableHistoryBlockAtomically(
        revisionKey: String,
        pendingToken: String?,
        trimCursor: Int,
        clearHoldCursors: [String],
        clearStateKey: String?,
        expectedPriorReceipt: ExpectedPriorReceiptCheck?,
        permit: HistoryCommitPermit?
    ) async throws -> Int {
        guard !revisionKey.isEmpty, pendingToken?.isEmpty != true else {
            throw CoreStoreError.invalidArgument("Invalid history receipt key")
        }
        return try syncWriteResult(durably: true) { db in
            if let permit, !permit.consumeIfValid() {
                throw CoreStoreError.unavailable("History commit permit invalidated or already used")
            }
            if let expected = expectedPriorReceipt {
                guard try Self.verifyLatestDurableHistoryReceipt(
                    db: db,
                    key: expected.revisionKey,
                    revision: expected.revision,
                    digest: expected.digest,
                    endHex: expected.endHex
                ) else {
                    throw CoreStoreError.unavailable("Prior covered history receipt superseded or mismatched")
                }
                if let stateKey = expected.stateKey, let expectedStateValue = expected.expectedStateValue {
                    let current = try Self.get(db: db, key: stateKey)
                    guard current == expectedStateValue else {
                        throw CoreStoreError.unavailable("Covered hold candidate changed before commit")
                    }
                }
            }
            let previous = try Int.fetchOne(db, sql: "SELECT value FROM cursors WHERE name = ?", arguments: [revisionKey]) ?? 0
            guard previous >= 0, previous < Int.max else {
                throw CoreStoreError.invalidArgument("History receipt revision out of bounds: \(previous)")
            }
            let revision = previous + 1
            let write = "INSERT OR REPLACE INTO cursors (name, value) VALUES (?, ?)"
            try db.execute(sql: write, arguments: [revisionKey, revision])
            if let pendingToken {
                try db.execute(sql: write, arguments: [pendingToken, revision])
            }
            try db.execute(sql: write, arguments: [Self.strapTrimCursor, trimCursor])
            if let clearStateKey, !clearStateKey.isEmpty {
                _ = try Self.delete(db: db, key: clearStateKey)
            }
            for holdCursor in clearHoldCursors where !holdCursor.isEmpty {
                try db.execute(sql: write, arguments: [holdCursor, 0])
            }
            if let permit, !permit.isActive {
                throw CoreStoreError.unavailable("History commit permit invalidated before SQLite commit")
            }
            return revision
        }.get()
    }

    /// True iff a persisted strap sync hold currently exists for `deviceId` (`strap_asked_block:<deviceId> != 0`
    /// OR `strap_asked_covered_candidate.v1:<deviceId>` present). Note that `strap_asked_block` packs a 32-bit
    /// CRC32 hash in its upper 32 bits, so active holds can be negative as signed 64-bit `Int` (`!= 0`).
    /// Fails closed (`false`) for empty/whitespace-only `deviceId`.
    public func hasPersistedStrapHold(for deviceId: String) async throws -> Bool {
        guard !deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        let blockKey = "strap_asked_block:\(deviceId)"
        let candidateKey = "strap_asked_covered_candidate.v1:\(deviceId)"
        return try syncRead { db in
            let hasBlock = (try Int.fetchOne(
                db,
                sql: "SELECT value FROM cursors WHERE name = ?",
                arguments: [blockKey]
            ) ?? 0) != 0
            if hasBlock { return true }
            return try Self.get(db: db, key: candidateKey) != nil
        }
    }

    /// User-confirmed manual recovery action: atomically clears ONLY the persisted strap sync hold keys
    /// for `deviceId` (`strap_asked_covered_candidate.v1:<deviceId>`, the five `strap_asked_*:<deviceId>`
    /// hold cursors, and any `strap_asked_came:<deviceId>:*` anchor rows) inside ONE `durableWrite`
    /// (`PRAGMA fullfsync = ON; PRAGMA synchronous = FULL`) transaction.
    ///
    /// NEVER touches `strap_trim`, `history.revision.*` receipts, biometric/sleep/dose/journal tables,
    /// or any other `deviceId`'s hold. Returns `true` iff a hold existed for `deviceId` and was cleared;
    /// returns `false` with zero writes if no hold existed or `deviceId` is empty/whitespace.
    public func clearPersistedStrapHoldAtomically(for deviceId: String) async throws -> Bool {
        guard !deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        let blockKey = "strap_asked_block:\(deviceId)"
        let candidateKey = "strap_asked_covered_candidate.v1:\(deviceId)"
        let holdCursors = [
            blockKey,
            "strap_asked_cut:\(deviceId)",
            "strap_asked_end:\(deviceId)",
            "strap_asked_decl:\(deviceId)",
            "strap_asked_min:\(deviceId)",
        ]
        let camePrefix = "strap_asked_came:\(deviceId):"
        return try syncWriteResult(durably: true) { db in
            let hasBlock = (try Int.fetchOne(
                db,
                sql: "SELECT value FROM cursors WHERE name = ?",
                arguments: [blockKey]
            ) ?? 0) != 0
            let hasCandidate = try Self.get(db: db, key: candidateKey) != nil
            guard hasBlock || hasCandidate else { return false }
            _ = try Self.delete(db: db, key: candidateKey)
            for name in holdCursors {
                try db.execute(
                    sql: "INSERT OR REPLACE INTO cursors (name, value) VALUES (?, 0)",
                    arguments: [name]
                )
            }
            try db.execute(
                sql: "DELETE FROM cursors WHERE substr(name, 1, ?) = ?",
                arguments: [camePrefix.count, camePrefix]
            )
            return true
        }.get()
    }

    /// Reads one text value from `coreHostState` under actor-isolated `syncRead` (throwing if isolated).
    public func historyStateString(forKey key: String) async throws -> String? {
        guard !key.isEmpty else { return nil }
        return try syncRead { db in
            try Self.get(db: db, key: key)
        }
    }

    /// Durably sets or deletes one text value in `coreHostState` under `durableWrite` (`fullfsync = ON`).
    public func setHistoryStateString(_ value: String?, forKey key: String) async throws {
        guard !key.isEmpty else {
            throw CoreStoreError.invalidArgument("Invalid history state key")
        }
        try durableWrite { db in
            if let value {
                try Self.set(db: db, key: key, value: value)
            } else {
                _ = try Self.delete(db: db, key: key)
            }
        }
    }

    // MARK: Journal, Rest Mode, Profile Host State, Zone History & Sleep Overrides

    /// Upserts a non-empty journal note in place (`ON CONFLICT DO UPDATE`) and records an `UndoCopies` snapshot in one
    /// atomic write transaction.
    @discardableResult
    package func upsertUndoableJournalNote(
        deviceId: String,
        dayIso: String,
        question: String,
        notes: String,
        tap: UndoTap
    ) async throws -> UndoTap? {
        try syncWrite { db -> UndoTap? in
            let one: StatementArguments = [deviceId, dayIso, question]
            return try UndoCopies.change(db, tap, [UndoRows("journal", where: "deviceId = ? AND day = ? AND question = ?", one)]) {
                try db.execute(
                    sql: """
                    INSERT INTO journal (deviceId, day, question, answeredYes, notes, numericValue)
                    VALUES (?, ?, ?, 1, ?, NULL)
                    ON CONFLICT(deviceId, day, question) DO UPDATE SET
                        answeredYes = 1,
                        notes = excluded.notes,
                        numericValue = NULL
                    """,
                    arguments: [deviceId, dayIso, question, notes]
                )
                return db.changesCount > 0 ? tap : nil
            }
        }
    }

    /// Reads imported + native journal entries and optional active-owner rest windows from one SQLite WAL snapshot.
    package nonisolated func journalAndRestSnapshot(
        importedIds: [String],
        nativeSource: String,
        from: String,
        to: String,
        activeOwner: SleepOverrideDevice?
    ) async throws -> (imported: [JournalEntry], native: [JournalEntry], restWindows: [SleepOverrideDevice.RestWindow]) {
        try await asyncRead { db in
            try Self.readJournalAndRestSnapshot(
                db: db, importedIds: importedIds, nativeSource: nativeSource,
                from: from, to: to, activeOwner: activeOwner
            )
        }
    }

    /// Synchronous sibling of `journalAndRestSnapshot` for synchronous callers (`JournalRead.currentBaselinePolicy`).
    package nonisolated func journalAndRestSnapshotSync(
        importedIds: [String],
        nativeSource: String,
        from: String,
        to: String,
        activeOwner: SleepOverrideDevice?
    ) throws -> (imported: [JournalEntry], native: [JournalEntry], restWindows: [SleepOverrideDevice.RestWindow]) {
        try checkAdmissible()
        return try dbWriter.read { db in
            try Self.readJournalAndRestSnapshot(
                db: db, importedIds: importedIds, nativeSource: nativeSource,
                from: from, to: to, activeOwner: activeOwner
            )
        }
    }

    private static func readJournalAndRestSnapshot(
        db: Database,
        importedIds: [String],
        nativeSource: String,
        from: String,
        to: String,
        activeOwner: SleepOverrideDevice?
    ) throws -> (imported: [JournalEntry], native: [JournalEntry], restWindows: [SleepOverrideDevice.RestWindow]) {
        let imported = try importedIds.flatMap {
            try Self.journalEntries(in: db, deviceId: $0, from: from, to: to)
        }
        let native = try Self.journalEntries(in: db, deviceId: nativeSource, from: from, to: to)
        let windows = try activeOwner.map { try $0.restWindows(in: db) } ?? []
        return (imported, native, windows)
    }

    /// Reads and validates all rest-mode windows for `owner` from one read snapshot.
    package nonisolated func restWindows(owner: SleepOverrideDevice) throws -> [SleepOverrideDevice.RestWindow] {
        try checkAdmissible()
        return try dbWriter.read { db in try owner.restWindows(in: db) }
    }

    /// Atomically inserts, updates, closes, or disables rest-mode windows for `owner` and refreshes `owner`'s
    /// `hostInputOwnership` rest-mode marker in a single write transaction.
    package nonisolated func updateRestWindowTransaction(
        owner: SleepOverrideDevice,
        record: SleepOverrideDevice.RestWindow?,
        nowMs: Int,
        dayKey: String,
        previousMomentDayKey: String,
        startOfDayEpoch: (String) -> Int?
    ) throws {
        try checkAdmissible()
        let prefix = owner.prefix(.restMode)
        func started(_ w: SleepOverrideDevice.RestWindow) -> Bool {
            w.activatedAtEpochMs.map { $0 <= nowMs } ?? (w.startDay <= dayKey)
        }
        func active(_ w: SleepOverrideDevice.RestWindow) -> Bool {
            started(w) && (w.expiresAtEpochMs.map { nowMs < $0 } ?? (w.endDay.map { dayKey <= $0 } ?? true))
        }
        try dbWriter.write { db in
            typealias Stored = SleepOverrideDevice.StoredRestWindow
            func save(_ w: SleepOverrideDevice.RestWindow, replacing previous: Stored? = nil) throws {
                let raw = try Stored(w, replacing: previous).encoded()
                try Self.set(db: db, key: prefix + w.startDay, value: raw)
            }
            func cancel(_ stored: Stored) throws {
                // Rolling back into the earlier interval must still leave Rest Mode off.
                if var prior = stored.preceding, let start = prior.activatedAtEpochMs, start < nowMs {
                    if active(prior) { prior.expiresAtEpochMs = nowMs }
                    try save(prior)
                } else {
                    _ = try Self.delete(db: db, key: prefix + stored.window.startDay)
                }
            }
            func close(_ stored: Stored, at end: Int, on endDay: String) throws {
                let w = stored.window
                var closed = w
                if closed.activatedAtEpochMs == nil, let midnight = startOfDayEpoch(w.startDay), midnight > 0 {
                    closed.activatedAtEpochMs = midnight * 1000
                }
                if let start = closed.activatedAtEpochMs {
                    if end <= start { try cancel(stored); return }
                    closed.expiresAtEpochMs = end
                }
                closed.endDay = max(w.startDay, endDay)
                try save(closed)
            }
            if let record {
                let raw = try Self.get(db: db, key: prefix + record.startDay)
                if raw == nil { _ = try owner.restWindows(in: db) }
                let previous = raw.flatMap { try? owner.decodeStoredRestWindow(Data($0.utf8)) }
                if started(record) || previous.map({ active($0.window) }) != true {
                    try save(record, replacing: previous)
                }
            }
            let windows = try owner.storedRestWindows(in: db)
            if record == nil || record.map(active) == true {
                for stored in windows where !started(stored.window) { try cancel(stored) }
                let current = windows.filter { active($0.window) }.sorted {
                    ($0.window.activatedAtEpochMs ?? 0, $0.window.startDay) < ($1.window.activatedAtEpochMs ?? 0, $1.window.startDay)
                }
                for (older, newer) in zip(current, current.dropFirst()) {
                    try close(older, at: newer.window.activatedAtEpochMs ?? nowMs, on: newer.window.startDay)
                }
                if record == nil, let last = current.last {
                    try close(last, at: nowMs, on: previousMomentDayKey)
                }
            }
            try owner.refreshRestModeMarker(in: db)
        }
    }

    /// Synchronous atomic read-modify-write over a primary `coreHostState` key (plus optional companion keys) in one transaction.
    package nonisolated func mutateHostStateKeySync<T>(
        key: String,
        _ transform: (_ current: String?, _ setExtra: (String, String) throws -> Void) throws -> (newValue: String?, result: T)
    ) throws -> T {
        try checkAdmissible()
        return try dbWriter.write { db in
            let current = try Self.get(db: db, key: key)
            let outcome = try transform(current) { extraKey, extraValue in
                try Self.set(db: db, key: extraKey, value: extraValue)
            }
            if let newValue = outcome.newValue {
                try Self.set(db: db, key: key, value: newValue)
            }
            return outcome.result
        }
    }

    /// Clears all rebuild day-publication cursors and removes `owedHostKey` iff its current value still equals `expectedOwed`.
    package func acknowledgeBodyRescoreRebuild(
        owedHostKey: String,
        expectedOwed: String,
        dayPublishedCursorPrefix: String
    ) async throws {
        try syncWrite { db in
            try db.execute(sql: "DELETE FROM cursors WHERE name GLOB ?", arguments: ["\(dayPublishedCursorPrefix)*"])
            guard try Self.get(db: db, key: owedHostKey) == expectedOwed else { return }
            _ = try Self.delete(db: db, key: owedHostKey)
        }
    }

    /// Returns `nil` when `coreHostState` does not exist yet, otherwise `(totalRowCount, textBlobForKey)` in one read snapshot.
    package nonisolated func singleTextHostStateSnapshot(forKey key: String) async throws -> (totalCount: Int, textData: Data?)? {
        try await asyncRead { db in
            guard try db.tableExists("coreHostState") else { return nil }
            let count = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM coreHostState") ?? 0
            guard count == 1 else { return (count, nil) }
            let raw = try Data.fetchOne(
                db,
                sql: "SELECT CAST(value AS BLOB) FROM coreHostState WHERE key = ? AND typeof(value) = 'text'",
                arguments: [key]
            )
            return (1, raw)
        }
    }

    /// Reads the stored `ZoneHistory` JSON together with `MAX(hrMaxTs)` and `(day, semanticSignature)` rows from
    /// `dayScanFingerprint` in one WAL snapshot.
    package nonisolated func zoneHistoryReadSnapshot(key: String) async throws -> (
        storedJSON: String?,
        maxFingerprintHrTs: Int,
        fingerprintSignatures: [(day: String, semanticSignature: String?)]
    ) {
        try await asyncRead { db in
            try Self.readZoneHistorySnapshot(db: db, key: key)
        }
    }

    /// Atomically reads and updates `ZoneHistory` JSON in `coreHostState` in one write transaction.
    package func mutateZoneHistoryTransaction<T: Sendable>(
        key: String,
        _ transform: @Sendable (
            _ storedJSON: String?,
            _ maxFingerprintHrTs: Int,
            _ fingerprintSignatures: [(day: String, semanticSignature: String?)]
        ) throws -> (newJSON: String?, result: T)
    ) async throws -> T {
        try syncWrite { db in
            let snap = try Self.readZoneHistorySnapshot(db: db, key: key)
            let outcome = try transform(snap.storedJSON, snap.maxFingerprintHrTs, snap.fingerprintSignatures)
            if let newJSON = outcome.newJSON {
                try Self.set(db: db, key: key, value: newJSON)
            }
            return outcome.result
        }
    }

    private static func readZoneHistorySnapshot(db: Database, key: String) throws -> (
        storedJSON: String?,
        maxFingerprintHrTs: Int,
        fingerprintSignatures: [(day: String, semanticSignature: String?)]
    ) {
        let stored = try Self.get(db: db, key: key)
        let maxHrTs = try Int.fetchOne(db, sql: "SELECT MAX(hrMaxTs) FROM dayScanFingerprint") ?? 0
        let rows = try Row.fetchAll(db, sql: "SELECT day, semanticSignature FROM dayScanFingerprint ORDER BY hrCount")
            .map { (day: $0["day"] as String, semanticSignature: $0["semanticSignature"] as String?) }
        return (stored, maxHrTs, rows)
    }

    /// Synchronous text-typed blob read from `coreHostState` (rejecting non-TEXT SQLite storage classes).
    package nonisolated func hostStateTextData(forKey key: String) throws -> Data? {
        try checkAdmissible()
        return try dbWriter.read { db in
            guard try db.tableExists("coreHostState") else { return nil }
            return try Data.fetchOne(
                db,
                sql: "SELECT CAST(value AS BLOB) FROM coreHostState WHERE key = ? AND typeof(value) = 'text'",
                arguments: [key]
            )
        }
    }

    /// Atomically verifies that `(deviceId, startTs)` still ends on `nightDate` at `endEpochMs` and persists `StoredWake`.
    /// Returns `false` when the session is absent or its end timestamp moved.
    package func confirmSleepWakeTransaction(
        owner: SleepOverrideDevice,
        deviceId: String,
        nightDate: String,
        startTs: Int,
        endEpochMs: Int,
        nowEpochMs: Int,
        wakeDayForEndTs: @Sendable (Int) -> String
    ) async throws -> Bool {
        try syncWrite { db in
            guard let row = try Self.sleepSessions(db: db, deviceId: deviceId, from: startTs, to: startTs, limit: 1).first,
                  (1...253_402_300_799).contains(row.endTs),
                  wakeDayForEndTs(row.endTs) == nightDate,
                  row.endTs * 1000 == endEpochMs else {
                return false
            }
            let record = SleepOverrideDevice.StoredWake(
                deviceToken: owner.token,
                nightDate: nightDate,
                startTs: row.startTs,
                confirmedEndEpochMs: endEpochMs,
                confirmedAtEpochMs: nowEpochMs
            )
            let raw = String(decoding: try JSONEncoder().encode(record), as: UTF8.self)
            try Self.set(db: db, key: owner.prefix(.wakeConfirm) + nightDate, value: raw)
            return true
        }
    }

    /// Atomically resolves `starts` under `deviceId` on `nightDate`, validates the merged group via `validateGroup`,
    /// and updates `StoredSplit` when the ordered starts changed. Returns `nil` when any session is missing or off-day.
    package func mergeSleepSplitTransaction(
        owner: SleepOverrideDevice,
        deviceId: String,
        nightDate: String,
        starts: [Int],
        nowEpochMs: Int,
        wakeDayForEndTs: @Sendable (Int) -> String,
        validateGroup: @Sendable ([CachedSleepSession]) throws -> [CachedSleepSession]
    ) async throws -> [CachedSleepSession]? {
        try syncWrite { db in
            var rows: [CachedSleepSession] = []
            rows.reserveCapacity(starts.count)
            for start in starts {
                guard let row = try Self.sleepSessions(db: db, deviceId: deviceId, from: start, to: start, limit: 1).first,
                      (1...253_402_300_799).contains(row.endTs),
                      wakeDayForEndTs(row.endTs) == nightDate else {
                    return nil
                }
                rows.append(row)
            }
            let group = try validateGroup(rows)
            let key = owner.prefix(.splitMerge) + nightDate
            let previousStarts: [Int]?
            if try db.tableExists("coreHostState"),
               let data = try Data.fetchOne(
                   db,
                   sql: "SELECT CAST(value AS BLOB) FROM coreHostState WHERE key = ? AND typeof(value) = 'text'",
                   arguments: [key]
               ),
               let split = try? owner.decodeSplit(data, nightDate: nightDate) {
                previousStarts = split.starts
            } else {
                previousStarts = nil
            }
            let nextStarts = group.map(\.startTs)
            if previousStarts != nextStarts {
                let record = SleepOverrideDevice.StoredSplit(
                    deviceToken: owner.token,
                    nightDate: nightDate,
                    starts: nextStarts,
                    createdAtEpochMs: nowEpochMs
                )
                let raw = String(decoding: try JSONEncoder().encode(record), as: UTF8.self)
                try Self.set(db: db, key: key, value: raw)
            }
            return group
        }
    }

    // MARK: CoreWrite Transactions (Health Day, Sleep Track Columns & Workouts)

    package struct ImportedHealthSleepWrite: Sendable {
        package let startTs: Int
        package let endTs: Int
        package let stagesJSON: String?
        package let spanTimestamps: [Int]

        package init(startTs: Int, endTs: Int, stagesJSON: String?, spanTimestamps: [Int]) {
            self.startTs = startTs
            self.endTs = endTs
            self.stagesJSON = stagesJSON
            self.spanTimestamps = spanTimestamps
        }
    }

    package struct ImportedHealthWorkoutWrite: Sendable {
        package let startTs: Int
        package let endTs: Int
        package let sport: String
        package let source: String
        package let durationS: Double?
        package let energyKcal: Double?
        package let avgHr: Int?
        package let maxHr: Int?
        package let strain: Double?
        package let distanceM: Double?
        package let zonesJSON: String?
        package let notes: String?
        package let routePolyline: String?
        package let steps: Int?
        package let spanTimestamps: [Int]

        package init(
            startTs: Int, endTs: Int, sport: String, source: String, durationS: Double?,
            energyKcal: Double?, avgHr: Int?, maxHr: Int?, strain: Double?, distanceM: Double?,
            zonesJSON: String?, notes: String?, routePolyline: String?, steps: Int?,
            spanTimestamps: [Int]
        ) {
            self.startTs = startTs; self.endTs = endTs; self.sport = sport; self.source = source
            self.durationS = durationS; self.energyKcal = energyKcal; self.avgHr = avgHr
            self.maxHr = maxHr; self.strain = strain; self.distanceM = distanceM
            self.zonesJSON = zonesJSON; self.notes = notes; self.routePolyline = routePolyline
            self.steps = steps; self.spanTimestamps = spanTimestamps
        }
    }

    /// Commits a validated Health Connect / external health day (`dailyMetric`, `sleepSession`, `metricSeries`, `workout`)
    /// and stamps `analysisInputRevision` atomically in one SQLite write transaction.
    package func importHealthDayTransaction(
        deviceId: String,
        externalDeviceId: String,
        dayTimestamps: Set<Int>,
        daily: (row: DailyMetric, includeSpo2: Bool)?,
        sleepSessions: [ImportedHealthSleepWrite],
        metricPoints: [MetricPoint],
        workouts: [ImportedHealthWorkoutWrite]
    ) async throws -> (changed: Bool, dailyInserted: Bool?) {
        try syncWrite { db in
            var byDevice: [String: Set<Int>] = [:]
            var dailyInserted: Bool?
            if let daily {
                let updated = try Self.upsertImportedHealthDaily(
                    db, daily.row, id: deviceId, includeSpo2: daily.includeSpo2
                )
                dailyInserted = updated
                if updated { byDevice[deviceId] = dayTimestamps }
            }
            for session in sleepSessions {
                let existingEdited = try Bool.fetchOne(
                    db,
                    sql: "SELECT userEdited != 0 FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                    arguments: [deviceId, session.startTs]
                ) ?? false
                if !existingEdited,
                   try Self.isSleepSuppressedByDismissal(
                       db,
                       deviceId: deviceId,
                       startTs: session.startTs,
                       effectiveStartTs: session.startTs,
                       endTs: session.endTs
                   ) {
                    continue
                }
                try db.execute(sql: """
                    INSERT INTO sleepSession (deviceId, startTs, endTs, stagesJSON) VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, startTs) DO UPDATE SET
                        endTs = excluded.endTs,
                        stagesJSON = COALESCE(excluded.stagesJSON, sleepSession.stagesJSON)
                    WHERE sleepSession.userEdited = 0
                      AND (sleepSession.endTs, sleepSession.stagesJSON)
                       IS NOT (excluded.endTs, COALESCE(excluded.stagesJSON, sleepSession.stagesJSON))
                    """, arguments: [deviceId, session.startTs, session.endTs, session.stagesJSON])
                if db.changesCount > 0 {
                    byDevice[deviceId, default: dayTimestamps].formUnion(session.spanTimestamps)
                }
            }
            for point in metricPoints {
                try db.execute(sql: """
                    INSERT INTO metricSeries (deviceId, day, key, value) VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, day, key) DO UPDATE SET value = excluded.value
                    WHERE metricSeries.value IS NOT excluded.value
                    """, arguments: [externalDeviceId, point.day, point.key, point.value])
                if db.changesCount > 0 {
                    byDevice[externalDeviceId, default: []].formUnion(dayTimestamps)
                }
            }
            for workout in workouts {
                if try Self.upsertImportedHealthWorkout(db, workout, id: externalDeviceId) {
                    byDevice[externalDeviceId, default: dayTimestamps].formUnion(workout.spanTimestamps)
                }
            }
            for (device, timestamps) in byDevice {
                try Self.markAnalysisInputsChanged(db, deviceId: device, timestamps: timestamps)
            }
            return (changed: !byDevice.isEmpty, dailyInserted: dailyInserted)
        }
    }

    private static func upsertImportedHealthDaily(
        _ db: Database,
        _ row: DailyMetric,
        id: String,
        includeSpo2: Bool
    ) throws -> Bool {
        let spo2 = row.spo2Pct.flatMap { includeSpo2 && $0 > 0 && $0 <= 100 ? $0 : nil }
        try db.execute(sql: """
            INSERT INTO dailyMetric (deviceId, day, totalSleepMin, efficiency, deepMin, remMin, lightMin,
                disturbances, restingHr, avgHrv, recovery, strain, exerciseCount, spo2Pct, skinTempDevC, respRateBpm,
                steps, activeKcalEst, avgSdnn, skinTempC, sleepHrOnly, energyCoverageSeconds)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(deviceId, day) DO UPDATE SET
                totalSleepMin = COALESCE(excluded.totalSleepMin, dailyMetric.totalSleepMin),
                efficiency = COALESCE(excluded.efficiency, dailyMetric.efficiency),
                deepMin = COALESCE(excluded.deepMin, dailyMetric.deepMin),
                remMin = COALESCE(excluded.remMin, dailyMetric.remMin),
                lightMin = COALESCE(excluded.lightMin, dailyMetric.lightMin),
                disturbances = COALESCE(excluded.disturbances, dailyMetric.disturbances),
                restingHr = COALESCE(excluded.restingHr, dailyMetric.restingHr),
                avgHrv = COALESCE(excluded.avgHrv, dailyMetric.avgHrv),
                recovery = COALESCE(excluded.recovery, dailyMetric.recovery),
                strain = COALESCE(excluded.strain, dailyMetric.strain),
                exerciseCount = COALESCE(excluded.exerciseCount, dailyMetric.exerciseCount),
                spo2Pct = COALESCE(excluded.spo2Pct, dailyMetric.spo2Pct),
                skinTempDevC = COALESCE(excluded.skinTempDevC, dailyMetric.skinTempDevC),
                respRateBpm = COALESCE(excluded.respRateBpm, dailyMetric.respRateBpm),
                steps = COALESCE(excluded.steps, dailyMetric.steps),
                activeKcalEst = COALESCE(excluded.activeKcalEst, dailyMetric.activeKcalEst),
                avgSdnn = COALESCE(excluded.avgSdnn, dailyMetric.avgSdnn),
                skinTempC = COALESCE(excluded.skinTempC, dailyMetric.skinTempC),
                sleepHrOnly = COALESCE(excluded.sleepHrOnly, dailyMetric.sleepHrOnly),
                energyCoverageSeconds = COALESCE(excluded.energyCoverageSeconds, dailyMetric.energyCoverageSeconds)
            WHERE (dailyMetric.totalSleepMin, dailyMetric.efficiency, dailyMetric.deepMin, dailyMetric.remMin,
                   dailyMetric.lightMin, dailyMetric.disturbances, dailyMetric.restingHr, dailyMetric.avgHrv,
                   dailyMetric.recovery, dailyMetric.strain, dailyMetric.exerciseCount, dailyMetric.spo2Pct,
                   dailyMetric.skinTempDevC, dailyMetric.respRateBpm, dailyMetric.steps, dailyMetric.activeKcalEst,
                   dailyMetric.avgSdnn, dailyMetric.skinTempC, dailyMetric.sleepHrOnly, dailyMetric.energyCoverageSeconds)
               IS NOT (COALESCE(excluded.totalSleepMin, dailyMetric.totalSleepMin),
                       COALESCE(excluded.efficiency, dailyMetric.efficiency),
                       COALESCE(excluded.deepMin, dailyMetric.deepMin),
                       COALESCE(excluded.remMin, dailyMetric.remMin),
                       COALESCE(excluded.lightMin, dailyMetric.lightMin),
                       COALESCE(excluded.disturbances, dailyMetric.disturbances),
                       COALESCE(excluded.restingHr, dailyMetric.restingHr),
                       COALESCE(excluded.avgHrv, dailyMetric.avgHrv),
                       COALESCE(excluded.recovery, dailyMetric.recovery),
                       COALESCE(excluded.strain, dailyMetric.strain),
                       COALESCE(excluded.exerciseCount, dailyMetric.exerciseCount),
                       COALESCE(excluded.spo2Pct, dailyMetric.spo2Pct),
                       COALESCE(excluded.skinTempDevC, dailyMetric.skinTempDevC),
                       COALESCE(excluded.respRateBpm, dailyMetric.respRateBpm),
                       COALESCE(excluded.steps, dailyMetric.steps),
                       COALESCE(excluded.activeKcalEst, dailyMetric.activeKcalEst),
                       COALESCE(excluded.avgSdnn, dailyMetric.avgSdnn),
                       COALESCE(excluded.skinTempC, dailyMetric.skinTempC),
                       COALESCE(excluded.sleepHrOnly, dailyMetric.sleepHrOnly),
                       COALESCE(excluded.energyCoverageSeconds, dailyMetric.energyCoverageSeconds))
            """, arguments: [id, row.day, row.totalSleepMin, row.efficiency, row.deepMin, row.remMin, row.lightMin,
                             row.disturbances, row.restingHr, row.avgHrv, row.recovery, row.strain, row.exerciseCount,
                             spo2, row.skinTempDevC, row.respRateBpm, row.steps, row.activeKcalEst, row.avgSdnn,
                             row.skinTempC, row.sleepHrOnly, row.energyCoverageSeconds])
        return db.changesCount > 0
    }

    private static func upsertImportedHealthWorkout(
        _ db: Database,
        _ row: ImportedHealthWorkoutWrite,
        id: String
    ) throws -> Bool {
        if !Self.isWearerLoggedWorkoutSource(row.source) {
            if try Self.isWorkoutSuppressedByDismissal(db, deviceId: id, startTs: row.startTs, endTs: row.endTs) {
                return false
            }
            if let existingSource = try String.fetchOne(
                db,
                sql: "SELECT source FROM workout WHERE deviceId = ? AND startTs = ? AND sport = ?",
                arguments: [id, row.startTs, row.sport]
            ), Self.isWearerLoggedWorkoutSource(existingSource) {
                return false
            }
        }
        try db.execute(sql: """
            INSERT INTO workout (deviceId, startTs, endTs, sport, source, durationS, energyKcal,
                avgHr, maxHr, strain, distanceM, zonesJSON, notes, routePolyline, steps)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(deviceId, startTs, sport) DO UPDATE SET endTs = excluded.endTs, source = excluded.source,
                durationS = excluded.durationS, energyKcal = excluded.energyKcal, avgHr = excluded.avgHr,
                maxHr = excluded.maxHr, strain = excluded.strain, distanceM = excluded.distanceM,
                zonesJSON = excluded.zonesJSON, notes = excluded.notes, routePolyline = excluded.routePolyline, steps = excluded.steps
            WHERE (workout.endTs, workout.source, workout.durationS, workout.energyKcal, workout.avgHr, workout.maxHr,
                   workout.strain, workout.distanceM, workout.zonesJSON, workout.notes, workout.routePolyline, workout.steps)
               IS NOT (excluded.endTs, excluded.source, excluded.durationS, excluded.energyKcal, excluded.avgHr, excluded.maxHr,
                       excluded.strain, excluded.distanceM, excluded.zonesJSON, excluded.notes, excluded.routePolyline, excluded.steps)
            """, arguments: [id, row.startTs, row.endTs, row.sport, row.source, row.durationS, row.energyKcal,
                             row.avgHr, row.maxHr, row.strain, row.distanceM, row.zonesJSON, row.notes,
                             row.routePolyline, row.steps])
        guard db.changesCount > 0 else { return false }
        try db.execute(sql: """
            UPDATE activitySuggestionAnswer SET workoutDeviceId = NULL
            WHERE workoutDeviceId = ? AND workoutStartTs = ? AND workoutSport = ?
            """, arguments: [id, row.startTs, row.sport])
        return true
    }

    package enum SleepSessionTrackColumn: Sendable {
        case editedStages
        case motion
        case sleepState
    }

    /// Updates a single JSON track column on `(deviceId, startTs)` and stamps `analysisInputRevision` iff the stored
    /// value actually changed.
    package func updateSleepSessionTrackTransaction(
        deviceId: String,
        startTs: Int,
        track: SleepSessionTrackColumn,
        value: String?
    ) async throws -> (matched: Bool, changed: Bool) {
        let (column, predicate): (String, String) = switch track {
        case .editedStages: ("stagesJSON", "AND userEdited = 1")
        case .motion: ("motionJSON", "")
        case .sleepState: ("sleepStateJSON", "")
        }
        return try syncWrite { db in
            guard let row = try Row.fetchOne(db, sql: """
                SELECT \(column) AS previous, MIN(startTs, COALESCE(startTsAdjusted, startTs)) AS fromTs, endTs
                FROM sleepSession WHERE deviceId = ? AND startTs = ? \(predicate)
                """, arguments: [deviceId, startTs]) else {
                return (matched: false, changed: false)
            }
            let previous: String? = row["previous"]
            guard previous != value else { return (matched: true, changed: false) }
            try db.execute(
                sql: "UPDATE sleepSession SET \(column) = ? WHERE deviceId = ? AND startTs = ?",
                arguments: [value, deviceId, startTs]
            )
            let fromTs: Int = row["fromTs"]
            let endTs: Int = row["endTs"]
            let buckets = stride(from: fromTs - fromTs % 86_400, through: endTs - endTs % 86_400, by: 86_400)
            try Self.markAnalysisInputsChanged(db, deviceId: deviceId, timestamps: buckets)
            return (matched: true, changed: true)
        }
    }

    package nonisolated func runningWorkoutSnapshot() async throws -> (startTs: Int, payloadJSON: String)? {
        try await asyncRead { db in try Self.runningWorkout(db) }
    }

    package func saveRunningWorkoutTransaction(startTs: Int, payloadJSON: String) async throws {
        try syncWrite { db in try Self.saveRunningWorkout(db, startTs: startTs, payloadJSON: payloadJSON) }
    }

    package func mutateRunningWorkoutTransaction(
        _ transform: @Sendable ((startTs: Int, payloadJSON: String)?) throws -> (startTs: Int, payloadJSON: String)
    ) async throws {
        try syncWrite { db in
            let current = try Self.runningWorkout(db)
            let updated = try transform(current)
            try Self.saveRunningWorkout(db, startTs: updated.startTs, payloadJSON: updated.payloadJSON)
        }
    }

    @discardableResult
    package func discardRunningWorkoutTransaction() async throws -> Bool {
        try syncWrite { db in try Self.endRunningWorkout(db) }
    }

    package struct FinishedRunningWorkoutCommit: Sendable {
        package let row: WorkoutRow
        package let owner: String
        package let payloadJSON: String
        package let routePolyline: String?
        package let energySource: WorkoutEnergySource?
        package let rating: Double?

        package init(
            row: WorkoutRow,
            owner: String,
            payloadJSON: String,
            routePolyline: String?,
            energySource: WorkoutEnergySource?,
            rating: Double?
        ) {
            self.row = row
            self.owner = owner
            self.payloadJSON = payloadJSON
            self.routePolyline = routePolyline
            self.energySource = energySource
            self.rating = rating
        }
    }

    /// Reads the currently running workout, runs `prepare` inside the same write transaction, and commits the finished
    /// workout row, recording payload, route polyline, energy provenance, optional rating, and running-workout teardown
    /// atomically (or rolls back completely if any validation or `SameStart` check throws).
    package func finishRunningWorkoutTransaction(
        _ prepare: @Sendable ((startTs: Int, payloadJSON: String)) throws -> FinishedRunningWorkoutCommit
    ) async throws -> WorkoutKey? {
        try syncWrite { db -> WorkoutKey? in
            guard let running = try Self.runningWorkout(db) else { return nil }
            let commit = try prepare(running)
            try Self.finishRunningWorkout(
                db, commit.row, deviceId: commit.owner, payloadJSON: commit.payloadJSON,
                routePolyline: commit.routePolyline, energySource: commit.energySource
            )
            let key = WorkoutKey(deviceId: commit.owner, startTs: commit.row.startTs, sport: commit.row.sport)
            if let rating = commit.rating {
                try Self.rate(db, key, rating, at: commit.row.endTs)
            }
            return key
        }
    }

    /// Saves or replaces a user-entered workout, its energy-source mark, optional rating, and `UndoCopies` snapshot in
    /// one atomic write transaction.
    package func saveTypedWorkoutTransaction(
        deviceId: String,
        start: Int,
        end: Int,
        sport: String,
        replacing old: WorkoutKey?,
        tap: UndoTap,
        energyKcal: Double?,
        avgHr: Int?,
        strainScaled: Double?,
        distanceM: Double?,
        notes: String?,
        rating: Double?,
        unrated: Bool,
        now: Int,
        namespacesForRegisteredWhoopIds: @Sendable ([String]) -> [String],
        validateAndResolveDuration: @Sendable (
            _ overlappingWorkouts: [(deviceId: String, row: WorkoutRow)],
            _ dismissedSpans: [(start: Int, end: Int)],
            _ priorRow: WorkoutRow?,
            _ priorRecordingJSON: String?
        ) throws -> Double
    ) async throws -> WorkoutKey {
        try syncWrite { db -> WorkoutKey in
            let registeredWhoops = try String.fetchAll(
                db, sql: "SELECT id FROM pairedDevice WHERE upper(brand) = 'WHOOP' ORDER BY addedAt, id"
            )
            let ids = namespacesForRegisteredWhoopIds(registeredWhoops)
            let deleted = try Row.fetchAll(
                db,
                sql: "SELECT startTs, endTs FROM dismissedWorkout WHERE startTs < ? AND endTs > ?",
                arguments: [end, start]
            ).map { (start: $0["startTs"] as Int, end: $0["endTs"] as Int) }
            let overlapping: [(deviceId: String, row: WorkoutRow)]
            if ids.isEmpty {
                overlapping = []
            } else {
                overlapping = try Row.fetchAll(
                    db,
                    sql: """
                    SELECT deviceId, startTs, endTs, sport, source FROM workout WHERE startTs < ? AND endTs > ?
                        AND deviceId IN (\(Array(repeating: "?", count: ids.count).joined(separator: ",")))
                    """,
                    arguments: [end, start] + StatementArguments(ids)
                ).map { r in
                    (
                        deviceId: r["deviceId"] as String,
                        row: WorkoutRow(
                            startTs: r["startTs"], endTs: r["endTs"], sport: r["sport"], source: r["source"],
                            durationS: nil, energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil,
                            distanceM: nil, zonesJSON: nil, notes: nil, steps: nil
                        )
                    )
                }
            }
            let before = try old.flatMap { try Self.workout(db, for: $0) }
            let priorRecording = try old.flatMap { try Self.workoutRecording(db, for: $0) }
            let durationS = try validateAndResolveDuration(overlapping, deleted, before, priorRecording)
            let row = WorkoutRow(
                startTs: start, endTs: end, sport: sport, source: "manual",
                durationS: durationS,
                energyKcal: energyKcal ?? before?.energyKcal,
                avgHr: avgHr ?? before?.avgHr,
                maxHr: before?.maxHr,
                strain: strainScaled ?? before?.strain,
                distanceM: distanceM ?? before?.distanceM,
                zonesJSON: before?.zonesJSON,
                notes: notes ?? before?.notes,
                steps: before?.steps
            )
            let key = WorkoutKey(deviceId: deviceId, startTs: row.startTs, sport: row.sport)
            let touched = [key] + (old.map { $0 == key ? [] : [$0] } ?? [])
            try UndoCopies.change(db, tap, touched.flatMap(Self.undoRows(of:))) {
                try Self.saveWorkout(db, row, deviceId: deviceId, replacing: old)
                if let given = energyKcal, given != before?.energyKcal {
                    try Self.markWorkoutEnergy(db, .entered, for: key, at: now)
                }
                if rating != nil || unrated {
                    try Self.rate(db, key, rating, at: now)
                }
            }
            return key
        }
    }

    /// Deletes a workout with idempotent action-ID receipt tracking, revision compare-and-swap, and `UndoCopies`
    /// snapshot in one atomic write transaction. Returns `nil` when `key` is already gone and no matching receipt exists.
    package func deleteWorkoutWithReceiptTransaction(
        key: WorkoutKey,
        receiptSlotKey: String,
        revisionHostKey: String,
        tap: UndoTap,
        checkExistingReceipt: @Sendable (String) throws -> (tap: UndoTap, revision: UInt64),
        verifyAndAdvanceRevision: @Sendable (String?) throws -> (committedRevision: UInt64, encodedReceipt: String)
    ) async throws -> (tap: UndoTap, revision: UInt64, replayed: Bool)? {
        try Task.checkCancellation()
        return try syncWrite { db in
            try Task.checkCancellation()
            if let existing = try Self.get(db: db, key: receiptSlotKey) {
                let replay = try checkExistingReceipt(existing)
                return (tap: replay.tap, revision: replay.revision, replayed: true)
            }
            let next = try verifyAndAdvanceRevision(try Self.get(db: db, key: revisionHostKey))
            guard try Self.deleteWorkout(db, key, tap) else { return nil }
            try Self.set(db: db, key: receiptSlotKey, value: next.encodedReceipt)
            try Self.set(db: db, key: revisionHostKey, value: String(next.committedRevision))
            try Task.checkCancellation()
            return (tap: tap, revision: next.committedRevision, replayed: false)
        }
    }

    /// Rates or unrates a stored workout inside `UndoCopies.change` in one write transaction. Returns `false` if the
    /// workout no longer exists.
    package func rateStoredWorkoutTransaction(
        key: WorkoutKey,
        rating: Double?,
        at now: Int,
        tap: UndoTap
    ) async throws -> Bool {
        try syncWrite { db in
            guard try Self.workout(db, for: key) != nil else { return false }
            try UndoCopies.change(db, tap, Self.undoRows(of: key)) {
                try Self.rate(db, key, rating, at: now)
            }
            return true
        }
    }

    // MARK: DailyAnalysis Score, Sidecar & Rebuild Publication Transactions

    package func clearRebuildDayPublications(cursorPrefix: String) async throws {
        try syncWrite { db in
            try db.execute(sql: "DELETE FROM cursors WHERE name GLOB ?", arguments: ["\(cursorPrefix)*"])
        }
    }

    /// Atomically deletes dirty `dayScanFingerprint` rows and invalidated day-publication cursors, recomputes verified
    /// contiguous rebuild days in the same transaction, and records `rebuildDaysCursor`.
    package func invalidateDirtyRebuildDaysTransaction(
        computedId: String,
        dirtyDays: Set<String>,
        invalidatedCursorNames: [String],
        dayPublishedCursorPrefix: String,
        target: Int,
        today: String,
        maxDays: Int,
        oldestCandidate: String,
        dayAtOffset: @Sendable (Int) -> String,
        decodePublication: @Sendable (Int) -> (recipe: Int, kindRaw: Int, inputRevision: Int)?,
        rebuildDaysCursor: String,
        rebuiltPositionForCount: @Sendable (Int) -> Int
    ) async throws {
        try syncWrite { db in
            for day in dirtyDays {
                try db.execute(
                    sql: "DELETE FROM dayScanFingerprint WHERE deviceId = ? AND day = ?",
                    arguments: [computedId, day]
                )
            }
            for name in invalidatedCursorNames {
                try db.execute(sql: "DELETE FROM cursors WHERE name = ?", arguments: [name])
            }
            let verified = try Self.verifiedContiguousRebuildDaysInDB(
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
            try db.execute(
                sql: """
                    INSERT INTO cursors (name, value) VALUES (?, ?)
                    ON CONFLICT(name) DO UPDATE SET value = excluded.value
                    """,
                arguments: [rebuildDaysCursor, rebuiltPositionForCount(verified)]
            )
        }
    }

    /// Atomically recomputes verified contiguous rebuild days and writes `rebuildDaysCursor` in one write transaction.
    package func recordVerifiedRebuildDaysTransaction(
        computedId: String,
        dayPublishedCursorPrefix: String,
        target: Int,
        today: String,
        maxDays: Int,
        oldestCandidate: String,
        dayAtOffset: @Sendable (Int) -> String,
        decodePublication: @Sendable (Int) -> (recipe: Int, kindRaw: Int, inputRevision: Int)?,
        rebuildDaysCursor: String,
        rebuiltPositionForCount: @Sendable (Int) -> Int
    ) async throws -> Int {
        try syncWrite { db in
            let count = try Self.verifiedContiguousRebuildDaysInDB(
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
            try db.execute(
                sql: """
                    INSERT INTO cursors (name, value) VALUES (?, ?)
                    ON CONFLICT(name) DO UPDATE SET value = excluded.value
                    """,
                arguments: [rebuildDaysCursor, rebuiltPositionForCount(count)]
            )
            return count
        }
    }

    package struct RebuildDayPublicationCommit: Sendable {
        package let dayPublishedCursorPrefix: String
        package let cursorKey: String
        package let cursorValue: Int
        package let target: Int
        package let today: String
        package let maxDays: Int
        package let oldestCandidate: String
        package let dayAtOffset: @Sendable (Int) -> String
        package let decodePublication: @Sendable (Int) -> (recipe: Int, kindRaw: Int, inputRevision: Int)?
        package let rebuildDaysCursor: String
        package let rebuiltPositionForCount: @Sendable (Int) -> Int

        package init(
            dayPublishedCursorPrefix: String,
            cursorKey: String,
            cursorValue: Int,
            target: Int,
            today: String,
            maxDays: Int,
            oldestCandidate: String,
            dayAtOffset: @escaping @Sendable (Int) -> String,
            decodePublication: @escaping @Sendable (Int) -> (recipe: Int, kindRaw: Int, inputRevision: Int)?,
            rebuildDaysCursor: String,
            rebuiltPositionForCount: @escaping @Sendable (Int) -> Int
        ) {
            self.dayPublishedCursorPrefix = dayPublishedCursorPrefix
            self.cursorKey = cursorKey
            self.cursorValue = cursorValue
            self.target = target
            self.today = today
            self.maxDays = maxDays
            self.oldestCandidate = oldestCandidate
            self.dayAtOffset = dayAtOffset
            self.decodePublication = decodePublication
            self.rebuildDaysCursor = rebuildDaysCursor
            self.rebuiltPositionForCount = rebuiltPositionForCount
        }
    }

    /// Commits one scored/kept/evicted day (`dailyMetric`, `metricSeries`, `scoreInputProvenance`, optional vitals
    /// shadow keys, `dayScanFingerprint`, and optional rebuild day-publication cursor) atomically in one write
    /// transaction. Rolls back every table on failure and holds back the day untouched if `isNightBroughtBack` fires.
    package func persistScoredDayTransaction(
        computedId: String,
        day: String,
        dayMetric: DailyMetric?,
        deleteStaleFoldedDaily: Bool,
        clearNightMetricsAndProvenance: Bool,
        replaceMetricKeys: [String],
        dayPoints: [MetricPoint],
        dayProvenance: [ScoreInputProvenanceRow],
        vitalsShadowWrite: (owner: String, clearKeys: [String], points: [MetricPoint])?,
        deleteFingerprint: Bool,
        fingerprintToWrite: DayScanFingerprint?,
        isScannedFingerprint: Bool,
        checkHeldBack: Bool,
        isNightBroughtBack: @Sendable (SleepUndoReadContext) throws -> Bool,
        rebuildPublication: RebuildDayPublicationCommit?
    ) async throws -> (heldBack: Bool, committedScanFp: Bool) {
        try syncWrite { db -> (heldBack: Bool, committedScanFp: Bool) in
            if checkHeldBack, try isNightBroughtBack(SleepUndoReadContext(db: db)) {
                return (true, false)
            }

            if let dayMetric {
                _ = try Self.upsertDailyMetrics([dayMetric], deviceId: computedId, in: db)
            } else if deleteStaleFoldedDaily {
                try db.execute(
                    sql: "DELETE FROM dailyMetric WHERE deviceId = ? AND day = ?",
                    arguments: [computedId, day]
                )
            }

            if clearNightMetricsAndProvenance {
                try Self.deleteMetricSeriesKeysForDay(replaceMetricKeys, deviceId: computedId, day: day, in: db)
                try db.execute(
                    sql: """
                        DELETE FROM scoreInputProvenance
                        WHERE deviceId = ? AND day = ? AND key != 'vo2max_est'
                        """,
                    arguments: [computedId, day]
                )
            }

            if !dayPoints.isEmpty {
                _ = try Self.upsertMetricSeries(dayPoints, deviceId: computedId, in: db)
            }

            for row in dayProvenance {
                try db.execute(
                    sql: """
                        INSERT INTO scoreInputProvenance (deviceId, day, key, sourceId)
                        VALUES (?, ?, ?, ?)
                        ON CONFLICT(deviceId, day, key) DO UPDATE SET sourceId = excluded.sourceId
                        """,
                    arguments: [computedId, row.day, row.key, row.sourceId]
                )
            }

            if let vitalsShadowWrite {
                try Self.deleteMetricSeriesKeysForDay(
                    vitalsShadowWrite.clearKeys,
                    deviceId: vitalsShadowWrite.owner,
                    day: day,
                    in: db
                )
                if !vitalsShadowWrite.points.isEmpty {
                    _ = try Self.upsertMetricSeries(vitalsShadowWrite.points, deviceId: vitalsShadowWrite.owner, in: db)
                }
            }

            if deleteFingerprint {
                try db.execute(
                    sql: "DELETE FROM dayScanFingerprint WHERE deviceId = ? AND day = ?",
                    arguments: [computedId, day]
                )
            } else if let r = fingerprintToWrite {
                try db.execute(sql: """
                    INSERT INTO dayScanFingerprint (deviceId, day, ownerId, hrCount, hrMaxTs, nightlySkinC,
                                                    traitSleepConsistency, traitNeedHoursTenths, traitMidsleepMin,
                                                    inputRevision, deviceRevision, scoringVersion, semanticSignature)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, day) DO UPDATE SET
                        ownerId = excluded.ownerId,
                        hrCount = excluded.hrCount,
                        hrMaxTs = excluded.hrMaxTs,
                        nightlySkinC = excluded.nightlySkinC,
                        traitSleepConsistency = excluded.traitSleepConsistency,
                        traitNeedHoursTenths = excluded.traitNeedHoursTenths,
                        traitMidsleepMin = excluded.traitMidsleepMin,
                        inputRevision = excluded.inputRevision,
                        deviceRevision = excluded.deviceRevision,
                        scoringVersion = excluded.scoringVersion,
                        semanticSignature = excluded.semanticSignature
                    """, arguments: [computedId, r.day, r.ownerId, r.hrCount, r.hrMaxTs, r.nightlySkinC,
                                     r.traits?.consistencyHundredths, r.traits?.needHoursTenths,
                                     r.traits?.midsleepMinutes, r.inputRevision, r.deviceRevision,
                                     r.scoringVersion, r.semanticSignature])
            }

            if let pub = rebuildPublication {
                try db.execute(
                    sql: """
                        INSERT INTO cursors (name, value) VALUES (?, ?)
                        ON CONFLICT(name) DO UPDATE SET value = excluded.value
                        """,
                    arguments: [pub.cursorKey, pub.cursorValue]
                )
                let contiguousDone = try Self.verifiedContiguousRebuildDaysInDB(
                    db,
                    dayPublishedCursorPrefix: pub.dayPublishedCursorPrefix,
                    computedId: computedId,
                    target: pub.target,
                    today: pub.today,
                    maxDays: pub.maxDays,
                    oldestCandidate: pub.oldestCandidate,
                    dayAtOffset: pub.dayAtOffset,
                    decodePublication: pub.decodePublication
                )
                try db.execute(
                    sql: """
                        INSERT INTO cursors (name, value) VALUES (?, ?)
                        ON CONFLICT(name) DO UPDATE SET value = excluded.value
                        """,
                    arguments: [pub.rebuildDaysCursor, pub.rebuiltPositionForCount(contiguousDone)]
                )
            }

            return (false, isScannedFingerprint)
        }
    }

    private static func deleteMetricSeriesKeysForDay(
        _ keys: [String],
        deviceId: String,
        day: String,
        in db: Database
    ) throws {
        guard !keys.isEmpty else { return }
        let placeholders = Array(repeating: "?", count: keys.count).joined(separator: ",")
        var arguments: [DatabaseValueConvertible?] = [deviceId, day]
        arguments.append(contentsOf: keys)
        try db.execute(
            sql: "DELETE FROM metricSeries WHERE deviceId = ? AND day = ? AND key IN (\(placeholders))",
            arguments: StatementArguments(arguments)
        )
    }

    /// Persists capped RLE sleep epoch sidecars and their index in `coreHostState` in one atomic write transaction.
    package func persistSleepEpochSidecarsTransaction(
        computedId: String,
        updates: [Int: String],
        maxCount: Int
    ) async throws {
        guard !updates.isEmpty else { return }
        try syncWrite { db in
            let indexKey = "sleep.epochs.index.v1"
            let existing = try Self.get(db: db, key: indexKey)
            var keys: [String]
            if let existing, let indexed = try? JSONDecoder().decode([String].self, from: Data(existing.utf8)) {
                keys = indexed
            } else {
                keys = try db.tableExists("coreHostState")
                    ? String.fetchAll(db, sql: "SELECT key FROM coreHostState WHERE key GLOB 'sleep.epochs.v1:*'")
                    : []
            }
            for (start, json) in updates {
                let key = "sleep.epochs.v1:\(computedId):\(start)"
                try Self.set(db: db, key: key, value: json)
                keys.append(key)
            }
            let sorted = Set(keys).compactMap { key -> (key: String, start: Int)? in
                guard key.hasPrefix("sleep.epochs.v1:"),
                      let last = key.split(separator: ":").last, let start = Int(last) else { return nil }
                return (key, start)
            }.sorted { a, b in
                a.start == b.start ? a.key < b.key : a.start > b.start
            }.map(\.key)
            let cap = max(0, maxCount)
            for key in sorted.dropFirst(cap) { _ = try Self.delete(db: db, key: key) }
            let data = try JSONEncoder().encode(Array(sorted.prefix(cap)))
            try Self.set(db: db, key: indexKey, value: String(decoding: data, as: UTF8.self))
        }
    }

    static func verifiedContiguousRebuildDaysInDB(
        _ db: Database,
        dayPublishedCursorPrefix: String,
        computedId: String,
        target: Int,
        today: String,
        maxDays: Int,
        oldestCandidate: String,
        dayAtOffset: (Int) -> String,
        decodePublication: (Int) -> (recipe: Int, kindRaw: Int, inputRevision: Int)?
    ) throws -> Int {
        guard maxDays > 0 else { return 0 }
        let prefix = "\(dayPublishedCursorPrefix)\(computedId):"
        let cursorRows = try Row.fetchAll(
            db,
            sql: "SELECT name, value FROM cursors WHERE name >= ? AND name < ?",
            arguments: [prefix, prefix + "\u{FFFF}"]
        )
        guard !cursorRows.isEmpty else { return 0 }
        var publishedByDay: [String: (kindRaw: Int, inputRevision: Int)] = [:]
        publishedByDay.reserveCapacity(cursorRows.count)
        for row in cursorRows {
            let name: String = row["name"]
            let val: Int = row["value"]
            guard name.hasPrefix(prefix),
                  let decoded = decodePublication(val),
                  decoded.recipe == target else { continue }
            let day = String(name.dropFirst(prefix.count))
            publishedByDay[day] = (decoded.kindRaw, decoded.inputRevision)
        }
        guard !publishedByDay.isEmpty else { return 0 }

        let metricDays = try String.fetchSet(
            db,
            sql: "SELECT day FROM dailyMetric WHERE deviceId = ? AND day >= ? AND day <= ?",
            arguments: [computedId, oldestCandidate, today]
        )
        let recipeTag = "|recipe=\(target)|"
        let fingerprintDays = try String.fetchSet(
            db,
            sql: """
                SELECT day FROM dayScanFingerprint
                WHERE deviceId = ? AND day >= ? AND day <= ?
                  AND instr(COALESCE(semanticSignature, ''), ?) > 0
                """,
            arguments: [computedId, oldestCandidate, today, recipeTag]
        )
        let provenanceDays = try String.fetchSet(
            db,
            sql: """
                SELECT DISTINCT day FROM scoreInputProvenance
                WHERE deviceId = ? AND day >= ? AND day <= ? AND key = 'recovery'
                """,
            arguments: [computedId, oldestCandidate, today]
        )

        var contiguous = 0
        for offset in 0..<maxDays {
            let day = dayAtOffset(offset)
            guard let pub = publishedByDay[day] else { break }
            let verified: Bool
            switch pub.kindRaw {
            case 1: // scoredOrKept
                verified = metricDays.contains(day) && fingerprintDays.contains(day)
            case 3: // foldedImport
                verified = metricDays.contains(day) && provenanceDays.contains(day)
            case 2: // skippedNoRow
                verified = true
            default:
                verified = false
            }
            guard verified else { break }
            contiguous += 1
        }
        return contiguous
    }
}
