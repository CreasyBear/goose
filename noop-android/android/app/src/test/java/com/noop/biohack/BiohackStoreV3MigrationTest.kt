package com.noop.biohack

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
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
 * RC-H10 Lane 2 persistence & migration verification:
 * - v1 -> v3 and v2 -> v3 SQLite migration atomicity & idempotency
 * - `dose_logs` `(id, takenAt, payload)` + `doseMg` compatibility for Mac Bridge
 * - v1, v2, and v3 vault JSON round-trip + SHA-256 tamper rejection
 * - `deleteDose` suppression for `FOOD_LOG_*` doses + FK cascade on `pk_dose_notes`
 * - `updateDose` setting `user_modified = 1` while preserving `source_kind`, `external_ref_id`, and attached notes
 * - `confirmScheduledDose` / `confirmScheduledStack` atomic double-tap idempotency (`CONFLICT_IGNORE`)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackStoreV3MigrationTest {

    private fun createPopulatedV1Database(dbFile: File) {
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL("CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)")
            db.execSQL("CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")

            val payload = JSONObject().apply {
                put("id", "v1_caff")
                put("compoundId", "caffeine")
                put("compoundName", "Caffeine")
                put("doseMg", 120.0)
                put("takenAtEpochSec", 1_760_000_000L)
                put("halfLifeHours", 5.5)
            }.toString()
            db.insertOrThrow(
                "dose_logs",
                null,
                ContentValues().apply {
                    put("id", "v1_caff")
                    put("takenAt", 1_760_000_000L)
                    put("payload", payload)
                },
            )
            db.version = 1
        } finally {
            db.close()
        }
    }

    private fun createPopulatedV2Database(dbFile: File) {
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
                    "override_half_life_hours REAL)",
            )
            db.execSQL("CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)")
            db.execSQL("CREATE INDEX idx_doses_schedule_takenAt ON dose_logs(schedule_id, takenAt)")
            db.execSQL("CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pk_custom_compounds (id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL, unit_family TEXT NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pk_compound_overrides (compound_id TEXT PRIMARY KEY, override_half_life_hours REAL NOT NULL, note TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE pk_dose_schedules (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, start_epoch_sec INTEGER NOT NULL, active INTEGER NOT NULL, route TEXT NOT NULL, formulation TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pk_schedule_steps (schedule_id TEXT NOT NULL, step_index INTEGER NOT NULL, dose_amount REAL NOT NULL, dose_unit TEXT NOT NULL, interval_hours REAL NOT NULL, duration_days INTEGER NOT NULL, label TEXT NOT NULL DEFAULT '', PRIMARY KEY (schedule_id, step_index))")

            val payload = JSONObject().apply {
                put("id", "v2_tirz")
                put("compoundId", "tirzepatide_sc")
                put("compoundName", "Tirzepatide (SC Weekly)")
                put("doseMg", 2.5)
                put("takenAtEpochSec", 1_765_000_000L)
                put("halfLifeHours", 120.0)
                put("doseAmount", 2.5)
                put("doseUnit", "MG")
                put("route", "SUBCUTANEOUS")
                put("formulation", "IMMEDIATE_RELEASE")
                put("fedState", "FASTED")
                put("scheduleId", "sched_v2")
                put("doseUnknown", false)
                put("note", "v2 weekly dose")
            }.toString()
            db.insertOrThrow(
                "dose_logs",
                null,
                ContentValues().apply {
                    put("id", "v2_tirz")
                    put("takenAt", 1_765_000_000L)
                    put("payload", payload)
                    put("dose_amount", 2.5)
                    put("dose_unit", "MG")
                    put("route", "SUBCUTANEOUS")
                    put("formulation", "IMMEDIATE_RELEASE")
                    put("fed_state", "FASTED")
                    put("schedule_id", "sched_v2")
                    put("dose_unknown", 0)
                    put("note", "v2 weekly dose")
                },
            )
            db.version = 2
        } finally {
            db.close()
        }
    }

    @Test
    fun `v1 and v2 SQLite databases migrate cleanly to v3 with idempotent re-open and Mac Bridge compatibility`() {
        val ctx = RuntimeEnvironment.getApplication()
        val v1Name = "goose_biohack_v1_to_v3_${UUID.randomUUID()}.sqlite"
        val v2Name = "goose_biohack_v2_to_v3_${UUID.randomUUID()}.sqlite"
        val v1File = ctx.getDatabasePath(v1Name)
        val v2File = ctx.getDatabasePath(v2Name)
        createPopulatedV1Database(v1File)
        createPopulatedV2Database(v2File)

        // 1. Upgrade v1 -> v3
        val v1Store = SqliteBiohackStore(ctx, v1Name)
        try {
            val loaded = v1Store.listAllDoses().single()
            assertEquals("v1_caff", loaded.id)
            assertEquals(120.0, loaded.doseMg, 1e-6)
            assertEquals(DoseSourceKind.MANUAL, loaded.sourceKind)
            assertNull(loaded.externalRefId)
            assertFalse(loaded.userModified)
        } finally {
            v1Store.close()
        }

        // 2. Upgrade v2 -> v3, then close & reopen to verify idempotency
        val v2Store = SqliteBiohackStore(ctx, v2Name)
        try {
            val loaded = v2Store.getDoseById("v2_tirz")
            assertNotNull(loaded)
            assertEquals(2.5, loaded!!.doseMg, 1e-6)
            assertEquals(DoseSourceKind.MANUAL, loaded.sourceKind)
            assertNull(loaded.externalRefId)
            assertFalse(loaded.userModified)
        } finally {
            v2Store.close()
        }

        val v2Reopened = SqliteBiohackStore(ctx, v2Name)
        try {
            assertEquals(1, v2Reopened.listAllDoses().size)
            val rawDb = SQLiteDatabase.openDatabase(v2File.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            try {
                assertEquals(SqliteBiohackStore.DB_VERSION, rawDb.version)

                val cols = mutableSetOf<String>()
                rawDb.rawQuery("PRAGMA table_info(dose_logs)", null).use { c ->
                    while (c.moveToNext()) cols.add(c.getString(1))
                }
                assertTrue(cols.containsAll(setOf("id", "takenAt", "payload", "source_kind", "external_ref_id", "user_modified")))

                val tables = mutableSetOf<String>()
                rawDb.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                    while (c.moveToNext()) tables.add(c.getString(0))
                }
                assertTrue("pk_dose_notes" in tables)
                assertTrue("pk_food_suppressions" in tables)

                val indexes = mutableSetOf<String>()
                rawDb.rawQuery("SELECT name FROM sqlite_master WHERE type = 'index'", null).use { c ->
                    while (c.moveToNext()) indexes.add(c.getString(0))
                }
                assertTrue("idx_doses_external_ref" in indexes)
                assertTrue("idx_pk_dose_notes_dose_time" in indexes)

                // Verify Mac Bridge contract: SELECT id, takenAt, json_extract(payload, '$.doseMg') FROM dose_logs
                rawDb.rawQuery("SELECT id, takenAt, payload FROM dose_logs WHERE id = 'v2_tirz'", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("v2_tirz", c.getString(0))
                    assertEquals(1_765_000_000L, c.getLong(1))
                    assertEquals(2.5, JSONObject(c.getString(2)).getDouble("doseMg"), 1e-6)
                }
            } finally {
                rawDb.close()
            }
        } finally {
            v2Reopened.close()
        }
    }

    @Test
    fun `v1, v2, and v3 vault JSON round-trip losslessly and reject SHA-256 tampering`() {
        val ctx = RuntimeEnvironment.getApplication()
        val sqliteSrc = SqliteBiohackStore(ctx, "vault_v3_src_${UUID.randomUUID()}.sqlite")
        val sqliteDst = SqliteBiohackStore(ctx, "vault_v3_dst_${UUID.randomUUID()}.sqlite")
        try {
            val pairs = listOf(
                InMemoryBiohackStore() to InMemoryBiohackStore(),
                sqliteSrc to sqliteDst,
            )
            for ((src, dst) in pairs) {
                val foodDose = DoseEvent(
                    id = "food:e1:caffeine",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 95.0,
                    takenAtEpochSec = 1_770_000_000L,
                    halfLifeHours = 5.5,
                    doseAmount = 95.0,
                    doseUnit = DoseUnit.MG,
                    sourceKind = DoseSourceKind.FOOD_LOG_ESTIMATED,
                    externalRefId = "food:e1:caffeine",
                    userModified = false,
                )
                assertEquals(FoodDoseUpsertStatus.INSERTED, src.upsertFoodDerivedDose(foodDose))
                src.insertDoseNote(
                    DoseSessionNote(
                        id = "note-1",
                        doseId = foodDose.id,
                        recordedAtEpochSec = 1_770_001_800L,
                        mood = DoseNoteMood.FOCUSED,
                        intensity = 4,
                        tags = listOf("smooth", "morning"),
                        text = "Steady focus",
                    ),
                )
                src.suppressExternalRef("food:e2:ethanol", BiohackStore.SUPPRESSION_REASON_USER_DELETED, 1_770_002_000L)

                val exportedV3 = src.exportBackupJson(nowMs = 1_800_000_000_000L)
                val root = JSONObject(exportedV3)
                assertEquals(BiohackJsonCodec.BACKUP_FORMAT, root.getString("format"))
                assertEquals(BiohackJsonCodec.BACKUP_SCHEMA_VERSION, root.getInt("schemaVersion"))

                // Tamper rejection leaves destination untouched
                dst.saveMetabolicLog(MetabolicDayLog(date = "2026-01-02", electrolytesMg = 250.0))
                val tampered = exportedV3.replace("Steady focus", "Tampered focus")
                try {
                    dst.importBackupJson(tampered)
                    fail("Expected tampered v3 vault to fail SHA-256 verification")
                } catch (e: BiohackBackupException) {
                    assertTrue(e.message!!.contains("checksum mismatch", ignoreCase = true))
                }
                assertTrue(dst.listAllDoses().isEmpty())
                assertTrue(dst.listAllDoseNotes().isEmpty())
                assertTrue(dst.listFoodSuppressions().isEmpty())

                // Clean current-version restore
                dst.clearAll()
                val summaryV3 = dst.importBackupJson(exportedV3)
                assertEquals(BiohackJsonCodec.BACKUP_SCHEMA_VERSION, summaryV3.schemaVersion)
                assertEquals(1, summaryV3.doseCount)
                assertEquals(1, summaryV3.doseNoteCount)
                assertEquals(1, summaryV3.foodSuppressionCount)
                assertEquals(src.listAllDoses(), dst.listAllDoses())
                assertEquals(src.listAllDoseNotes(), dst.listAllDoseNotes())
                assertEquals(src.listFoodSuppressions(), dst.listFoodSuppressions())

                // Authentic v2 vault JSON imports losslessly into v3 store
                val canonicalV2Payload =
                    """{"biomarkerPanels":[],"compoundOverrides":[],"customCompounds":[],"doses":[{"compoundId":"caffeine","compoundName":"Caffeine","doseAmount":100,"doseMg":100,"doseUnit":"MG","doseUnknown":false,"fedState":"AUTO","formulation":"IMMEDIATE_RELEASE","halfLifeHours":5.5,"id":"v2-d1","route":"ORAL","takenAtEpochSec":1760000000}],"evidenceLedger":[],"metabolicLogs":[],"observations":[],"protocols":[],"sailingSessions":[],"schedules":[],"stack":[]}"""
                val v2Sha = sha256(canonicalV2Payload)
                val v2Json = """
                    {
                      "format": "goose-biohack-vault-v2",
                      "schemaVersion": 2,
                      "exportedAtMs": 1760000000000,
                      "sha256": "$v2Sha",
                      "payload": $canonicalV2Payload
                    }
                """.trimIndent()
                dst.clearAll()
                val summaryV2 = dst.importBackupJson(v2Json)
                assertEquals(2, summaryV2.schemaVersion)
                assertEquals(1, summaryV2.doseCount)
                assertEquals(0, summaryV2.doseNoteCount)
                assertEquals(DoseSourceKind.MANUAL, dst.getDoseById("v2-d1")!!.sourceKind)

                // Authentic v1 vault JSON imports losslessly into v3 store
                val canonicalV1Payload =
                    """{"biomarkerPanels":[],"doses":[{"compoundId":"caffeine","compoundName":"Caffeine","doseMg":80,"halfLifeHours":5.5,"id":"v1-d1","takenAtEpochSec":1750000000}],"evidenceLedger":[],"metabolicLogs":[],"observations":[],"protocols":[],"sailingSessions":[],"stack":[]}"""
                val v1Sha = sha256(canonicalV1Payload)
                val v1Json = """
                    {
                      "format": "goose-biohack-vault-v1",
                      "schemaVersion": 1,
                      "exportedAtMs": 1750000000000,
                      "sha256": "$v1Sha",
                      "payload": $canonicalV1Payload
                    }
                """.trimIndent()
                dst.clearAll()
                val summaryV1 = dst.importBackupJson(v1Json)
                assertEquals(1, summaryV1.schemaVersion)
                assertEquals(1, summaryV1.doseCount)
                assertEquals(80.0, dst.getDoseById("v1-d1")!!.doseMg, 1e-6)
            }
        } finally {
            sqliteSrc.close()
            sqliteDst.close()
        }
    }

    @Test
    fun `food dose edit sets user_modified lock preserving notes, and delete records suppression and cascades notes`() {
        val ctx = RuntimeEnvironment.getApplication()
        val sqlite = SqliteBiohackStore(ctx, "food_lifecycle_${UUID.randomUUID()}.sqlite")
        try {
            val stores: List<BiohackStore> = listOf(InMemoryBiohackStore(), sqlite)
            for (store in stores) {
                val foodDose = DoseEvent(
                    id = "food:meal_99:caffeine",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 95.0,
                    takenAtEpochSec = 1_771_000_000L,
                    halfLifeHours = 5.5,
                    doseAmount = 95.0,
                    doseUnit = DoseUnit.MG,
                    sourceKind = DoseSourceKind.FOOD_LOG_ESTIMATED,
                    externalRefId = "food:meal_99:caffeine",
                )
                assertEquals(FoodDoseUpsertStatus.INSERTED, store.upsertFoodDerivedDose(foodDose))

                val note1 = DoseSessionNote(
                    id = "n1",
                    doseId = foodDose.id,
                    recordedAtEpochSec = 1_771_001_800L,
                    mood = DoseNoteMood.ENERGIZED,
                    intensity = 3,
                    text = "Alert",
                )
                val note2 = DoseSessionNote(
                    id = "n2",
                    doseId = foodDose.id,
                    recordedAtEpochSec = 1_771_003_600L,
                    mood = DoseNoteMood.CALM,
                    intensity = 2,
                    text = "Settled",
                )
                store.insertDoseNote(note2)
                store.insertDoseNote(note1)
                // Notes are returned chronologically
                assertEquals(listOf("n1", "n2"), store.getDoseNotes(foodDose.id).map { it.id })

                // Simulate editing via a form that doesn't forward sourceKind/externalRefId:
                // updateDose MUST preserve FOOD_LOG_ESTIMATED + externalRefId, set userModified = true, AND keep notes!
                store.updateDose(
                    DoseEvent(
                        id = foodDose.id,
                        compoundId = "caffeine",
                        compoundName = "Caffeine",
                        doseMg = 140.0,
                        takenAtEpochSec = 1_771_000_000L,
                        halfLifeHours = 5.5,
                        doseAmount = 140.0,
                        doseUnit = DoseUnit.MG,
                        note = "Actually a double shot",
                    ),
                )
                val edited = store.getDoseById(foodDose.id)!!
                assertEquals(140.0, edited.doseAmount, 1e-6)
                assertEquals(DoseSourceKind.FOOD_LOG_ESTIMATED, edited.sourceKind)
                assertEquals("food:meal_99:caffeine", edited.externalRefId)
                assertTrue(edited.userModified)
                assertEquals("Editing a dose must never wipe attached pk_dose_notes", 2, store.getDoseNotes(foodDose.id).size)

                // Subsequent food upsert MUST NOT overwrite user_modified dose
                assertEquals(
                    FoodDoseUpsertStatus.SKIPPED_USER_MODIFIED,
                    store.upsertFoodDerivedDose(foodDose.copy(doseMg = 90.0, doseAmount = 90.0)),
                )
                assertEquals(140.0, store.getDoseById(foodDose.id)!!.doseAmount, 1e-6)

                // Deleting single note works
                assertTrue(store.deleteDoseNote("n1"))
                assertEquals(listOf("n2"), store.getDoseNotes(foodDose.id).map { it.id })

                // Deleting FOOD_LOG_* dose auto-suppresses externalRefId and cascades remaining notes
                assertTrue(store.deleteDose(foodDose.id))
                assertNull(store.getDoseById(foodDose.id))
                assertTrue(store.getDoseNotes(foodDose.id).isEmpty())
                assertTrue(store.isExternalRefSuppressed("food:meal_99:caffeine"))
                assertEquals(
                    BiohackStore.SUPPRESSION_REASON_USER_DELETED,
                    store.listFoodSuppressions().single { it.externalRefId == "food:meal_99:caffeine" }.reason,
                )

                // Re-upserting suppressed food ref is rejected
                assertEquals(FoodDoseUpsertStatus.SKIPPED_SUPPRESSED, store.upsertFoodDerivedDose(foodDose))

                // Deleting a MANUAL dose does NOT create a food suppression
                val manual = DoseEvent(
                    id = "manual_1",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    takenAtEpochSec = 1_771_010_000L,
                    halfLifeHours = 5.5,
                    sourceKind = DoseSourceKind.MANUAL,
                )
                store.logDose(manual)
                assertTrue(store.deleteDose("manual_1"))
                assertEquals(1, store.listFoodSuppressions().size)
            }
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun `confirmScheduledDose and confirmScheduledStack are atomic and idempotent on double-tap`() {
        val ctx = RuntimeEnvironment.getApplication()
        val sqlite = SqliteBiohackStore(ctx, "sched_confirm_${UUID.randomUUID()}.sqlite")
        try {
            val stores: List<BiohackStore> = listOf(InMemoryBiohackStore(), sqlite)
            for (store in stores) {
                val slot1 = "sched:s_creatine:2026-12-01"
                val slot2 = "sched:s_vitd:2026-12-01"
                val item1 = ScheduledDoseConfirmation(
                    scheduleId = "s_creatine",
                    slotKey = slot1,
                    doseEvent = DoseEvent(
                        id = "confirm_1a",
                        compoundId = "creatine",
                        compoundName = "Creatine",
                        doseMg = 5_000.0,
                        takenAtEpochSec = 1_796_112_000L,
                        halfLifeHours = 0.0,
                        doseAmount = 5.0,
                        doseUnit = DoseUnit.G,
                    ),
                )
                val item2 = ScheduledDoseConfirmation(
                    scheduleId = "s_vitd",
                    slotKey = slot2,
                    doseEvent = DoseEvent(
                        id = "confirm_2a",
                        compoundId = "vitamin_d3",
                        compoundName = "Vitamin D3",
                        doseMg = 0.0,
                        takenAtEpochSec = 1_796_112_000L,
                        halfLifeHours = 0.0,
                        doseAmount = 4_000.0,
                        doseUnit = DoseUnit.IU,
                    ),
                )

                // First tap inserts both
                assertEquals(2, store.confirmScheduledStack(listOf(item1, item2)))
                assertEquals(2, store.listAllDoses().size)
                assertEquals(DoseSourceKind.SCHEDULE, store.findDoseByExternalRef(slot1)!!.sourceKind)

                // Double-tap with DIFFERENT event IDs but SAME slotKeys inserts ZERO duplicates!
                val repeat1 = item1.copy(doseEvent = item1.doseEvent.copy(id = "confirm_1b"))
                val repeat2 = item2.copy(doseEvent = item2.doseEvent.copy(id = "confirm_2b"))
                assertEquals(0, store.confirmScheduledStack(listOf(repeat1, repeat2)))
                assertFalse(store.confirmScheduledDose("s_creatine", slot1, repeat1.doseEvent))
                assertEquals(2, store.listAllDoses().size)
            }
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun `M1 regression editing a confirmed SCHEDULE dose preserves sourceKind, externalRefId, notes, and slot idempotency`() {
        val ctx = RuntimeEnvironment.getApplication()
        val sqlite = SqliteBiohackStore(ctx, "sched_edit_m1_${UUID.randomUUID()}.sqlite")
        try {
            val stores: List<BiohackStore> = listOf(InMemoryBiohackStore(), sqlite)
            for (store in stores) {
                val slotKey = "sched:s_tirz_m1:slot_4"
                val confirmed = DoseEvent(
                    id = slotKey,
                    compoundId = "tirzepatide_sc",
                    compoundName = "Tirzepatide (SC Weekly)",
                    doseMg = 5.0,
                    takenAtEpochSec = 1_796_112_000L,
                    halfLifeHours = 120.0,
                    doseAmount = 5.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.SUBCUTANEOUS,
                    scheduleId = "s_tirz_m1",
                    sourceKind = DoseSourceKind.SCHEDULE,
                    externalRefId = slotKey,
                )
                assertTrue(store.confirmScheduledDose("s_tirz_m1", slotKey, confirmed))
                store.insertDoseNote(
                    DoseSessionNote(
                        id = "note_tirz_m1",
                        doseId = slotKey,
                        recordedAtEpochSec = 1_796_115_600L,
                        mood = DoseNoteMood.SMOOTH,
                        intensity = 3,
                        text = "Left abdomen",
                    ),
                )

                // Simulate editing through a form (like GoosePkDoseSheet) that omits sourceKind/externalRefId/scheduleId
                // and shifts the injection timestamp by +48h.
                store.updateDose(
                    DoseEvent(
                        id = slotKey,
                        compoundId = "tirzepatide_sc",
                        compoundName = "Tirzepatide (SC Weekly)",
                        doseMg = 5.0,
                        takenAtEpochSec = 1_796_112_000L + 48L * 3_600L,
                        halfLifeHours = 120.0,
                        doseAmount = 5.0,
                        doseUnit = DoseUnit.MG,
                        route = Route.SUBCUTANEOUS,
                        note = "Shifted shot time",
                    ),
                )

                val edited = store.getDoseById(slotKey)!!
                assertEquals(DoseSourceKind.SCHEDULE, edited.sourceKind)
                assertEquals(slotKey, edited.externalRefId)
                assertEquals("s_tirz_m1", edited.scheduleId)
                assertTrue(edited.userModified)
                assertEquals("Shifted shot time", edited.note)
                assertEquals(1, store.getDoseNotes(slotKey).size)

                // Re-confirming the same slotKey with a new ID MUST still be rejected as a duplicate!
                assertFalse(
                    store.confirmScheduledDose(
                        scheduleId = "s_tirz_m1",
                        slotKey = slotKey,
                        doseEvent = confirmed.copy(id = "duplicate_after_edit"),
                    ),
                )
                assertEquals(1, store.listAllDoses().size)
            }
        } finally {
            sqlite.close()
        }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
