package com.noop.biohack

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Way-out behaviour proof, audit finding 7 "deleting a dose logged before this update shows an error first".
 *
 * Doses logged on main have no capture record: the v5 migration only creates `pk_dose_captures`
 * (BiohackStore.kt:3773, DoseCaptureRecord.kt:95-98) and backfills nothing. `deleteDoseForUndo` throws
 * `UnknownSupplyHistory` for such a dose whenever its compound has a supply counter (BiohackStore.kt:2660-2662),
 * and `deleteDose` goes through it (:2652).
 *
 * Expected to FAIL on rc-h16 (throws "The original supply debit is unknown."). Not run: written without a build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WayOutLegacyDoseDeleteProofTest {

    @Test fun aDoseLoggedBeforeTheLedgerCanBeDeletedWhileItsCompoundHasASupplyCounter() {
        val ctx = RuntimeEnvironment.getApplication()
        val name = "way_out_legacy_delete_${UUID.randomUUID()}.sqlite"
        writeMainEraDatabase(ctx.getDatabasePath(name))
        val store = SqliteBiohackStore(ctx, name)
        try {
            store.upsertInventory(PkInventoryItem("caffeine", "mg", 1_000.0))
            assertTrue(store.deleteDose("legacy_caff"))
            assertNull(store.getDoseById("legacy_caff"))
        } finally {
            store.close()
        }
    }

    // Same shape as BiohackStoreV3MigrationTest's v1 fixture: one dose row, no capture table.
    private fun writeMainEraDatabase(file: java.io.File) {
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.execSQL("CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)")
            db.execSQL("CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            val payload = JSONObject()
                .put("id", "legacy_caff")
                .put("compoundId", "caffeine")
                .put("compoundName", "Caffeine")
                .put("doseMg", 120.0)
                .put("takenAtEpochSec", 1_760_000_000L)
                .put("halfLifeHours", 5.5)
                .toString()
            db.insertOrThrow("dose_logs", null, ContentValues().apply {
                put("id", "legacy_caff")
                put("takenAt", 1_760_000_000L)
                put("payload", payload)
            })
            db.version = 1
        } finally {
            db.close()
        }
    }
}
