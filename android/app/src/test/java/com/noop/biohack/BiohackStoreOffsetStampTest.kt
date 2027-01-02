package com.noop.biohack

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.pk.DoseNight
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkSimilarDayMatcher
import com.noop.biohack.pk.Route
import com.noop.concierge.buildConciergeCaffeineDoseEvent
import com.noop.data.buildCheckInCaffeineDoseEvent
import com.noop.data.buildDraftCaffeinePreviewEvents
import com.noop.ui.biohack.createDoseEventForSpec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID

/**
 * BIO-3 P1-C verification:
 * - [BiohackStore] choke-point (`logDose`, `logDoseStack`, `updateDose`) across InMemory & SQLite
 * - Explicit `utcOffsetSeconds` across all 6 direct `DoseEvent` writers
 * - [CoreBiohackStore] legacy offset-stamp compatibility (`integrity_check = ok`, 0 lost rows)
 * - `-8h` westward timezone shift yields 0% morning dose mis-pairing
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackStoreOffsetStampTest {

    private fun withDefaultTimeZone(zoneId: String, block: (ZoneId) -> Unit) {
        val previous = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
        try {
            block(ZoneId.of(zoneId))
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    private fun runAgainstBothStores(block: (BiohackStore) -> Unit) {
        block(InMemoryBiohackStore())
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "offset_choke_${UUID.randomUUID()}.sqlite"
        val sqlite = FakeCoreBiohackSeam.openStore(ctx, dbName)
        try {
            block(sqlite)
        } finally {
            sqlite.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun biohackStoreChokePointStampsNullOffsetOnLogStackAndUpdateWithoutOverwritingExplicitOffset() {
        withDefaultTimeZone("America/Los_Angeles") { _ ->
            val winterTs = Instant.parse("2026-12-01T16:00:00Z").epochSecond // PST -08:00 (-28800)
            val summerTs = Instant.parse("2026-07-01T16:00:00Z").epochSecond // PDT -07:00 (-25200)
            runAgainstBothStores { store ->
                val unstamped = DoseEvent(
                    id = "choke_null",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    takenAtEpochSec = winterTs,
                    halfLifeHours = 5.5,
                )
                store.logDose(unstamped)
                // Idempotent replay with original utcOffsetSeconds = null succeeds.
                store.logDose(unstamped)
                val loaded = store.getDoseById("choke_null")!!
                assertEquals(-28_800, loaded.utcOffsetSeconds)

                // Explicit non-null offset is preserved untouched.
                val explicit = DoseEvent(
                    id = "choke_explicit",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 80.0,
                    takenAtEpochSec = winterTs,
                    halfLifeHours = 5.5,
                    utcOffsetSeconds = 32_400,
                )
                store.logDose(explicit)
                assertEquals(32_400, store.getDoseById("choke_explicit")!!.utcOffsetSeconds)

                // logDoseStack stamps all unstamped members and allows replay.
                val stackMembers = listOf(
                    DoseEvent("stack_a", "caffeine", "Caffeine", 100.0, summerTs, 5.5),
                    DoseEvent("stack_b", "l_theanine", "L-Theanine", 200.0, summerTs, 3.0),
                )
                val recipe = StackRecipe("Morning", "morning_sig")
                assertTrue(store.logDoseStack(recipe, stackMembers))
                assertFalse(store.logDoseStack(recipe, stackMembers))
                assertEquals(-25_200, store.getDoseById("stack_a")!!.utcOffsetSeconds)
                assertEquals(-25_200, store.getDoseById("stack_b")!!.utcOffsetSeconds)

                // updateDose with unchanged takenAt preserves historical explicit offset even if incoming omits it.
                store.updateDose(explicit.copy(note = "Edited note", utcOffsetSeconds = null))
                assertEquals(32_400, store.getDoseById("choke_explicit")!!.utcOffsetSeconds)

                // updateDose with changed takenAt and incoming null stamps current default zone at new takenAt.
                store.updateDose(explicit.copy(takenAtEpochSec = summerTs, utcOffsetSeconds = null))
                assertEquals(-25_200, store.getDoseById("choke_explicit")!!.utcOffsetSeconds)

                // Exported JSON payloads carry utcOffsetSeconds.
                val payloads = store.doseExportPayloads().associate {
                    val obj = JSONObject(it)
                    obj.getString("id") to obj
                }
                assertEquals(-28_800, payloads.getValue("choke_null").getInt("utcOffsetSeconds"))
                assertEquals(-25_200, payloads.getValue("stack_a").getInt("utcOffsetSeconds"))
                assertEquals(-25_200, payloads.getValue("choke_explicit").getInt("utcOffsetSeconds"))
            }
        }
    }

    @Test
    fun allDirectWritersStampExplicitUtcOffsetSeconds() = runBlocking {
        val takenAtWinter = Instant.parse("2026-12-01T16:00:00Z").epochSecond // LA = -28800, Tokyo = +32400
        val takenAtSummer = Instant.parse("2026-07-01T16:00:00Z").epochSecond // LA = -25200
        val laZone = ZoneId.of("America/Los_Angeles")
        val tokyoZone = ZoneId.of("Asia/Tokyo")

        // 1. PkSnapshotLoader.PkPendingScheduleItem.toConfirmDoseEvent / toConfirmation
        val pending = PkPendingScheduleItem(
            phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
            scheduleId = "sched_creatine",
            slotKey = "sched:sched_creatine:2026-12-01",
            compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
            compoundName = ClinicalCatalog.CREATINE_MONOHYDRATE.name,
            doseQuantity = DoseQuantity(5.0, DoseUnit.G),
            scheduledEpochSec = takenAtWinter,
            stepIndex = 0,
            stepLabel = "Daily 5 g",
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = 0.0,
        )
        assertEquals(-28_800, pending.toConfirmDoseEvent(takenAtWinter, laZone).utcOffsetSeconds)
        assertEquals(-25_200, pending.toConfirmation(takenAtSummer, laZone).doseEvent.utcOffsetSeconds)

        // 2. JournalConfirmSheet draft caffeine preview events
        val proposal = CaffeineDoseProposal(
            count = 1,
            doseMgEach = 100.0,
            inferredEpochSec = takenAtWinter,
            label = "Espresso",
        )
        val previewEvents = buildDraftCaffeinePreviewEvents(listOf(proposal), tokyoZone)
        assertEquals(32_400, previewEvents.single().utcOffsetSeconds)

        // 3. JournalCheckInModels check-in writer
        assertEquals(-28_800, buildCheckInCaffeineDoseEvent("2026-12-01", 0, proposal, laZone).utcOffsetSeconds)

        // 4. SubstancePresets.createDoseEventForSpec
        withDefaultTimeZone("America/Los_Angeles") {
            val presetWinter = createDoseEventForSpec(
                id = "preset_w",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(100.0, DoseUnit.MG),
                takenAtEpochSec = takenAtWinter,
            )
            val presetSummer = createDoseEventForSpec(
                id = "preset_s",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(100.0, DoseUnit.MG),
                takenAtEpochSec = takenAtSummer,
            )
            assertEquals(-28_800, presetWinter.utcOffsetSeconds)
            assertEquals(-25_200, presetSummer.utcOffsetSeconds)

            // 5. ConciergeCardExecutor caffeine writer
            assertEquals(-28_800, buildConciergeCaffeineDoseEvent("2026-12-01", 0, proposal).utcOffsetSeconds)
        }
    }

    @org.junit.Ignore("Retired with Kotlin SqliteBiohackStore in Wave A2b; SQLite v1->v6 on-open offset backfill is covered by Swift GooseBiohackTests/DoseUtcOffsetBackfillTests.swift")
    @Test
    fun sqliteOnOpenLegacyBackfillPopulatesMissingAndNullOffsetsIdempotentlyWithOkIntegrity() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "legacy_offset_backfill_${UUID.randomUUID()}.sqlite"
        val dbFile = ctx.getDatabasePath(dbName)
        try {
            // Seed a legacy v5 database whose dose_logs rows lack utcOffsetSeconds or have null.
            FakeCoreBiohackSeam.openStore(ctx, dbName).apply { listAllDoses() }.close()
            val winterTs = Instant.parse("2026-12-01T16:00:00Z").epochSecond // LA = -28800
            val summerTs = Instant.parse("2026-07-01T16:00:00Z").epochSecond // LA = -25200
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                fun insertRawRow(id: String, takenAt: Long, payload: JSONObject) {
                    db.insertOrThrow(
                        "dose_logs",
                        null,
                        ContentValues().apply {
                            put("id", id)
                            put("takenAt", takenAt)
                            put("payload", payload.toString())
                        },
                    )
                }
                insertRawRow(
                    id = "legacy_missing",
                    takenAt = winterTs,
                    payload = JSONObject()
                        .put("id", "legacy_missing")
                        .put("compoundId", "caffeine")
                        .put("compoundName", "Caffeine")
                        .put("doseMg", 100.0)
                        .put("takenAtEpochSec", winterTs)
                        .put("halfLifeHours", 5.5),
                )
                insertRawRow(
                    id = "legacy_null",
                    takenAt = summerTs,
                    payload = JSONObject()
                        .put("id", "legacy_null")
                        .put("compoundId", "l_theanine")
                        .put("compoundName", "L-Theanine")
                        .put("doseMg", 200.0)
                        .put("takenAtEpochSec", summerTs)
                        .put("halfLifeHours", 3.0)
                        .put("utcOffsetSeconds", JSONObject.NULL),
                )
                insertRawRow(
                    id = "legacy_already_stamped",
                    takenAt = winterTs,
                    payload = JSONObject()
                        .put("id", "legacy_already_stamped")
                        .put("compoundId", "creatine")
                        .put("compoundName", "Creatine")
                        .put("doseMg", 5000.0)
                        .put("takenAtEpochSec", winterTs)
                        .put("halfLifeHours", 0.0)
                        .put("utcOffsetSeconds", -18_000),
                )
            }

            // First open in America/Los_Angeles backfills missing & null rows in one transaction. The rows were written
            // from outside after this process's first open, so start as a new process would (the backfill runs once per
            // process per file).
            FakeCoreBiohackSeam.install()
            withDefaultTimeZone("America/Los_Angeles") {
                FakeCoreBiohackSeam.openStore(ctx, dbName).use { store ->
                    val doses = store.listAllDoses().associateBy { it.id }
                    assertEquals(3, doses.size)
                    assertEquals(-28_800, doses.getValue("legacy_missing").utcOffsetSeconds)
                    assertEquals(-25_200, doses.getValue("legacy_null").utcOffsetSeconds)
                    assertEquals(-18_000, doses.getValue("legacy_already_stamped").utcOffsetSeconds)
                }
            }

            // Reopen in a completely different timezone (Asia/Tokyo), as a new process: idempotent, 0 rows overwritten, integrity ok.
            FakeCoreBiohackSeam.install()
            withDefaultTimeZone("Asia/Tokyo") {
                FakeCoreBiohackSeam.openStore(ctx, dbName).use { store ->
                    val doses = store.listAllDoses().associateBy { it.id }
                    assertEquals(3, doses.size)
                    assertEquals(-28_800, doses.getValue("legacy_missing").utcOffsetSeconds)
                    assertEquals(-25_200, doses.getValue("legacy_null").utcOffsetSeconds)
                    assertEquals(-18_000, doses.getValue("legacy_already_stamped").utcOffsetSeconds)
                }
            }

            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
                rawDb.rawQuery("PRAGMA integrity_check", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("ok", c.getString(0))
                }
                val rawPayloads = mutableMapOf<String, JSONObject>()
                rawDb.rawQuery("SELECT id, payload FROM dose_logs", null).use { c ->
                    while (c.moveToNext()) rawPayloads[c.getString(0)] = JSONObject(c.getString(1))
                }
                assertEquals(3, rawPayloads.size)
                assertEquals(-28_800, rawPayloads.getValue("legacy_missing").getInt("utcOffsetSeconds"))
                assertEquals(-25_200, rawPayloads.getValue("legacy_null").getInt("utcOffsetSeconds"))
                assertEquals(-18_000, rawPayloads.getValue("legacy_already_stamped").getInt("utcOffsetSeconds"))
            }
        } finally {
            ctx.deleteDatabase(dbName)
        }
    }

    @org.junit.Ignore("Retired with Kotlin SqliteBiohackStore in Wave A2b; SQLite on-open backfill is covered by Swift GooseBiohackTests/DoseUtcOffsetBackfillTests.swift")
    @Test
    fun theLegacyOffsetBackfillRunsOncePerProcessAndAgainForAReplacedFile() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "offset_backfill_once_${UUID.randomUUID()}.sqlite"
        val dbFile = ctx.getDatabasePath(dbName)
        val winterTs = Instant.parse("2026-12-01T16:00:00Z").epochSecond // LA = -28800
        fun insertLegacyRow(id: String) {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.insertOrThrow("dose_logs", null, ContentValues().apply {
                    put("id", id)
                    put("takenAt", winterTs)
                    put("payload", JSONObject().put("id", id).put("compoundId", "caffeine").put("compoundName", "Caffeine")
                        .put("doseMg", 100.0).put("takenAtEpochSec", winterTs).put("halfLifeHours", 5.5).toString())
                })
            }
        }
        try {
            withDefaultTimeZone("America/Los_Angeles") {
                val store = FakeCoreBiohackSeam.openStore(ctx, dbName)
                try {
                    store.listAllDoses() // the first open in this process back-fills (nothing to do yet)
                    store.close()
                    insertLegacyRow("arrived_after_first_open")
                    // A reopen in the same process (as after every biohack op) does not rescan.
                    assertEquals(null, store.getDoseById("arrived_after_first_open")!!.utcOffsetSeconds)
                    // The file is replaced (restore, rollback): the next open back-fills again.
                    BiohackStoreProvider.replaceMountedDatabase { insertLegacyRow("arrived_with_a_replaced_file") }
                    val doses = store.listAllDoses().associateBy { it.id }
                    assertEquals(-28_800, doses.getValue("arrived_after_first_open").utcOffsetSeconds)
                    assertEquals(-28_800, doses.getValue("arrived_with_a_replaced_file").utcOffsetSeconds)
                } finally {
                    store.close()
                }
                // An upgrade is a new process over an older build's file: its first open back-fills.
                insertLegacyRow("arrived_before_upgrade")
                FakeCoreBiohackSeam.install() // what a new process starts with
                FakeCoreBiohackSeam.openStore(ctx, dbName).use { upgraded ->
                    assertEquals(-28_800, upgraded.getDoseById("arrived_before_upgrade")!!.utcOffsetSeconds)
                }
            }
        } finally {
            FakeCoreBiohackSeam.install()
            ctx.deleteDatabase(dbName)
        }
    }

    @org.junit.Ignore("Retired with Kotlin SqliteBiohackStore in Wave A2b; SQLite v1->v6 upgrade is covered by Swift GooseBiohackTests/BiohackSchemaTests.swift")
    @Test
    fun v1LegacyUpgradeAndBackfillPreservesAllRowsWithOkIntegrity() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "legacy_v1_offset_${UUID.randomUUID()}.sqlite"
        val dbFile = ctx.getDatabasePath(dbName)
        try {
            dbFile.parentFile?.mkdirs()
            val v1Ts = Instant.parse("2026-12-01T16:00:00Z").epochSecond
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.execSQL("CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)")
                db.execSQL("CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
                val payload = JSONObject()
                    .put("id", "v1_caff")
                    .put("compoundId", "caffeine")
                    .put("compoundName", "Caffeine")
                    .put("doseMg", 120.0)
                    .put("takenAtEpochSec", v1Ts)
                    .put("halfLifeHours", 5.5)
                    .toString()
                db.insertOrThrow(
                    "dose_logs",
                    null,
                    ContentValues().apply {
                        put("id", "v1_caff")
                        put("takenAt", v1Ts)
                        put("payload", payload)
                    },
                )
                db.version = 1
            }

            withDefaultTimeZone("America/Los_Angeles") {
                FakeCoreBiohackSeam.openStore(ctx, dbName).use { store ->
                    val rows = store.listAllDoses()
                    assertEquals(1, rows.size)
                    assertEquals("v1_caff", rows.single().id)
                    assertEquals(-28_800, rows.single().utcOffsetSeconds)
                }
            }

            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
                assertEquals(BiohackStoreProvider.DB_VERSION, rawDb.version)
                rawDb.rawQuery("PRAGMA integrity_check", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("ok", c.getString(0))
                }
            }
        } finally {
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun westwardMinus8HourJumpProducesZeroMorningDoseNightMispairing() {
        val homeZone = ZoneOffset.UTC
        val deviceWestwardZone = ZoneOffset.ofHours(-8)
        val anchorDay = LocalDate.of(2026, 12, 15)
        val store = InMemoryBiohackStore()

        // Capture 14 days of 08:00 AM doses while device is in home zone (UTC+0).
        // Under an -8h westward shift without capture offset, 08:00 UTC reads as 00:00 (< 05:00 cutoff),
        // mis-pairing 100% of morning doses to the prior night!
        val outcomes = linkedMapOf<String, PkDayBodyOutcome>()
        withDefaultTimeZone("UTC") {
            for (d in 0..13) {
                val doseDay = anchorDay.minusDays(d.toLong())
                val takenAt = doseDay.atTime(8, 0).atZone(homeZone).toEpochSecond()
                store.logDose(
                    DoseEvent(
                        id = "am_caff_$d",
                        compoundId = ClinicalCatalog.CAFFEINE.id,
                        compoundName = ClinicalCatalog.CAFFEINE.name,
                        doseMg = 120.0,
                        takenAtEpochSec = takenAt,
                        halfLifeHours = 5.5,
                    ),
                )
                outcomes[doseDay.toString()] = PkDayBodyOutcome(
                    dayIso = doseDay.toString(),
                    deepMinutes = 62.0,
                    hrvMs = 54.0,
                    recoveryPct = 68.0,
                )
            }
        }

        // Simulate device flying -8h westward before pairing and similar-day lookup.
        val allDoses = store.listAllDoses()
        assertEquals(14, allDoses.size)
        var mispairedWithCaptureZone = 0
        var mispairedWithoutCaptureZone = 0
        for (dose in allDoses) {
            val expectedWakeDate = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(homeZone).toLocalDate().plusDays(1)
            val actualWakeDate = DoseNight.wakeDate(dose.takenAtEpochSec, dose.captureZoneOr(deviceWestwardZone))
            if (actualWakeDate != expectedWakeDate) mispairedWithCaptureZone++
            val unStampedWakeDate = DoseNight.wakeDate(dose.takenAtEpochSec, deviceWestwardZone)
            if (unStampedWakeDate != expectedWakeDate) mispairedWithoutCaptureZone++
        }
        assertEquals(0, mispairedWithCaptureZone)
        assertEquals(14, mispairedWithoutCaptureZone)

        val target = allDoses.first { it.id == "am_caff_0" }
        val candidates = allDoses.filter { it.id != target.id }
        val matches = PkSimilarDayMatcher.findSimilarDays(
            targetDose = target,
            candidateDoses = candidates,
            outcomesByDayIso = outcomes,
            compoundSpec = ClinicalCatalog.CAFFEINE,
            zoneId = deviceWestwardZone,
            maxMatches = 13,
        )
        assertEquals(13, matches.size)
        assertTrue(matches.all { it.timeDiffMinutes == 0 })
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
