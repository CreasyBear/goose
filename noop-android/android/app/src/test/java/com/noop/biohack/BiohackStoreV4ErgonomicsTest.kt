package com.noop.biohack

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.Route
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * RC-H10.1 persistence & v3 -> v4 ergonomics verification:
 * - Additive v3 -> v4 SQLite migration preserving all v3 rows, Mac Bridge `dose_logs` contract,
 *   and creating `pk_presets` + `pk_inventory` idempotently.
 * - Full CRUD for `upsertPreset`/`listPresets`/`deletePreset` & `upsertInventory`/`listInventory`.
 * - Auto-decrement on confirmed dose insert (`logDose` & `confirmScheduledDose`), clamped `>= 0`,
 *   with mL vial concentration support and clean reversal on `deleteDose`.
 * - Vault JSON v4 export/import round-trip + v3 backward-compatible import + SHA-256 tamper rejection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackStoreV4ErgonomicsTest {

    private fun createPopulatedV3Database(dbFile: File) {
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL("CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL(
                "CREATE TABLE dose_logs (" +
                    "id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, " +
                    "dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', " +
                    "formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', " +
                    "schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '', " +
                    "override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', " +
                    "external_ref_id TEXT, user_modified INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL("CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)")
            db.execSQL("CREATE INDEX idx_doses_schedule_takenAt ON dose_logs(schedule_id, takenAt)")
            db.execSQL("CREATE UNIQUE INDEX idx_doses_external_ref ON dose_logs(external_ref_id) WHERE external_ref_id IS NOT NULL")
            db.execSQL("CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pk_custom_compounds (id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL, unit_family TEXT NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pk_compound_overrides (compound_id TEXT PRIMARY KEY, override_half_life_hours REAL NOT NULL, note TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE pk_dose_schedules (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, start_epoch_sec INTEGER NOT NULL, active INTEGER NOT NULL, route TEXT NOT NULL, formulation TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pk_schedule_steps (schedule_id TEXT NOT NULL, step_index INTEGER NOT NULL, dose_amount REAL NOT NULL, dose_unit TEXT NOT NULL, interval_hours REAL NOT NULL, duration_days INTEGER NOT NULL, label TEXT NOT NULL DEFAULT '', PRIMARY KEY (schedule_id, step_index))")
            db.execSQL("CREATE TABLE pk_dose_notes (id TEXT PRIMARY KEY, dose_id TEXT NOT NULL, recorded_at INTEGER NOT NULL, mood TEXT, intensity INTEGER, tags_json TEXT NOT NULL DEFAULT '[]', text TEXT NOT NULL DEFAULT '')")
            db.execSQL("CREATE TABLE pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)")

            val payload = JSONObject().apply {
                put("id", "v3_tirz")
                put("compoundId", "tirzepatide_sc")
                put("compoundName", "Tirzepatide (SC Weekly)")
                put("doseMg", 5.0)
                put("takenAtEpochSec", 1_765_000_000L)
                put("halfLifeHours", 120.0)
                put("doseAmount", 5.0)
                put("doseUnit", "MG")
                put("route", "SUBCUTANEOUS")
                put("sourceKind", "SCHEDULE")
                put("externalRefId", "sched:s1:slot_1")
            }.toString()
            db.insertOrThrow(
                "dose_logs",
                null,
                ContentValues().apply {
                    put("id", "v3_tirz")
                    put("takenAt", 1_765_000_000L)
                    put("payload", payload)
                    put("dose_amount", 5.0)
                    put("dose_unit", "MG")
                    put("route", "SUBCUTANEOUS")
                    put("source_kind", "SCHEDULE")
                    put("external_ref_id", "sched:s1:slot_1")
                },
            )
            db.version = 3
        } finally {
            db.close()
        }
    }

    @Test
    fun `v3 SQLite migrates cleanly preserving rows and enabling pk_presets and pk_inventory`() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "goose_biohack_v3_to_v4_${UUID.randomUUID()}.sqlite"
        val dbFile = ctx.getDatabasePath(dbName)
        createPopulatedV3Database(dbFile)

        val store = SqliteBiohackStore(ctx, dbName)
        try {
            val loaded = store.getDoseById("v3_tirz")
            assertNotNull(loaded)
            assertEquals(5.0, loaded!!.doseMg, 1e-6)
            assertEquals(DoseSourceKind.SCHEDULE, loaded.sourceKind)
        } finally {
            store.close()
        }

        // Reopen to verify idempotency and v4 schema tables/columns
        val reopened = SqliteBiohackStore(ctx, dbName)
        try {
            val rawDb = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            try {
                assertEquals(5, rawDb.version)
                val tables = mutableSetOf<String>()
                rawDb.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                    while (c.moveToNext()) tables.add(c.getString(0))
                }
                assertTrue("pk_presets" in tables)
                assertTrue("pk_inventory" in tables)

                val presetCols = mutableSetOf<String>()
                rawDb.rawQuery("PRAGMA table_info(pk_presets)", null).use { c ->
                    while (c.moveToNext()) presetCols.add(c.getString(1))
                }
                assertTrue(
                    presetCols.containsAll(
                        setOf(
                            "id", "compound_id", "label", "mode", "unit_strength_mg",
                            "vial_mg", "diluent_ml", "default_count_or_dose", "unit", "created_at",
                        ),
                    ),
                )

                val invCols = mutableSetOf<String>()
                rawDb.rawQuery("PRAGMA table_info(pk_inventory)", null).use { c ->
                    while (c.moveToNext()) invCols.add(c.getString(1))
                }
                assertTrue(
                    invCols.containsAll(
                        setOf("compound_id", "unit_label", "remaining_amount", "low_threshold", "updated_at"),
                    ),
                )
            } finally {
                rawDb.close()
            }
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `presets CRUD and inventory auto-decrement clamp and reversal work across InMemory and SQLite`() {
        val ctx = RuntimeEnvironment.getApplication()
        val sqlite = SqliteBiohackStore(ctx, "ergonomics_crud_${UUID.randomUUID()}.sqlite")
        try {
            for (store in listOf(InMemoryBiohackStore(), sqlite)) {
                // 1. Preset CRUD
                val vialPreset = PkPreset(
                    id = "preset_tirz_vial",
                    compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
                    label = "Tirz 10mg/2mL · 50u",
                    mode = PkPresetMode.VIAL_RECONSTITUTION,
                    vialMg = 10.0,
                    diluentMl = 2.0,
                    defaultCountOrDose = 2.5,
                    unit = DoseUnit.MG,
                    createdAtEpochSec = 1_765_000_000L,
                )
                val capPreset = PkPreset(
                    id = "preset_theanine_cap",
                    compoundId = PkCompoundCatalog.L_THEANINE.id,
                    label = "200mg cap × 1",
                    mode = PkPresetMode.CAPSULE_TABLET,
                    unitStrengthMg = 200.0,
                    defaultCountOrDose = 1.0,
                    unit = DoseUnit.MG,
                    createdAtEpochSec = 1_765_000_100L,
                )
                store.upsertPreset(vialPreset)
                store.upsertPreset(capPreset)

                assertEquals(2, store.listPresets().size)
                assertEquals(listOf(vialPreset), store.listPresets(PkCompoundCatalog.TIRZEPATIDE_SC.id))
                assertTrue(store.deletePreset(capPreset.id))
                assertFalse(store.deletePreset(capPreset.id))
                assertEquals(1, store.listPresets().size)

                // 2. Inventory tracked in mL uses vial concentration (5 mg/mL -> 2.5 mg draws 0.50 mL)
                store.upsertInventory(
                    PkInventoryItem(
                        compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
                        unitLabel = "mL",
                        remainingAmount = 2.0,
                        lowThreshold = 0.6,
                        updatedAtEpochSec = 1_765_000_000L,
                    ),
                )
                val dose1 = DoseEvent(
                    id = "dose_tirz_1",
                    compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
                    compoundName = PkCompoundCatalog.TIRZEPATIDE_SC.name,
                    doseMg = 2.5,
                    takenAtEpochSec = 1_765_010_000L,
                    halfLifeHours = 120.0,
                    doseAmount = 2.5,
                    doseUnit = DoseUnit.MG,
                    route = Route.SUBCUTANEOUS,
                )
                store.logDose(dose1)
                assertEquals(1.5, store.getInventory(PkCompoundCatalog.TIRZEPATIDE_SC.id)!!.remainingAmount, 1e-6)

                // Re-logging same dose ID does not double-decrement
                store.logDose(dose1)
                assertEquals(1.5, store.getInventory(PkCompoundCatalog.TIRZEPATIDE_SC.id)!!.remainingAmount, 1e-6)

                // Deleting dose reverses decrement cleanly
                assertTrue(store.deleteDose(dose1.id))
                assertEquals(2.0, store.getInventory(PkCompoundCatalog.TIRZEPATIDE_SC.id)!!.remainingAmount, 1e-6)

                // 3. Count-based inventory clamps strictly at 0 and decrements via confirmScheduledDose
                store.upsertInventory(
                    PkInventoryItem(
                        compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
                        unitLabel = "doses",
                        remainingAmount = 1.0,
                        lowThreshold = 2.0,
                        updatedAtEpochSec = 1_765_000_000L,
                    ),
                )
                assertTrue(store.getInventory(PkCompoundCatalog.CREATINE_MONOHYDRATE.id)!!.isLowSupply)
                val schedDose = DoseEvent(
                    id = "sched_cre_1",
                    compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
                    compoundName = PkCompoundCatalog.CREATINE_MONOHYDRATE.name,
                    doseMg = 5_000.0,
                    takenAtEpochSec = 1_765_020_000L,
                    halfLifeHours = 0.0,
                    doseAmount = 5.0,
                    doseUnit = DoseUnit.G,
                )
                assertTrue(store.confirmScheduledDose("s_cre", "slot_cre_1", schedDose))
                assertEquals(0.0, store.getInventory(PkCompoundCatalog.CREATINE_MONOHYDRATE.id)!!.remainingAmount, 1e-6)

                // Second dose clamps at 0.0 (never negative)
                store.logDose(schedDose.copy(id = "sched_cre_2", externalRefId = null, sourceKind = DoseSourceKind.MANUAL))
                assertEquals(0.0, store.getInventory(PkCompoundCatalog.CREATINE_MONOHYDRATE.id)!!.remainingAmount, 1e-6)
                assertEquals(2, store.listInventory().size)
                assertTrue(store.deleteInventory(PkCompoundCatalog.CREATINE_MONOHYDRATE.id))
                assertNull(store.getInventory(PkCompoundCatalog.CREATINE_MONOHYDRATE.id))
            }
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun `current vault round-trips presets and inventory and restores older vaults`() {
        val ctx = RuntimeEnvironment.getApplication()
        val sqliteSrc = SqliteBiohackStore(ctx, "vault_v4_src_${UUID.randomUUID()}.sqlite")
        val sqliteDst = SqliteBiohackStore(ctx, "vault_v4_dst_${UUID.randomUUID()}.sqlite")
        try {
            val pairs = listOf(
                InMemoryBiohackStore() to InMemoryBiohackStore(),
                sqliteSrc to sqliteDst,
            )
            for ((src, dst) in pairs) {
                val preset = PkPreset(
                    id = "p1",
                    compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
                    label = "Tirz 10mg/2mL · 50u",
                    mode = PkPresetMode.VIAL_RECONSTITUTION,
                    vialMg = 10.0,
                    diluentMl = 2.0,
                    defaultCountOrDose = 2.5,
                    unit = DoseUnit.MG,
                    createdAtEpochSec = 1_765_000_000L,
                )
                val inv = PkInventoryItem(
                    compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
                    unitLabel = "doses",
                    remainingAmount = 3.0,
                    lowThreshold = 2.0,
                    updatedAtEpochSec = 1_765_000_100L,
                )
                src.upsertPreset(preset)
                src.upsertInventory(inv)

                val exported = src.exportBackupJson(nowMs = 1_800_000_000_000L)
                val root = JSONObject(exported)
                assertEquals(BiohackJsonCodec.BACKUP_FORMAT, root.getString("format"))
                assertEquals(5, root.getInt("schemaVersion"))

                // Tamper check
                val tampered = exported.replace("Tirz 10mg/2mL", "Tampered")
                try {
                    dst.importBackupJson(tampered)
                    fail("Expected SHA-256 tamper failure")
                } catch (e: BiohackBackupException) {
                    assertTrue(e.message!!.contains("checksum mismatch", ignoreCase = true))
                }
                assertTrue(dst.listPresets().isEmpty())
                assertTrue(dst.listInventory().isEmpty())

                // Current archive restore
                val summary = dst.importBackupJson(exported)
                assertEquals(5, summary.schemaVersion)
                assertEquals(1, summary.presetCount)
                assertEquals(1, summary.inventoryCount)
                assertEquals(listOf(preset), dst.listPresets())
                assertEquals(listOf(inv), dst.listInventory())

                val oldPayload = """{"biomarkerPanels":[],"compoundOverrides":[],"customCompounds":[],"doseNotes":[],"doses":[],"evidenceLedger":[],"foodSuppressions":[],"inventory":[{"compoundId":"caffeine","lowThreshold":0,"remainingAmount":4,"unitLabel":"mL","updatedAtEpochSec":0}],"metabolicLogs":[],"observations":[],"presets":[],"protocols":[],"sailingSessions":[],"schedules":[],"stack":[]}"""
                val oldArchive = JSONObject().put("format", "goose-biohack-vault-v4").put("schemaVersion", 4)
                    .put("exportedAtMs", 42).put("sha256", sha256(oldPayload)).put("payload", JSONObject(oldPayload))
                dst.clearAll()
                assertEquals(4, dst.importBackupJson(oldArchive.toString()).schemaVersion)
                assertEquals(4.0, dst.getInventory("caffeine")!!.remainingAmount, 0.0)

                // Authentic v3 vault still imports losslessly
                val canonicalV3Payload =
                    """{"biomarkerPanels":[],"compoundOverrides":[],"customCompounds":[],"doseNotes":[],"doses":[{"compoundId":"caffeine","compoundName":"Caffeine","doseAmount":100,"doseMg":100,"doseUnit":"MG","doseUnknown":false,"fedState":"AUTO","formulation":"IMMEDIATE_RELEASE","halfLifeHours":5.5,"id":"v3-d1","route":"ORAL","sourceKind":"MANUAL","takenAtEpochSec":1760000000,"userModified":false}],"evidenceLedger":[],"foodSuppressions":[],"metabolicLogs":[],"observations":[],"protocols":[],"sailingSessions":[],"schedules":[],"stack":[]}"""
                val v3Sha = sha256(canonicalV3Payload)
                val v3Json = """
                    {
                      "format": "goose-biohack-vault-v3",
                      "schemaVersion": 3,
                      "exportedAtMs": 1760000000000,
                      "sha256": "$v3Sha",
                      "payload": $canonicalV3Payload
                    }
                """.trimIndent()
                dst.clearAll()
                val v3Summary = dst.importBackupJson(v3Json)
                assertEquals(3, v3Summary.schemaVersion)
                assertEquals(1, v3Summary.doseCount)
                assertEquals(0, v3Summary.presetCount)
                assertEquals(0, v3Summary.inventoryCount)
            }
        } finally {
            sqliteSrc.close()
            sqliteDst.close()
        }
    }

    @Test
    fun `PkCatalogRegistry parses dosewiki TSV strictly once in memory across repeated loads`() {
        val ctx = RuntimeEnvironment.getApplication()
        PkCatalogRegistry.resetForTesting()
        try {
            val first = PkCatalogRegistry.loadAll(ctx)
            val second = PkCatalogRegistry.loadAll(ctx)
            val third = PkCatalogRegistry.loadAll(ctx)
            assertEquals(1, PkCatalogRegistry.assetParseCountForTesting)
            assertTrue("Expected cached list instance reuse", first === second && second === third)
            assertTrue(first.size >= PkCompoundCatalog.ALL.size)
        } finally {
            PkCatalogRegistry.resetForTesting()
        }
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
