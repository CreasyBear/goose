import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// `goose_biohack.sqlite` v1–v5: the fresh schema matches Android's DDL column for column, legacy files written by Android
// upgrade to the same bytes, `android_metadata` is never touched, and a newer file fails closed.

/// Android `SqliteBiohackStore` v5 schema, column by column: `name type notnull default pk`.
private let expectedColumns: [String: [String]] = [
    "stack_items": ["id TEXT 0 NULL 1", "payload TEXT 1 NULL 0"],
    "dose_logs": ["id TEXT 0 NULL 1", "takenAt INTEGER 1 NULL 0", "payload TEXT 1 NULL 0", "dose_amount REAL 0 NULL 0",
                  "dose_unit TEXT 1 'MG' 0", "route TEXT 1 'ORAL' 0", "formulation TEXT 1 'IMMEDIATE_RELEASE' 0", "fed_state TEXT 1 'AUTO' 0",
                  "schedule_id TEXT 0 NULL 0", "dose_unknown INTEGER 1 0 0", "note TEXT 1 '' 0", "override_half_life_hours REAL 0 NULL 0",
                  "source_kind TEXT 1 'MANUAL' 0", "external_ref_id TEXT 0 NULL 0", "user_modified INTEGER 1 0 0",
                  "compound_id TEXT 0 NULL 0", "injection_site TEXT 0 NULL 0", "program_id TEXT 0 NULL 0", "lot_id TEXT 0 NULL 0",
                  "preset_id TEXT 0 NULL 0", "stack_capture_id TEXT 0 NULL 0", "schedule_step_index INTEGER 0 NULL 0", "trial_id TEXT 0 NULL 0"],
    "trials": ["id TEXT 0 NULL 1", "updatedAt INTEGER 1 NULL 0", "payload TEXT 1 NULL 0"],
    "evidence_ledger": ["id TEXT 0 NULL 1", "auditedAt INTEGER 1 NULL 0", "payload TEXT 1 NULL 0"],
    "metabolic_logs": ["id TEXT 0 NULL 1", "payload TEXT 1 NULL 0"],
    "sailing_sessions": ["id TEXT 0 NULL 1", "startedAt INTEGER 1 NULL 0", "payload TEXT 1 NULL 0"],
    "biomarker_panels": ["id TEXT 0 NULL 1", "panelDate TEXT 1 NULL 0", "payload TEXT 1 NULL 0"],
    "pk_custom_compounds": ["id TEXT 0 NULL 1", "name TEXT 1 NULL 0", "category TEXT 1 NULL 0", "unit_family TEXT 1 NULL 0", "payload TEXT 1 NULL 0",
                            "deleted_at_sec INTEGER 0 NULL 0"],
    "pk_compound_overrides": ["compound_id TEXT 0 NULL 1", "override_half_life_hours REAL 1 NULL 0", "note TEXT 1 '' 0", "updated_at INTEGER 1 0 0"],
    "pk_dose_schedules": ["id TEXT 0 NULL 1", "compound_id TEXT 1 NULL 0", "start_epoch_sec INTEGER 1 NULL 0", "active INTEGER 1 NULL 0",
                          "route TEXT 1 NULL 0", "formulation TEXT 1 NULL 0", "note TEXT 1 '' 0", "payload TEXT 1 NULL 0",
                          "program_id TEXT 0 NULL 0", "stack_recipe_id TEXT 0 NULL 0", "trial_id TEXT 0 NULL 0",
                          "end_epoch_sec INTEGER 0 NULL 0", "cycle_on_days INTEGER 0 NULL 0", "cycle_off_days INTEGER 0 NULL 0",
                          "cycle_anchor_day_iso TEXT 0 NULL 0", "step_advance_mode TEXT 1 'CALENDAR' 0", "rotate_injection_sites INTEGER 1 0 0"],
    "pk_schedule_steps": ["schedule_id TEXT 1 NULL 1", "step_index INTEGER 1 NULL 2", "dose_amount REAL 1 NULL 0", "dose_unit TEXT 1 NULL 0",
                          "interval_hours REAL 1 NULL 0", "duration_days INTEGER 1 NULL 0", "label TEXT 1 '' 0",
                          "route TEXT 0 NULL 0", "formulation TEXT 0 NULL 0", "target_local_min INTEGER 0 NULL 0",
                          "step_kind TEXT 1 'ACTIVE' 0"],
    "pk_dose_notes": ["id TEXT 0 NULL 1", "dose_id TEXT 1 NULL 0", "recorded_at INTEGER 1 NULL 0", "mood TEXT 0 NULL 0", "intensity INTEGER 0 NULL 0",
                      "tags_json TEXT 1 '[]' 0", "text TEXT 1 '' 0"],
    "pk_food_suppressions": ["external_ref_id TEXT 0 NULL 1", "reason TEXT 1 NULL 0", "suppressed_at INTEGER 1 NULL 0"],
    "pk_presets": ["id TEXT 0 NULL 1", "compound_id TEXT 1 NULL 0", "label TEXT 1 NULL 0", "mode TEXT 1 NULL 0", "unit_strength_mg REAL 0 NULL 0",
                   "vial_mg REAL 0 NULL 0", "diluent_ml REAL 0 NULL 0", "default_count_or_dose REAL 1 NULL 0", "unit TEXT 1 'MG' 0",
                   "created_at INTEGER 1 0 0", "route TEXT 0 NULL 0", "formulation TEXT 0 NULL 0",
                   "reconstituted_at_epoch_sec INTEGER 0 NULL 0", "expires_at_epoch_sec INTEGER 0 NULL 0",
                   "concentration_mg_per_ml REAL 0 NULL 0", "active_vial_id TEXT 0 NULL 0"],
    "pk_inventory": ["compound_id TEXT 0 NULL 1", "unit_label TEXT 1 NULL 0", "remaining_amount REAL 1 NULL 0", "low_threshold REAL 1 0.0 0",
                     "updated_at INTEGER 1 0 0"],
    "pk_intake_recovery": ["id TEXT 0 NULL 1", "payload TEXT 1 NULL 0"],
    "pk_dose_captures": ["id TEXT 0 NULL 1", "compound_id TEXT 1 NULL 0", "payload TEXT 1 NULL 0",
                         "lot_id TEXT 0 NULL 0", "stack_capture_id TEXT 0 NULL 0", "receipt_expires_at_sec INTEGER 0 NULL 0"],
    "goose_twin_state": ["state_key TEXT 1 NULL 1", "schema_version INTEGER 1 1 0", "payload_json TEXT 1 NULL 0", "updated_epoch_sec INTEGER 1 NULL 0"],
    "pk_stack_recipes": ["id TEXT 0 NULL 1", "name TEXT 1 NULL 0", "signature TEXT 1 NULL 0", "timing_label TEXT 1 '' 0",
                         "default_hour_min INTEGER 0 NULL 0", "route_defaults_json TEXT 1 '{}' 0", "items_json TEXT 1 NULL 0",
                         "active INTEGER 1 1 0", "pinned INTEGER 1 0 0", "created_at INTEGER 1 0 0", "updated_at INTEGER 1 0 0"],
    "pk_programs": ["id TEXT 0 NULL 1", "title TEXT 1 NULL 0", "program_kind TEXT 1 NULL 0", "stack_recipe_id TEXT 0 NULL 0",
                    "trial_id TEXT 0 NULL 0", "start_day_iso TEXT 1 NULL 0", "end_day_iso TEXT 0 NULL 0",
                    "cycle_on_days INTEGER 0 NULL 0", "cycle_off_days INTEGER 0 NULL 0", "timezone_id TEXT 1 'UTC' 0",
                    "active INTEGER 1 1 0", "payload TEXT 1 NULL 0", "created_at INTEGER 1 0 0", "updated_at INTEGER 1 0 0"],
    "pk_inventory_lots": ["id TEXT 0 NULL 1", "compound_id TEXT 1 NULL 0", "preset_id TEXT 0 NULL 0", "label TEXT 1 NULL 0",
                          "mode TEXT 1 NULL 0", "initial_amount REAL 1 NULL 0", "remaining_amount REAL 1 NULL 0",
                          "low_threshold REAL 1 0.0 0", "unit_label TEXT 1 NULL 0", "vial_mg REAL 0 NULL 0",
                          "diluent_ml REAL 0 NULL 0", "reconstituted_at_sec INTEGER 0 NULL 0", "expires_at_sec INTEGER 0 NULL 0",
                          "is_active_draw INTEGER 1 1 0", "updated_at INTEGER 1 0 0",
                          "closed_at_sec INTEGER 0 NULL 0", "deleted_at_sec INTEGER 0 NULL 0", "last_day_iso TEXT 0 NULL 0"],
    "pk_undo": ["operation_id TEXT 1 NULL 1", "table_name TEXT 1 NULL 2", "row_id TEXT 1 NULL 3", "kind TEXT 1 NULL 0", "name TEXT 1 NULL 0",
                "counts_json TEXT 1 '{}' 0", "before_json TEXT 0 NULL 0", "after_json TEXT 0 NULL 0",
                "made_at_ms INTEGER 1 NULL 0", "ends_at_ms INTEGER 1 NULL 0"],
    "pk_custom_behaviours": ["id TEXT 0 NULL 1", "title TEXT 1 NULL 0", "prompt TEXT 1 NULL 0", "answer_kind TEXT 1 'TOGGLE' 0",
                             "linked_confounder TEXT 0 NULL 0", "active INTEGER 1 1 0", "payload TEXT 1 NULL 0",
                             "created_at INTEGER 1 0 0", "updated_at INTEGER 1 0 0"],
]

private let expectedIndexes: [String: String] = [
    "idx_doses_takenAt": "CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)",
    "idx_doses_schedule_takenAt": "CREATE INDEX idx_doses_schedule_takenAt ON dose_logs(schedule_id, takenAt)",
    "idx_doses_external_ref": "CREATE UNIQUE INDEX idx_doses_external_ref ON dose_logs(external_ref_id) WHERE external_ref_id IS NOT NULL",
    "idx_doses_compound_takenAt": "CREATE INDEX idx_doses_compound_takenAt ON dose_logs(compound_id, takenAt)",
    "idx_doses_stack_capture": "CREATE INDEX idx_doses_stack_capture ON dose_logs(stack_capture_id) WHERE stack_capture_id IS NOT NULL",
    "idx_pk_schedules_compound_active": "CREATE INDEX idx_pk_schedules_compound_active ON pk_dose_schedules(compound_id, active)",
    "idx_pk_schedule_steps_schedule": "CREATE INDEX idx_pk_schedule_steps_schedule ON pk_schedule_steps(schedule_id, step_index)",
    "idx_pk_dose_notes_dose_time": "CREATE INDEX idx_pk_dose_notes_dose_time ON pk_dose_notes(dose_id, recorded_at)",
    "idx_pk_presets_compound": "CREATE INDEX idx_pk_presets_compound ON pk_presets(compound_id, created_at)",
    "idx_pk_capture_compound": "CREATE INDEX idx_pk_capture_compound ON pk_dose_captures(compound_id)",
    "idx_pk_capture_stack": "CREATE INDEX idx_pk_capture_stack ON pk_dose_captures(stack_capture_id) WHERE stack_capture_id IS NOT NULL",
    "idx_stack_recipes_sig": "CREATE INDEX idx_stack_recipes_sig ON pk_stack_recipes(signature)",
    "idx_pk_programs_active": "CREATE INDEX idx_pk_programs_active ON pk_programs(active, start_day_iso)",
    "idx_inv_lots_compound": "CREATE INDEX idx_inv_lots_compound ON pk_inventory_lots(compound_id, is_active_draw)",
    "idx_pk_undo_row": "CREATE INDEX idx_pk_undo_row ON pk_undo(table_name, row_id)",
]

private let expectedDoseLogsSql = "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, " +
    "dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', formulation TEXT NOT NULL DEFAULT " +
    "'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT " +
    "NOT NULL DEFAULT '', override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', external_ref_id TEXT, user_modified " +
    "INTEGER NOT NULL DEFAULT 0, compound_id TEXT, injection_site TEXT, program_id TEXT, lot_id TEXT, preset_id TEXT, " +
    "stack_capture_id TEXT, schedule_step_index INTEGER, trial_id TEXT)"

@Test func freshDatabaseHasTheExactAndroidSchema() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("goose_biohack.sqlite"), zone: storeZone, clock: fixedClock)
        // Values are read inside GRDB's queue and asserted here, so every issue is pinned to this test.
        let tables = try await store.writer.read { db in try String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name") }
        #expect(Set(tables) == Set(expectedColumns.keys))
        #expect(!tables.contains("grdb_migrations"))
        let actualColumns = try await store.writer.read { db in try expectedColumns.keys.map { ($0, try columns(db, $0)) } }
        for (table, cols) in actualColumns { #expect(cols == expectedColumns[table], "\(table)") }
        let indexes = try await store.writer.read { db in
            try Row.fetchAll(db, sql: "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL")
                .map { ($0["name"] as String, $0["sql"] as String) }
        }
        #expect(Dictionary(uniqueKeysWithValues: indexes) == expectedIndexes)
        #expect(try await store.writer.read { db in try String.fetchOne(db, sql: "SELECT sql FROM sqlite_master WHERE name = 'dose_logs'") } == expectedDoseLogsSql)
        #expect(try await store.writer.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") } == BiohackSchema.version)
        #expect(try await store.writer.read { db in try Int.fetchOne(db, sql: "PRAGMA foreign_keys") } == 1)
        let fks = try await store.writer.read { db in
            try (Row.fetchAll(db, sql: "PRAGMA foreign_key_list(pk_schedule_steps)") + Row.fetchAll(db, sql: "PRAGMA foreign_key_list(pk_dose_notes)"))
                .map { "\($0["table"] as String).\($0["to"] as String) \($0["on_delete"] as String)" }
        }
        #expect(fks == ["pk_dose_schedules.id CASCADE", "dose_logs.id CASCADE"])
        #expect(try await store.writer.write { db in try Int.fetchOne(db, sql: "PRAGMA foreign_keys") } == 1)
        #expect(try await store.writer.read { db in try String.fetchOne(db, sql: "PRAGMA journal_mode") } == "wal")
    }
}

@Test func inMemoryDatabaseUsesTheSameSchema() async throws {
    try await withScratch { dir in
        let file = try SqliteBiohackStore(path: dir.path("a.sqlite"), zone: storeZone, clock: fixedClock)
        let memory = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
        let a = try await file.writer.read(schemaDump)
        let b = try await memory.writer.read(schemaDump)
        #expect(a == b)
    }
}

// MARK: - Legacy files, as Android wrote them

/// The v1 `onCreate` DDL, then each Android upgrade step verbatim, so a "v<N>" file is what a v1 install upgraded on the
/// phone to v<N> holds.
private func legacyStatements(_ version: Int) -> [String] {
    var s = [
        "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)",
        "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)",
        "CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)",
        "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
        "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
        "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)",
        "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
        "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)",
    ]
    if version >= 2 {
        s += [
            "ALTER TABLE dose_logs ADD COLUMN dose_amount REAL",
            "ALTER TABLE dose_logs ADD COLUMN dose_unit TEXT NOT NULL DEFAULT 'MG'",
            "ALTER TABLE dose_logs ADD COLUMN route TEXT NOT NULL DEFAULT 'ORAL'",
            "ALTER TABLE dose_logs ADD COLUMN formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE'",
            "ALTER TABLE dose_logs ADD COLUMN fed_state TEXT NOT NULL DEFAULT 'AUTO'",
            "ALTER TABLE dose_logs ADD COLUMN schedule_id TEXT",
            "ALTER TABLE dose_logs ADD COLUMN dose_unknown INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE dose_logs ADD COLUMN note TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE dose_logs ADD COLUMN override_half_life_hours REAL",
            "CREATE INDEX IF NOT EXISTS idx_doses_schedule_takenAt ON dose_logs(schedule_id, takenAt)",
            "CREATE TABLE IF NOT EXISTS pk_custom_compounds (id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL, unit_family TEXT NOT NULL, payload TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS pk_compound_overrides (compound_id TEXT PRIMARY KEY, override_half_life_hours REAL NOT NULL, note TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS pk_dose_schedules (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, start_epoch_sec INTEGER NOT NULL, active INTEGER NOT NULL, route TEXT NOT NULL, formulation TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', payload TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS pk_schedule_steps (schedule_id TEXT NOT NULL, step_index INTEGER NOT NULL, dose_amount REAL NOT NULL, dose_unit TEXT NOT NULL, interval_hours REAL NOT NULL, duration_days INTEGER NOT NULL, label TEXT NOT NULL DEFAULT '', PRIMARY KEY (schedule_id, step_index), FOREIGN KEY (schedule_id) REFERENCES pk_dose_schedules(id) ON DELETE CASCADE)",
            "CREATE INDEX IF NOT EXISTS idx_pk_schedules_compound_active ON pk_dose_schedules(compound_id, active)",
            "CREATE INDEX IF NOT EXISTS idx_pk_schedule_steps_schedule ON pk_schedule_steps(schedule_id, step_index)",
        ]
    }
    if version >= 3 {
        s += [
            "ALTER TABLE dose_logs ADD COLUMN source_kind TEXT NOT NULL DEFAULT 'MANUAL'",
            "ALTER TABLE dose_logs ADD COLUMN external_ref_id TEXT",
            "ALTER TABLE dose_logs ADD COLUMN user_modified INTEGER NOT NULL DEFAULT 0",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_doses_external_ref ON dose_logs(external_ref_id) WHERE external_ref_id IS NOT NULL",
            "CREATE TABLE IF NOT EXISTS pk_dose_notes (id TEXT PRIMARY KEY, dose_id TEXT NOT NULL, recorded_at INTEGER NOT NULL, mood TEXT, intensity INTEGER, tags_json TEXT NOT NULL DEFAULT '[]', text TEXT NOT NULL DEFAULT '', FOREIGN KEY (dose_id) REFERENCES dose_logs(id) ON DELETE CASCADE)",
            "CREATE INDEX IF NOT EXISTS idx_pk_dose_notes_dose_time ON pk_dose_notes(dose_id, recorded_at)",
            "CREATE TABLE IF NOT EXISTS pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)",
        ]
    }
    if version >= 4 {
        s += [
            "CREATE TABLE IF NOT EXISTS pk_presets (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, label TEXT NOT NULL, mode TEXT NOT NULL, unit_strength_mg REAL, vial_mg REAL, diluent_ml REAL, default_count_or_dose REAL NOT NULL, unit TEXT NOT NULL DEFAULT 'MG', created_at INTEGER NOT NULL DEFAULT 0)",
            "CREATE INDEX IF NOT EXISTS idx_pk_presets_compound ON pk_presets(compound_id, created_at)",
            "CREATE TABLE IF NOT EXISTS pk_inventory (compound_id TEXT PRIMARY KEY, unit_label TEXT NOT NULL, remaining_amount REAL NOT NULL, low_threshold REAL NOT NULL DEFAULT 0.0, updated_at INTEGER NOT NULL DEFAULT 0)",
        ]
    }
    if version >= 5 {
        s += [
            "CREATE TABLE IF NOT EXISTS pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS pk_dose_captures (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)",
            "CREATE INDEX IF NOT EXISTS idx_pk_capture_compound ON pk_dose_captures(compound_id)",
        ]
    }
    return s
}

/// Payloads exactly as Android `org.json` wrote them before `utcOffsetSeconds` existed (`150.0` prints as `150`).
private let legacyCaffeinePayload = #"{"id":"v1_dose_caff","compoundId":"caffeine","compoundName":"Caffeine","doseMg":150,"takenAtEpochSec":1760000000,"halfLifeHours":5.5}"#
private let legacyFoodPayload = #"{"id":"v3_food","compoundId":"caffeine","compoundName":"Caffeine","doseMg":64,"takenAtEpochSec":1760040000,"halfLifeHours":5.5,"doseAmount":64,"doseUnit":"MG","route":"ORAL","formulation":"IMMEDIATE_RELEASE","fedState":"AUTO","doseUnknown":false,"sourceKind":"FOOD_LOG_ESTIMATED","externalRefId":"food:abc:0","userModified":false}"#

func makeLegacyFile(_ path: String, version: Int) throws {
    let q = try DatabaseQueue(path: path)
    try q.writeWithoutTransaction { (db: Database) throws in
        try db.execute(sql: "CREATE TABLE android_metadata (locale TEXT)")
        try db.execute(sql: "INSERT INTO android_metadata VALUES ('en_US')")
        for statement in legacyStatements(version) { try db.execute(sql: statement) }
        try db.execute(sql: "INSERT INTO stack_items (id, payload) VALUES ('caffeine', ?)",
                       arguments: [#"{"id":"caffeine","name":"Caffeine","defaultDoseMg":100,"halfLifeHours":5.5,"timingLabel":"Before 2 PM","active":true}"#])
        try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('v1_dose_caff', 1760000000, ?)", arguments: [legacyCaffeinePayload])
        try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('broken', 1760000001, '{not json')")
        if version >= 3 {
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, source_kind, external_ref_id) VALUES ('v3_food', 1760040000, ?, 64.0, 'FOOD_LOG_ESTIMATED', 'food:abc:0')",
                           arguments: [legacyFoodPayload])
        }
        if version >= 5 {
            // Unsited SC dose + qualitative lab marker for v0.2.2 -> v6 upgrade oracle.
            let unsitedSc = #"{"id":"v5_sc_unsited","compoundId":"semaglutide_sc","compoundName":"Semaglutide SC","doseMg":0.5,"takenAtEpochSec":1760050000,"halfLifeHours":168.0,"doseAmount":0.5,"doseUnit":"MG","route":"SUBCUTANEOUS","formulation":"IMMEDIATE_RELEASE","fedState":"AUTO","doseUnknown":false,"sourceKind":"MANUAL","userModified":false}"#
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, source_kind) VALUES ('v5_sc_unsited', 1760050000, ?, 0.5, 'MG', 'SUBCUTANEOUS', 'IMMEDIATE_RELEASE', 'MANUAL')",
                           arguments: [unsitedSc])
            let qualLab = #"{"panelId":"v5_panel_1","date":"2026-10-01","labName":"OracleLab","readings":[{"markerKey":"hla_b27","displayName":"HLA-B27","value":null,"unit":"","date":"2026-10-01","labName":"OracleLab","qualifier":"","valueText":"Negative"}]}"#
            try db.execute(sql: "INSERT INTO biomarker_panels (id, panelDate, payload) VALUES ('v5_panel_1', '2026-10-01', ?)",
                           arguments: [qualLab])
        }
        try db.execute(sql: "PRAGMA user_version = \(version)")
    }
    try q.close()
}

@Test(arguments: [1, 2, 3, 4, 5])
func legacyFileUpgradesToTheFreshSchemaByteForByte(version: Int) async throws {
    try await withScratch { dir in
        let fresh = try SqliteBiohackStore(path: dir.path("fresh.sqlite"), zone: storeZone, clock: fixedClock)
        let freshDump = try await fresh.writer.read(schemaDump)

        let path = dir.path("legacy_v\(version).sqlite")
        try makeLegacyFile(path, version: version)
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        #expect(try await store.writer.read(schemaDump) == freshDump)
        #expect(fresh.unindexedDoseCount == 0)
        let f = try await scalars(store.writer, [
            "version": "PRAGMA user_version",
            "doseSql": "SELECT sql FROM sqlite_master WHERE name = 'dose_logs'",
            "grdb": "SELECT COUNT(*) FROM sqlite_master WHERE name = 'grdb_migrations'",
            "metaSql": "SELECT sql FROM sqlite_master WHERE name = 'android_metadata'",
            "locales": "SELECT group_concat(locale) FROM android_metadata",
            "amount": "SELECT dose_amount FROM dose_logs WHERE id = 'v1_dose_caff'",
            "columns": "SELECT dose_unit || ' ' || route || ' ' || source_kind || ' ' || coalesce(external_ref_id, 'NULL') || ' ' || user_modified FROM dose_logs WHERE id = 'v1_dose_caff'",
            "payload": "SELECT payload FROM dose_logs WHERE id = 'v1_dose_caff'",
            "broken": "SELECT payload FROM dose_logs WHERE id = 'broken'",
            "food": "SELECT payload FROM dose_logs WHERE id = 'v3_food'",
        ])
        #expect(f["version"] == "\(BiohackSchema.version)")
        #expect(f["doseSql"] == expectedDoseLogsSql)
        #expect(f["grdb"] == "0")
        // Android's platform table and its row are left exactly as they were.
        #expect(f["metaSql"] == "CREATE TABLE android_metadata (locale TEXT)")
        #expect(f["locales"] == "en_US")
        // v1 -> v2 backfilled the dose columns from the payload; v2 -> v3 added the provenance columns.
        if version == 1 { #expect(f["amount"] == "150.0") }
        #expect(f["columns"] == "MG ORAL MANUAL NULL 0")
        // Nobody recorded the time zone of these doses, and an open writes none into them.
        #expect(f["payload"] == legacyCaffeinePayload)
        // An undecodable payload is skipped by every backfill, not dropped.
        #expect(f["broken"] == "{not json")
        // It has no index columns, and the store says so: on the upgrade and on every later open.
        #expect(store.unindexedDoseCount == 1)
        #expect(try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock).unindexedDoseCount == 1)
        if version >= 3 { #expect(f["food"] == legacyFoodPayload) }
        if version >= 5 {
            let sc = try await store.getDoseById("v5_sc_unsited")
            #expect(sc?.route == .subcutaneous)
            #expect(sc?.injectionSite == nil)
            #expect(sc?.effectiveInjectionSiteSource == nil)
            let panels = try await store.listBiomarkerPanels()
            #expect(panels.first?.readings.first?.valueText == "Negative")
        }
        #expect(try await store.getDoseById("v1_dose_caff")?.timeZoneNote == "time zone not recorded")
        #expect(try await store.listStack().map(\.id) == ["caffeine"])
        // The upgraded file takes v4 / v5 writes.
        try await store.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 1_000))
        try await store.logDose(try makeDose("after_upgrade"))
        #expect(try await store.getInventory("caffeine")?.remainingAmount == 900)
    }
}

/// An old dose has no time zone. The phone's own was stored in it at the first open, wherever the phone was, and was read as the place of the
/// dose from then on. Only the user can say it: with a new time, on the clock of the phone.
@Test func noOpenAndNoEditGivesAnOldDoseATimeZone() async throws {
    try await withScratch { dir in
        let path = dir.path("v1.sqlite")
        try makeLegacyFile(path, version: 1)
        for zone in [storeZone, PkZone.fixed(offsetSec: -18_000)] {
            let store = try SqliteBiohackStore(path: path, zone: zone, clock: fixedClock)
            let dose = try #require(try await store.getDoseById("v1_dose_caff"))
            #expect(dose.utcOffsetSeconds == nil && dose.captureZoneOr(zone) == zone)
            // An edit of its note, from a phone that sends its own clock along.
            var noted = dose
            (noted.note, noted.utcOffsetSeconds) = ("with milk", 3_600)
            try await store.updateDose(noted)
            let kept = try await store.getDoseById("v1_dose_caff")
            #expect(kept?.note == "with milk" && kept?.utcOffsetSeconds == nil)
            try await store.closeAllConnections()
        }
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        var moved = try #require(try await store.getDoseById("v1_dose_caff"))
        moved.takenAtEpochSec += 600
        try await store.updateDose(moved)
        let timed = try await store.getDoseById("v1_dose_caff")
        #expect(timed?.utcOffsetSeconds == 36_000 && timed?.timeZoneNote == nil)
    }
}

@Test func newerSchemaFailsClosedAndLeavesTheFileUntouched() async throws {
    try await withScratch { dir in
        let path = dir.path("future.sqlite")
        let q = try DatabaseQueue(path: path)
        try await q.write { (db: Database) throws in
            try db.execute(sql: "CREATE TABLE future_table (x INTEGER)")
            try db.execute(sql: "PRAGMA user_version = \(BiohackSchema.version + 1)")
        }
        try q.close()
        let before = try Data(contentsOf: URL(fileURLWithPath: path))
        #expect(throws: BiohackStoreError.unsupportedSchemaVersion(found: BiohackSchema.version + 1, supported: BiohackSchema.version)) {
            _ = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        }
        #expect(try Data(contentsOf: URL(fileURLWithPath: path)) == before)
        #expect(!FileManager.default.fileExists(atPath: path + "-wal"))
        let check = try DatabaseQueue(path: path)
        let f = try await scalars(check, ["names": "SELECT group_concat(name) FROM sqlite_master", "version": "PRAGMA user_version"])
        #expect(f["names"] == "future_table" && f["version"] == "\(BiohackSchema.version + 1)")
        try check.close()
    }
}

@Test func kotlinTestStyleV3FileWithCompactDdlStillUpgrades() async throws {
    // `BiohackStoreV4ErgonomicsTest` builds its v3 file with one-line DDL and no FK clauses; the upgrade must still add v4/v5.
    try await withScratch { dir in
        let path = dir.path("compact_v3.sqlite")
        let q = try DatabaseQueue(path: path)
        try await q.write { (db: Database) throws in
            try db.execute(sql: "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '', override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', external_ref_id TEXT, user_modified INTEGER NOT NULL DEFAULT 0)")
            for t in ["trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
                      "evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
                      "metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)",
                      "sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
                      "biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)",
                      "pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)"] {
                try db.execute(sql: "CREATE TABLE \(t)")
            }
            try db.execute(sql: "PRAGMA user_version = 3")
        }
        try q.close()
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        let added = ["pk_presets", "pk_inventory", "pk_intake_recovery", "pk_dose_captures", "goose_twin_state",
                     "pk_stack_recipes", "pk_programs", "pk_inventory_lots", "pk_custom_behaviours"]
        let actual = try await store.writer.read { db in try added.map { try columns(db, $0) } }
        for (t, cols) in zip(added, actual) { #expect(cols == expectedColumns[t], "\(t)") }
        #expect(try await store.writer.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") } == BiohackSchema.version)
    }
}

/// Opens `path` from `count` detached tasks at once, like the app and its widget racing on first launch.
private func openConcurrently(_ path: String, count: Int) async throws -> [Int] {
    try await withThrowingTaskGroup(of: Int.self) { group in
        for _ in 0..<count {
            group.addTask {
                try await Task.detached {
                    let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
                    return try await store.writer.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") ?? -1 }
                }.value
            }
        }
        var versions: [Int] = []
        for try await v in group { versions.append(v) }
        return versions
    }
}

@Test func concurrentFirstOpenCreatesTheSchemaOnce() async throws {
    try await withScratch { dir in
        let path = dir.path("race_fresh.sqlite")
        // Any `SQLITE_BUSY` or "table already exists" would throw out of a task and fail the test.
        #expect(try await openConcurrently(path, count: 6) == Array(repeating: BiohackSchema.version, count: 6))
        let fresh = try SqliteBiohackStore(path: dir.path("reference.sqlite"), zone: storeZone, clock: fixedClock)
        let reopened = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        #expect(try await reopened.writer.read(schemaDump) == fresh.writer.read(schemaDump))
    }
}

@Test func concurrentV4UpgradeRunsEachStepOnce() async throws {
    try await withScratch { dir in
        let path = dir.path("race_v4.sqlite")
        try makeLegacyFile(path, version: 4)
        #expect(try await openConcurrently(path, count: 6) == Array(repeating: BiohackSchema.version, count: 6))
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        let f = try await scalars(store.writer, ["payload": "SELECT payload FROM dose_logs WHERE id = 'v1_dose_caff'",
                                                 "captures": "SELECT COUNT(*) FROM sqlite_master WHERE name = 'pk_dose_captures'"])
        #expect(f["payload"] == legacyCaffeinePayload)
        #expect(f["captures"] == "1")
    }
}

@Test func newerWalModeSchemaFailsClosedWithoutTouchingTheMainFile() async throws {
    try await withScratch { dir in
        // A newer iOS build leaves a WAL-mode file; write it with a pool, checkpoint, and close.
        let path = dir.path("future_wal.sqlite")
        let pool = try DatabasePool(path: path)
        try await pool.write { db in
            try db.execute(sql: "CREATE TABLE future_table (x INTEGER)")
            try db.execute(sql: "INSERT INTO future_table VALUES (1)")
            try db.execute(sql: "PRAGMA user_version = \(BiohackSchema.version + 1)")
        }
        _ = try await pool.writeWithoutTransaction { db in try db.checkpoint(.truncate) }
        try pool.close()
        #expect(try String(decoding: Data(contentsOf: URL(fileURLWithPath: path)).prefix(16), as: UTF8.self).hasPrefix("SQLite format 3"))
        let before = try Data(contentsOf: URL(fileURLWithPath: path))
        #expect(throws: BiohackStoreError.unsupportedSchemaVersion(found: BiohackSchema.version + 1, supported: BiohackSchema.version)) {
            _ = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        }
        #expect(try Data(contentsOf: URL(fileURLWithPath: path)) == before)
        let check = try DatabaseQueue(path: path)
        let f = try await scalars(check, ["mode": "PRAGMA journal_mode", "version": "PRAGMA user_version",
                                          "names": "SELECT group_concat(name) FROM sqlite_master"])
        #expect(f["mode"] == "wal" && f["version"] == "\(BiohackSchema.version + 1)" && f["names"] == "future_table")
        try check.close()
    }
}
