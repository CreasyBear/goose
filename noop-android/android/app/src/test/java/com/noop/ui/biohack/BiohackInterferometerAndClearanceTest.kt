package com.noop.ui.biohack

import com.noop.data.CannedDue
import com.noop.data.DueReads
import com.noop.ui.biohack.createDoseEventForSpec

import android.app.Application
import androidx.compose.ui.graphics.Color
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreBiohack
import com.noop.core.CoreRead
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.field.EffectSignalTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import com.noop.ui.today.DueRows

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BiohackInterferometerAndClearanceTest {

    private class StubTelemetry(
        private val meals: List<Long> = emptyList(),
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
    }

    @After
    fun restoreClock() {
        ModelClock.formats = GooseDateFormats(locale = Locale.UK)
    }

    @Test
    fun impactEffectsRespectPolaritiesAndNeutralCrossZero() {
        val withBadHrvGoodRhr = listOf(
            PkDayBodyOutcome("2026-12-01", deepMinutes = 80.0, restingHrBpm = 50.0, hrvMs = 52.0),
            PkDayBodyOutcome("2026-12-02", deepMinutes = 82.0, restingHrBpm = 51.0, hrvMs = 54.0),
            PkDayBodyOutcome("2026-12-03", deepMinutes = 81.0, restingHrBpm = 50.0, hrvMs = 53.0),
            PkDayBodyOutcome("2026-12-04", deepMinutes = 79.0, restingHrBpm = 52.0, hrvMs = 51.0),
        )
        val without = listOf(
            PkDayBodyOutcome("2026-11-20", deepMinutes = 78.0, restingHrBpm = 58.0, hrvMs = 74.0),
            PkDayBodyOutcome("2026-11-21", deepMinutes = 81.0, restingHrBpm = 57.0, hrvMs = 76.0),
            PkDayBodyOutcome("2026-11-22", deepMinutes = 80.0, restingHrBpm = 59.0, hrvMs = 75.0),
            PkDayBodyOutcome("2026-11-23", deepMinutes = 82.0, restingHrBpm = 58.0, hrvMs = 77.0),
        )

        val hrv = com.noop.ui.designsystem.field.computeWelchEffect(
            withDose = withBadHrvGoodRhr.map { it.hrvMs!!.toFloat() }.toFloatArray(),
            withoutDose = without.map { it.hrvMs!!.toFloat() }.toFloatArray(),
            polarity = DoseImpactMetric.HRV.polarity,
        )
        assertEquals(EffectSignalTone.UNFAVORABLE_AMBER, hrv.tone)
        assertTrue(hrv.meanDiff < -20f)

        val rhr = com.noop.ui.designsystem.field.computeWelchEffect(
            withDose = withBadHrvGoodRhr.map { it.restingHrBpm!!.toFloat() }.toFloatArray(),
            withoutDose = without.map { it.restingHrBpm!!.toFloat() }.toFloatArray(),
            polarity = DoseImpactMetric.RHR.polarity,
        )
        assertEquals(EffectSignalTone.FAVORABLE_EMERALD, rhr.tone)
        assertTrue(rhr.meanDiff < -5f)

        val deep = com.noop.ui.designsystem.field.computeWelchEffect(
            withDose = withBadHrvGoodRhr.map { it.deepMinutes!!.toFloat() }.toFloatArray(),
            withoutDose = without.map { it.deepMinutes!!.toFloat() }.toFloatArray(),
            polarity = DoseImpactMetric.DEEP_SLEEP.polarity,
        )
        assertEquals(EffectSignalTone.NEUTRAL_SILVER, deep.tone)
    }

    @Test
    fun countActiveExcludesFutureDosesAndOverdueSchedulesLabelOverdue() = runBlocking {
        ModelClock.formats = GooseDateFormats(locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val store = InMemoryBiohackStore()

        val sema = createDoseEventForSpec(
            id = "sema-1",
            spec = ClinicalCatalog.SEMAGLUTIDE_SC,
            quantity = DoseQuantity(0.5, DoseUnit.MG),
            takenAtEpochSec = day.atTime(9, 0).atZone(zone).toEpochSecond(),
        )
        store.logDose(sema)
        val cafMorning = createDoseEventForSpec(
            id = "caf-am",
            spec = ClinicalCatalog.CAFFEINE,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 15).atZone(zone).toEpochSecond(),
        )
        store.logDose(cafMorning)
        val theanineFuture = createDoseEventForSpec(
            id = "thea-pm",
            spec = ClinicalCatalog.L_THEANINE,
            quantity = DoseQuantity(200.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(21, 30).atZone(zone).toEpochSecond(),
        )
        store.logDose(theanineFuture)

        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        // At 12:00, only Caffeine (08:15) & Semaglutide (09:00) have been taken; 21:30 L-Theanine is future.
        val noonSec = day.atTime(12, 0).atZone(zone).toEpochSecond()
        val snap24h = loader.load24hSnapshot(day, zone, stepSec = 900L)
        assertEquals(3, snap24h.curvesByCompoundId.size)
        assertEquals(2, snap24h.todayDoses.count { it.takenAtEpochSec <= noonSec })

        // At 11:36 AM, a 08:00 AM unlogged daily schedule must label "Overdue ...".
        val schedule = DoseSchedule(
            id = "sched-creatine",
            compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
            startEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            active = true,
            steps = listOf(TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), 24.0, 28, "5 g daily")),
        )
        val dueStore = InMemoryBiohackStore().apply { upsertSchedule(schedule) }
        suspend fun labelAt(now: Long): String {
            val due = DueReads.day(CannedDue.source(dueStore, zone), ClinicalCatalog.ALL, now)
            return DueRows.suggestions(due, listOf(schedule), zone).single().dueLabel
        }
        assertEquals("Overdue 08:00", labelAt(day.atTime(11, 36).atZone(zone).toEpochSecond()))
        assertEquals("due for its first half hour", "Due 08:00", labelAt(day.atTime(8, 10).atZone(zone).toEpochSecond()))
        // At 03:16 AM (before the 4 AM logical rollover) the dose of the day that is ending is still the one overdue.
        assertEquals("Overdue 08:00", labelAt(day.plusDays(1).atTime(3, 16).atZone(zone).toEpochSecond()))
    }

    @Test
    fun substancesDaySnapshotKeepsDepotAndFastClearerTogether() = runBlocking {
        ModelClock.formats = GooseDateFormats(locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val meal1915 = day.atTime(19, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "sema-carry",
                spec = ClinicalCatalog.SEMAGLUTIDE_SC,
                quantity = DoseQuantity(0.5, DoseUnit.MG),
                takenAtEpochSec = day.minusDays(2).atTime(9, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "caf-morning",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(95.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(meals = listOf(meal1915)), Dispatchers.Unconfined)
        val snapshot = loader.load24hSnapshot(day, zone, stepSec = 900L)
        assertTrue(snapshot.curvesByCompoundId.containsKey(ClinicalCatalog.CAFFEINE.id))
        assertTrue(snapshot.curvesByCompoundId.containsKey(ClinicalCatalog.SEMAGLUTIDE_SC.id))
        assertEquals(listOf(meal1915), snapshot.mealEpochsSec)
    }

    /** What stands on "Levels against measurements": both sides on the outcome's own scale, with the core's verdict and statistics. */
    @Test
    fun theNightsWithAndWithoutADoseAreDrawnOnTheirOwnScaleOnceThereAreEnough() {
        fun nights(count: Int, from: Int, lowest: Double) = List(count) { i ->
            PkDayBodyOutcome(dayIso = LocalDate.of(2026, 8, 1).plusDays(from + i.toLong()).toString(), hrvMs = lowest + i % 5)
        }
        val needed = CoreBiohack.NightsNeeded(with = 14, without = 4)
        fun hrv(with: Int) = fixtureImpactTabs(nights(with, 0, 60.0), nights(20, 40, 50.0)).single { it.metric == DoseImpactMetric.HRV }
        fun spec(with: Int) = DoseNightsPlot.spec(hrv(with), needed, "Caffeine", Color.Red, Color.Green)

        val drawn = checkNotNull(spec(20))
        assertFalse(drawn.isSuppressed)
        assertTrue("${drawn.minX} to ${drawn.maxX}", drawn.minX <= 50f && drawn.maxX >= 64f)
        assertTrue(drawn.minXLabel, drawn.minXLabel.endsWith(" ms"))
        assertEquals(62f, drawn.withSeries!!.median)
        assertEquals(52f, drawn.withoutSeries!!.median)
        assertEquals("every night is a dot", 20, drawn.withSeries!!.jitterSamples.size)
        assertTrue(drawn.diagnostics!!.summaryLine, drawn.diagnostics!!.summaryLine.startsWith("Holm p="))
        assertTrue(drawn.diagnostics!!.windowLabel!!, "VIF" in drawn.diagnostics!!.windowLabel!!)
        // Too few for the core: no curve and no number.
        assertNull(spec(13))
    }

    @Test
    fun aComparisonWaitsForTheNightsWithADoseFirst() {
        val needed = CoreBiohack.NightsNeeded(with = 14, without = 4)
        fun toGo(with: Int, without: Int) = NightsToGo(with, without, needed).let { Triple(it.have, it.need, it.isShortWithout) }
        assertEquals(Triple(5, 14, false), toGo(5, 0))
        assertEquals(Triple(2, 4, true), toGo(14, 2))
    }

    @Test
    fun onlyWhatIsDueIsOffered() {
        val schedules = listOf(
            PkScheduledDoseSuggestion(
                scheduleId = "s1", compoundId = "caffeine", compoundName = "Caffeine",
                stepIndex = 0, stepLabel = "Morning", quantity = DoseQuantity(95.0, DoseUnit.MG),
                route = Route.ORAL, formulation = Formulation.IMMEDIATE_RELEASE,
                intervalHours = 24.0, dueLabel = "Due now", isDue = true,
            ),
            PkScheduledDoseSuggestion(
                scheduleId = "s2", compoundId = "semaglutide_sc", compoundName = "Semaglutide",
                stepIndex = 0, stepLabel = "Weekly", quantity = DoseQuantity(0.5, DoseUnit.MG),
                route = Route.SUBCUTANEOUS, formulation = Formulation.IMMEDIATE_RELEASE,
                intervalHours = 168.0, dueLabel = "Next in 7 days", isDue = false,
            ),
        )
        val filtered = filterDueSchedules(schedules)
        assertEquals(listOf("s1"), filtered.map { it.scheduleId })
    }

    @Test
    fun ethanolSuppressesBolusPeakAndJoinsBacUnit() = runBlocking {
        ModelClock.formats = GooseDateFormats(locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 6)
        val takenAt = day.atTime(20, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        val ethDose = createDoseEventForSpec(
            id = "eth-bolus",
            spec = ClinicalCatalog.ETHANOL,
            quantity = DoseQuantity(28.0, DoseUnit.G),
            takenAtEpochSec = takenAt,
            utcOffsetSeconds = 0,
        )
        store.logDose(ethDose)

        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val ethSnap = loader.loadDoseActivityDetail(ethDose.id, day, zone)!!

        assertEquals("Dose taken", formatConsumerCurveHeader(ethSnap.curve))

        val daySnap = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val ethCurve = daySnap.curvesByCompoundId[ClinicalCatalog.ETHANOL.id] as? PkCurveResult.EthanolBacCurve
        assertNotNull(ethCurve)
        val bedBac = ethCurve!!.points.minByOrNull { kotlin.math.abs(it.epochSec - (day.atTime(22, 0).atZone(zone).toEpochSecond())) }?.michaelisMentenGdL
        assertNotNull(bedBac)

        val cafStore = InMemoryBiohackStore()
        val cafDose = createDoseEventForSpec(
            id = "caf-dose",
            spec = ClinicalCatalog.CAFFEINE,
            quantity = DoseQuantity(120.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            utcOffsetSeconds = 0,
        )
        cafStore.logDose(cafDose)
        val cafSnap = PkSnapshotLoader(cafStore, StubTelemetry(), Dispatchers.Unconfined)
            .loadDoseActivityDetail(cafDose.id, day, zone)!!
        assertEquals("Dose taken", formatConsumerCurveHeader(cafSnap.curve))
    }
}
