package com.noop.biohack

import android.app.Application
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkForecastTail
import com.noop.biohack.pk.PkSamplePoint
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreRead
import com.noop.ui.biohack.GoosePkVerticalWaterfallMath
import com.noop.ui.biohack.PkBiometricMetric
import com.noop.ui.biohack.PkWaterfallEventKind
import com.noop.ui.biohack.buildOverlayScrubReadout
import com.noop.ui.biohack.buildPkActivityRowModel
import com.noop.ui.biohack.buildPkOverlayChartModel
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.formatOverlayGlossaryValue
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.biohack.resolveNextScheduledDose
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.goose.GooseDarkTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackR3Slice2UnitTest {

    private class StubTelemetry(
        private val meals: List<Long> = emptyList(),
        private val rhr: Map<String, Double> = emptyMap(),
        private val hrv: Map<String, Double> = emptyMap(),
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> =
            when (metric) {
                CoreRead.Metric.RestingHr -> rhr
                CoreRead.Metric.Hrv -> hrv
                else -> emptyMap()
            }.filterKeys { it in fromDayIso..toDayIso }
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
    }

    @Test
    fun loadBiometricOverlayThreadsLocalTzIntoDstDays() = runBlocking {
        val ny = ZoneId.of("America/New_York")
        val dstFallBackDay = LocalDate.of(2026, 11, 1) // 25h = 90,000s
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "ny_caf_prev",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(100.0, DoseUnit.MG),
                takenAtEpochSec = dstFallBackDay.minusDays(1).atTime(18, 0).atZone(ny).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "ny_caf_day",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(120.0, DoseUnit.MG),
                takenAtEpochSec = dstFallBackDay.atTime(8, 0).atZone(ny).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val nySnap = loader.loadBiometricOverlay(
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            endDay = dstFallBackDay,
            windowDays = 1,
            includeForecast = false,
            zone = ny,
        )!!
        val utcSnap = loader.loadBiometricOverlay(
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            endDay = dstFallBackDay,
            windowDays = 1,
            includeForecast = false,
            zone = ZoneOffset.UTC,
        )!!

        assertEquals(1, nySnap.overlay.days.size)
        assertTrue(
            "Local America/New_York DST window must differ from UTC window",
            abs(nySnap.overlay.days.single().pkMeanCanonical - utcSnap.overlay.days.single().pkMeanCanonical) > 1e-3,
        )
    }

    @Test
    fun resolveNextScheduledDoseTracksIsDueIndependentlyFromNextInLabel() {
        val zone = ZoneOffset.UTC
        val schedStart = LocalDate.of(2026, 12, 1).atTime(8, 0).atZone(zone).toEpochSecond()
        val schedule = DoseSchedule(
            id = "sched_sema",
            compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
            startEpochSec = schedStart,
            active = true,
            steps = listOf(TitrationStep(0, DoseQuantity(0.5, DoseUnit.MG), 168.0, 28, "0.5 mg weekly")),
            route = Route.SUBCUTANEOUS,
            formulation = Formulation.IMMEDIATE_RELEASE,
        )

        val neverLogged = resolveNextScheduledDose(schedule, "Semaglutide", emptyList(), schedStart + 3_600L)!!
        assertTrue(neverLogged.isDue)
        assertTrue(neverLogged.dueLabel.startsWith("Overdue "))

        val logged2dAgo = createDoseEventForSpec(
            id = "sema_recent",
            spec = PkCompoundCatalog.SEMAGLUTIDE_SC,
            quantity = DoseQuantity(0.5, DoseUnit.MG),
            takenAtEpochSec = schedStart,
            scheduleId = schedule.id,
        )
        val notDue = resolveNextScheduledDose(schedule, "Semaglutide", listOf(logged2dAgo), schedStart + 48L * 3_600L)!!
        assertFalse(notDue.isDue)
        assertEquals("Next in 5 days", notDue.dueLabel)

        val dueAgain = resolveNextScheduledDose(schedule, "Semaglutide", listOf(logged2dAgo), schedStart + 168L * 3_600L)!!
        assertTrue(dueAgain.isDue)
        assertTrue(dueAgain.dueLabel.startsWith("Due "))
    }

    @Test
    fun overlayScrubReadoutRoundsSimulatedEstimatesToGlossaryCiResolution() {
        val g = formatOverlayGlossaryValue(173.1, DoseUnit.MG)
        assertEquals("≈175 mg", g)

        val endDay = LocalDate.of(2026, 12, 1)
        val startEpoch = endDay.minusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val forecastStart = endDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val snapshot = PkOverlaySnapshot(
            compound = PkCompoundCatalog.CAFFEINE,
            windowStartDayIso = endDay.minusDays(1).toString(),
            windowEndDayIso = endDay.toString(),
            windowDays = 2,
            lookbackStartEpochSec = startEpoch,
            confirmedDoses = emptyList(),
            overlay = com.noop.biohack.pk.PkBiometricOverlaySummary(
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                days = listOf(
                    com.noop.biohack.pk.PkBiometricDayPoint(endDay.minusDays(1).toString(), 62.4, 83.2, 12.1, 55.0, 62.0),
                    com.noop.biohack.pk.PkBiometricDayPoint(endDay.toString(), 110.2, 173.1, 22.4, 56.0, 61.0),
                ),
                preStartBaselineRhrBpm = null,
                recent14dMeanRhrBpm = 55.5,
                deltaRhrBpm = null,
                preStartBaselineHrvMs = null,
                recent14dMeanHrvMs = 61.5,
                deltaHrvMs = null,
            ),
            forecastTail = PkForecastTail(
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                displayUnit = DoseUnit.MG,
                startEpochSec = forecastStart,
                endEpochSec = forecastStart + 2L * 86_400L,
                points = listOf(
                    PkSamplePoint(forecastStart, 63.4, 63.4, isProjected = true),
                    PkSamplePoint(forecastStart + 86_400L, 122.4, 122.4, isProjected = true),
                ),
                plannedDoseEpochsSec = listOf(forecastStart),
            ),
            activeSchedule = null,
        )
        val model = buildPkOverlayChartModel(snapshot, PkBiometricMetric.RHR, showForecast = true, zone = ZoneOffset.UTC)
        val histReadout = buildOverlayScrubReadout(model, model.historyEndXFraction)!!
        assertTrue("Expected CI-rounded '≈175 mg peak' in ${histReadout.primaryLine}", histReadout.primaryLine.contains("≈175 mg peak"))

        val forecastReadout = buildOverlayScrubReadout(model, 1.0f)!!
        assertTrue("Expected CI-rounded '≈120 mg est.' in ${forecastReadout.primaryLine}", forecastReadout.primaryLine.contains("≈120 mg est."))
        assertTrue(forecastReadout.primaryLine.contains(PkForecast.PROJECTED_ADHERENT_LABEL))
    }

    @Test
    fun uniformCompoundColorsAndCanonicalEventIdsHoldAcrossAliasesAndWaterfall() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val meal1915 = day.atTime(19, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        val espressoDose = DoseEvent(
            id = "d_esp_1",
            compoundId = "espresso",
            compoundName = "Espresso",
            doseMg = 95.0,
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            halfLifeHours = 5.5,
            doseAmount = 95.0,
            doseUnit = DoseUnit.MG,
        )
        val cafDose = createDoseEventForSpec(
            id = "d_caf_2",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(95.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(14, 0).atZone(zone).toEpochSecond(),
        )
        store.logDose(espressoDose)
        store.logDose(cafDose)

        val loader = PkSnapshotLoader(store, StubTelemetry(meals = listOf(meal1915)), Dispatchers.Unconfined)
        val snap = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val row0 = buildPkActivityRowModel(
            dose = espressoDose,
            spec = PkCompoundCatalog.CAFFEINE,
            curve = snap.curvesByCompoundId[PkCompoundCatalog.CAFFEINE.id],
            windowStartEpochSec = snap.windowStartEpochSec,
            windowEndEpochSec = snap.windowEndEpochSec,
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
            bedtimeEpochSec = day.atTime(23, 0).atZone(zone).toEpochSecond(),
            zone = zone,
            colorIndex = 0,
        )
        val row4 = buildPkActivityRowModel(
            dose = cafDose,
            spec = PkCompoundCatalog.CAFFEINE,
            curve = snap.curvesByCompoundId[PkCompoundCatalog.CAFFEINE.id],
            windowStartEpochSec = snap.windowStartEpochSec,
            windowEndEpochSec = snap.windowEndEpochSec,
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
            bedtimeEpochSec = day.atTime(23, 0).atZone(zone).toEpochSecond(),
            zone = zone,
            colorIndex = 4,
        )
        assertEquals(row0.compoundId, row4.compoundId)
        assertEquals(
            GooseCompoundColors.forCompound(row0.compoundId, GooseDarkTokens),
            GooseCompoundColors.forCompound(row4.compoundId, GooseDarkTokens),
        )
        assertEquals(
            GooseCompoundColors.forCompound(resolveCanonicalPkCompoundId("espresso")!!, GooseDarkTokens),
            GooseCompoundColors.forCompound(PkCompoundCatalog.CAFFEINE.id, GooseDarkTokens),
        )

        val model = GoosePkVerticalWaterfallMath.buildDayModel(snap, zone, day.atTime(21, 0).atZone(zone).toEpochSecond())
        val compoundEvents = model.events.filter {
            it.kind == PkWaterfallEventKind.DOSE ||
                it.kind == PkWaterfallEventKind.PEAK ||
                it.kind == PkWaterfallEventKind.LEVEL
        }
        assertTrue(compoundEvents.isNotEmpty())
        assertTrue(compoundEvents.all { it.compoundId == PkCompoundCatalog.CAFFEINE.id })

        val fitted13x = GoosePkVerticalWaterfallMath.fitModelToMajorViewport(model, zone, targetPlotHeightDp = 400f * 1.3f)
        val tick20Label = fitted13x.hourTicks.firstOrNull { Instant.ofEpochSecond(it.first).atZone(zone).hour == 20 }?.second
        assertNotNull("Evening 20:00 (8:00 PM) tick must stay labeled at 1.3x", tick20Label)
        assertTrue(
            "Meal 19:15 (7:15 PM) event must be preserved at 1.3x",
            fitted13x.events.any { it.kind == PkWaterfallEventKind.MEAL && it.title.startsWith("Meal ") },
        )

        // Preserve DURATION PHASE WINDOW (CC0) contract on PhaseEnvelope detail waterfall.
        val tsv = "slug\tname\taliases\tpsychoactive_class\troute\tdose_unit\ttypical_dose\tonset_min_min\tonset_max_min\tcomeup_min_min\tcomeup_max_min\tpeak_min_min\tpeak_max_min\toffset_min_min\toffset_max_min\ttotal_min_min\ttotal_max_min\tafter_min_min\tafter_max_min\n" +
            "modafinil\tModafinil\tProvigil\tEugeroic\tORAL\tmg\t100\t60\t120\t0\t0\t120\t240\t240\t480\t600\t900\t60\t720"
        val phaseSpec = DoseWikiCatalogParser.parseTsv(tsv).single()
        val detailStore = InMemoryBiohackStore()
        val detailDose = DoseEvent(
            id = "phase_1",
            compoundId = phaseSpec.id,
            compoundName = phaseSpec.name,
            doseMg = 100.0,
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            halfLifeHours = 0.0,
            doseAmount = 100.0,
            doseUnit = DoseUnit.MG,
        )
        detailStore.logDose(detailDose)
        val phaseLoader = PkSnapshotLoader(detailStore, StubTelemetry(), Dispatchers.Unconfined) {
            PkCompoundCatalog.ALL + phaseSpec
        }
        val detailSnap = phaseLoader.loadDoseActivityDetail("phase_1", day, zone)!!
        val detailModel = GoosePkVerticalWaterfallMath.buildDoseDetailModel(detailSnap, zone, emptyList(), null)
        assertEquals("DURATION PHASE WINDOW (CC0)", detailModel.rangeLegend)
    }
}
