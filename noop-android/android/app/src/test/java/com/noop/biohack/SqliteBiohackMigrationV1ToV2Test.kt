package com.noop.biohack

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSteadyState
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Falsifier `PK-F11`: proves a real v1 `goose_biohack.sqlite` upgrades cleanly to v2, preserving
 * 100% of v1 rows, backfilling additive `dose_logs` columns, enabling custom compounds, personal
 * `USER_OVERRIDE` half-lives, multi-step titration schedules, and `PkSteadyState` lookback queries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SqliteBiohackMigrationV1ToV2Test {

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

            // Seed v1 rows using exact legacy 6-field dose_logs JSON format
            val v1StackPayload = JSONObject().apply {
                put("id", "caffeine")
                put("name", "Caffeine")
                put("defaultDoseMg", 100.0)
                put("halfLifeHours", 5.5)
                put("timingLabel", "Before 2 PM")
                put("active", true)
            }.toString()
            db.insertOrThrow(
                "stack_items",
                null,
                ContentValues().apply {
                    put("id", "caffeine")
                    put("payload", v1StackPayload)
                },
            )

            val v1Dose1Payload = JSONObject().apply {
                put("id", "v1_dose_caff")
                put("compoundId", "caffeine")
                put("compoundName", "Caffeine")
                put("doseMg", 150.0)
                put("takenAtEpochSec", 1_760_000_000L)
                put("halfLifeHours", 5.5)
            }.toString()
            db.insertOrThrow(
                "dose_logs",
                null,
                ContentValues().apply {
                    put("id", "v1_dose_caff")
                    put("takenAt", 1_760_000_000L)
                    put("payload", v1Dose1Payload)
                },
            )

            val v1Dose2Payload = JSONObject().apply {
                put("id", "v1_dose_mag")
                put("compoundId", "magnesium_l_threonate")
                put("compoundName", "Mg L-Threonate")
                put("doseMg", 144.0)
                put("takenAtEpochSec", 1_760_040_000L)
                put("halfLifeHours", 6.0)
            }.toString()
            db.insertOrThrow(
                "dose_logs",
                null,
                ContentValues().apply {
                    put("id", "v1_dose_mag")
                    put("takenAt", 1_760_040_000L)
                    put("payload", v1Dose2Payload)
                },
            )

            val v1MetabolicPayload = JSONObject().apply {
                put("date", "2026-10-10")
                put("lastMealEpochSec", 1_760_030_000L)
                put("bedtimeEpochSec", 1_760_042_000L)
                put("alcoholUnits", 1.0)
                put("electrolytesMg", 750.0)
                put("rhrNadirOffsetHours", 3.6)
                put("notes", "Legacy v1 metabolic row")
            }.toString()
            db.insertOrThrow(
                "metabolic_logs",
                null,
                ContentValues().apply {
                    put("id", "2026-10-10")
                    put("payload", v1MetabolicPayload)
                },
            )

            db.version = 1
        } finally {
            db.close()
        }
    }

    @org.junit.Ignore("Retired with Kotlin SqliteBiohackStore in Wave A2b; SQLite v1->v6 DDL migration is covered by Swift GooseBiohackTests/BiohackSchemaTests.swift")
    @Test
    fun `v1 database upgrades cleanly to v2 preserving all v1 rows and enabling v2 PK features`() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "goose_biohack_mig_${UUID.randomUUID()}.sqlite"
        val dbFile = ctx.getDatabasePath(dbName)
        createPopulatedV1Database(dbFile)

        val store = FakeCoreBiohackSeam.openStore(ctx, dbName)
        try {
            // 1. Verify 100% of v1 rows survived upgrade intact
            val stack = store.listStack()
            assertEquals(1, stack.size)
            assertEquals("caffeine", stack.single().id)

            val doses = store.listAllDoses()
            assertEquals(2, doses.size)
            assertEquals("v1_dose_caff", doses[0].id)
            assertEquals(150.0, doses[0].doseMg, 1e-6)
            assertEquals(150.0, doses[0].doseAmount, 1e-6)
            assertEquals(DoseUnit.MG, doses[0].doseUnit)
            assertEquals(Route.ORAL, doses[0].route)
            assertEquals(Formulation.IMMEDIATE_RELEASE, doses[0].formulation)
            assertEquals(FedState.AUTO, doses[0].fedState)
            assertEquals("v1_dose_mag", doses[1].id)
            assertEquals(144.0, doses[1].doseMg, 1e-6)

            val metabolic = store.metabolicLog("2026-10-10")
            assertNotNull(metabolic)
            assertEquals(750.0, metabolic!!.electrolytesMg, 1e-6)
            assertEquals(1.0, metabolic.alcoholUnits, 1e-6)
            assertEquals(3.6, metabolic.rhrNadirOffsetHours!!, 1e-6)
            assertEquals("Legacy v1 metabolic row", metabolic.notes)

            // 2. Verify SQLite schema upgraded cleanly to current DB_VERSION (v3), additive dose_logs columns backfilled, and PK tables exist
            val rawDb = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            try {
                assertEquals(BiohackStoreProvider.DB_VERSION, rawDb.version)

                val doseCols = mutableSetOf<String>()
                rawDb.rawQuery("PRAGMA table_info(dose_logs)", null).use { c ->
                    while (c.moveToNext()) doseCols.add(c.getString(1))
                }
                val expectedCols = setOf(
                    "id", "takenAt", "payload",
                    "dose_amount", "dose_unit", "route", "formulation",
                    "fed_state", "schedule_id", "dose_unknown", "note", "override_half_life_hours",
                )
                assertTrue("Missing additive columns: ${expectedCols - doseCols}", doseCols.containsAll(expectedCols))

                // Verify backfilled v1 row column values match payload
                rawDb.rawQuery(
                    "SELECT dose_amount, dose_unit, route, formulation, fed_state, dose_unknown FROM dose_logs WHERE id = ?",
                    arrayOf("v1_dose_caff"),
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(150.0, c.getDouble(0), 1e-6)
                    assertEquals("MG", c.getString(1))
                    assertEquals("ORAL", c.getString(2))
                    assertEquals("IMMEDIATE_RELEASE", c.getString(3))
                    assertEquals("AUTO", c.getString(4))
                    assertEquals(0, c.getInt(5))
                }

                val tables = mutableSetOf<String>()
                rawDb.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                    while (c.moveToNext()) tables.add(c.getString(0))
                }
                assertTrue("pk_custom_compounds" in tables)
                assertTrue("pk_compound_overrides" in tables)
                assertTrue("pk_dose_schedules" in tables)
                assertTrue("pk_schedule_steps" in tables)
            } finally {
                rawDb.close()
            }

            // 3. Verify v2 DoseEvent fields + update + delete
            val v2Dose = DoseEvent(
                id = "v2_melatonin_er",
                compoundId = "melatonin_er",
                compoundName = "Melatonin (ER / Bimodal)",
                doseMg = 2.0,
                takenAtEpochSec = 1_760_100_000L,
                halfLifeHours = 0.75,
                doseAmount = 2000.0,
                doseUnit = DoseUnit.MCG,
                route = Route.ORAL,
                formulation = Formulation.EXTENDED_BIMODAL,
                fedState = FedState.FED,
                scheduleId = "sched_mel_01",
                doseUnknown = false,
                note = "Travel adjustment",
                overrideHalfLifeHours = 0.9,
                utcOffsetSeconds = 0,
            )
            store.logDose(v2Dose)
            val loadedV2 = store.listAllDoses().first { it.id == "v2_melatonin_er" }
            assertEquals(v2Dose, loadedV2)

            store.updateDose(v2Dose.copy(note = "Updated travel note"))
            assertEquals("Updated travel note", store.listAllDoses().first { it.id == "v2_melatonin_er" }.note)
            assertTrue(store.deleteDose("v2_melatonin_er"))
            assertFalse(store.deleteDose("v2_melatonin_er"))

            // 4. Verify custom compound CRUD
            val customSpec = PkCompoundSpec(
                id = "custom_theacrine",
                name = "Theacrine",
                category = PkCompoundCategory.CUSTOM,
                defaultRoute = Route.ORAL,
                defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                unitFamily = UnitFamily.MASS,
                defaultDose = DoseQuantity(100.0, DoseUnit.MG),
                model = KineticModel.Bateman1Comp(halfLifeHours = 20.0, timeToPeakHours = 1.8, bioavailability = 0.9),
                provenance = PkProvenance(
                    sourceTier = PkProvenanceTier.USER_CUSTOM,
                    citation = "User-entered literature estimate",
                    halfLifeRangeHours = 16.0..26.0,
                ),
                qualitativeNotes = "Long-acting purine alkaloid.",
                aliases = setOf("teacrine"),
            )
            store.upsertCustomCompound(customSpec)
            assertEquals(listOf(customSpec), store.listCustomCompounds())
            assertTrue(store.deleteCustomCompound("custom_theacrine"))
            assertTrue(store.listCustomCompounds().isEmpty())

            // 5. Verify per-compound USER_OVERRIDE half-life CRUD
            val override = PkCompoundOverride(
                compoundId = "caffeine",
                overrideHalfLifeHours = 7.2,
                note = "Slow CYP1A2 personal estimate",
                updatedAtEpochSec = 1_760_150_000L,
            )
            store.upsertCompoundOverride(override)
            assertEquals(override, store.getCompoundOverride("caffeine"))
            assertEquals(listOf(override), store.listCompoundOverrides())
            assertTrue(store.deleteCompoundOverride("caffeine"))
            assertNull(store.getCompoundOverride("caffeine"))

            // 6. Verify multi-step GLP-1 titration schedule + relational pk_schedule_steps CRUD
            val schedule = DoseSchedule(
                id = "sched_tirz_1",
                compoundId = "tirzepatide_sc",
                startEpochSec = 1_760_000_000L,
                active = true,
                steps = listOf(
                    TitrationStep(0, DoseQuantity(2.5, DoseUnit.MG), 168.0, 28, "2.5 mg weekly"),
                    TitrationStep(1, DoseQuantity(5.0, DoseUnit.MG), 168.0, 28, "5.0 mg weekly"),
                    TitrationStep(2, DoseQuantity(7.5, DoseUnit.MG), 168.0, 28, "7.5 mg weekly"),
                ),
                route = Route.SUBCUTANEOUS,
                formulation = Formulation.IMMEDIATE_RELEASE,
                note = "Reference label cadence",
            )
            store.upsertSchedule(schedule)
            assertEquals(listOf(schedule), store.listSchedules())
            assertEquals(1, store.activeSchedules().size)

            // Verify relational steps exist in pk_schedule_steps
            val checkDb = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            try {
                checkDb.rawQuery(
                    "SELECT COUNT(*) FROM pk_schedule_steps WHERE schedule_id = ?",
                    arrayOf("sched_tirz_1"),
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(3, c.getInt(0))
                }
            } finally {
                checkDb.close()
            }

            assertTrue(store.deleteSchedule("sched_tirz_1"))
            assertTrue(store.listSchedules().isEmpty())

            // 7. Verify dosesForWindowWithLookback enforces PkSteadyState.recommendedLookbackSec
            val windowStart = 1_770_000_000L
            val windowEnd = windowStart + 30L * 86_400L
            val lookbackSec = PkSteadyState.recommendedLookbackSec(168.0) // >= 45d (1080h > 1008h)
            assertEquals(45L * 86_400L, lookbackSec)

            val insideLookback = DoseEvent(
                id = "glp1_prior_40d",
                compoundId = "semaglutide_sc",
                compoundName = "Semaglutide (SC Weekly)",
                doseMg = 0.5,
                takenAtEpochSec = windowStart - 40L * 86_400L,
                halfLifeHours = 168.0,
                route = Route.SUBCUTANEOUS,
            )
            val outsideLookback = DoseEvent(
                id = "glp1_prior_60d",
                compoundId = "semaglutide_sc",
                compoundName = "Semaglutide (SC Weekly)",
                doseMg = 0.5,
                takenAtEpochSec = windowStart - 60L * 86_400L,
                halfLifeHours = 168.0,
                route = Route.SUBCUTANEOUS,
            )
            val insideWindow = DoseEvent(
                id = "glp1_in_window",
                compoundId = "semaglutide_sc",
                compoundName = "Semaglutide (SC Weekly)",
                doseMg = 0.5,
                takenAtEpochSec = windowStart + 7L * 86_400L,
                halfLifeHours = 168.0,
                route = Route.SUBCUTANEOUS,
            )
            store.logDose(outsideLookback)
            store.logDose(insideLookback)
            store.logDose(insideWindow)

            val queried = store.dosesForWindowWithLookback(windowStart, windowEnd, maxHalfLifeHours = 168.0)
            assertEquals(listOf("glp1_prior_40d", "glp1_in_window"), queried.map { it.id })
        } finally {
            store.close()
        }
    }

    @Test
    fun `M3 and L2 regression schedules, custom compounds, and overrides enforce UnitFamily, distinct stepIndex, and case normalization`() {
        val ctx = RuntimeEnvironment.getApplication()
        val sqlite = FakeCoreBiohackSeam.openStore(ctx, "goose_biohack_val_${UUID.randomUUID()}.sqlite")
        val stores: List<BiohackStore> = listOf(InMemoryBiohackStore(), sqlite)
        try {
            for (store in stores) {
                // 1. Cross-family schedule step for MASS compound (semaglutide_sc) must be rejected
                val crossFamilySched = DoseSchedule(
                    id = "bad_unit_sched",
                    compoundId = "semaglutide_sc",
                    startEpochSec = 1_760_000_000L,
                    steps = listOf(TitrationStep(0, DoseQuantity(500.0, DoseUnit.IU), 168.0, 28)),
                )
                assertTrue(runCatching { store.upsertSchedule(crossFamilySched) }.exceptionOrNull() is IllegalArgumentException)

                // 2. Duplicate stepIndex must be rejected
                val dupStepSched = DoseSchedule(
                    id = "dup_step_sched",
                    compoundId = "semaglutide_sc",
                    startEpochSec = 1_760_000_000L,
                    steps = listOf(
                        TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), 168.0, 28),
                        TitrationStep(0, DoseQuantity(0.5, DoseUnit.MG), 168.0, 28),
                    ),
                )
                assertTrue(runCatching { store.upsertSchedule(dupStepSched) }.exceptionOrNull() is IllegalArgumentException)

                // 3. Unsorted valid steps are persisted sorted by stepIndex ASC in BOTH InMemory and SQLite
                val unsortedSched = DoseSchedule(
                    id = "sorted_sched",
                    compoundId = "semaglutide_sc",
                    startEpochSec = 1_760_000_000L,
                    steps = listOf(
                        TitrationStep(1, DoseQuantity(0.5, DoseUnit.MG), 168.0, 28, "Step 2"),
                        TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), 168.0, 28, "Step 1"),
                    ),
                    route = Route.SUBCUTANEOUS,
                )
                store.upsertSchedule(unsortedSched)
                assertEquals(listOf(0, 1), store.listSchedules().single().steps.map { it.stepIndex })

                // 4. Custom compound with mismatched titrationCadence UnitFamily must be rejected
                val badCadenceSpec = PkCompoundSpec(
                    id = "custom_bad_cadence",
                    name = "Bad Cadence Compound",
                    category = PkCompoundCategory.CUSTOM,
                    defaultRoute = Route.ORAL,
                    defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                    unitFamily = UnitFamily.MASS,
                    defaultDose = DoseQuantity(10.0, DoseUnit.MG),
                    model = KineticModel.Bateman1Comp(halfLifeHours = 4.0, timeToPeakHours = 1.0),
                    provenance = PkProvenance(PkProvenanceTier.USER_CUSTOM, "User test"),
                    qualitativeNotes = "",
                    titrationCadence = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.IU), 24.0, 7)),
                )
                assertTrue(runCatching { store.upsertCustomCompound(badCadenceSpec) }.exceptionOrNull() is IllegalArgumentException)

                // 5. Override on non-kinetic compound (vitamin_d3) rejected; mixed-case caffeine deduplicated
                assertTrue(
                    runCatching {
                        store.upsertCompoundOverride(PkCompoundOverride("vitamin_d3", 24.0))
                    }.exceptionOrNull() is IllegalArgumentException,
                )
                store.upsertCompoundOverride(PkCompoundOverride("Caffeine", 6.2, note = "v1"))
                store.upsertCompoundOverride(PkCompoundOverride("caffeine", 7.0, note = "v2"))
                assertEquals(1, store.listCompoundOverrides().size)
                assertEquals(7.0, store.getCompoundOverride("CAFFEINE")!!.overrideHalfLifeHours, 1e-6)
                assertTrue(store.deleteCompoundOverride("Caffeine"))
                assertNull(store.getCompoundOverride("caffeine"))
            }

            // 6. Strict codec rejects unrecognized DoseUnit enum in schedule/custom compound JSON (L2)
            val badUnitScheduleJson = """{"id":"s1","compoundId":"caffeine","startEpochSec":1760000000,"steps":[{"stepIndex":0,"doseAmount":100,"doseUnit":"INVALID_UNIT","intervalHours":24,"durationDays":7}]}"""
            assertTrue(runCatching { BiohackJsonCodec.decodeSchedule(badUnitScheduleJson) }.exceptionOrNull() is IllegalArgumentException)
        } finally {
            sqlite.close()
        }
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
