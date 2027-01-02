package com.noop.ui.biohack

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.NoopApplication
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStoreHandle
import com.noop.biohack.BiohackStoreMode
import com.noop.biohack.CoreBiohackStore
import com.noop.biohack.PkProgram
import com.noop.biohack.ProgramKind
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.biohack.pk.StepAdvanceMode
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.saveStudioSchedule
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRuntime
import com.noop.data.DoseUnitCode
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Production-path arm64 `libgoose_core.so` persistence suite for `D16` (`P1-S1-2.9`):
 * exercises [resolveEditableProgramSchedule] -> [assembleStudioDraft] -> [com.noop.biohack.saveStudioSchedule]
 * (`BiohackPrograms.kt:174`) -> [CoreBiohackStore.saveProgramDraft] (`CoreBiohackStore.kt:753`) /
 * [CoreBiohackStore.upsertSchedule] -> JNI -> `CoreBiohackCrudOps.swift:1075` -> `SqliteBiohackStore.swift:3730`
 * with `CoreBiohack.callSeam == null`, verifying both raw SQLite tables and [CoreBiohack.programOverview]
 * after initial save and idempotent retry.
 */
@RunWith(AndroidJUnit4::class)
class ProgramStudioPersistenceIT {

    private lateinit var context: Context
    private val perth: ZoneId = ZoneId.of("Australia/Perth")
    private val sampleToday: LocalDate = LocalDate.of(2026, 12, 22)
    private val sampleNowSec: Long = 1_797_944_400L // 2026-12-22T21:00+08:00 (Australia/Perth)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        assertNull("CoreBiohack.callSeam must be null so writes execute through real JNI", CoreBiohack.callSeam)
        assertTrue("libgoose_core.so must be available on arm64 emulator", CoreBiohack.available)
    }

    private data class RawScheduleRow(
        val id: String,
        val compoundId: String,
        val active: Int,
        val programId: String?,
        val cycleOnDays: Int?,
        val cycleOffDays: Int?,
        val cycleAnchorDayIso: String?,
        val stepAdvanceMode: String,
        val payload: String,
    )

    private data class RawStepRow(
        val scheduleId: String,
        val stepIndex: Int,
        val doseAmount: Double,
        val doseUnit: String,
        val intervalHours: Double,
        val durationDays: Int,
        val targetLocalMin: Int?,
        val stepKind: String,
    )

    private data class RawProgramRow(
        val id: String,
        val title: String,
        val kind: String,
        val startDayIso: String,
        val cycleOnDays: Int?,
        val cycleOffDays: Int?,
        val active: Int,
    )

    private data class RawSqliteSnapshot(
        val schedules: Map<String, RawScheduleRow>,
        val stepsBySchedule: Map<String, List<RawStepRow>>,
        val programs: Map<String, RawProgramRow>,
    )

    private class DisposableJournal(
        val dbPath: String,
        val zone: ZoneId,
        val nowSec: Long,
        val generation: Long,
        val store: CoreBiohackStore,
    ) {
        val zoneRecord: CoreGooseWire.ZoneRecord =
            CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))

        suspend fun overviews(): List<CoreBiohack.ProgramOverviewDto> =
            CoreBiohack.programOverview(dbPath = dbPath, zone = zoneRecord, nowEpochSec = nowSec)

        fun offeredCompounds(): List<PkCompoundSpec> =
            (store.listCustomCompounds() + ClinicalCatalog.ALL).distinctBy { it.id }

        /**
         * Seeds [schedule] through a real `biohack.scheduleWrite` (`op = "upsertSchedule"`) native call
         * carrying an explicit `"stepAdvanceMode"` JSON field (`"CALENDAR"` or `"ACTUAL_DOSE_ALIGNED"`),
         * because [BiohackJsonCodec.encodeSchedule] omits `"stepAdvanceMode"` when `CALENDAR` and
         * Swift `BiohackStoreValidation.withUnsaid` defaults a brand-new multi-step schedule with an
         * unsaid mode to `.actualDoseAligned`.
         */
        fun seedScheduleWithExplicitAdvanceMode(schedule: DoseSchedule) {
            assertNull("CoreBiohack.callSeam must stay null for native fixture seed", CoreBiohack.callSeam)
            val payloadJson = JSONObject(BiohackJsonCodec.encodeSchedule(schedule))
                .put("stepAdvanceMode", schedule.stepAdvanceMode.name)
                .toString()
            val args = JSONObject()
                .put("dbPath", dbPath)
                .put("zone", CoreGooseWire.encode(zoneRecord))
                .put("nowEpochSec", nowSec)
                .put("op", "upsertSchedule")
                .put("payloadJson", payloadJson)
            val raw = CoreBiohack.callBiohackSync(
                op = "biohack.scheduleWrite",
                args = args.toString(),
                ticket = CoreRuntime.BiohackAdmission.Ticket(
                    dbPath = dbPath,
                    openMode = CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE,
                    operationId = "biohack.scheduleWrite:${UUID.randomUUID()}",
                    expectedGeneration = generation,
                ),
            )
            val response = JSONObject(raw)
            assertTrue(
                "native scheduleWrite seed must succeed ($raw)",
                response.getBoolean("ok") && response.getBoolean("changed"),
            )
        }

        /**
         * Releases the cached native `SqliteBiohackStore` by explicit [dbPath] (`CoreRuntime.kt:240`)
         * before opening Android SQLite read-only under [BiohackFileGate.journal.kotlinSide].
         */
        fun readRawSqlite(): RawSqliteSnapshot {
            CoreRuntime.releaseBiohackStoreIfLoaded(dbPath)
            return BiohackFileGate.journal.kotlinSide {
                SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    val schedules = linkedMapOf<String, RawScheduleRow>()
                    db.rawQuery(
                        """
                        SELECT id, compound_id, active, program_id, cycle_on_days, cycle_off_days, cycle_anchor_day_iso, step_advance_mode, payload
                        FROM pk_dose_schedules
                        ORDER BY id ASC
                        """.trimIndent(),
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0)
                            schedules[id] = RawScheduleRow(
                                id = id,
                                compoundId = c.getString(1),
                                active = c.getInt(2),
                                programId = if (c.isNull(3)) null else c.getString(3),
                                cycleOnDays = if (c.isNull(4)) null else c.getInt(4),
                                cycleOffDays = if (c.isNull(5)) null else c.getInt(5),
                                cycleAnchorDayIso = if (c.isNull(6)) null else c.getString(6),
                                stepAdvanceMode = c.getString(7),
                                payload = c.getString(8),
                            )
                        }
                    }

                    val steps = linkedMapOf<String, MutableList<RawStepRow>>()
                    db.rawQuery(
                        """
                        SELECT schedule_id, step_index, dose_amount, dose_unit, interval_hours, duration_days, target_local_min, step_kind
                        FROM pk_schedule_steps
                        ORDER BY schedule_id ASC, step_index ASC
                        """.trimIndent(),
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val sid = c.getString(0)
                            steps.getOrPut(sid) { mutableListOf() }.add(
                                RawStepRow(
                                    scheduleId = sid,
                                    stepIndex = c.getInt(1),
                                    doseAmount = c.getDouble(2),
                                    doseUnit = c.getString(3),
                                    intervalHours = c.getDouble(4),
                                    durationDays = c.getInt(5),
                                    targetLocalMin = if (c.isNull(6)) null else c.getInt(6),
                                    stepKind = c.getString(7),
                                ),
                            )
                        }
                    }

                    val programs = linkedMapOf<String, RawProgramRow>()
                    db.rawQuery(
                        """
                        SELECT id, title, program_kind, start_day_iso, cycle_on_days, cycle_off_days, active
                        FROM pk_programs
                        ORDER BY id ASC
                        """.trimIndent(),
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0)
                            programs[id] = RawProgramRow(
                                id = id,
                                title = c.getString(1),
                                kind = c.getString(2),
                                startDayIso = c.getString(3),
                                cycleOnDays = if (c.isNull(4)) null else c.getInt(4),
                                cycleOffDays = if (c.isNull(5)) null else c.getInt(5),
                                active = c.getInt(6),
                            )
                        }
                    }

                    RawSqliteSnapshot(schedules = schedules, stepsBySchedule = steps, programs = programs)
                }
            }
        }
    }

    private fun withDisposableJournal(
        prefix: String,
        seedAssetSql: String? = null,
        zone: ZoneId = perth,
        nowSec: Long = sampleNowSec,
        block: suspend (DisposableJournal) -> Unit,
    ): Unit = runBlocking {
        val dbFile = File(context.cacheDir, "p1_s1_29_${prefix}_${UUID.randomUUID()}.sqlite")
        dbFile.parentFile?.mkdirs()
        val dbPath = dbFile.absolutePath
        val zoneRecord = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))
        var store: CoreBiohackStore? = null
        try {
            if (seedAssetSql != null) {
                val lines = InstrumentationRegistry.getInstrumentation().context.assets.open(seedAssetSql)
                    .bufferedReader()
                    .use { it.readLines() }
                BiohackFileGate.journal.kotlinSide {
                    SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                        lines.filter { it.isNotBlank() && !it.startsWith("--") }.forEach { db.execSQL(it) }
                    }
                }
            }
            CoreBiohack.ensureSchema(dbPath = dbPath, zone = zoneRecord, zoneId = zone.id, nowEpochSec = nowSec)
            val generation = NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L
            val opened = CoreBiohackStore(
                BiohackStoreHandle(
                    mode = BiohackStoreMode.LIVE,
                    dbPath = dbPath,
                    zoneId = zone,
                    generation = generation,
                    ownerContext = null,
                ),
            )
            store = opened
            block(DisposableJournal(dbPath = dbPath, zone = zone, nowSec = nowSec, generation = generation, store = opened))
        } finally {
            runCatching { store?.close() }
            runCatching { CoreRuntime.releaseBiohackStoreIfLoaded(dbPath) }
            for (suffix in listOf("", "-wal", "-shm", "-journal")) {
                File("$dbPath$suffix").delete()
            }
        }
    }

    private fun buildEditedDraftThroughStudio(
        editingSchedule: DoseSchedule,
        compounds: List<PkCompoundSpec>,
        amount: Double,
        unit: DoseUnit,
        startTimeText: String? = null,
    ): DoseSchedule {
        val canonicalId = checkNotNull(resolveCanonicalPkCompoundId(editingSchedule.compoundId, compounds))
        val spec = checkNotNull(compounds.firstOrNull { it.id.equals(canonicalId, ignoreCase = true) })
        val identity = resolveStudioScheduleIdentity(
            editingSchedule = editingSchedule,
            compoundId = spec.id,
            newScheduleId = { error("must not mint new scheduleId on edit") },
            newProgramId = { error("must not mint new programId on edit") },
        )
        val shape = initialStudioShape(editingSchedule, spec)
        val cadence = initialStudioCadence(editingSchedule, spec)
        val seedTime = seedStudioStartTime(editingSchedule, perth)
        val nonWashout = editingSchedule.steps.filter { it.stepKind != ScheduleStepKind.WASHOUT }
        val stepRows = nonWashout.mapIndexed { idx, step ->
            val a = if (idx == 0) amount else step.doseQuantity.amount
            val u = if (idx == 0) unit else step.doseQuantity.unit
            EditableTitrationStep.of(DoseQuantity(a, u), step.durationDays)
        }
        val (draft, err) = assembleStudioDraft(
            editingSchedule = editingSchedule,
            identity = identity,
            selectedDate = sampleToday,
            zone = perth,
            selectedSpec = spec,
            shape = shape,
            cadence = cadence,
            startTimeText = startTimeText ?: seedTime,
            seedTime = seedTime,
            stepRows = stepRows,
            onDaysText = (editingSchedule.cycleOnDays ?: 5).toString(),
            offDaysText = (editingSchedule.cycleOffDays ?: 2).toString(),
            washoutDaysText = (editingSchedule.steps.firstOrNull { it.stepKind == ScheduleStepKind.WASHOUT }?.durationDays ?: 7).toString(),
            activeDaysText = (nonWashout.firstOrNull()?.durationDays ?: 14).toString(),
            route = editingSchedule.route,
            formulation = editingSchedule.formulation,
        )
        assertNull("Studio draft assembly must succeed: $err", err)
        return checkNotNull(draft)
    }

    private fun assertMondayThroughSaturdayCycle(onDays: Int?, offDays: Int?, anchorDayIso: String?) {
        assertEquals(6, onDays)
        assertEquals(1, offDays)
        assertEquals("2026-11-23", anchorDayIso)
        val monday = LocalDate.parse(requireNotNull(anchorDayIso))
        assertEquals(DayOfWeek.MONDAY, monday.dayOfWeek)
        for (offset in 0L..5L) {
            val day = monday.plusDays(offset)
            val slot = Math.floorMod(ChronoUnit.DAYS.between(monday, day), 7L).toInt()
            assertTrue("$day (${day.dayOfWeek}) must be an active cycle day", slot < 6)
        }
        val sunday = monday.plusDays(6)
        assertEquals(DayOfWeek.SUNDAY, sunday.dayOfWeek)
        val sundaySlot = Math.floorMod(ChronoUnit.DAYS.between(monday, sunday), 7L).toInt()
        assertFalse("$sunday (SUNDAY) must be the 1 off day", sundaySlot < 6)
    }

    @Test
    fun pausedSampleCreatinePersistsThroughNativeStoreSaveAndRetryStayingPausedMonToSatWithUnchangedCounts(): Unit =
        withDisposableJournal(prefix = "sample_creatine", seedAssetSql = "journal-v6-sample.sql") { h ->
            val beforeSql = h.readRawSqlite()
            val expectedScheduleCount = beforeSql.schedules.size
            val expectedProgramCount = beforeSql.programs.size
            assertEquals(6, expectedScheduleCount)
            assertEquals(5, expectedProgramCount)
            assertEquals("CALENDAR", beforeSql.schedules.getValue("creatine").stepAdvanceMode)
            assertEquals(28, beforeSql.stepsBySchedule.getValue("creatine").single().durationDays)

            val initialOverviews = h.overviews()
            assertEquals(expectedProgramCount, initialOverviews.size)
            val creatineBefore = initialOverviews.first { it.id == "creatine" }
            assertEquals(CoreBiohack.ProgramStands.Paused, creatineBefore.stands)
            assertEquals(5.0, creatineBefore.doses.single().amount, 1e-9)
            assertEquals(DoseUnitCode.G, creatineBefore.doses.single().unit)
            assertEquals(6, creatineBefore.howOften.cycleOnDays)
            assertEquals(1, creatineBefore.howOften.cycleOffDays)
            assertEquals(listOf(450), creatineBefore.timesMinutes)
            assertEquals(28, creatineBefore.steps.single().doses)
            assertEquals(17, creatineBefore.takenSoFar.taken)
            assertEquals(18, creatineBefore.takenSoFar.due)

            val compounds = h.offeredCompounds()
            val resolvedInitial = resolveEditableProgramSchedule(creatineBefore, h.store.listSchedules(), compounds)
            assertTrue(resolvedInitial is ProgramScheduleResolution.Eligible)
            val targetInitial = (resolvedInitial as ProgramScheduleResolution.Eligible).schedule
            assertFalse(targetInitial.active)
            assertEquals(StepAdvanceMode.CALENDAR, targetInitial.stepAdvanceMode)
            assertEquals(28, targetInitial.steps.single().durationDays)
            assertMondayThroughSaturdayCycle(targetInitial.cycleOnDays, targetInitial.cycleOffDays, targetInitial.cycleAnchorDayIso)

            // Step 1: mutate 5 g -> 4 g through production saveStudioSchedule to prove the native write lands on disk.
            val draft4g = buildEditedDraftThroughStudio(targetInitial, compounds, amount = 4.0, unit = DoseUnit.G)
            assertEquals(28, draft4g.steps.single().durationDays)
            assertEquals(StepAdvanceMode.CALENDAR, draft4g.stepAdvanceMode)
            h.store.saveStudioSchedule(draft4g, perth.id)
            val after4gSql = h.readRawSqlite()
            assertEquals(expectedScheduleCount, after4gSql.schedules.size)
            assertEquals(expectedProgramCount, after4gSql.programs.size)
            assertEquals(0, after4gSql.schedules.getValue("creatine").active)
            assertEquals("CALENDAR", after4gSql.schedules.getValue("creatine").stepAdvanceMode)
            assertEquals(0, after4gSql.programs.getValue("creatine").active)
            assertEquals(4.0, after4gSql.stepsBySchedule.getValue("creatine").single().doseAmount, 1e-9)
            assertEquals(28, after4gSql.stepsBySchedule.getValue("creatine").single().durationDays)
            val overviewAfter4g = h.overviews().first { it.id == "creatine" }
            assertEquals(CoreBiohack.ProgramStands.Paused, overviewAfter4g.stands)
            assertEquals(4.0, overviewAfter4g.doses.single().amount, 1e-9)
            assertEquals(28, overviewAfter4g.steps.single().doses)

            // Step 2: reopen from real store readback, save 5 g at 07:30 Mon-Sat (6 on / 1 off), then retry the identical save.
            val resolvedAfter4g = resolveEditableProgramSchedule(overviewAfter4g, h.store.listSchedules(), compounds)
            val targetAfter4g = (resolvedAfter4g as ProgramScheduleResolution.Eligible).schedule
            val draft5g = buildEditedDraftThroughStudio(targetAfter4g, compounds, amount = 5.0, unit = DoseUnit.G, startTimeText = "07:30")

            fun verifyPausedCreatine5gAt0730(stage: String) {
                val sql = h.readRawSqlite()
                assertEquals("$stage schedule count", expectedScheduleCount, sql.schedules.size)
                assertEquals("$stage program count", expectedProgramCount, sql.programs.size)

                val schedRow = sql.schedules.getValue("creatine")
                assertEquals("creatine", schedRow.id)
                assertEquals("creatine", schedRow.programId)
                assertEquals("$stage schedule must remain inactive in SQLite", 0, schedRow.active)
                assertEquals("$stage step_advance_mode", "CALENDAR", schedRow.stepAdvanceMode)
                assertMondayThroughSaturdayCycle(schedRow.cycleOnDays, schedRow.cycleOffDays, schedRow.cycleAnchorDayIso)

                val stepRow = sql.stepsBySchedule.getValue("creatine").single()
                assertEquals(5.0, stepRow.doseAmount, 1e-9)
                assertEquals("G", stepRow.doseUnit)
                assertEquals(24.0, stepRow.intervalHours, 1e-9)
                assertEquals("$stage duration_days must stay 28", 28, stepRow.durationDays)
                assertEquals(450, stepRow.targetLocalMin)

                val progRow = sql.programs.getValue("creatine")
                assertEquals("$stage program must remain inactive in SQLite", 0, progRow.active)
                assertEquals("2026-11-23", progRow.startDayIso)
                assertEquals(6, progRow.cycleOnDays)
                assertEquals(1, progRow.cycleOffDays)

                val listedSchedule = h.store.listSchedules().first { it.id == "creatine" }
                assertFalse(listedSchedule.active)
                assertEquals("creatine", listedSchedule.programId)
                assertEquals(StepAdvanceMode.CALENDAR, listedSchedule.stepAdvanceMode)
                assertEquals(DoseQuantity(5.0, DoseUnit.G), listedSchedule.steps.single().doseQuantity)
                assertEquals(28, listedSchedule.steps.single().durationDays)
                assertEquals(450, listedSchedule.steps.single().targetLocalMin)
                assertTrue("paused Creatine must stay absent from activeOnly program list", h.store.listPrograms(activeOnly = true).none { it.id == "creatine" })
            }

            h.store.saveStudioSchedule(draft5g, perth.id)
            verifyPausedCreatine5gAt0730("after save")
            val overviewAfterSave = h.overviews().first { it.id == "creatine" }
            assertEquals(CoreBiohack.ProgramStands.Paused, overviewAfterSave.stands)
            assertEquals(5.0, overviewAfterSave.doses.single().amount, 1e-9)
            assertEquals(DoseUnitCode.G, overviewAfterSave.doses.single().unit)
            assertEquals(6, overviewAfterSave.howOften.cycleOnDays)
            assertEquals(1, overviewAfterSave.howOften.cycleOffDays)
            assertEquals(listOf(450), overviewAfterSave.timesMinutes)
            assertEquals(28, overviewAfterSave.steps.single().doses)

            // Retry identical save.
            h.store.saveStudioSchedule(draft5g, perth.id)
            verifyPausedCreatine5gAt0730("after retry")
            val overviewAfterRetry = h.overviews().first { it.id == "creatine" }
            assertEquals(CoreBiohack.ProgramStands.Paused, overviewAfterRetry.stands)
            assertEquals(5.0, overviewAfterRetry.doses.single().amount, 1e-9)
            assertEquals(DoseUnitCode.G, overviewAfterRetry.doses.single().unit)
            assertEquals(6, overviewAfterRetry.howOften.cycleOnDays)
            assertEquals(1, overviewAfterRetry.howOften.cycleOffDays)
            assertEquals(listOf(450), overviewAfterRetry.timesMinutes)
            assertEquals(28, overviewAfterRetry.steps.single().doses)
        }

    @Test
    fun allFourSteadyIntervalsPreserveExactHoursDistinctIdsPausedStateAndUntouchedSiblingAcrossSaveAndRetry() {
        for (hours in listOf(24.0, 48.0, 72.0, 168.0)) {
            val tag = hours.toInt()
            withDisposableJournal(prefix = "steady_${tag}h") { h ->
                val programId = "prog_steady_$tag"
                val primaryScheduleId = "sched_a_primary_$tag"
                val siblingScheduleId = "sched_z_sibling_$tag"

                h.store.upsertProgram(
                    PkProgram(
                        id = programId,
                        title = "Paused ${tag}h Stack",
                        kind = ProgramKind.STACK,
                        startDayIso = "2026-11-23",
                        timezoneId = perth.id,
                        active = false,
                    ),
                )
                h.store.upsertSchedule(
                    DoseSchedule(
                        id = primaryScheduleId,
                        compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
                        startEpochSec = 1_795_390_200L,
                        active = false,
                        steps = listOf(
                            TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), hours, 28, targetLocalMin = 450),
                        ),
                        route = Route.ORAL,
                        programId = programId,
                        startDayIso = "2026-11-23",
                        note = "primary-$tag",
                    ),
                )
                h.store.upsertSchedule(
                    DoseSchedule(
                        id = siblingScheduleId,
                        compoundId = ClinicalCatalog.MAGNESIUM_GLYCINATE.id,
                        startEpochSec = 1_795_390_200L,
                        active = false,
                        steps = listOf(
                            TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), hours, 28, targetLocalMin = 450),
                        ),
                        route = Route.ORAL,
                        programId = programId,
                        startDayIso = "2026-11-23",
                        note = "sibling-$tag",
                    ),
                )

                val siblingListedBefore = h.store.listSchedules().first { it.id == siblingScheduleId }
                val sqlBefore = h.readRawSqlite()
                val siblingSqlRowBefore = sqlBefore.schedules.getValue(siblingScheduleId)
                val siblingStepsSqlBefore = sqlBefore.stepsBySchedule.getValue(siblingScheduleId)

                val overviewBefore = h.overviews().single()
                assertEquals(programId, overviewBefore.id)
                assertEquals(primaryScheduleId, overviewBefore.doses.first().scheduleId)
                assertNotEquals(overviewBefore.id, overviewBefore.doses.first().scheduleId)
                assertEquals(CoreBiohack.ProgramStands.Paused, overviewBefore.stands)
                assertEquals(hours, overviewBefore.howOften.intervalHours!!, 1e-9)

                val compounds = h.offeredCompounds()
                val resolved = resolveEditableProgramSchedule(overviewBefore, h.store.listSchedules(), compounds)
                val target = (resolved as ProgramScheduleResolution.Eligible).schedule
                assertEquals(primaryScheduleId, target.id)
                assertEquals(programId, target.programId)

                // Amount-only edit (5 g -> 3.5 g): exact intervalHours (24/48/72/168) must remain intact.
                val edited = buildEditedDraftThroughStudio(target, compounds, amount = 3.5, unit = DoseUnit.G)
                assertEquals(hours, edited.steps.single().intervalHours, 1e-9)

                suspend fun verifyIntervalPersistence(stage: String) {
                    val sql = h.readRawSqlite()
                    assertEquals("$stage (${hours}h) schedule count", 2, sql.schedules.size)
                    assertEquals("$stage (${hours}h) program count", 1, sql.programs.size)

                    val primarySql = sql.schedules.getValue(primaryScheduleId)
                    assertEquals(programId, primarySql.programId)
                    assertEquals(0, primarySql.active)
                    assertEquals("CALENDAR", primarySql.stepAdvanceMode)
                    val primaryStepSql = sql.stepsBySchedule.getValue(primaryScheduleId).single()
                    assertEquals(3.5, primaryStepSql.doseAmount, 1e-9)
                    assertEquals("G", primaryStepSql.doseUnit)
                    assertEquals("$stage SQLite interval_hours", hours, primaryStepSql.intervalHours, 1e-9)
                    assertEquals(28, primaryStepSql.durationDays)
                    assertEquals(450, primaryStepSql.targetLocalMin)

                    assertEquals("$stage sibling SQLite row must stay untouched", siblingSqlRowBefore, sql.schedules.getValue(siblingScheduleId))
                    assertEquals("$stage sibling SQLite steps must stay untouched", siblingStepsSqlBefore, sql.stepsBySchedule.getValue(siblingScheduleId))
                    assertEquals(0, sql.programs.getValue(programId).active)

                    val byId = h.store.listSchedules().associateBy { it.id }
                    val primaryListed = byId.getValue(primaryScheduleId)
                    assertEquals(programId, primaryListed.programId)
                    assertFalse(primaryListed.active)
                    assertEquals(StepAdvanceMode.CALENDAR, primaryListed.stepAdvanceMode)
                    assertEquals(DoseQuantity(3.5, DoseUnit.G), primaryListed.steps.single().doseQuantity)
                    assertEquals(hours, primaryListed.steps.single().intervalHours, 1e-9)
                    assertEquals(28, primaryListed.steps.single().durationDays)
                    assertEquals("$stage sibling DoseSchedule must stay untouched", siblingListedBefore, byId.getValue(siblingScheduleId))
                    assertTrue(h.store.listPrograms(activeOnly = true).isEmpty())

                    val overviewAfter = h.overviews().single()
                    assertEquals(programId, overviewAfter.id)
                    assertEquals(CoreBiohack.ProgramStands.Paused, overviewAfter.stands)
                    assertEquals("$stage programOverview intervalHours", hours, overviewAfter.howOften.intervalHours!!, 1e-9)
                    assertEquals(3.5, overviewAfter.doses.first { it.scheduleId == primaryScheduleId }.amount, 1e-9)
                    assertEquals(200.0, overviewAfter.doses.first { it.scheduleId == siblingScheduleId }.amount, 1e-9)
                }

                h.store.saveStudioSchedule(edited, perth.id)
                verifyIntervalPersistence("after save")

                // Retry identical draft.
                h.store.saveStudioSchedule(edited, perth.id)
                verifyIntervalPersistence("after identical retry")

                // Reopen from readback and re-save.
                val rereadTarget = (resolveEditableProgramSchedule(h.overviews().single(), h.store.listSchedules(), compounds) as ProgramScheduleResolution.Eligible).schedule
                val retried = buildEditedDraftThroughStudio(rereadTarget, compounds, amount = 3.5, unit = DoseUnit.G)
                h.store.saveStudioSchedule(retried, perth.id)
                verifyIntervalPersistence("after reread save")
            }
        }

        // Multi-step paused titrations preserve BOTH CALENDAR and ACTUAL_DOSE_ALIGNED stepAdvanceMode and step durationDays on native save & retry.
        for (mode in listOf(StepAdvanceMode.CALENDAR, StepAdvanceMode.ACTUAL_DOSE_ALIGNED)) {
            withDisposableJournal(prefix = "titration_${mode.name.lowercase()}") { h ->
                val programId = "prog_titration_${mode.name.lowercase()}"
                val scheduleId = "sched_titration_${mode.name.lowercase()}"
                h.store.upsertProgram(
                    PkProgram(
                        id = programId,
                        title = "Paused ${mode.name} Titration",
                        kind = ProgramKind.TITRATION,
                        startDayIso = "2026-11-14",
                        timezoneId = perth.id,
                        active = false,
                    ),
                )
                h.seedScheduleWithExplicitAdvanceMode(
                    DoseSchedule(
                        id = scheduleId,
                        compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
                        startEpochSec = 1_794_661_200L,
                        active = false,
                        steps = listOf(
                            TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), 168.0, 28, targetLocalMin = 1260),
                            TitrationStep(1, DoseQuantity(0.5, DoseUnit.MG), 168.0, 56, targetLocalMin = 1260),
                        ),
                        route = Route.SUBCUTANEOUS,
                        programId = programId,
                        stepAdvanceMode = mode,
                        startDayIso = "2026-11-14",
                        note = "titration-${mode.name}",
                    ),
                )

                val seededSql = h.readRawSqlite()
                assertEquals(
                    "initial SQLite step_advance_mode ($mode)",
                    mode.name,
                    seededSql.schedules.getValue(scheduleId).stepAdvanceMode,
                )
                assertEquals(
                    "initial SQLite step durations ($mode)",
                    listOf(28, 56),
                    seededSql.stepsBySchedule.getValue(scheduleId).map { it.durationDays },
                )

                val expectedCurrentStepNumber = if (mode == StepAdvanceMode.CALENDAR) 2 else 1
                val expectedInitialCurrentAmount = if (mode == StepAdvanceMode.CALENDAR) 0.5 else 0.25
                val overviewBefore = h.overviews().single()
                assertNull(ProgramWords(overviewBefore, perth, sampleToday).notEditable)
                assertEquals(CoreBiohack.ProgramStands.Paused, overviewBefore.stands)
                assertEquals(168.0, overviewBefore.howOften.intervalHours!!, 1e-9)
                assertEquals(
                    "initial overview current amount ($mode)",
                    expectedInitialCurrentAmount,
                    overviewBefore.doses.single().amount,
                    1e-9,
                )
                assertEquals(
                    "initial overview step amounts ($mode)",
                    listOf(0.25, 0.5),
                    overviewBefore.steps.map { it.amount },
                )
                assertEquals(
                    "initial overview current step number ($mode)",
                    expectedCurrentStepNumber,
                    overviewBefore.steps.first { it.isNow }.number,
                )

                val compounds = h.offeredCompounds()
                val target = (resolveEditableProgramSchedule(overviewBefore, h.store.listSchedules(), compounds) as ProgramScheduleResolution.Eligible).schedule
                assertEquals("initial listed stepAdvanceMode ($mode)", mode, target.stepAdvanceMode)
                assertEquals(listOf(0.25, 0.5), target.steps.map { it.doseQuantity.amount })
                assertEquals(listOf(28, 56), target.steps.map { it.durationDays })

                val edited = buildEditedDraftThroughStudio(target, compounds, amount = 0.3, unit = DoseUnit.MG)
                assertEquals(mode, edited.stepAdvanceMode)
                assertEquals(listOf(28, 56), edited.steps.map { it.durationDays })

                suspend fun verifyTitrationMode(expectedFirstMg: Double, stage: String) {
                    val sql = h.readRawSqlite()
                    assertEquals(1, sql.schedules.size)
                    assertEquals(1, sql.programs.size)
                    val schedSql = sql.schedules.getValue(scheduleId)
                    assertEquals(programId, schedSql.programId)
                    assertEquals(0, schedSql.active)
                    assertEquals("$stage SQLite step_advance_mode", mode.name, schedSql.stepAdvanceMode)
                    val stepsSql = sql.stepsBySchedule.getValue(scheduleId)
                    assertEquals(listOf(expectedFirstMg, 0.5), stepsSql.map { it.doseAmount })
                    assertEquals(listOf(168.0, 168.0), stepsSql.map { it.intervalHours })
                    assertEquals(listOf(28, 56), stepsSql.map { it.durationDays })

                    val listed = h.store.listSchedules().single()
                    assertFalse(listed.active)
                    assertEquals("$stage listed stepAdvanceMode", mode, listed.stepAdvanceMode)
                    assertEquals(listOf(expectedFirstMg, 0.5), listed.steps.map { it.doseQuantity.amount })
                    assertEquals(listOf(28, 56), listed.steps.map { it.durationDays })

                    val overviewAfter = h.overviews().single()
                    assertEquals(CoreBiohack.ProgramStands.Paused, overviewAfter.stands)
                    assertEquals(168.0, overviewAfter.howOften.intervalHours!!, 1e-9)
                    val expectedCurrentAmount = if (mode == StepAdvanceMode.CALENDAR) 0.5 else expectedFirstMg
                    assertEquals(
                        "$stage overview current amount ($mode)",
                        expectedCurrentAmount,
                        overviewAfter.doses.single().amount,
                        1e-9,
                    )
                    assertEquals(
                        "$stage overview step amounts ($mode)",
                        listOf(expectedFirstMg, 0.5),
                        overviewAfter.steps.map { it.amount },
                    )
                    assertEquals(
                        "$stage overview current step number ($mode)",
                        expectedCurrentStepNumber,
                        overviewAfter.steps.first { it.isNow }.number,
                    )
                }

                h.store.saveStudioSchedule(edited, perth.id)
                verifyTitrationMode(0.3, "after save")
                h.store.saveStudioSchedule(edited, perth.id)
                verifyTitrationMode(0.3, "after identical retry")

                val rereadTarget = (resolveEditableProgramSchedule(h.overviews().single(), h.store.listSchedules(), compounds) as ProgramScheduleResolution.Eligible).schedule
                val rereadEdited = buildEditedDraftThroughStudio(rereadTarget, compounds, amount = 0.35, unit = DoseUnit.MG)
                assertEquals(mode, rereadEdited.stepAdvanceMode)
                h.store.saveStudioSchedule(rereadEdited, perth.id)
                verifyTitrationMode(0.35, "after reread edit")
            }
        }
    }

    @Test
    fun standaloneLegacyPausedScheduleSaveAndRetryKeepsNullProgramIdPausedStateAndZeroPrograms(): Unit =
        withDisposableJournal(prefix = "standalone_paused") { h ->
            val standaloneId = "sched_standalone_paused_48h"
            h.store.upsertSchedule(
                DoseSchedule(
                    id = standaloneId,
                    compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
                    startEpochSec = 1_795_390_200L,
                    active = false,
                    steps = listOf(
                        TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), 48.0, 28, targetLocalMin = 450),
                    ),
                    route = Route.ORAL,
                    programId = null,
                    startDayIso = "2026-11-23",
                    note = "legacy standalone",
                ),
            )

            val overviewBefore = h.overviews().single()
            assertFalse(overviewBefore.isProgram)
            assertEquals(standaloneId, overviewBefore.id)
            assertEquals(CoreBiohack.ProgramStands.Paused, overviewBefore.stands)
            assertEquals(48.0, overviewBefore.howOften.intervalHours!!, 1e-9)

            val compounds = h.offeredCompounds()
            val resolved = resolveEditableProgramSchedule(overviewBefore, h.store.listSchedules(), compounds)
            val target = (resolved as ProgramScheduleResolution.Eligible).schedule
            assertNull(target.programId)

            val edited = buildEditedDraftThroughStudio(target, compounds, amount = 2.5, unit = DoseUnit.G, startTimeText = "08:15")
            assertNull("standalone draft must keep null programId", edited.programId)
            assertFalse(edited.active)

            suspend fun verifyStandaloneState(expectedGrams: Double, stage: String) {
                val sql = h.readRawSqlite()
                assertEquals("$stage schedule count", 1, sql.schedules.size)
                assertEquals("$stage program count must stay zero", 0, sql.programs.size)

                val schedSql = sql.schedules.getValue(standaloneId)
                assertNull("$stage SQLite program_id must remain NULL", schedSql.programId)
                assertEquals(0, schedSql.active)
                assertEquals("CALENDAR", schedSql.stepAdvanceMode)
                val stepSql = sql.stepsBySchedule.getValue(standaloneId).single()
                assertEquals(expectedGrams, stepSql.doseAmount, 1e-9)
                assertEquals(48.0, stepSql.intervalHours, 1e-9)
                assertEquals(28, stepSql.durationDays)
                assertEquals(495, stepSql.targetLocalMin)

                val listed = h.store.listSchedules().single()
                assertEquals(standaloneId, listed.id)
                assertNull(listed.programId)
                assertFalse(listed.active)
                assertEquals(StepAdvanceMode.CALENDAR, listed.stepAdvanceMode)
                assertEquals(48.0, listed.steps.single().intervalHours, 1e-9)
                assertEquals(28, listed.steps.single().durationDays)
                assertTrue(h.store.listPrograms(activeOnly = false).isEmpty())

                val overview = h.overviews().single()
                assertFalse(overview.isProgram)
                assertEquals(standaloneId, overview.id)
                assertEquals(CoreBiohack.ProgramStands.Paused, overview.stands)
                assertEquals(expectedGrams, overview.doses.single().amount, 1e-9)
                assertEquals(48.0, overview.howOften.intervalHours!!, 1e-9)
                assertEquals(listOf(495), overview.timesMinutes)
            }

            h.store.saveStudioSchedule(edited, perth.id)
            verifyStandaloneState(2.5, "after save")

            // Identical standalone draft retry (B2): repeat the exact same 2.5 g draft and verify convergence.
            h.store.saveStudioSchedule(edited, perth.id)
            verifyStandaloneState(2.5, "after identical retry")

            // Separate subsequent edit reopened from readback.
            val rereadTarget = (resolveEditableProgramSchedule(h.overviews().single(), h.store.listSchedules(), compounds) as ProgramScheduleResolution.Eligible).schedule
            val secondEdit = buildEditedDraftThroughStudio(rereadTarget, compounds, amount = 3.0, unit = DoseUnit.G)
            assertNull(secondEdit.programId)
            h.store.saveStudioSchedule(secondEdit, perth.id)
            verifyStandaloneState(3.0, "after second edit")
        }

    @Test
    fun newScheduleDraftWithNullEditingScheduleConvergesToOneScheduleAndOneActiveProgramAcrossRetry(): Unit =
        withDisposableJournal(prefix = "new_draft_retry") { h ->
            val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE
            val identity = resolveStudioScheduleIdentity(editingSchedule = null, compoundId = spec.id)
            assertNotNull("new draft must mint a non-null programId", identity.programId)
            val programId = checkNotNull(identity.programId)
            val (draft, err) = assembleStudioDraft(
                editingSchedule = null,
                identity = identity,
                selectedDate = sampleToday,
                zone = perth,
                selectedSpec = spec,
                shape = ProgramShape.DailyStack,
                cadence = StudioCadence.EveryThreeDays,
                startTimeText = "20:45",
                seedTime = "08:00",
                stepRows = listOf(EditableTitrationStep.of(DoseQuantity(250.0, DoseUnit.MG), 28)),
                onDaysText = "5",
                offDaysText = "2",
                washoutDaysText = "7",
                activeDaysText = "14",
            )
            assertNull(err)
            val built = checkNotNull(draft)
            assertTrue(built.active)

            suspend fun verifyNewDraft(stage: String) {
                val sql = h.readRawSqlite()
                assertEquals("$stage schedule count", 1, sql.schedules.size)
                assertEquals("$stage program count", 1, sql.programs.size)

                val schedSql = sql.schedules.getValue(identity.scheduleId)
                assertEquals(programId, schedSql.programId)
                assertEquals(1, schedSql.active)
                assertEquals("CALENDAR", schedSql.stepAdvanceMode)
                val stepSql = sql.stepsBySchedule.getValue(identity.scheduleId).single()
                assertEquals(250.0, stepSql.doseAmount, 1e-9)
                assertEquals("MG", stepSql.doseUnit)
                assertEquals(72.0, stepSql.intervalHours, 1e-9)
                assertEquals(28, stepSql.durationDays)
                assertEquals(1245, stepSql.targetLocalMin)

                val progSql = sql.programs.getValue(programId)
                assertEquals(1, progSql.active)
                assertEquals("2026-12-22", progSql.startDayIso)

                assertEquals(1, h.store.listSchedules().size)
                assertEquals(1, h.store.listPrograms(activeOnly = false).size)
                assertEquals(1, h.store.listPrograms(activeOnly = true).size)

                val overview = h.overviews().single()
                assertEquals(programId, overview.id)
                assertTrue(overview.isProgram)
                assertEquals(CoreBiohack.ProgramStands.Running, overview.stands)
                assertEquals(250.0, overview.doses.single().amount, 1e-9)
                assertEquals(72.0, overview.howOften.intervalHours!!, 1e-9)
                assertEquals(listOf(1245), overview.timesMinutes)
            }

            h.store.saveStudioSchedule(built, perth.id)
            verifyNewDraft("after save")

            // Retry saving the same draft identity: must converge on 1 schedule and 1 active program.
            h.store.saveStudioSchedule(built, perth.id)
            verifyNewDraft("after retry")
        }
}
