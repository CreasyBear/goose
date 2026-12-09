package com.noop.biohack

import android.app.Application
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FoodLogEntryInput
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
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
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * RC-H10 Lane 2 tests for [PkSnapshotLoader] surface context loaders and [DemoPkScenarios]:
 * - 0-tap food reconciliation inside `load24hSnapshot` (and graceful skip when `readFoodEntriesForDay == null`)
 * - `loadDoseActivityDetail` across Scenarios A, B, D, plus `PhaseEnvelope` CC0 & `USER_OVERRIDE` collapse
 * - `loadActiveAtWindow` (Scenario C Tempo Run: Tirzepatide + Caffeine active simultaneously)
 * - `loadPreSleepContext` (Scenario B Alcohol + Late Dinner: ethanol clearance vs sleep onset + badges)
 * - `loadMultiWeekStepMarkers` (Scenario C 2.5 -> 5.0 mg titration step-up + day context badges)
 * - `loadPendingTodaySchedules` (daily stack + weekly GLP-1 deterministic slotKey & 1-tap confirm)
 * - Worker-dispatcher enforcement & `CancellationException` rethrow safety
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PkSnapshotLoaderContextTest {

    private val anchorDay = LocalDate.of(2026, 12, 1)
    private val zone = ZoneOffset.UTC

    @Test
    fun `load24hSnapshot reconciles day-1 and day food entries off-main without extra taps`() = runBlocking {
        val callerThread = Thread.currentThread().name
        val threads = CopyOnWriteArrayList<String>()
        val store = InMemoryBiohackStore()
        val prevDay = anchorDay.minusDays(1)

        val telemetry = object : PkTelemetrySource {
            override fun readBodyContext(): PkBodyContext {
                threads.add(Thread.currentThread().name)
                return PkBodyContext(weightKg = 75.0, sex = "male")
            }

            override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> {
                threads.add(Thread.currentThread().name)
                return emptyList()
            }

            override fun readDailySeries(
                metric: CoreRead.Metric,
                fromDayIso: String,
                toDayIso: String,
            ): Map<String, Double> = emptyMap()

            override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null

            override fun readFoodEntriesForDay(dayKey: String): List<FoodLogEntryInput> {
                threads.add(Thread.currentThread().name)
                return when (dayKey) {
                    prevDay.toString() -> listOf(
                        FoodLogEntryInput(
                            entryId = "prev_beer",
                            loggedAtEpochSec = prevDay.atTime(20, 30).toEpochSecond(zone),
                            name = "Craft IPA",
                            grams = 355.0,
                            alcoholGrams = 14.0,
                        ),
                    )
                    anchorDay.toString() -> listOf(
                        FoodLogEntryInput(
                            entryId = "am_espresso",
                            loggedAtEpochSec = anchorDay.atTime(8, 15).toEpochSecond(zone),
                            name = "Espresso",
                            grams = 60.0,
                        ),
                    )
                    else -> emptyList()
                }
            }
        }

        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-ctx-io") }
        val io = executor.asCoroutineDispatcher()
        try {
            val loader = PkSnapshotLoader(store = store, telemetry = telemetry, ioDispatcher = io)
            val snap = loader.load24hSnapshot(anchorDay, zone = zone)

            assertTrue(threads.isNotEmpty())
            assertTrue(threads.all { it.startsWith("pk-ctx-io") && it != callerThread })
            assertEquals(1, snap.todayDoses.size)
            assertEquals("food:am_espresso:caffeine", snap.todayDoses.single().externalRefId)
            assertEquals(DoseSourceKind.FOOD_LOG_ESTIMATED, snap.todayDoses.single().sourceKind)
            assertNotNull(store.findDoseByExternalRef("food:prev_beer:ethanol"))
            assertTrue(snap.curvesByCompoundId.containsKey(PkCompoundCatalog.CAFFEINE.id))
        } finally {
            io.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `Scenario A and D loadDoseActivityDetail returns ribbon, notes, night context, confounders, and similar days`() =
        runBlocking {
            val ctx = RuntimeEnvironment.getApplication()
            val store = SqliteBiohackStore(ctx, "pk_detail_ad_${UUID.randomUUID()}.sqlite")
            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pk-detail-io") }
            val io = executor.asCoroutineDispatcher()
            try {
                // Scenario A: Late afternoon caffeine + 0-tap espresso + 3 clean historical matches
                val handlesA = DemoPkScenarios.seedIntoStore(
                    store = store,
                    today = anchorDay,
                    scenario = DemoPkScenario.CAFFEINE_DEEP_SLEEP,
                    zone = zone,
                    clearExisting = true,
                )!!
                val telemetryA = DemoPkScenarios.buildSyntheticTelemetrySource(
                    today = anchorDay,
                    scenario = DemoPkScenario.CAFFEINE_DEEP_SLEEP,
                    zone = zone,
                )!!
                val loaderA = PkSnapshotLoader(store = store, telemetry = telemetryA, ioDispatcher = io)
                val detailA = loaderA.loadDoseActivityDetail(handlesA.scenarioAAfternoonCaffeineDoseId, anchorDay, zone = zone)

                assertNotNull(detailA)
                val a = detailA!!
                assertEquals(PkCompoundCatalog.CAFFEINE.id, a.compound.id)
                assertFalse(a.isLongActingWeekly)
                val curveA = a.curve as PkCurveResult.SystemicMassCurve
                assertFalse("Population ribbon must not collapse without USER_OVERRIDE", curveA.isRibbonCollapsed)
                assertNotNull(curveA.halfLifeRangeHoursUsed)
                assertEquals(1, a.sessionNotes.size)
                assertEquals("Clean focus, zero jitters", a.sessionNotes.single().text)
                assertEquals(46.0, a.thatNight.deepMinutes!!, 1e-6)
                assertEquals(51.0, a.thatNight.hrvMs!!, 1e-6)
                assertEquals(54.0, a.thatNight.recoveryPct!!, 1e-6)
                assertTrue("Scenario A night has zero confounders", a.thatNight.contextTags.isEmpty())
                assertTrue(
                    "Bedtime caffeine estimate must form a non-collapsed [low, high] range",
                    a.thatNight.estimatedAtSleepOnsetLow!! < a.thatNight.estimatedAtSleepOnsetHigh!!,
                )
                assertEquals(3, a.similarDays.size)
                assertTrue(a.similarDays.all { it.outcome.confounders.isEmpty() })

                // Scenario D: NULL L-Theanine with flat baseline clean nights + visibly confounded bad nights
                val handlesD = DemoPkScenarios.seedIntoStore(
                    store = store,
                    today = anchorDay,
                    scenario = DemoPkScenario.NULL_L_THEANINE,
                    zone = zone,
                    clearExisting = true,
                )!!
                val telemetryD = DemoPkScenarios.buildSyntheticTelemetrySource(
                    today = anchorDay,
                    scenario = DemoPkScenario.NULL_L_THEANINE,
                    zone = zone,
                )!!
                val loaderD = PkSnapshotLoader(store = store, telemetry = telemetryD, ioDispatcher = io)
                val detailD = loaderD.loadDoseActivityDetail(handlesD.scenarioDLTheanineDoseId, anchorDay, zone = zone)!!

                assertEquals("l_theanine", detailD.compound.id)
                assertEquals(86.0, detailD.thatNight.deepMinutes!!, 1e-6)
                assertEquals(65.0, detailD.thatNight.hrvMs!!, 1e-6)
                assertTrue(detailD.thatNight.contextTags.isEmpty())
                assertEquals(4, detailD.similarDays.size)
                val highStrainNight = detailD.similarDays.first { it.outcome.dayIso == anchorDay.minusDays(9).toString() }
                assertTrue(PkDayContextTag.HIGH_STRAIN in highStrainNight.outcome.confounders)
                assertTrue(PkDayContextTag.LATE_MEAL in highStrainNight.outcome.confounders)
                val alcoholNight = detailD.similarDays.first { it.outcome.dayIso == anchorDay.minusDays(21).toString() }
                assertTrue(PkDayContextTag.ALCOHOL in alcoholNight.outcome.confounders)
            } finally {
                io.close()
                executor.shutdownNow()
                store.close()
            }
        }

    @Test
    fun `loadDoseActivityDetail supports CC0 PhaseEnvelope compounds and USER_OVERRIDE ribbon collapse`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val phaseSpec = PkCompoundSpec(
                id = "dosewiki_kava",
                name = "Kava",
                category = PkCompoundCategory.REFERENCE_CATALOG,
                defaultRoute = Route.ORAL,
                defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                unitFamily = UnitFamily.MASS,
                defaultDose = DoseQuantity(150.0, DoseUnit.MG),
                model = KineticModel.PhaseEnvelope(
                    onsetMinMin = 15.0, onsetMaxMin = 30.0,
                    comeupMinMin = 15.0, comeupMaxMin = 30.0,
                    peakMinMin = 60.0, peakMaxMin = 120.0,
                    offsetMinMin = 60.0, offsetMaxMin = 120.0,
                    totalMinMin = 180.0, totalMaxMin = 300.0,
                ),
                provenance = PkProvenance(PkProvenanceTier.DOSEWIKI_CC0, "dose.wiki CC0"),
                qualitativeNotes = PkCurveResult.PHASE_ENVELOPE_DISCLAIMER,
            )
            val ts = anchorDay.atTime(18, 0).toEpochSecond(zone)
            store.logDose(
                DoseEvent(
                    id = "kava_1",
                    compoundId = "dosewiki_kava",
                    compoundName = "Kava",
                    doseMg = 150.0,
                    takenAtEpochSec = ts,
                    halfLifeHours = 0.0,
                    utcOffsetSeconds = 0,
                ),
            )
            store.upsertCompoundOverride(PkCompoundOverride("caffeine", 7.0, note = "Personal t1/2"))
            store.logDose(
                DoseEvent(
                    id = "caff_ov",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    takenAtEpochSec = anchorDay.atTime(10, 0).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    utcOffsetSeconds = 0,
                ),
            )

            val loader = PkSnapshotLoader(
                store = store,
                telemetry = DemoPkScenarios.buildSyntheticTelemetrySource(anchorDay, DemoPkScenario.ALL, zone)!!,
                catalogProvider = { PkCompoundCatalog.ALL + phaseSpec },
            )

            val phaseDetail = loader.loadDoseActivityDetail("kava_1", anchorDay, zone = zone)!!
            assertTrue(phaseDetail.curve is PkCurveResult.PhaseEnvelopeCurve)
            assertEquals(PkCurveResult.PHASE_ENVELOPE_DISCLAIMER, phaseDetail.disclaimer)

            val overrideDetail = loader.loadDoseActivityDetail("caff_ov", anchorDay, zone = zone)!!
            val sys = overrideDetail.curve as PkCurveResult.SystemicMassCurve
            assertTrue(sys.isRibbonCollapsed)
            assertNull(sys.halfLifeRangeHoursUsed)
        }

    @Test
    fun `Scenario B loadPreSleepContext anchors to sleep onset with ethanol clearance, late meal gap, and badges`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            DemoPkScenarios.seedIntoStore(store, anchorDay, DemoPkScenario.ALCOHOL_LATE_DINNER, zone)
            val telemetry = DemoPkScenarios.buildSyntheticTelemetrySource(anchorDay, DemoPkScenario.ALCOHOL_LATE_DINNER, zone)!!
            val loader = PkSnapshotLoader(store = store, telemetry = telemetry)

            val prevDay = anchorDay.minusDays(1)
            val nightStart = prevDay.atTime(23, 0).toEpochSecond(zone)
            val nightEnd = anchorDay.atTime(6, 50).toEpochSecond(zone)

            val preSleep = loader.loadPreSleepContext(nightStart, nightEnd, anchorDay, zone = zone)

            assertEquals(prevDay, preSleep.priorEveningDay)
            assertTrue(preSleep.ethanolActiveDuringSleep)
            assertNotNull(preSleep.ethanolAtSleepOnsetLowGdL)
            assertNotNull(preSleep.ethanolAtSleepOnsetHighGdL)
            assertTrue(preSleep.ethanolAtSleepOnsetLowGdL!! <= preSleep.ethanolAtSleepOnsetHighGdL!!)
            assertNotNull(preSleep.ethanolClearedFastEpochSec)
            assertNotNull(preSleep.ethanolClearedSlowEpochSec)
            assertTrue(preSleep.ethanolClearedSlowEpochSec!! > nightStart)
            assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, preSleep.ethanolDisclaimer)
            assertEquals(105L, preSleep.lastMealToBedMinutes) // 21:15 -> 23:00 = 1h 45m
            assertTrue(preSleep.isLateMeal)
            assertTrue(PkDayContextTag.ALCOHOL in preSleep.contextTags)
            assertTrue(PkDayContextTag.LATE_MEAL in preSleep.contextTags)
        }

    @Test
    fun `loadPreSleepContext counts only doses before onset as bedtime load and lists a 03_00 dose as taken during the night`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val prevDay = anchorDay.minusDays(1)
            val nightStart = prevDay.atTime(23, 0).toEpochSecond(zone)
            val nightEnd = anchorDay.atTime(7, 0).toEpochSecond(zone)
            fun caffeine(id: String, at: Long) = DoseEvent(id, "caffeine", "Caffeine", 100.0, at, 5.5, utcOffsetSeconds = 0)
            store.logDose(caffeine("eve", prevDay.atTime(20, 0).toEpochSecond(zone)))
            store.logDose(caffeine("night", anchorDay.atTime(3, 0).toEpochSecond(zone)))
            val loader = PkSnapshotLoader(
                store = store,
                telemetry = DemoPkScenarios.buildSyntheticTelemetrySource(anchorDay, DemoPkScenario.ALL, zone)!!,
            )

            val snap = loader.loadPreSleepContext(nightStart, nightEnd, anchorDay, zone = zone)

            val caff = snap.bedtimeLoad.single { it.compoundId == "caffeine" }
            assertEquals("eve", caff.primaryDoseId)
            assertEquals(listOf("night"), snap.nightDoses.map { it.id })

            // The curve keeps the 03:00 dose: higher after 03:00 than with the 20:00 dose alone.
            val eveOnly = InMemoryBiohackStore().also {
                it.logDose(caffeine("eve", prevDay.atTime(20, 0).toEpochSecond(zone)))
            }
            val aloneSnap = PkSnapshotLoader(
                store = eveOnly,
                telemetry = DemoPkScenarios.buildSyntheticTelemetrySource(anchorDay, DemoPkScenario.ALL, zone)!!,
            ).loadPreSleepContext(nightStart, nightEnd, anchorDay, zone = zone)
            val at = anchorDay.atTime(3, 30).toEpochSecond(zone)
            fun valueAt(item: PkActiveCompoundWindowItem) =
                (item.curve as PkCurveResult.SystemicMassCurve).points.minByOrNull { kotlin.math.abs(it.epochSec - at) }!!.centralCanonical
            val withNight = snap.activeCompounds.single { it.compoundId == "caffeine" }
            val alone = aloneSnap.activeCompounds.single { it.compoundId == "caffeine" }
            assertTrue(valueAt(withNight) > valueAt(alone))
        }

    @Test
    fun `Scenario C loadActiveAtWindow and loadMultiWeekStepMarkers surface Tempo Run compounds and 2_5 to 5_0 mg step-up`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val handles = DemoPkScenarios.seedIntoStore(store, anchorDay, DemoPkScenario.TIRZEPATIDE_TITRATION, zone)!!
            val telemetry = DemoPkScenarios.buildSyntheticTelemetrySource(anchorDay, DemoPkScenario.TIRZEPATIDE_TITRATION, zone)!!
            val loader = PkSnapshotLoader(store = store, telemetry = telemetry)

            // 1. Active during Day -11 Tempo Run (09:00-09:45): Tirzepatide Day 3 peak + morning Caffeine
            val active = loader.loadActiveAtWindow(
                startEpochSec = handles.scenarioCTempoRunStartEpochSec,
                endEpochSec = handles.scenarioCTempoRunEndEpochSec,
                day = handles.scenarioCTempoRunDay,
                zone = zone,
            )
            assertEquals(2, active.activeCompounds.size)
            assertTrue(active.useNormalizedPercentOfPeak)
            val tirz = active.activeCompounds.first { it.compoundId == "tirzepatide_sc" }
            val caff = active.activeCompounds.first { it.compoundId == "caffeine" }
            assertTrue(tirz.isLongActingWeekly)
            assertEquals(3, tirz.postDoseDay)
            assertTrue(tirz.startLow > 0.0 && tirz.startLow <= tirz.startHigh)
            assertTrue(caff.startLow > 0.0 && caff.startHigh > caff.startLow)

            // 2. 30-day multi-week step markers: 2.5 -> 5.0 mg step-up on Day -14, ZERO hourly caffeine spikes!
            val stepSnap = loader.loadMultiWeekStepMarkers(windowDays = 30, endDay = anchorDay, zone = zone)
            assertTrue(stepSnap.hasMultiWeekRegimen)
            assertEquals(1, stepSnap.markers.size)
            val stepMarker = stepSnap.markers.single()
            assertEquals(anchorDay.minusDays(14).toString(), stepMarker.dayIso)
            assertEquals("tirzepatide_sc", stepMarker.compoundId)
            assertEquals(PkStepMarkerKind.DOSE_STEP_UP, stepMarker.kind)
            assertTrue(stepMarker.isWarning)
            assertEquals("2.5→5 mg", stepMarker.shortLabel)
            assertTrue(stepSnap.activeRegimenSummaryByDayIso[anchorDay.toString()]!!.contains("Tirzepatide"))

            // 3. 60-day window also captures PROTOCOL_START on Day -42
            val step60 = loader.loadMultiWeekStepMarkers(windowDays = 60, endDay = anchorDay, zone = zone)
            assertEquals(2, step60.markers.size)
            assertEquals(PkStepMarkerKind.PROTOCOL_START, step60.markers[0].kind)
            assertEquals(PkStepMarkerKind.DOSE_STEP_UP, step60.markers[1].kind)
        }

    @Test
    fun `loadPendingTodaySchedules returns due daily and weekly schedules and clears atomically on 1-tap confirm`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            DemoPkScenarios.seedIntoStore(store, anchorDay, DemoPkScenario.ALL, zone)
            val telemetry = DemoPkScenarios.buildSyntheticTelemetrySource(anchorDay, DemoPkScenario.ALL, zone)!!
            val loader = PkSnapshotLoader(store = store, telemetry = telemetry)

            // On anchorDay (42 days after start, 6 prior doses w0..w5 logged -> slot_6 is due today!)
            // plus 2 daily morning stack schedules (creatine + vitamin D3) -> 3 total pending items.
            val pending = loader.loadPendingTodaySchedules(anchorDay, zone = zone)
            assertEquals(3, pending.size)
            val tirzPending = pending.first { it.compoundId == "tirzepatide_sc" }
            assertEquals("sched:${DemoPkScenarios.SCENARIO_C_TIRZ_SCHEDULE_ID}:slot_6", tirzPending.slotKey)
            assertTrue(tirzPending.isWeeklyOrMultiDay)
            assertEquals(5.0, tirzPending.doseQuantity.amount, 1e-6)

            val creatinePending = pending.first { it.compoundId == PkCompoundCatalog.CREATINE_MONOHYDRATE.id }
            assertEquals("sched:${DemoPkScenarios.DEMO_DAILY_CREATINE_SCHEDULE_ID}:$anchorDay", creatinePending.slotKey)
            assertFalse(creatinePending.isWeeklyOrMultiDay)

            // 1-tap atomic confirm of entire stack
            val confirmTime = anchorDay.atTime(8, 30).toEpochSecond(zone)
            val confirmations = pending.map { it.toConfirmation(confirmTime) }
            assertEquals(3, store.confirmScheduledStack(confirmations))
            // Repeat double-tap inserts 0
            assertEquals(0, store.confirmScheduledStack(confirmations))

            // Pending strip is now empty for today
            assertTrue(loader.loadPendingTodaySchedules(anchorDay, zone = zone).isEmpty())
        }

    @Test
    fun `CancellationException inside telemetry is always rethrown rather than swallowed`() = runBlocking {
        val cancellingTelemetry = object : PkTelemetrySource {
            override fun readBodyContext(): PkBodyContext = throw CancellationException("cancelled")
            override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
            override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
            override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
        }
        val loader = PkSnapshotLoader(InMemoryBiohackStore(), cancellingTelemetry)
        try {
            loader.load24hSnapshot(anchorDay, zone = zone)
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun `H1 regression missing nextDay summary returns null night biometrics instead of leaking prior night`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            // Dose logged today at 16:15 (tonight's sleep / anchorDay+1 summary does not exist yet!)
            val todayDoseId = "h1_today_caff"
            store.logDose(
                DoseEvent(
                    id = todayDoseId,
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 110.0,
                    takenAtEpochSec = anchorDay.atTime(16, 15).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    utcOffsetSeconds = 0,
                ),
            )
            // Post-midnight pre-sleep dose at 00:30 on anchorDay (belongs to night ending morning of anchorDay)
            val postMidnightId = "h1_post_midnight_mel"
            store.logDose(
                DoseEvent(
                    id = postMidnightId,
                    compoundId = "melatonin_ir",
                    compoundName = "Melatonin (IR)",
                    doseMg = 1.0,
                    takenAtEpochSec = anchorDay.atTime(0, 30).toEpochSecond(zone),
                    halfLifeHours = 0.75,
                    utcOffsetSeconds = 0,
                ),
            )
            // Historical day -5: strap NOT worn on night -5 -> -4 (day -4 missing), while day -5 has prior night 88%
            val histUnwornDay = anchorDay.minusDays(5)
            store.logDose(
                DoseEvent(
                    id = "h1_hist_unworn",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    takenAtEpochSec = histUnwornDay.atTime(16, 0).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    utcOffsetSeconds = 0,
                ),
            )
            // Historical day -10: strap worn on night -10 -> -9 (day -9 has 52% recovery)
            val histWornDay = anchorDay.minusDays(10)
            store.logDose(
                DoseEvent(
                    id = "h1_hist_worn",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 105.0,
                    takenAtEpochSec = histWornDay.atTime(16, 10).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    utcOffsetSeconds = 0,
                ),
            )

            val summaries = mapOf(
                // anchorDay has THIS morning's pre-dose recovery (38%) from yesterday's night; anchorDay+1 is ABSENT!
                anchorDay.toString() to PkDaySummaryRaw(
                    dayIso = anchorDay.toString(),
                    sleepPerfPct = 66.0, asleepMinutes = 390.0, deepMinutes = 62.0, remMinutes = 54.0,
                    restingHrBpm = 60.0, hrvMs = 44.0, recoveryPct = 38.0, dayStrain = 11.2,
                ),
                // histUnwornDay has prior night 88%, but histUnwornDay+1 is ABSENT (strap not worn that night)
                histUnwornDay.toString() to PkDaySummaryRaw(
                    dayIso = histUnwornDay.toString(),
                    sleepPerfPct = 90.0, asleepMinutes = 470.0, deepMinutes = 98.0,
                    restingHrBpm = 51.0, hrvMs = 74.0, recoveryPct = 88.0, dayStrain = 9.5,
                ),
                // histWornDay+1 has genuine post-dose night 52%
                histWornDay.plusDays(1).toString() to PkDaySummaryRaw(
                    dayIso = histWornDay.plusDays(1).toString(),
                    sleepPerfPct = 67.0, asleepMinutes = 420.0, deepMinutes = 45.0,
                    restingHrBpm = 56.0, hrvMs = 50.0, recoveryPct = 52.0, dayStrain = 10.0,
                ),
            )

            val telemetry = object : PkTelemetrySource {
                override fun readBodyContext(): PkBodyContext = PkBodyContext()
                override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
                override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
                override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
                override fun readDaySummary(dayIso: String): PkDaySummaryRaw? = summaries[dayIso]
                override fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> =
                    summaries.filterKeys { it in fromDayIso..toDayIso }
            }

            val loader = PkSnapshotLoader(store = store, telemetry = telemetry)

            // 1. Daytime dose today MUST NOT leak this morning's pre-dose 38% recovery into "THAT NIGHT"
            val detailToday = loader.loadDoseActivityDetail(todayDoseId, anchorDay, zone = zone)!!
            assertNull(detailToday.thatNight.recoveryPct)
            assertNull(detailToday.thatNight.deepMinutes)
            assertNull(detailToday.thatNight.hrvMs)
            assertNull(detailToday.thatNight.restingHrBpm)
            assertNull(detailToday.thisDayOutcome.recoveryPct)

            // 2. Historical unworn night MUST NOT leak prior night's 88% recovery
            val unwornMatch = detailToday.similarDays.firstOrNull { it.outcome.dayIso == histUnwornDay.toString() }
            if (unwornMatch != null) {
                assertNull(unwornMatch.outcome.recoveryPct)
                assertNull(unwornMatch.outcome.deepMinutes)
                assertNull(unwornMatch.outcome.hrvMs)
                assertNull(unwornMatch.outcome.restingHrBpm)
            }
            val wornMatch = detailToday.similarDays.first { it.outcome.dayIso == histWornDay.toString() }
            assertEquals(52.0, wornMatch.outcome.recoveryPct!!, 1e-6)
            assertEquals(45.0, wornMatch.outcome.deepMinutes!!, 1e-6)

            // 3. Post-midnight pre-sleep dose (00:30) DOES map to anchorDay's upcoming morning wake summary (38%)
            val detailPostMidnight = loader.loadDoseActivityDetail(postMidnightId, anchorDay, zone = zone)!!
            assertEquals(38.0, detailPostMidnight.thatNight.recoveryPct!!, 1e-6)
            assertEquals(62.0, detailPostMidnight.thatNight.deepMinutes!!, 1e-6)
        }

    @Test
    fun `M2 regression pre-window HomeostaticIntake and TissueStore doses within 4h surface in pre-sleep and workout windows`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val prevDay = anchorDay.minusDays(1)

            // Pre-bed Magnesium L-Threonate at 22:15 (45m before 23:00 sleep onset)
            store.logDose(
                DoseEvent(
                    id = "m2_mag_prebed",
                    compoundId = "magnesium_l_threonate",
                    compoundName = "Mg L-Threonate",
                    doseMg = 144.0,
                    takenAtEpochSec = prevDay.atTime(22, 15).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    utcOffsetSeconds = 0,
                ),
            )
            // Pre-workout Electrolytes at 06:15 (2h 45m before 09:00 workout — outside chartStart=07:00 but inside 4h!)
            store.logDose(
                DoseEvent(
                    id = "m2_elec_preworkout",
                    compoundId = "electrolytes_sodium",
                    compoundName = "Electrolytes (Sodium)",
                    doseMg = 1_000.0,
                    takenAtEpochSec = anchorDay.atTime(6, 15).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    utcOffsetSeconds = 0,
                ),
            )
            // Vitamin D3 (TissueStore) at 07:30 (1h 30m before 09:00 workout)
            store.logDose(
                DoseEvent(
                    id = "m2_vitd_preworkout",
                    compoundId = "vitamin_d3",
                    compoundName = "Vitamin D3",
                    doseMg = 0.0,
                    takenAtEpochSec = anchorDay.atTime(7, 30).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    doseAmount = 4_000.0,
                    doseUnit = DoseUnit.IU,
                    utcOffsetSeconds = 0,
                ),
            )
            // Stale Magnesium Glycinate taken 6h before workout (03:00) -> MUST be excluded from 09:00 workout
            store.logDose(
                DoseEvent(
                    id = "m2_mag_stale",
                    compoundId = "magnesium_glycinate",
                    compoundName = "Magnesium Glycinate",
                    doseMg = 200.0,
                    takenAtEpochSec = anchorDay.atTime(3, 0).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    utcOffsetSeconds = 0,
                ),
            )

            val loader = PkSnapshotLoader(
                store = store,
                telemetry = DemoPkScenarios.buildSyntheticTelemetrySource(anchorDay, DemoPkScenario.ALL, zone)!!,
            )

            // 1. Pre-sleep context [23:00 -> 06:40] must include 22:15 Magnesium as NonKinetic
            val preSleep = loader.loadPreSleepContext(
                nightStartEpochSec = prevDay.atTime(23, 0).toEpochSecond(zone),
                nightEndEpochSec = anchorDay.atTime(6, 40).toEpochSecond(zone),
                day = anchorDay,
                zone = zone,
            )
            val magItem = preSleep.activeCompounds.firstOrNull { it.compoundId == "magnesium_l_threonate" }
            assertNotNull("Pre-bed Magnesium within 4h must surface in loadPreSleepContext", magItem)
            assertFalse(magItem!!.isKinetic)
            assertTrue(magItem.curve is PkCurveResult.NonKinetic)

            // 2. Workout active window [09:00 -> 09:45] must include 06:15 Electrolytes & 07:30 Vit D3, exclude 03:00 Mag
            val workoutActive = loader.loadActiveAtWindow(
                startEpochSec = anchorDay.atTime(9, 0).toEpochSecond(zone),
                endEpochSec = anchorDay.atTime(9, 45).toEpochSecond(zone),
                day = anchorDay,
                zone = zone,
            )
            val activeIds = workoutActive.activeCompounds.map { it.compoundId }.toSet()
            assertTrue("electrolytes_sodium" in activeIds)
            assertTrue("vitamin_d3" in activeIds)
            assertFalse("magnesium_glycinate" in activeIds)
        }

    @Test
    fun `L1 and L2 regression alias canonicalization in similar-day lookup, cumulative ethanol threshold, and narrow journal tags`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val cc0Kava = PkCompoundSpec(
                id = "dosewiki_kava",
                name = "Kava",
                category = PkCompoundCategory.REFERENCE_CATALOG,
                defaultRoute = Route.ORAL,
                defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                unitFamily = UnitFamily.MASS,
                defaultDose = DoseQuantity(150.0, DoseUnit.MG),
                model = KineticModel.PhaseEnvelope(
                    onsetMinMin = 15.0, onsetMaxMin = 30.0,
                    comeupMinMin = 15.0, comeupMaxMin = 30.0,
                    peakMinMin = 60.0, peakMaxMin = 120.0,
                    offsetMinMin = 60.0, offsetMaxMin = 120.0,
                    totalMinMin = 180.0, totalMaxMin = 300.0,
                ),
                provenance = PkProvenance(PkProvenanceTier.DOSEWIKI_CC0, "dose.wiki CC0"),
                qualitativeNotes = PkCurveResult.PHASE_ENVELOPE_DISCLAIMER,
                aliases = setOf("kava-kava"),
            )

            // L1: Manual "coffee" today should match historical "caffeine" Food Log dose; "kava-kava" matches "dosewiki_kava"
            val pastDay = anchorDay.minusDays(6)
            store.logDose(
                DoseEvent(
                    id = "l1_coffee_today",
                    compoundId = "coffee",
                    compoundName = "Coffee",
                    doseMg = 110.0,
                    takenAtEpochSec = anchorDay.atTime(16, 15).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    utcOffsetSeconds = 0,
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "l1_caff_past",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    takenAtEpochSec = pastDay.atTime(16, 0).toEpochSecond(zone),
                    halfLifeHours = 5.5,
                    utcOffsetSeconds = 0,
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "l1_kava_today",
                    compoundId = "kava-kava",
                    compoundName = "Kava-Kava",
                    doseMg = 150.0,
                    takenAtEpochSec = anchorDay.atTime(19, 0).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    utcOffsetSeconds = 0,
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "l1_kava_past",
                    compoundId = "dosewiki_kava",
                    compoundName = "Kava",
                    doseMg = 150.0,
                    takenAtEpochSec = pastDay.atTime(19, 10).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    utcOffsetSeconds = 0,
                ),
            )

            // L2: Two separate 7g ethanol drinks (14g total >= 10g) on prevDay MUST trigger ALCOHOL tag
            val prevDay = anchorDay.minusDays(1)
            store.logDose(
                DoseEvent(
                    id = "l2_eth_1",
                    compoundId = "ethanol",
                    compoundName = "Ethanol (Alcohol)",
                    doseMg = 7_000.0,
                    takenAtEpochSec = prevDay.atTime(19, 30).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    doseAmount = 7.0,
                    doseUnit = DoseUnit.G,
                    utcOffsetSeconds = 0,
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "l2_eth_2",
                    compoundId = "ethanol",
                    compoundName = "Ethanol (Alcohol)",
                    doseMg = 7_000.0,
                    takenAtEpochSec = prevDay.atTime(20, 30).toEpochSecond(zone),
                    halfLifeHours = 0.0,
                    doseAmount = 7.0,
                    doseUnit = DoseUnit.G,
                    utcOffsetSeconds = 0,
                ),
            )

            val summaries = mapOf(
                pastDay.plusDays(1).toString() to PkDaySummaryRaw(
                    dayIso = pastDay.plusDays(1).toString(),
                    sleepPerfPct = 70.0, deepMinutes = 50.0, restingHrBpm = 55.0, hrvMs = 52.0, recoveryPct = 56.0,
                ),
            )
            val telemetry = object : PkTelemetrySource {
                override fun readBodyContext(): PkBodyContext = PkBodyContext()
                override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
                override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
                override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
                override fun readDaySummary(dayIso: String): PkDaySummaryRaw? = summaries[dayIso]
                override fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> =
                    summaries.filterKeys { it in fromDayIso..toDayIso }
            }

            val loader = PkSnapshotLoader(
                store = store,
                telemetry = telemetry,
                catalogProvider = { PkCompoundCatalog.ALL + cc0Kava },
            )

            // Verify L1 alias matching across both caffeine/coffee and CC0 kava/kava-kava
            val coffeeDetail = loader.loadDoseActivityDetail("l1_coffee_today", anchorDay, zone = zone)!!
            assertEquals(listOf("l1_caff_past"), coffeeDetail.similarDays.map { it.referenceDose.id })

            val kavaDetail = loader.loadDoseActivityDetail("l1_kava_today", anchorDay, zone = zone)!!
            assertEquals(listOf("l1_kava_past"), kavaDetail.similarDays.map { it.referenceDose.id })

            // Verify L2 cumulative 7g + 7g = 14g ethanol triggers ALCOHOL badge
            val preSleep = loader.loadPreSleepContext(
                nightStartEpochSec = prevDay.atTime(23, 0).toEpochSecond(zone),
                nightEndEpochSec = anchorDay.atTime(6, 40).toEpochSecond(zone),
                day = anchorDay,
                zone = zone,
            )
            assertTrue("Cumulative 14g ethanol (7g + 7g) must emit ALCOHOL tag", PkDayContextTag.ALCOHOL in preSleep.contextTags)

            // Verify L2 narrow journal question classification never false-positives on non-alcohol drinks or substrings
            assertTrue(PkSnapshotLoader.classifyJournalQuestionTags("Drink water").isEmpty())
            assertTrue(PkSnapshotLoader.classifyJournalQuestionTags("Caffeinated drink").isEmpty())
            assertTrue(PkSnapshotLoader.classifyJournalQuestionTags("Energy drink").isEmpty())
            assertTrue(PkSnapshotLoader.classifyJournalQuestionTags("Chilled after work").isEmpty())
            assertEquals(setOf(PkDayContextTag.ALCOHOL), PkSnapshotLoader.classifyJournalQuestionTags("Had alcohol"))
            assertEquals(setOf(PkDayContextTag.ALCOHOL), PkSnapshotLoader.classifyJournalQuestionTags("Alcoholic beverage"))
            assertEquals(setOf(PkDayContextTag.LATE_MEAL), PkSnapshotLoader.classifyJournalQuestionTags("Ate a late meal"))
            assertEquals(setOf(PkDayContextTag.SICK), PkSnapshotLoader.classifyJournalQuestionTags("Felt sick today"))
        }

    @Test
    fun `BIO-1 impactWithOutcomes caps at 20 while similarDays remains capped at 4 across 25 matching days`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val targetId = "bio1_target_caffeine"
            store.logDose(
                DoseEvent(
                    id = targetId,
                    compoundId = PkCompoundCatalog.CAFFEINE.id,
                    compoundName = PkCompoundCatalog.CAFFEINE.name,
                    doseMg = 120.0,
                    takenAtEpochSec = anchorDay.atTime(15, 0).toEpochSecond(zone),
                    utcOffsetSeconds = 0,
                    halfLifeHours = 5.5,
                ),
            )
            val summaries = linkedMapOf<String, PkDaySummaryRaw>()
            summaries[anchorDay.plusDays(1).toString()] = PkDaySummaryRaw(
                dayIso = anchorDay.plusDays(1).toString(),
                sleepPerfPct = 78.0,
                asleepMinutes = 420.0,
                deepMinutes = 68.0,
                remMinutes = 90.0,
                restingHrBpm = 54.0,
                hrvMs = 58.0,
                recoveryPct = 66.0,
            )
            for (d in 1..25) {
                val doseDay = anchorDay.minusDays(d.toLong())
                val wakeDay = doseDay.plusDays(1)
                store.logDose(
                    DoseEvent(
                        id = "bio1_hist_$d",
                        compoundId = PkCompoundCatalog.CAFFEINE.id,
                        compoundName = PkCompoundCatalog.CAFFEINE.name,
                        doseMg = 120.0,
                        takenAtEpochSec = doseDay.atTime(15, 0).toEpochSecond(zone),
                        utcOffsetSeconds = 0,
                        halfLifeHours = 5.5,
                    ),
                )
                summaries[wakeDay.toString()] = PkDaySummaryRaw(
                    dayIso = wakeDay.toString(),
                    sleepPerfPct = 80.0,
                    asleepMinutes = 430.0,
                    deepMinutes = 70.0 + (d % 5),
                    remMinutes = 92.0,
                    restingHrBpm = 53.0,
                    hrvMs = 60.0 + (d % 4),
                    recoveryPct = 70.0,
                )
            }
            val telemetry = object : PkTelemetrySource {
                override fun readBodyContext(): PkBodyContext = PkBodyContext()
                override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
                override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
                override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
                override fun readDaySummary(dayIso: String): PkDaySummaryRaw? = summaries[dayIso]
                override fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> =
                    summaries.filterKeys { it in fromDayIso..toDayIso }
            }

            val loader = PkSnapshotLoader(store = store, telemetry = telemetry)
            val detail = loader.loadDoseActivityDetail(targetId, anchorDay, zone = zone)!!

            assertEquals(4, detail.similarDays.size)
            assertEquals(20, detail.impactWithOutcomes.size)
            assertEquals(detail.thisDayOutcome, detail.impactWithOutcomes.first())
            assertEquals(
                detail.similarDays.map { it.outcome.dayIso },
                detail.impactWithOutcomes.drop(1).take(4).map { it.dayIso },
            )
            assertEquals(20, detail.impactWithOutcomes.map { it.dayIso }.distinct().size)
        }
}
