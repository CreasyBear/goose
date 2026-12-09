package com.noop.biohack

import android.app.Application
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreRead
import com.noop.ui.biohack.formatActiveCarryoverSummary
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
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
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Falsifier `PK-F12` & P07 off-main execution tests for [PkSnapshotLoader]:
 * - Verifies 6-week prior GLP-1 doses populate exact steady-state trough at `windowStart` (never zeroed left edge).
 * - Verifies all `BiohackStore` and `PkTelemetrySource` calls execute strictly on the worker `ioDispatcher`.
 * - Verifies `CoreFood` fed-lag, `ProfileStore`/`CoreBody` Widmark ethanol, `USER_OVERRIDE`, nocturnal RHR nadir,
 *   multi-compound `% of Peak` mode, and `BiomarkerVault` linking for tissue-stored compounds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PkSnapshotLoaderTest {

    private class FakeTelemetrySource(
        private val body: PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male"),
        private val mealsByDay: Map<String, List<Long>> = emptyMap(),
        private val rhrByDay: Map<String, Double> = emptyMap(),
        private val hrvByDay: Map<String, Double> = emptyMap(),
        private val nocturnal: PkNocturnalSleepRaw? = null,
        private val threadLog: MutableList<String>? = null,
    ) : PkTelemetrySource {

        private fun recordThread() {
            threadLog?.add(Thread.currentThread().name)
        }

        override fun readBodyContext(): PkBodyContext {
            recordThread()
            return body
        }

        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> {
            recordThread()
            return dayKeys.flatMap { mealsByDay[it].orEmpty() }.distinct().sorted()
        }

        override fun readDailySeries(
            metric: CoreRead.Metric,
            fromDayIso: String,
            toDayIso: String,
        ): Map<String, Double> {
            recordThread()
            val src = when (metric) {
                CoreRead.Metric.RestingHr -> rhrByDay
                CoreRead.Metric.Hrv -> hrvByDay
                else -> emptyMap()
            }
            return src.filterKeys { it in fromDayIso..toDayIso }
        }

        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? {
            recordThread()
            return nocturnal
        }
    }

    @Test fun weeklyDoseOnDayZeroGivesCarryoverOnDayOneAndDaySix() = runBlocking {
        val day0 = LocalDate.of(2026, 11, 27)
        val store = InMemoryBiohackStore()
        store.logDose(
            DoseEvent(
                id = "weekly-0", compoundId = "tirzepatide_sc", compoundName = "Tirzepatide (SC Weekly)",
                doseMg = 5.0, takenAtEpochSec = day0.atTime(8, 0).toEpochSecond(ZoneOffset.UTC),
                halfLifeHours = 120.0, doseAmount = 5.0, doseUnit = DoseUnit.MG, route = Route.SUBCUTANEOUS,
            ),
        )
        val loader = PkSnapshotLoader(store, FakeTelemetrySource())
        for (offset in listOf(1L, 6L)) {
            val snap = loader.load24hSnapshot(day0.plusDays(offset), ZoneOffset.UTC)
            assertTrue(snap.todayDoses.isEmpty())
            val summary = formatActiveCarryoverSummary(snap, snap.windowEndEpochSec)
            assertNotNull("no carryover row on day $offset", summary)
            assertTrue(summary!!, summary.contains("Day $offset"))
        }
    }

    @Test fun unmodelledDoseAppearsOnlyOnItsOwnDayAndOpensById() = runBlocking {
        val day = LocalDate.of(2026, 12, 3)
        val epoch = day.atTime(7, 40).toEpochSecond(ZoneOffset.UTC)
        val dose = DoseEvent("record-2", "journal-blend", "Breakfast blend", 0.0, epoch, 0.0,
            doseUnknown = true, journalQuantity = JournalQuantity("2", "scoops"), utcOffsetSeconds = 0)
        val store = InMemoryBiohackStore()
        store.logDose(dose)
        val loader = PkSnapshotLoader(store, FakeTelemetrySource())
        val today = loader.load24hSnapshot(day, ZoneOffset.UTC)
        assertEquals(listOf(dose), today.todayDoses)
        assertFalse(dose.compoundId in today.curvesByCompoundId)
        assertTrue(loader.load24hSnapshot(day.plusDays(1), ZoneOffset.UTC).todayDoses.isEmpty())
        val detail = checkNotNull(loader.loadDoseActivityDetail(dose.id, day, ZoneOffset.UTC))
        assertEquals(dose, detail.dose)
        assertTrue(detail.curve is PkCurveResult.NonKinetic)
    }

    @Test
    fun completeCompoundHistoryIncludesUnmatchedTiesAndMovesBeyond900Days() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = "previous-doses-${UUID.randomUUID()}.sqlite"
        try {
            val recent = 1_800_000_000L
            val old = recent - 940L * 86400
            val anchor = DoseEvent("a", "caffeine", "Caffeine", 100.0, recent, 5.0)
            SqliteBiohackStore(context, db).use { store ->
                store.logDose(anchor)
                store.logDose(anchor.copy(id = "tied", doseMg = 450.0, doseAmount = 450.0))
                store.logDose(anchor.copy(id = "old", takenAtEpochSec = old))
                val drink = anchor.copy(id = "drink", compoundId = "ethanol", compoundName = "Alcohol")
                store.logDose(drink)
                store.logDose(drink.copy(id = "prior-drink", takenAtEpochSec = old))
            }
            SqliteBiohackStore(context, db).use { store ->
                val loader = PkSnapshotLoader(store, FakeTelemetrySource())
                assertEquals(listOf("tied", "a", "old"), loader.loadDoseHistory("a")!!.second.map { it.id })
                assertEquals(listOf("drink", "prior-drink"), loader.loadDoseHistory("drink")!!.second.map { it.id })
                store.updateDose(anchor.copy(takenAtEpochSec = old - 1))
                assertEquals(listOf("tied", "old", "a"), loader.loadDoseHistory("a")!!.second.map { it.id })
                store.deleteDose("a")
                assertNull(loader.loadDoseHistory("a"))
            }
        } finally {
            context.deleteDatabase(db)
        }
    }

    @Test fun deniedFoodReadKeepsDerivedRowAndNote() = runBlocking {
        val day = LocalDate.of(2026, 11, 29)
        val store = InMemoryBiohackStore()
        val at = day.atTime(16, 53).toEpochSecond(ZoneOffset.UTC)
        val input = com.noop.biohack.pk.FoodLogEntryInput("F", at, "Black coffee, brewed", grams = 240.0)
        PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(input), store, ZoneOffset.UTC)
        val original = store.listAllDoses().single()
        val note = com.noop.biohack.pk.DoseSessionNote("N", original.id, at, text = "Focused")
        store.insertDoseNote(note)
        val generation = BiohackMutationSignal.generation.value
        val reader = object : PkTelemetrySource by FakeTelemetrySource() {
            override fun readFoodEntriesForDay(dayKey: String): List<com.noop.biohack.pk.FoodLogEntryInput>? = error("read denied")
        }
        PkSnapshotLoader(store, reader, kotlinx.coroutines.Dispatchers.Unconfined).load24hSnapshot(day, ZoneOffset.UTC)
        assertEquals(listOf(original), store.listAllDoses())
        assertEquals(listOf(note), store.getDoseNotes(original.id))
        assertEquals(generation, BiohackMutationSignal.generation.value)
    }

    @Test fun staleFoodPassCannotOverwriteCorrection() {
        val sunday = LocalDate.of(2026, 11, 29)
        val monday = sunday.plusDays(1)
        val at = sunday.atTime(16, 53).toEpochSecond(ZoneOffset.UTC)
        val input = com.noop.biohack.pk.FoodLogEntryInput("F", at, "Black coffee, brewed", grams = 240.0)
        val store = InMemoryBiohackStore()
        val atWrite = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val revision = java.util.concurrent.atomic.AtomicInteger()
        val completedEdit = java.util.concurrent.atomic.AtomicBoolean()
        val firstError = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val writer = object : BiohackStore by store {
            override fun upsertFoodDerivedDose(event: DoseEvent): FoodDoseUpsertStatus {
                atWrite.countDown()
                check(release.await(6, java.util.concurrent.TimeUnit.SECONDS))
                return store.upsertFoodDerivedDose(event)
            }
        }
        val source = object : PkTelemetrySource by FakeTelemetrySource() {
            override fun foodReconcileRevisionToken() = revision.get().toString()
            override fun readFoodEntriesForDay(dayKey: String) =
                listOf(input).takeIf { dayKey == sunday.toString() && revision.get() == 0 }
        }
        val old = kotlin.concurrent.thread {
            try { runBlocking { PkSnapshotLoader(writer, source, kotlinx.coroutines.Dispatchers.Unconfined)
                .load24hSnapshot(sunday, ZoneOffset.UTC) } } catch (t: Throwable) { firstError.set(t) }
        }
        assertTrue(atWrite.await(6, java.util.concurrent.TimeUnit.SECONDS))
        val edit = kotlin.concurrent.thread {
            synchronized(com.noop.core.CoreFood) {
                revision.incrementAndGet()
                PkFoodSyncEngine.reconcileDayInputs(monday.toString(), listOf(input.copy(loggedAtEpochSec = at + 86400)),
                    store, ZoneOffset.UTC)
                completedEdit.set(true)
            }
        }
        try {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60)
            while (edit.state != Thread.State.BLOCKED && !completedEdit.get() && System.nanoTime() < deadline) Thread.yield()
        } finally {
            release.countDown()
            old.join(6000)
            edit.join(6000)
        }
        assertNull(firstError.get())
        assertTrue(completedEdit.get())
        assertEquals(at + 86400, store.listAllDoses().single().takenAtEpochSec)
    }

    @Test
    fun snapshotExposesDoseInputsAndPlannedBedtime() = runBlocking {
        val day = LocalDate.of(2026, 12, 1)
        val zone = ZoneOffset.UTC
        val takenAt = day.atTime(8, 0).toEpochSecond(zone)
        val store = InMemoryBiohackStore()
        val caffeine = PkCompoundCatalog.CAFFEINE
        store.logDose(DoseEvent("caffeine-1", caffeine.id, caffeine.name, 150.0, takenAt, 5.5))
        store.logDose(DoseEvent("caffeine-2", caffeine.id, caffeine.name, 80.0, takenAt + 3600, 5.5))
        val loader = PkSnapshotLoader(store, FakeTelemetrySource(), kotlinx.coroutines.Dispatchers.Unconfined)
        val snapshot = loader.load24hSnapshot(day, zone)
        val inputs = snapshot.doseInputsByCompoundId.getValue(caffeine.id)
        assertEquals(listOf("caffeine-1", "caffeine-2"), inputs.map { it.id })
        assertEquals(listOf(takenAt, takenAt + 3600), inputs.map { it.takenAtEpochSec })
        assertEquals(listOf(150.0, 80.0), inputs.map { it.quantity.toCanonical() })
        assertEquals(day.atTime(23, 0).toEpochSecond(zone), snapshot.plannedBedtimeEpochSec)
        val override = day.atTime(22, 15).toEpochSecond(zone)
        store.saveMetabolicLog(MetabolicDayLog(day.toString(), bedtimeEpochSec = override))
        assertEquals(override, loader.load24hSnapshot(day, zone).plannedBedtimeEpochSec)
    }

    @Test
    fun `PK-F12 6-week prior GLP-1 doses populate exact steady-state trough at windowStart`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val store = SqliteBiohackStore(ctx, "pk_loader_glp1_${UUID.randomUUID()}.sqlite")
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-io-test-worker") }
        val ioDispatcher = executor.asCoroutineDispatcher()
        try {
            val windowStartDay = LocalDate.of(2026, 10, 1)
            val windowEndDay = windowStartDay.plusDays(29) // 30-day window
            val windowStartSec = windowStartDay.atStartOfDay(ZoneOffset.UTC).toEpochSecond()

            // Seed 6 weekly 0.5 mg SC Semaglutide doses strictly BEFORE windowStart:
            // weeks -6, -5, -4, -3, -2, -1 (so t = windowStartSec is exact W6 trough: 0.462995 mg per V03!)
            val scheduleId = "sched_sema_test"
            val firstDoseSec = windowStartSec - 42L * 86_400L
            store.upsertSchedule(
                DoseSchedule(
                    id = scheduleId,
                    compoundId = "semaglutide_sc",
                    startEpochSec = firstDoseSec,
                    active = true,
                    steps = listOf(
                        TitrationStep(0, DoseQuantity(0.5, DoseUnit.MG), 168.0, 84, "0.5 mg weekly"),
                    ),
                    route = Route.SUBCUTANEOUS,
                ),
            )
            for (week in 0 until 6) {
                val ts = firstDoseSec + week * 7L * 86_400L
                store.logDose(
                    DoseEvent(
                        id = "sema_pre_w${week + 1}",
                        compoundId = "semaglutide_sc",
                        compoundName = "Semaglutide (SC Weekly)",
                        doseMg = 0.5,
                        takenAtEpochSec = ts,
                        halfLifeHours = 168.0,
                        doseAmount = 0.5,
                        doseUnit = DoseUnit.MG,
                        route = Route.SUBCUTANEOUS,
                        scheduleId = scheduleId,
                    ),
                )
            }
            // Add weekly doses during the 30-day window on exact 7-day cadence (00:00 UTC on days 0, 7, 14, 21, 28)
            // At t = windowStartSec (00:00 UTC), the new Day-0 dose has A_central(0) == 0, so Day-0 trough == exact W6 trough (0.462995 mg)!
            for (w in 0..4) {
                val ts = windowStartSec + w * 7L * 86_400L
                store.logDose(
                    DoseEvent(
                        id = "sema_win_w${w + 1}",
                        compoundId = "semaglutide_sc",
                        compoundName = "Semaglutide (SC Weekly)",
                        doseMg = 0.5,
                        takenAtEpochSec = ts,
                        halfLifeHours = 168.0,
                        doseAmount = 0.5,
                        doseUnit = DoseUnit.MG,
                        route = Route.SUBCUTANEOUS,
                        scheduleId = scheduleId,
                    ),
                )
            }

            val rhr = (0..29).associate { d ->
                windowStartDay.plusDays(d.toLong()).toString() to (54.0 + (d % 3) * 0.5)
            }
            val hrv = (0..29).associate { d ->
                windowStartDay.plusDays(d.toLong()).toString() to (68.0 - (d % 4) * 1.0)
            }
            val loader = PkSnapshotLoader(
                store = store,
                telemetry = FakeTelemetrySource(rhrByDay = rhr, hrvByDay = hrv),
                ioDispatcher = ioDispatcher,
            )

            val snapshot = loader.loadBiometricOverlay(
                compoundId = "semaglutide_sc",
                endDay = windowEndDay,
                windowDays = 30,
                includeForecast = true,
                forecastHorizonDays = 14,
                zone = ZoneOffset.UTC,
            )

            assertNotNull(snapshot)
            val snap = snapshot!!
            assertEquals("semaglutide_sc", snap.compound.id)
            assertEquals(30, snap.overlay.days.size)
            assertEquals(11, snap.confirmedDoses.size) // 6 prior lookback + 5 in-window

            // Day 0 trough at 00:00 UTC MUST match exact 6-dose analytical steady-state trough:
            // A_ss_trough (0.477931 mg per V03) * (1 - 2^-6) = 0.470463 mg, NOT zeroed left edge!
            val day0 = snap.overlay.days.first()
            assertEquals("2026-10-01", day0.dayIso)
            assertEquals(0.470463, day0.pkTroughCanonical, 1e-4)
            assertTrue("Left-edge trough must not be zeroed", day0.pkTroughCanonical > 0.46)

            // Verify optional 14-day dashed forecast tail is populated and clearly tagged
            assertNotNull(snap.forecastTail)
            assertEquals(PkForecast.PROJECTED_ADHERENT_LABEL, snap.forecastTail!!.label)
            assertTrue(snap.forecastTail!!.points.all { it.isProjected })
            assertTrue(snap.forecastTail!!.plannedDoseEpochsSec.isNotEmpty())
        } finally {
            ioDispatcher.close()
            executor.shutdownNow()
            store.close()
        }
    }

    @Test
    fun `load24hSnapshot joins CoreFood fed lag, Widmark ethanol, USER_OVERRIDE, and nocturnal nadir off-main`() =
        runBlocking {
            val callerThread = Thread.currentThread().name
            val observedThreads = CopyOnWriteArrayList<String>()
            val baseStore = InMemoryBiohackStore()
            val trackingStore = object : BiohackStore by baseStore {
                override fun listCustomCompounds() = baseStore.listCustomCompounds().also {
                    observedThreads.add(Thread.currentThread().name)
                }
                override fun dosesForWindow(startEpochSec: Long, endEpochSec: Long) =
                    baseStore.dosesForWindow(startEpochSec, endEpochSec).also {
                        observedThreads.add(Thread.currentThread().name)
                    }
            }

            val day = LocalDate.of(2026, 10, 15)
            val zone = ZoneOffset.UTC
            val mealAt0800 = day.atTime(8, 0).toEpochSecond(zone)
            val caffAt0830 = day.atTime(8, 30).toEpochSecond(zone) // 30m after meal -> FedState.AUTO triggers fed lag!
            val ethAt1900 = day.atTime(19, 0).toEpochSecond(zone)

            trackingStore.upsertCompoundOverride(
                PkCompoundOverride(
                    compoundId = "caffeine",
                    overrideHalfLifeHours = 6.5,
                    note = "Personal caffeine half-life",
                    updatedAtEpochSec = caffAt0830,
                ),
            )
            trackingStore.logDose(
                DoseEvent(
                    id = "caff-1",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 200.0,
                    takenAtEpochSec = caffAt0830,
                    halfLifeHours = 5.5,
                    doseAmount = 200.0,
                    doseUnit = DoseUnit.MG,
                    fedState = FedState.AUTO,
                ),
            )
            trackingStore.logDose(
                DoseEvent(
                    id = "eth-1",
                    compoundId = "ethanol",
                    compoundName = "Ethanol (Alcohol)",
                    doseMg = 28_000.0,
                    takenAtEpochSec = ethAt1900,
                    halfLifeHours = 0.0,
                    doseAmount = 28.0,
                    doseUnit = DoseUnit.G,
                    fedState = FedState.FED,
                ),
            )

            // Synthetic nocturnal sleep 23:00 -> 07:00 with HR nadir at +3.0h (02:00)
            val sleepStart = day.atTime(23, 0).toEpochSecond(zone)
            val sleepEnd = day.plusDays(1).atTime(7, 0).toEpochSecond(zone)
            val hrPoints = (0..16).map { idx ->
                val ts = sleepStart + idx * 1_800L
                val hrs = idx * 0.5
                val bpm = 52.0 + kotlin.math.abs(hrs - 3.0) * 3.0
                ts to bpm
            }

            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-io-test-worker") }
            val ioDispatcher = executor.asCoroutineDispatcher()
            try {
                val loader = PkSnapshotLoader(
                    store = trackingStore,
                    telemetry = FakeTelemetrySource(
                        body = PkBodyContext(weightKg = 75.0, sex = "male"),
                        mealsByDay = mapOf(day.toString() to listOf(mealAt0800)),
                        nocturnal = PkNocturnalSleepRaw(sleepStart, sleepEnd, hrPoints),
                        threadLog = observedThreads,
                    ),
                    ioDispatcher = ioDispatcher,
                )

                val catalog = loader.loadCatalogWithOverrides()
                val resolvedCaff = catalog.first { it.id == PkCompoundCatalog.CAFFEINE.id }
                assertEquals(6.5, resolvedCaff.halfLifeHours!!, 1e-6)
                assertEquals(PkProvenanceTier.USER_OVERRIDE, resolvedCaff.provenance.sourceTier)

                val snap = loader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)

                // Every single store & telemetry call MUST have executed on the worker thread, NEVER caller thread!
                assertTrue("Expected recorded worker thread calls", observedThreads.isNotEmpty())
                assertTrue(
                    "All DB/telemetry reads must run off caller thread (caller=$callerThread, seen=$observedThreads)",
                    observedThreads.all { it.startsWith("pk-io-test-worker") && it != callerThread },
                )

                // 2 active kinetic compounds (caffeine + ethanol) -> automatic NORMALIZED_PCT_OF_PEAK
                assertEquals(MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK, snap.multiCompoundChart.yAxisMode)
                assertEquals(2, snap.multiCompoundChart.series.size)

                // Fed caffeine peak should shift past fasted 0.75h (09:15) to fed ~1.75h (10:15)
                val caffCurve = snap.curvesByCompoundId["caffeine"] as PkCurveResult.SystemicMassCurve
                val peakEpoch = caffCurve.points.maxByOrNull { it.centralCanonical }!!.epochSec
                assertTrue(
                    "Fed lag should shift caffeine peak past 09:30 UTC (was ${(peakEpoch - caffAt0830) / 3600.0}h post-dose)",
                    peakEpoch >= caffAt0830 + 5_400L,
                )
                assertEquals(PkProvenanceTier.USER_OVERRIDE, caffCurve.provenanceTier)

                // Ethanol 28 g in 75 kg male at 19:00 -> conservative clear ~23:00 UTC (V07: 4.00 h)
                val ethCurve = snap.curvesByCompoundId["ethanol"] as PkCurveResult.EthanolBacCurve
                assertNotNull(ethCurve.clearedByEpochSec)
                val clearHours = (ethCurve.clearedByEpochSec!! - ethAt1900) / 3600.0
                assertEquals(4.0, clearHours, 0.05)

                // Nocturnal RHR nadir near +3.0h -> not delayed (< 4.5h)
                assertNotNull(snap.nocturnalNadir.rhrNadirOffsetHours)
                assertEquals(3.0, snap.nocturnalNadir.rhrNadirOffsetHours!!, 0.3)
                assertEquals(false, snap.nocturnalNadir.nadirDelayed)
                assertNotNull(snap.caffeineBedtime)
                assertEquals(PkProvenanceTier.USER_OVERRIDE, snap.caffeineBedtime!!.provenanceTier)
            } finally {
                ioDispatcher.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun `loadBiometricOverlay returns NonKinetic with linked BiomarkerVault reading for Vitamin D3`() = runBlocking {
        val store = InMemoryBiohackStore()
        store.saveBiomarkerPanel(
            BiomarkerPanel(
                panelId = "p-oct",
                date = "2026-10-20",
                labName = "Synthetic Lab",
                readings = listOf(
                    BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-10-20", "Synthetic Lab", ""),
                ),
            ),
        )
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-io-test-worker") }
        val ioDispatcher = executor.asCoroutineDispatcher()
        try {
            val loader = PkSnapshotLoader(
                store = store,
                telemetry = FakeTelemetrySource(),
                ioDispatcher = ioDispatcher,
            )
            val snap = loader.loadBiometricOverlay(
                compoundId = "vitamin_d3",
                endDay = LocalDate.of(2026, 10, 25),
                windowDays = 30,
            )
            assertNotNull(snap)
            assertNotNull(snap!!.nonKineticResult)
            assertNull(snap.nonKineticResult!!.halfLifeHours)
            assertEquals("Vitamin D", snap.nonKineticResult!!.linkedBiomarkerKey)
            assertNotNull(snap.linkedBiomarkerReading)
            assertEquals(64.0, snap.linkedBiomarkerReading!!.value, 1e-6)
            assertNull(snap.forecastTail)
            assertFalse(snap.compound.isUserOverride)
        } finally {
            ioDispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `M2 regression 45-day caffeine history does not inflate totalDailyMg, espresso alias counts, and cross-family IU dose is safely ignored`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val day = LocalDate.of(2026, 10, 25)
            val zone = ZoneOffset.UTC

            // Seed 20 prior daily 200 mg caffeine doses (days -20..-1 at 09:00 UTC)
            for (d in 20 downTo 1) {
                store.logDose(
                    DoseEvent(
                        id = "hist_caff_$d",
                        compoundId = "caffeine",
                        compoundName = "Caffeine",
                        doseMg = 200.0,
                        takenAtEpochSec = day.minusDays(d.toLong()).atTime(9, 0).toEpochSecond(zone),
                        halfLifeHours = 5.5,
                        doseAmount = 200.0,
                        doseUnit = DoseUnit.MG,
                    ),
                )
            }
            // Today: alias-logged "espresso" (65 mg @ 08:30) + canonical "caffeine" (100 mg @ 13:00)
            store.logDose(
                DoseEvent(
                    id = "today_espresso",
                    compoundId = "espresso",
                    compoundName = "Espresso",
                    doseMg = 65.0,
                    takenAtEpochSec = day.atTime(8, 30).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    doseAmount = 65.0,
                    doseUnit = DoseUnit.MG,
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "today_caff",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    takenAtEpochSec = day.atTime(13, 0).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    doseAmount = 100.0,
                    doseUnit = DoseUnit.MG,
                ),
            )
            // Corrupted cross-family IU caffeine row MUST NOT crash load24hSnapshot
            store.logDose(
                DoseEvent(
                    id = "bad_iu_caff",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 0.0,
                    takenAtEpochSec = day.atTime(10, 0).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    doseAmount = 500.0,
                    doseUnit = DoseUnit.IU,
                ),
            )

            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-io-test-worker") }
            val ioDispatcher = executor.asCoroutineDispatcher()
            try {
                val loader = PkSnapshotLoader(
                    store = store,
                    telemetry = FakeTelemetrySource(),
                    ioDispatcher = ioDispatcher,
                )
                val snap = loader.load24hSnapshot(day = day, zone = zone)
                assertNotNull(snap.caffeineBedtime)
                val caff = snap.caffeineBedtime!!
                // totalDailyMg MUST equal strictly today's valid MASS intake (65 + 100 = 165 mg), NOT 4165 mg!
                assertEquals(165.0, caff.base.totalDailyMg, 1e-4)
                // Residual at 23:00 UTC must exceed 100 mg-only residual (~28.4 mg) because 65 mg espresso contributes too
                assertTrue(
                    "Expected espresso alias + canonical caffeine bedtime residual > 35 mg, got ${caff.base.residualMgAtBedtime}",
                    caff.base.residualMgAtBedtime > 35.0,
                )

                // Caffeine-free day 14 days later must return null (no stale assessment from 14d ago)
                val cleanDaySnap = loader.load24hSnapshot(day = day.plusDays(14), zone = zone)
                assertNull(cleanDaySnap.caffeineBedtime)
            } finally {
                ioDispatcher.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun `M3 defensive guard loadBiometricOverlay skips forecast tail when persisted schedule UnitFamily mismatches compound`() =
        runBlocking {
            val baseStore = InMemoryBiohackStore()
            val badSchedule = DoseSchedule(
                id = "legacy_bad_sched",
                compoundId = "semaglutide_sc",
                startEpochSec = LocalDate.of(2026, 9, 1).atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
                active = true,
                steps = listOf(TitrationStep(0, DoseQuantity(500.0, DoseUnit.IU), 168.0, 28, "Corrupt IU step")),
                route = Route.SUBCUTANEOUS,
            )
            val storeWithLegacyBadSchedule = object : BiohackStore by baseStore {
                override fun listSchedules(): List<DoseSchedule> = listOf(badSchedule)
                override fun activeSchedules(): List<DoseSchedule> = listOf(badSchedule)
            }
            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-io-test-worker") }
            val ioDispatcher = executor.asCoroutineDispatcher()
            try {
                val loader = PkSnapshotLoader(
                    store = storeWithLegacyBadSchedule,
                    telemetry = FakeTelemetrySource(),
                    ioDispatcher = ioDispatcher,
                )
                val snap = loader.loadBiometricOverlay(
                    compoundId = "semaglutide_sc",
                    endDay = LocalDate.of(2026, 10, 25),
                    windowDays = 30,
                    includeForecast = true,
                )
                assertNotNull(snap)
                assertNull("Mismatched UnitFamily schedule must not crash and must suppress forecastTail", snap!!.forecastTail)
            } finally {
                ioDispatcher.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun `L2 matchesCompound and loadBiometricOverlay resolve dose_wiki aliases and normalized slugs`() =
        runBlocking {
            val fixtureTsv = """
                slug	name	aliases	psychoactive_class	route	dose_unit	typical_dose	onset_min_min	onset_max_min	comeup_min_min	comeup_max_min	peak_min_min	peak_max_min	offset_min_min	offset_max_min	total_min_min	total_max_min	after_min_min	after_max_min
                2c-b	2C-B	Nexus	Psychedelic	ORAL	mg	15	15	45	30	60	120	240	60	120	240	480	60	240
                modafinil	Modafinil	Provigil|Modalert	Stimulant|Eugeroic	ORAL	mg	100	60	120	0	0	120	240	240	480	600	900	60	720
            """.trimIndent()
            val merged = DoseWikiCatalogParser.mergeWithClinicalCatalog(
                PkCompoundCatalog.ALL,
                DoseWikiCatalogParser.parseTsv(fixtureTsv),
            )
            val modafinil = merged.first { it.id == "modafinil" }
            val twoCb = merged.first { it.id == "2c-b" }

            assertTrue(PkSnapshotLoader.matchesCompound("Provigil", modafinil, merged))
            assertTrue(PkSnapshotLoader.matchesCompound("2c_b", twoCb, merged))
            assertFalse(PkSnapshotLoader.matchesCompound("---", twoCb, merged))

            val store = InMemoryBiohackStore()
            val endDay = LocalDate.of(2026, 10, 25)
            store.logDose(
                DoseEvent(
                    id = "dw_overlay_1",
                    compoundId = "Provigil",
                    compoundName = "Modafinil",
                    doseMg = 100.0,
                    takenAtEpochSec = endDay.atTime(8, 0).atZone(ZoneOffset.UTC).toEpochSecond(),
                    halfLifeHours = 0.0,
                    doseAmount = 100.0,
                    doseUnit = DoseUnit.MG,
                ),
            )
            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-io-test-worker") }
            val ioDispatcher = executor.asCoroutineDispatcher()
            try {
                val loader = PkSnapshotLoader(
                    store = store,
                    telemetry = FakeTelemetrySource(),
                    ioDispatcher = ioDispatcher,
                    catalogProvider = { merged },
                )
                val overlaySnap = loader.loadBiometricOverlay(
                    compoundId = "modafinil",
                    endDay = endDay,
                    windowDays = 7,
                    includeForecast = false,
                    zone = ZoneOffset.UTC,
                )
                assertNotNull(overlaySnap)
                assertEquals(1, overlaySnap!!.confirmedDoses.size)
                assertEquals("dw_overlay_1", overlaySnap.confirmedDoses.single().id)
            } finally {
                ioDispatcher.close()
                executor.shutdownNow()
            }
        }
}
