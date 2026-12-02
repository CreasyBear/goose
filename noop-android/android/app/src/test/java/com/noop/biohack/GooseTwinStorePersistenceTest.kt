package com.noop.biohack

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.twin.CritterSpeciesId
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.SpeciationLineage
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinVoiceRegister
import com.noop.core.CoreBackup
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * RC-H12 Lane 1B additive persistence & `.noopbak` portability verification:
 * - Idempotent `goose_twin_state` creation preserving `SqliteBiohackStore.DB_VERSION` (`0` twin-specific migrations)
 * - Compact `~300-600 B` JSON payload round-trip via off-Main `Dispatchers.IO` `loadTwinState()` / `saveTwinState()`
 * - Fail-closed parsing on corrupted `payload_json` (never crashes)
 * - `.noopbak` sidecar `VACUUM INTO` + API 26-29 WAL-checkpoint snapshot & `CoreBackup.restoreSqliteSidecar` round-trip
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseTwinStorePersistenceTest {

    private fun sampleVeteranState(): GooseTwinPersistedState = GooseTwinPersistedState(
        schemaVersion = 1,
        vaultSeedHex = "9e3779b97f4a7c15",
        genesisReplayedAtEpochSec = 1_796_134_020L,
        lastEvaluatedDayIso = "2026-12-01",
        lifetimeXp = 11_420L,
        level = 45,
        activeLineage = SpeciationLineage.ADMIRAL_PETREL,
        activeStage = 4,
        chimeraSecondary = SpeciationLineage.MAD_LAB,
        unlockedGearMask = TwinPropId.entries.fold(0L) { acc, prop -> acc or prop.bitMask },
        unlockedSpecimensMask = 904_812,
        species = CritterSpeciesId.STARTER_GOOSE,
        pinnedHeadOverride = TwinPropId.CAPTAINS_HAT,
        pinnedMountOverride = TwinPropId.TACKING_DINGHY_MOUNT,
        voiceRegister = TwinVoiceRegister.TARS_70_DEFAULT,
        updatedEpochSec = 1_796_134_500L,
    )

    @Test
    fun roundTripTwinStateAcrossInMemoryAndSqliteWithCompactJsonAndIoHelpers() = runBlocking {
        val expected = sampleVeteranState()
        val encoded = GooseTwinStateJsonCodec.encode(expected)
        val byteLen = encoded.toByteArray(Charsets.UTF_8).size
        assertTrue("Expected compact payload <= 640 bytes, got $byteLen B: $encoded", byteLen in 120..640)

        // 1. InMemoryBiohackStore round-trip via suspend Dispatchers.IO helpers
        val memStore = InMemoryBiohackStore()
        assertNull(memStore.loadTwinState())
        memStore.saveTwinState(expected)
        assertEquals(expected, memStore.loadTwinState())
        memStore.clearAll()
        assertNull(memStore.loadTwinState())

        // 2. SqliteBiohackStore round-trip preserving SqliteBiohackStore.DB_VERSION (no twin migration)
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "goose_twin_rt_${UUID.randomUUID()}.sqlite"
        val dbFile = ctx.getDatabasePath(dbName)
        val store = SqliteBiohackStore(ctx, dbName)
        try {
            assertNull(store.loadTwinState())
            store.saveTwinState(expected)
            assertEquals(expected, store.loadTwinState())
        } finally {
            store.close()
        }

        // Reopen fresh instance & inspect raw SQLite version + table schema
        val reopened = SqliteBiohackStore(ctx, dbName)
        try {
            assertEquals(expected, reopened.loadTwinState())
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
                assertEquals(SqliteBiohackStore.DB_VERSION, raw.version)
                val cols = mutableSetOf<String>()
                raw.rawQuery("PRAGMA table_info(goose_twin_state)", null).use { c ->
                    while (c.moveToNext()) cols.add(c.getString(1))
                }
                assertEquals(
                    setOf("state_key", "schema_version", "payload_json", "updated_epoch_sec"),
                    cols,
                )
            }
        } finally {
            reopened.close()
        }
    }

    @Test
    fun existingLegacyDatabaseWithoutTwinTableOpensIdempotentlyAtCurrentVersion() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "goose_twin_legacy_v3_${UUID.randomUUID()}.sqlite"
        val dbFile = ctx.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Create a pre-RC-H12 v3 database with zero goose_twin_state table
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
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
            db.version = 3
        }

        val store = SqliteBiohackStore(ctx, dbName)
        try {
            val state = sampleVeteranState()
            store.saveTwinState(state)
            assertEquals(state, store.loadTwinState())
        } finally {
            store.close()
        }

        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(SqliteBiohackStore.DB_VERSION, raw.version)
        }
    }

    @Test
    fun corruptedTwinJsonFailsClosedWithoutThrowing() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "goose_twin_corrupt_${UUID.randomUUID()}.sqlite"
        val store = SqliteBiohackStore(ctx, dbName)
        try {
            store.writeTwinStateJson("{not valid json!!", updatedEpochSec = 100L)
            assertNull(store.readTwinState())
            val fallback = GooseTwinStateJsonCodec.decodeOrDefault(store.readTwinStateJson())
            assertEquals(GooseTwinPersistedState(), fallback)

            // Unknown schema version < 1 also fails closed
            store.writeTwinStateJson("""{"v":0,"xp":100}""", updatedEpochSec = 101L)
            assertNull(store.readTwinState())

            // Cross-socket or eye-bridge tampered pins are stripped cleanly on decode
            store.writeTwinStateJson(
                """{"v":1,"xp":100,"lv":5,"headPin":"TACKING_DINGHY_MOUNT","mountPin":"CAPTAINS_HAT"}""",
                updatedEpochSec = 102L,
            )
            val decodedBadPins = store.readTwinState()
            assertNotNull(decodedBadPins)
            assertNull(decodedBadPins!!.pinnedHeadOverride)
            assertNull(decodedBadPins.pinnedMountOverride)

            store.writeTwinStateJson(
                """{"v":1,"xp":100,"lv":5,"headPin":"LAB_GOGGLES"}""",
                updatedEpochSec = 103L,
            )
            val decodedEyePin = store.readTwinState()
            assertNotNull(decodedEyePin)
            assertNull(decodedEyePin!!.pinnedHeadOverride)
        } finally {
            store.close()
        }
    }

    @Test
    fun noopbakSnapshotAndRestoreRoundTripPreservesTwinStateAcrossVacuumAndLegacyFallback() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val srcName = "goose_twin_bak_src_${UUID.randomUUID()}.sqlite"
        val dstVacuumName = "goose_twin_bak_dst_vac_${UUID.randomUUID()}.sqlite"
        val dstLegacyName = "goose_twin_bak_dst_leg_${UUID.randomUUID()}.sqlite"

        val expected = sampleVeteranState()
        val stagedVacuum = File(ctx.cacheDir, "staged_vac_${UUID.randomUUID()}.sqlite")
        val stagedLegacy = File(ctx.cacheDir, "staged_leg_${UUID.randomUUID()}.sqlite")

        val src = SqliteBiohackStore(ctx, srcName)
        try {
            src.saveTwinState(expected)
            assertTrue(src.snapshotTo(stagedVacuum))

            src.forceLegacySnapshotFallback = true
            assertTrue(src.snapshotTo(stagedLegacy))
        } finally {
            src.close()
        }

        // Restore both snapshots through CoreBackup.restoreSqliteSidecar
        val dstVacFile = ctx.getDatabasePath(dstVacuumName)
        val dstLegFile = ctx.getDatabasePath(dstLegacyName)
        assertTrue(CoreBackup.restoreSqliteSidecar(stagedVacuum, dstVacFile))
        assertTrue(CoreBackup.restoreSqliteSidecar(stagedLegacy, dstLegFile))

        val restoredVac = SqliteBiohackStore(ctx, dstVacuumName)
        val restoredLeg = SqliteBiohackStore(ctx, dstLegacyName)
        try {
            assertEquals(expected, restoredVac.loadTwinState())
            assertEquals(expected, restoredLeg.loadTwinState())
            assertNotNull(restoredVac.readTwinStateJson())
            assertEquals(restoredVac.readTwinStateJson(), restoredLeg.readTwinStateJson())
        } finally {
            restoredVac.close()
            restoredLeg.close()
            stagedVacuum.delete()
            stagedLegacy.delete()
        }
    }
}
