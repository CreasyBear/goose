import Foundation
import GRDB

/// `goose_biohack.sqlite` schema v1–v7, v1–v5 byte-for-byte the DDL of Android `SqliteBiohackStore.OpenHelper` and
/// `DoseCaptureLedger.create` (R6 §1.2), migrated on `PRAGMA user_version` exactly as `SQLiteOpenHelper` does. No
/// `GRDB.DatabaseMigrator`: its `grdb_migrations` table would break the Android <-> iOS file round trip. Unknown tables
/// (Android's `android_metadata`) are never touched.
public enum BiohackSchema {
    public static let version = 7
    public static let defaultDatabaseName = "goose_biohack.sqlite"

    static let tableStack = "stack_items"
    static let tableDoses = "dose_logs"
    static let tableTrials = "trials"
    static let tableEvidence = "evidence_ledger"
    static let tableMetabolic = "metabolic_logs"
    static let tableSailing = "sailing_sessions"
    static let tableBiomarkers = "biomarker_panels"
    static let tableCustomCompounds = "pk_custom_compounds"
    static let tableCompoundOverrides = "pk_compound_overrides"
    static let tableDoseSchedules = "pk_dose_schedules"
    static let tableScheduleSteps = "pk_schedule_steps"
    static let tableDoseNotes = "pk_dose_notes"
    static let tableFoodSuppressions = "pk_food_suppressions"
    static let tablePresets = "pk_presets"
    static let tableInventory = "pk_inventory"
    static let tableRecovery = "pk_intake_recovery"
    static let tableCaptures = "pk_dose_captures"
    static let tableTwinState = "goose_twin_state"
    static let tableStackRecipes = "pk_stack_recipes"
    static let tablePrograms = "pk_programs"
    static let tableInventoryLots = "pk_inventory_lots"
    static let tableCustomBehaviours = "pk_custom_behaviours"
    static let tableUndo = "pk_undo"

    /// Where what the user entered is (`NoopBakArchive.hasEntries`). The others are what Goose keeps for itself: what it worked out, what can
    /// be undone, which meals give no dose, and what a dose took from its vial. A dose that a meal gave has a capture too, and one stays
    /// after its dose was deleted. A dose that the user logged is counted by its own row.
    static let tablesOfTheUser = [
        tableDoses, tableDoseNotes, tableStack, tableStackRecipes, tableDoseSchedules, tablePrograms, tablePresets, tableInventory,
        tableInventoryLots, tableCustomCompounds, tableCompoundOverrides, tableTrials, tableEvidence, tableMetabolic, tableSailing,
        tableBiomarkers, tableCustomBehaviours,
    ]

    /// Opens (creating or upgrading) the schema, then runs the `onOpen` side effects.
    ///
    /// An upgrade is one transaction, whatever version it starts from. It takes the journal's write lock first, then asks
    /// `keepCopy` to keep the file as it is, then changes it. So nothing can be saved between the copy and the upgrade, the
    /// app and the widget cannot both do it, and a crash or a full disk anywhere in it leaves the journal as it was.
    ///
    /// Returns how many dose rows have no v6 index columns. Every writer sets `compound_id`, and the backfills set it on
    /// every row whose payload decodes, so a row without one is a dose the site-rotation and adherence indexes cannot
    /// see. Counted on each open rather than once at the upgrade, so the number does not vanish with that launch.
    @discardableResult
    static func migrate(_ db: Database, zone: PkZone, countUnindexedDoses: Bool = true,
                        keepCopy: (_ version: Int) throws -> Void = { _ in }) throws -> Int {
        let found = try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0
        if found > version { throw BiohackStoreError.unsupportedSchemaVersion(found: found, supported: version) }
        if found < version { try upgrade(db, zone: zone, keepCopy: keepCopy) }
        // `onOpen` on every writable open. A dose from before doses kept their time zone stays as it is: the phone can be anywhere now, and
        // its zone in that dose would be read as the user's from then on (`DoseEvent.timeZoneNotRecordedText`).
        try ensureTwinStateTable(db)
        guard countUnindexedDoses else { return 0 }
        return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(tableDoses) WHERE compound_id IS NULL") ?? 0
    }

    /// Every step from the version found to this one, under one `BEGIN IMMEDIATE`. The version is read again inside the write
    /// lock: another process (the widget) that opened the same file first may already have done all of it.
    static func upgrade(_ db: Database, zone: PkZone, keepCopy: (_ version: Int) throws -> Void) throws {
        try db.inTransaction(.immediate) {
            let found = try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0
            if found > version { throw BiohackStoreError.unsupportedSchemaVersion(found: found, supported: version) }
            if found == version { return .commit }
            if found == 0 {
                try onCreate(db, zone: zone)
            } else {
                try keepCopy(found)
                if found < 2 { try upgradeV1ToV2(db) }
                if found < 3 { try upgradeV2ToV3(db) }
                if found < 4 { try createV4PkTablesAndIndexes(db) }
                if found < 5 { try createV5CaptureLedger(db) }
                if found < 6 { try upgradeV5ToV6(db) }
                try upgradeV6ToV7(db, zone: zone)
            }
            try db.execute(sql: "PRAGMA user_version = \(version)")
            return .commit
        }
    }

    static func onCreate(_ db: Database, zone: PkZone) throws {
        try db.execute(sql: "CREATE TABLE \(tableStack) (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        try db.execute(sql:
            "CREATE TABLE \(tableDoses) (" +
            "id TEXT PRIMARY KEY, " +
            "takenAt INTEGER NOT NULL, " +
            "payload TEXT NOT NULL, " +
            "dose_amount REAL, " +
            "dose_unit TEXT NOT NULL DEFAULT 'MG', " +
            "route TEXT NOT NULL DEFAULT 'ORAL', " +
            "formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', " +
            "fed_state TEXT NOT NULL DEFAULT 'AUTO', " +
            "schedule_id TEXT, " +
            "dose_unknown INTEGER NOT NULL DEFAULT 0, " +
            "note TEXT NOT NULL DEFAULT '', " +
            "override_half_life_hours REAL, " +
            "source_kind TEXT NOT NULL DEFAULT 'MANUAL', " +
            "external_ref_id TEXT, " +
            "user_modified INTEGER NOT NULL DEFAULT 0" +
            ")")
        try db.execute(sql: "CREATE INDEX idx_doses_takenAt ON \(tableDoses)(takenAt)")
        try db.execute(sql: "CREATE TABLE \(tableTrials) (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE \(tableEvidence) (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE \(tableMetabolic) (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE \(tableSailing) (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE \(tableBiomarkers) (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
        try createV2PkTablesAndIndexes(db)
        try createV3PkTablesAndIndexes(db)
        try createV4PkTablesAndIndexes(db)
        try createV5CaptureLedger(db)
        try upgradeV5ToV6(db)
        try upgradeV6ToV7(db, zone: zone)
    }

    static func tableColumns(_ db: Database, _ table: String) throws -> Set<String> {
        var cols: Set<String> = []
        for row in try Row.fetchAll(db, sql: "PRAGMA table_info(\(table))") {
            if let name = SqlCell.text(row, 1) { cols.insert(name.lowercasedUS) }
        }
        return cols
    }

    /// `PRAGMA table_info(dose_logs)` names, lower-cased (Kotlin `lowercase(Locale.US)`).
    private static func doseColumns(_ db: Database) throws -> Set<String> {
        Set(try Row.fetchAll(db, sql: "PRAGMA table_info(\(tableDoses))").map { (SqlCell.text($0, 1) ?? "").lowercasedUS })
    }

    /// `id, payload` of every dose row, read before any update (Kotlin collects first, then writes).
    private static func dosePayloads(_ db: Database) throws -> [(String, String)] {
        try Row.fetchAll(db, sql: "SELECT id, payload FROM \(tableDoses)").map { (SqlCell.text($0, 0) ?? "", SqlCell.text($0, 1) ?? "") }
    }

    static func upgradeV1ToV2(_ db: Database) throws {
        let existing = try doseColumns(db)
        let additive: [(String, String)] = [
            ("dose_amount", "REAL"),
            ("dose_unit", "TEXT NOT NULL DEFAULT 'MG'"),
            ("route", "TEXT NOT NULL DEFAULT 'ORAL'"),
            ("formulation", "TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE'"),
            ("fed_state", "TEXT NOT NULL DEFAULT 'AUTO'"),
            ("schedule_id", "TEXT"),
            ("dose_unknown", "INTEGER NOT NULL DEFAULT 0"),
            ("note", "TEXT NOT NULL DEFAULT ''"),
            ("override_half_life_hours", "REAL"),
        ]
        for (name, def) in additive where !existing.contains(name) {
            try db.execute(sql: "ALTER TABLE \(tableDoses) ADD COLUMN \(name) \(def)")
        }
        // Backfill the additive columns from each v1 JSON payload; rows that do not decode are skipped, as on Android.
        for (rowId, payload) in try dosePayloads(db) {
            guard let d = try? BiohackJsonCodec.decodeDose(payload) else { continue }
            try db.execute(sql: """
                UPDATE \(tableDoses) SET dose_amount = ?, dose_unit = ?, route = ?, formulation = ?, fed_state = ?, schedule_id = ?, \
                dose_unknown = ?, note = ?, override_half_life_hours = ? WHERE id = ?
                """, arguments: [d.doseAmount, d.doseUnit.rawValue, d.route.rawValue, d.formulation.rawValue, d.fedState.rawValue,
                                 d.scheduleId, d.doseUnknown ? 1 : 0, d.note, d.overrideHalfLifeHours, rowId])
        }
        try createV2PkTablesAndIndexes(db)
    }

    static func createV2PkTablesAndIndexes(_ db: Database) throws {
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_doses_schedule_takenAt ON \(tableDoses)(schedule_id, takenAt)")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableCustomCompounds) (" +
            "id TEXT PRIMARY KEY, " +
            "name TEXT NOT NULL, " +
            "category TEXT NOT NULL, " +
            "unit_family TEXT NOT NULL, " +
            "payload TEXT NOT NULL" +
            ")")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableCompoundOverrides) (" +
            "compound_id TEXT PRIMARY KEY, " +
            "override_half_life_hours REAL NOT NULL, " +
            "note TEXT NOT NULL DEFAULT '', " +
            "updated_at INTEGER NOT NULL DEFAULT 0" +
            ")")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableDoseSchedules) (" +
            "id TEXT PRIMARY KEY, " +
            "compound_id TEXT NOT NULL, " +
            "start_epoch_sec INTEGER NOT NULL, " +
            "active INTEGER NOT NULL, " +
            "route TEXT NOT NULL, " +
            "formulation TEXT NOT NULL, " +
            "note TEXT NOT NULL DEFAULT '', " +
            "payload TEXT NOT NULL" +
            ")")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableScheduleSteps) (" +
            "schedule_id TEXT NOT NULL, " +
            "step_index INTEGER NOT NULL, " +
            "dose_amount REAL NOT NULL, " +
            "dose_unit TEXT NOT NULL, " +
            "interval_hours REAL NOT NULL, " +
            "duration_days INTEGER NOT NULL, " +
            "label TEXT NOT NULL DEFAULT '', " +
            "PRIMARY KEY (schedule_id, step_index), " +
            "FOREIGN KEY (schedule_id) REFERENCES \(tableDoseSchedules)(id) ON DELETE CASCADE" +
            ")")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_pk_schedules_compound_active ON \(tableDoseSchedules)(compound_id, active)")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_pk_schedule_steps_schedule ON \(tableScheduleSteps)(schedule_id, step_index)")
    }

    static func upgradeV2ToV3(_ db: Database) throws {
        let existing = try doseColumns(db)
        let additive: [(String, String)] = [
            ("source_kind", "TEXT NOT NULL DEFAULT 'MANUAL'"),
            ("external_ref_id", "TEXT"),
            ("user_modified", "INTEGER NOT NULL DEFAULT 0"),
        ]
        for (name, def) in additive where !existing.contains(name) {
            try db.execute(sql: "ALTER TABLE \(tableDoses) ADD COLUMN \(name) \(def)")
        }
        for (rowId, payload) in try dosePayloads(db) {
            guard let d = try? BiohackJsonCodec.decodeDose(payload) else { continue }
            try db.execute(sql: "UPDATE \(tableDoses) SET source_kind = ?, external_ref_id = ?, user_modified = ? WHERE id = ?",
                           arguments: [d.sourceKind.rawValue, d.externalRefId, d.userModified ? 1 : 0, rowId])
        }
        try createV3PkTablesAndIndexes(db)
    }

    static func createV3PkTablesAndIndexes(_ db: Database) throws {
        try db.execute(sql: "CREATE UNIQUE INDEX IF NOT EXISTS idx_doses_external_ref ON \(tableDoses)(external_ref_id) WHERE external_ref_id IS NOT NULL")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableDoseNotes) (" +
            "id TEXT PRIMARY KEY, " +
            "dose_id TEXT NOT NULL, " +
            "recorded_at INTEGER NOT NULL, " +
            "mood TEXT, " +
            "intensity INTEGER, " +
            "tags_json TEXT NOT NULL DEFAULT '[]', " +
            "text TEXT NOT NULL DEFAULT '', " +
            "FOREIGN KEY (dose_id) REFERENCES \(tableDoses)(id) ON DELETE CASCADE" +
            ")")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_pk_dose_notes_dose_time ON \(tableDoseNotes)(dose_id, recorded_at)")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableFoodSuppressions) (" +
            "external_ref_id TEXT PRIMARY KEY, " +
            "reason TEXT NOT NULL, " +
            "suppressed_at INTEGER NOT NULL" +
            ")")
    }

    static func createV4PkTablesAndIndexes(_ db: Database) throws {
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tablePresets) (" +
            "id TEXT PRIMARY KEY, " +
            "compound_id TEXT NOT NULL, " +
            "label TEXT NOT NULL, " +
            "mode TEXT NOT NULL, " +
            "unit_strength_mg REAL, " +
            "vial_mg REAL, " +
            "diluent_ml REAL, " +
            "default_count_or_dose REAL NOT NULL, " +
            "unit TEXT NOT NULL DEFAULT 'MG', " +
            "created_at INTEGER NOT NULL DEFAULT 0" +
            ")")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_pk_presets_compound ON \(tablePresets)(compound_id, created_at)")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableInventory) (" +
            "compound_id TEXT PRIMARY KEY, " +
            "unit_label TEXT NOT NULL, " +
            "remaining_amount REAL NOT NULL, " +
            "low_threshold REAL NOT NULL DEFAULT 0.0, " +
            "updated_at INTEGER NOT NULL DEFAULT 0" +
            ")")
    }

    /// `DoseCaptureLedger.create`: plain `CREATE` (no `IF NOT EXISTS`), so it relies on running inside its version step.
    static func createV5CaptureLedger(_ db: Database) throws {
        try db.execute(sql: "CREATE TABLE \(tableRecovery) (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE \(tableCaptures) (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE INDEX idx_pk_capture_compound ON \(tableCaptures)(compound_id)")
    }

    static func upgradeV5ToV6(_ db: Database) throws {
        try createV2PkTablesAndIndexes(db)
        try createV3PkTablesAndIndexes(db)
        try createV4PkTablesAndIndexes(db)
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableRecovery) (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableCaptures) (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql:
            "CREATE INDEX IF NOT EXISTS idx_pk_capture_compound ON \(tableCaptures)(compound_id)")

        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableStackRecipes) (" +
            "id TEXT PRIMARY KEY, " +
            "name TEXT NOT NULL, " +
            "signature TEXT NOT NULL, " +
            "timing_label TEXT NOT NULL DEFAULT '', " +
            "default_hour_min INTEGER, " +
            "route_defaults_json TEXT NOT NULL DEFAULT '{}', " +
            "items_json TEXT NOT NULL, " +
            "active INTEGER NOT NULL DEFAULT 1, " +
            "pinned INTEGER NOT NULL DEFAULT 0, " +
            "created_at INTEGER NOT NULL DEFAULT 0, " +
            "updated_at INTEGER NOT NULL DEFAULT 0" +
            ")")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_stack_recipes_sig ON \(tableStackRecipes)(signature)")

        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tablePrograms) (" +
            "id TEXT PRIMARY KEY, " +
            "title TEXT NOT NULL, " +
            "program_kind TEXT NOT NULL, " +
            "stack_recipe_id TEXT, " +
            "trial_id TEXT, " +
            "start_day_iso TEXT NOT NULL, " +
            "end_day_iso TEXT, " +
            "cycle_on_days INTEGER, " +
            "cycle_off_days INTEGER, " +
            "timezone_id TEXT NOT NULL DEFAULT 'UTC', " +
            "active INTEGER NOT NULL DEFAULT 1, " +
            "payload TEXT NOT NULL, " +
            "created_at INTEGER NOT NULL DEFAULT 0, " +
            "updated_at INTEGER NOT NULL DEFAULT 0" +
            ")")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_pk_programs_active ON \(tablePrograms)(active, start_day_iso)")

        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableInventoryLots) (" +
            "id TEXT PRIMARY KEY, " +
            "compound_id TEXT NOT NULL, " +
            "preset_id TEXT, " +
            "label TEXT NOT NULL, " +
            "mode TEXT NOT NULL, " +
            "initial_amount REAL NOT NULL, " +
            "remaining_amount REAL NOT NULL, " +
            "low_threshold REAL NOT NULL DEFAULT 0.0, " +
            "unit_label TEXT NOT NULL, " +
            "vial_mg REAL, " +
            "diluent_ml REAL, " +
            "reconstituted_at_sec INTEGER, " +
            "expires_at_sec INTEGER, " +
            "is_active_draw INTEGER NOT NULL DEFAULT 1, " +
            "updated_at INTEGER NOT NULL DEFAULT 0" +
            ")")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_inv_lots_compound ON \(tableInventoryLots)(compound_id, is_active_draw)")

        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableCustomBehaviours) (" +
            "id TEXT PRIMARY KEY, " +
            "title TEXT NOT NULL, " +
            "prompt TEXT NOT NULL, " +
            "answer_kind TEXT NOT NULL DEFAULT 'TOGGLE', " +
            "linked_confounder TEXT, " +
            "active INTEGER NOT NULL DEFAULT 1, " +
            "payload TEXT NOT NULL, " +
            "created_at INTEGER NOT NULL DEFAULT 0, " +
            "updated_at INTEGER NOT NULL DEFAULT 0" +
            ")")

        try addMissing(db, tableDoses, [
            ("compound_id", "TEXT"),
            ("injection_site", "TEXT"),
            ("program_id", "TEXT"),
            ("lot_id", "TEXT"),
            ("preset_id", "TEXT"),
            ("stack_capture_id", "TEXT"),
            ("schedule_step_index", "INTEGER"),
            ("trial_id", "TEXT"),
        ])
        // A payload that does not decode keeps NULL columns and is counted by `migrate` (it was skipped at v2 and v3 too).
        for (rowId, payload) in try dosePayloads(db) {
            guard let d = try? BiohackJsonCodec.decodeDose(payload) else { continue }
            try db.execute(sql: """
                UPDATE \(tableDoses) SET
                    compound_id = COALESCE(compound_id, ?),
                    injection_site = COALESCE(injection_site, ?),
                    program_id = COALESCE(program_id, ?),
                    lot_id = COALESCE(lot_id, ?),
                    preset_id = COALESCE(preset_id, ?),
                    stack_capture_id = COALESCE(stack_capture_id, ?),
                    schedule_step_index = COALESCE(schedule_step_index, ?),
                    trial_id = COALESCE(trial_id, ?)
                WHERE id = ?
                """,
                arguments: [d.compoundId, d.injectionSite?.rawValue, d.programId, d.lotId, d.presetId,
                            d.stackCaptureId, d.scheduleStepIndex, d.trialId, rowId])
        }
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_doses_compound_takenAt ON \(tableDoses)(compound_id, takenAt)")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_doses_stack_capture ON \(tableDoses)(stack_capture_id) WHERE stack_capture_id IS NOT NULL")

        try addMissing(db, tableDoseSchedules, [
            ("program_id", "TEXT"),
            ("stack_recipe_id", "TEXT"),
            ("trial_id", "TEXT"),
            ("end_epoch_sec", "INTEGER"),
            ("cycle_on_days", "INTEGER"),
            ("cycle_off_days", "INTEGER"),
            ("cycle_anchor_day_iso", "TEXT"),
            ("step_advance_mode", "TEXT NOT NULL DEFAULT 'CALENDAR'"),
            ("rotate_injection_sites", "INTEGER NOT NULL DEFAULT 0"),
        ])

        try addMissing(db, tableScheduleSteps, [
            ("route", "TEXT"),
            ("formulation", "TEXT"),
            ("target_local_min", "INTEGER"),
            ("step_kind", "TEXT NOT NULL DEFAULT 'ACTIVE'"),
        ])

        try addMissing(db, tablePresets, [
            ("route", "TEXT"),
            ("formulation", "TEXT"),
            ("reconstituted_at_epoch_sec", "INTEGER"),
            ("expires_at_epoch_sec", "INTEGER"),
            ("concentration_mg_per_ml", "REAL"),
            ("active_vial_id", "TEXT"),
        ])

        try addMissing(db, tableCaptures, [
            ("lot_id", "TEXT"),
            ("stack_capture_id", "TEXT"),
            ("receipt_expires_at_sec", "INTEGER"),
        ])
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_pk_capture_stack ON \(tableCaptures)(stack_capture_id) WHERE stack_capture_id IS NOT NULL")
    }

    /// Undo, the dates of a vial, and names no two vials share. It adds one table and four columns, and changes a stored value
    /// in one table only: a vial's two dates, where they can be worked out from what is stored, and the name of a vial that
    /// Goose had named itself (`VialNames`). No dose, schedule, program or capture is read or written.
    static func upgradeV6ToV7(_ db: Database, zone: PkZone) throws {
        try addMissing(db, tableInventoryLots, [
            ("closed_at_sec", "INTEGER"),
            ("deleted_at_sec", "INTEGER"),
            ("last_day_iso", "TEXT"),
        ])
        try addMissing(db, tableCustomCompounds, [
            ("deleted_at_sec", "INTEGER"),
        ])
        // One row for each record a tap changed. `UndoLog` writes and reads it.
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableUndo) (" +
            "operation_id TEXT NOT NULL, " +
            "table_name TEXT NOT NULL, " +
            "row_id TEXT NOT NULL, " +
            "kind TEXT NOT NULL, " +
            "name TEXT NOT NULL, " +
            "counts_json TEXT NOT NULL DEFAULT '{}', " +
            "before_json TEXT, " +
            "after_json TEXT, " +
            "made_at_ms INTEGER NOT NULL, " +
            "ends_at_ms INTEGER NOT NULL, " +
            "PRIMARY KEY (operation_id, table_name, row_id)" +
            ")")
        try db.execute(sql: "CREATE INDEX IF NOT EXISTS idx_pk_undo_row ON \(tableUndo)(table_name, row_id)")
        try ensureTwinStateTable(db)
        try fillVialDates(db, zone: zone)
        try VialNames.settle(db)
    }

    private static func addMissing(_ db: Database, _ table: String, _ columns: [(String, String)]) throws {
        let existing = try tableColumns(db, table)
        for (name, def) in columns where !existing.contains(name.lowercasedUS) {
            try db.execute(sql: "ALTER TABLE \(table) ADD COLUMN \(name) \(def)")
        }
    }

    /// The two dates of a vial that are on record without being stored, for the vials that lack them: those saved before this
    /// version, and those in an older backup. A vial with neither on record keeps an empty field.
    static func fillVialDates(_ db: Database, zone: PkZone) throws {
        // Mixing the next vial of a compound is the one thing that has ever closed a vial, so that is when it was closed.
        try db.execute(sql: """
            UPDATE \(tableInventoryLots) SET closed_at_sec = (
                SELECT MIN(later.reconstituted_at_sec) FROM \(tableInventoryLots) AS later
                WHERE LOWER(later.compound_id) = LOWER(\(tableInventoryLots).compound_id)
                    AND later.reconstituted_at_sec > \(tableInventoryLots).reconstituted_at_sec)
            WHERE is_active_draw = 0 AND closed_at_sec IS NULL
            """)
        let undated = try Row.fetchAll(db, sql: "SELECT id, reconstituted_at_sec, expires_at_sec FROM \(tableInventoryLots) " +
                                       "WHERE expires_at_sec IS NOT NULL AND last_day_iso IS NULL")
        for row in undated {
            let mixed = SqlCell.isNull(row, 1) ? nil : SqlCell.int64(row, 1), expires = SqlCell.int64(row, 2), near = mixed ?? expires
            /// The dose nearest the mixing that has a clock, however many without one are nearer. A restore looks at every dose too.
            func nearest(_ condition: String, _ arguments: StatementArguments) throws -> [DoseEvent] {
                let rows = try Row.fetchCursor(db, sql: "SELECT payload FROM \(tableDoses) WHERE \(condition) ORDER BY ABS(takenAt - ?), id",
                                               arguments: arguments + [near])
                while let row = try rows.next() {
                    if let dose = SqliteBiohackStore.readDose(SqlCell.text(row, 0)), dose.clockOffsetSec != nil { return [dose] }
                }
                return []
            }
            let clock = InventoryLot.clockOfMixing(near, own: try nearest("lot_id = ?", [SqlCell.text(row, 0)]), others: try nearest("1", []), phone: zone)
            let lastDay = InventoryLot.lastDay(mixedAtEpochSec: mixed, expiresAtEpochSec: expires, zone: clock)
            try db.execute(sql: "UPDATE \(tableInventoryLots) SET last_day_iso = ? WHERE id = ?",
                           arguments: [lastDay.description, SqlCell.text(row, 0)])
        }
    }

    /// Unversioned: created on create and on every writable open.
    static func ensureTwinStateTable(_ db: Database) throws {
        try db.execute(sql:
            "CREATE TABLE IF NOT EXISTS \(tableTwinState) (" +
            "state_key TEXT PRIMARY KEY NOT NULL, " +
            "schema_version INTEGER NOT NULL DEFAULT 1, " +
            "payload_json TEXT NOT NULL, " +
            "updated_epoch_sec INTEGER NOT NULL" +
            ")")
    }
}

/// Android `Cursor` column reads: SQLite's own type coercions, never a trap on an unexpected storage class.
enum SqlCell {
    static func text(_ row: Row, _ i: Int) -> String? {
        switch (row[i] as DatabaseValue).storage {
        case .null: return nil
        case .string(let s): return s
        case .int64(let v): return String(v)
        case .double(let d): return OrgJson.javaDoubleToString(d)
        case .blob(let b): return String(decoding: b, as: UTF8.self)
        }
    }

    static func int64(_ row: Row, _ i: Int) -> Int64 {
        switch (row[i] as DatabaseValue).storage {
        case .null: return 0
        case .int64(let v): return v
        case .double(let d): return d.kotlinToLong
        case .string(let s): return Int64(s) ?? OrgJson.javaParseDouble(s)?.kotlinToLong ?? 0
        case .blob: return 0
        }
    }

    static func int(_ row: Row, _ i: Int) -> Int { Int(Int32(truncatingIfNeeded: int64(row, i))) }

    static func double(_ row: Row, _ i: Int) -> Double {
        switch (row[i] as DatabaseValue).storage {
        case .null, .blob: return 0.0
        case .int64(let v): return Double(v)
        case .double(let d): return d
        case .string(let s): return OrgJson.javaParseDouble(s) ?? 0.0
        }
    }

    static func isNull(_ row: Row, _ i: Int) -> Bool { (row[i] as DatabaseValue).isNull }
}
