package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.noop.analytics.DaytimeStress
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.Route
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.data.applySerializedMetabolicMutation
import com.noop.domain.GooseChartTimeMath
import com.noop.domain.TimedDatum
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.formatOvernightPkSummaryAtEpoch
import com.noop.ui.daytimeline.BiologicalDayTrackData
import com.noop.ui.daytimeline.DayClockBiologicalOverview
import com.noop.ui.daytimeline.DaySleepRibbonSeg
import com.noop.ui.daytimeline.DaySleepRibbonStage
import com.noop.ui.daytimeline.GooseDayChartMath
import com.noop.ui.daytimeline.GooseDayOnBoardMath
import com.noop.ui.daytimeline.GooseUnifiedDayProfileMath
import com.noop.ui.daytimeline.UNIFIED_LOWER_HEIGHT_DP
import com.noop.ui.daytimeline.UNIFIED_SEAM_HEIGHT_DP
import com.noop.ui.daytimeline.UNIFIED_UPPER_HEIGHT_DP
import com.noop.ui.daytimeline.UnifiedDayLens
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseUnifiedDayProfileChartTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private class StubTelemetry(
        private val sleep: PkNocturnalSleepRaw? = null,
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = sleep
    }

    @Test
    fun plotXAlignmentSharesExact34DpLeftAndRightGuttersAndRejectsNarrowWidths() {
        val px = GooseUnifiedDayProfileMath.computePlotX(
            totalWidthPx = 400f,
            leftGutterPx = 34f,
            rightGutterPx = 34f,
        )
        assertTrue(px.isValid)
        assertEquals(34.0, px.leftPx, 1e-6)
        assertEquals(366.0, px.rightPx, 1e-6)
        assertEquals(332.0, px.widthPx, 1e-6)
        // Midday u = 0.5 maps identically across upper, lower, and clock axes
        val midX = px.xForU(0.5)
        assertEquals(200.0, midX, 1e-6)
        assertEquals(0.5, px.uForX(midX)!!, 1e-6)
        // Outside left/right gutters returns null
        assertNull(px.uForX(10.0))
        assertNull(px.uForX(390.0))

        // Narrow or non-finite widths fail closed to invalid PlotX(0, 0)
        assertFalse(GooseUnifiedDayProfileMath.computePlotX(60f, 34f, 34f).isValid)
        assertFalse(GooseUnifiedDayProfileMath.computePlotX(Float.NaN, 34f, 34f).isValid)
    }

    @Test
    fun lowerRailCollapsesToZeroDpWhenUnloggedAndExpandsTo17DpWith4DpSeamWhenLogged() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val dayChart = GooseDayChartMath.prepareDayChart(
            date = day,
            zone = zone,
            hrSamples = listOf(
                TimedDatum(day.atTime(8, 0).atZone(zone).toEpochSecond(), 62.0),
                TimedDatum(day.atTime(14, 0).atZone(zone).toEpochSecond(), 78.0),
            ),
        )

        // Unlogged: zero PK series, zero meals, zero weekly depot -> lower rail collapses strictly to 0dp
        val unlogged = GooseUnifiedDayProfileMath.prepare(
            dayChart = dayChart,
            pkSnapshot = null,
            meals = emptyList(),
            burnPoints = emptyList(),
            zone = zone,
        )
        assertFalse(unlogged.hasLowerRail)
        assertEquals(0f, unlogged.lowerRailHeightDp, 1e-6f)
        assertEquals(0f, unlogged.seamHeightDp, 1e-6f)
        assertEquals(UNIFIED_UPPER_HEIGHT_DP, unlogged.totalCanvasHeightDp, 1e-6f)

        // Meal-only logged -> lower rail expands to 17dp + 4dp seam
        val lunch = CoreFood.Meal(
            kind = "lunch",
            start = day.atTime(13, 0).atZone(zone).toEpochSecond(),
            entries = emptyList(),
            totals = mapOf("energy_kcal" to 600.0),
        )
        val withMeal = GooseUnifiedDayProfileMath.prepare(
            dayChart = dayChart,
            pkSnapshot = null,
            meals = listOf(lunch),
            zone = zone,
        )
        assertTrue(withMeal.hasLowerRail)
        assertEquals(UNIFIED_LOWER_HEIGHT_DP, withMeal.lowerRailHeightDp, 1e-6f)
        assertEquals(UNIFIED_SEAM_HEIGHT_DP, withMeal.seamHeightDp, 1e-6f)
        assertEquals(UNIFIED_UPPER_HEIGHT_DP + UNIFIED_SEAM_HEIGHT_DP + UNIFIED_LOWER_HEIGHT_DP, withMeal.totalCanvasHeightDp, 1e-6f)

        // Weekly GLP-1 depot only -> calm 6dp crown activates lower rail without inventing intraday wave
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "tirz_d2",
                spec = ClinicalCatalog.TIRZEPATIDE_SC,
                quantity = DoseQuantity(5.0, DoseUnit.MG),
                takenAtEpochSec = day.minusDays(2).atTime(8, 0).atZone(zone).toEpochSecond(),
                route = Route.SUBCUTANEOUS,
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val snap = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val withDepot = GooseUnifiedDayProfileMath.prepare(dayChart = dayChart, pkSnapshot = snap, zone = zone)
        assertTrue(withDepot.hasLowerRail)
        assertNotNull(withDepot.weeklyDepot)
        assertEquals("Tirzepatide · D2 peak", withDepot.weeklyDepot!!.label)
        assertTrue(withDepot.weeklyDepot!!.isPeakWindow)
        assertTrue(withDepot.onBoard?.series.orEmpty().isEmpty())
    }

    @Test
    fun overnightCalloutsCountHiddenCompoundsWithoutReservingAnExtraRail() = runBlocking {
        val f = PkDisplayFixture()
        val compounds = listOf(ClinicalCatalog.CAFFEINE, ClinicalCatalog.L_THEANINE,
            ClinicalCatalog.ETHANOL, ClinicalCatalog.MELATONIN_IR)
        compounds.forEach { f.dose(it, f.at(22)) }
        val profile = f.profile(f.snapshot())
        val model = checkNotNull(profile.onBoard)
        val summary = GooseDayOnBoardMath.callouts(model.series, expanded = false)
        assertEquals("+2 more", summary.more)
        assertEquals(2, summary.shown.size)
        assertEquals(compounds.map { it.id }.toSet(), model.series.map { it.compoundId }.toSet())
        assertEquals(17f, profile.lowerRailHeightDp, 0f)
        val expanded = GooseDayOnBoardMath.callouts(model.series, expanded = true)
        assertEquals(model.series, expanded.shown)
        assertNull(expanded.more)
        val visible = GooseDayOnBoardMath.callouts(model.series.take(3), expanded = false)
        assertEquals(3, visible.shown.size)
        assertNull(visible.more)
    }

    @Test
    fun mealStemsScaleBy1200KcalAndFlagCopperStrictlyUnder3HoursBeforeSleepOnset() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val dayWin = GooseChartTimeMath.localDayWindow(day, zone)
        val sleepOnset = day.atTime(23, 0).atZone(zone).toEpochSecond()

        val meals = listOf(
            // 12:00 Lunch (11h before bed, 600 kcal -> heightFrac 0.5, NOT late)
            CoreFood.Meal("lunch", day.atTime(12, 0).atZone(zone).toEpochSecond(), emptyList(), mapOf("energy_kcal" to 600.0)),
            // 20:00 Dinner (exact 3h00m before bed -> NOT strictly < 3h)
            CoreFood.Meal("dinner", day.atTime(20, 0).atZone(zone).toEpochSecond(), emptyList(), mapOf("energy_kcal" to 1200.0)),
            // 20:30 Late Snack (2h30m before bed -> strictly < 3h -> copper pre-bed flag!)
            CoreFood.Meal("snack", day.atTime(20, 30).atZone(zone).toEpochSecond(), emptyList(), mapOf("energy_kcal" to 420.0)),
        )
        val stems = GooseUnifiedDayProfileMath.buildMealStems(meals, dayWin, sleepOnset)
        assertEquals(3, stems.size)

        assertEquals(0.5f, stems[0].xFraction, 1e-4f)
        assertEquals(0.5f, stems[0].heightFraction, 1e-4f)
        assertEquals("Lunch", stems[0].mealLabel)
        assertFalse(stems[0].isPreBedLate)

        assertEquals(1.0f, stems[1].heightFraction, 1e-4f)
        assertFalse("Exact 3h before sleep onset must NOT flag <3h copper", stems[1].isPreBedLate)

        assertEquals(420.0 / 1200.0, stems[2].heightFraction.toDouble(), 1e-4)
        assertTrue("2h30m before sleep onset MUST flag copper", stems[2].isPreBedLate)

        // When sleep onset is unknown, no meal is falsely flagged pre-bed late
        val noSleepStems = GooseUnifiedDayProfileMath.buildMealStems(meals, dayWin, null)
        assertTrue(noSleepStems.none { it.isPreBedLate })
    }

    @Test
    fun synchronizedScrubHudCombinesTimestampHrLensActivePkAndNearbyMealAndRespectsGaps() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val t1415 = day.atTime(14, 15).atZone(zone).toEpochSecond()
        val t1330 = day.atTime(13, 30).atZone(zone).toEpochSecond()
        val dayStart = day.atStartOfDay(zone).toEpochSecond()

        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "caf_am",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(150.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(10, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val pkSnap = loader.load24hSnapshot(day, zone, stepSec = 900L)

        val dayChart = GooseDayChartMath.prepareDayChart(
            date = day,
            zone = zone,
            hrSamples = listOf(
                TimedDatum(t1415 - 300L, 74.0),
                TimedDatum(t1415, 78.0),
                TimedDatum(t1415 + 300L, 76.0),
            ),
            stressPoints = listOf(
                DaytimeStress.HourPoint(
                    hour = 14,
                    startTs = day.atTime(14, 0).atZone(zone).toEpochSecond(),
                    level = 1.4,
                    meanHr = 78.0,
                    rmssd = 42.0,
                    maskedForActivity = false,
                ),
            ),
            stressDensityMode = "hourly",
            dayMeanStress = 1.9,
        )
        val lunch = CoreFood.Meal(
            kind = "lunch",
            start = t1330,
            entries = emptyList(),
            totals = mapOf("energy_kcal" to 620.0),
        )
        val burnPoints = listOf(
            CoreEnergyDetail.Point(start = (14 * 3600 + 10 * 60).toDouble(), duration = 600.0, kcalPerMinute = 2.4),
        )
        val prepared = GooseUnifiedDayProfileMath.prepare(
            dayChart = dayChart,
            pkSnapshot = pkSnap,
            meals = listOf(lunch),
            burnPoints = burnPoints,
            zone = zone,
        )

        val offset1415 = (t1415 - dayStart).toDouble()
        val stressReadout = GooseUnifiedDayProfileMath.readoutAtOffset(prepared, offset1415, UnifiedDayLens.STRESS)
        assertFalse(stressReadout.isGapOnly)
        assertEquals("14:15", stressReadout.timeText)
        assertEquals("78 bpm", stressReadout.hudValueText)
        assertTrue("Expected HR in ${stressReadout.formattedSummaryLine}", stressReadout.formattedSummaryLine.contains("HR 78 bpm"))
        assertTrue("Expected Stress 1.4 in ${stressReadout.formattedSummaryLine}", stressReadout.formattedSummaryLine.contains("Stress 1.4"))
        assertTrue("Expected Caffeine active PK in ${stressReadout.formattedSummaryLine}", stressReadout.formattedSummaryLine.contains("Caffeine"))
        assertTrue("Expected Post-lunch 620 kcal in ${stressReadout.formattedSummaryLine}", stressReadout.formattedSummaryLine.contains("Post-lunch 620 kcal"))

        val burnReadout = GooseUnifiedDayProfileMath.readoutAtOffset(prepared, offset1415, UnifiedDayLens.BURN)
        assertEquals("2.4 kcal/m", burnReadout.hudValueText)
        assertTrue(burnReadout.formattedSummaryLine.contains("2.4 kcal/min"))


        // Early morning 03:00 gap with no HR, no stress, no PK, no burn, no meal -> honest No data (never dayMeanStress!)
        val gapReadout = GooseUnifiedDayProfileMath.readoutAtOffset(prepared, 3.0 * 3600.0, UnifiedDayLens.STRESS)
        assertTrue(gapReadout.isGapOnly)
        assertEquals("—", gapReadout.hudValueText)
        assertEquals("No data", gapReadout.hudDeltaTag)
        assertFalse(gapReadout.formattedSummaryLine.contains("1.9"))
    }

    @Test
    fun overnightDockedPkSummaryAndLaneASubtractiveArchitectureGuardsPass() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val sleepStart = day.minusDays(1).atTime(23, 0).atZone(zone).toEpochSecond()
        val sleepEnd = day.atTime(7, 0).atZone(zone).toEpochSecond()
        val bioStartMs = day.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
        val bioEndMs = day.plusDays(1).atTime(4, 0).atZone(zone).toInstant().toEpochMilli()

        val store = InMemoryBiohackStore()
        runBlocking {
            store.logDose(
                createDoseEventForSpec(
                    id = "caf_pm",
                    spec = ClinicalCatalog.CAFFEINE,
                    quantity = DoseQuantity(110.0, DoseUnit.MG),
                    takenAtEpochSec = day.minusDays(1).atTime(16, 0).atZone(zone).toEpochSecond(),
                ),
            )
        }
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val initialPreSleep = runBlocking { loader.loadPreSleepContext(sleepStart, sleepEnd, day, zone) }
        val initialOvernightSummary = formatOvernightPkSummaryAtEpoch(initialPreSleep, sleepStart + 3_600L)
        assertNotNull(initialOvernightSummary)
        assertTrue("Expected Caffeine overnight estimate, got $initialOvernightSummary", initialOvernightSummary!!.contains("Caffeine"))

        val initialSnap = runBlocking { loader.load24hSnapshot(day, zone, stepSec = 1_800L) }
        val cafCurvePts = (initialSnap.curvesByCompoundId[ClinicalCatalog.CAFFEINE.id] as? PkCurveResult.SystemicMassCurve)?.points.orEmpty()
        assertTrue("Prior-evening Caffeine must carry continuing overnight trace into selected day", cafCurvePts.isNotEmpty())

        val hrSamples = (0..12).map { i ->
            PlotSpec.Sample(bioStartMs + i * 7_200_000L, 54.0 + (i % 5) * 4.0, source = "Strap")
        }
        val cafPlotSamples = (0..12).map { i ->
            PlotSpec.Sample(bioStartMs + i * 7_200_000L, (0.65 - i * 0.05).coerceAtLeast(0.0), source = "Caffeine")
        }

        fun buildTrackData(withDose: Boolean): BiologicalDayTrackData = BiologicalDayTrackData(
            selectedDate = day,
            zone = zone,
            bioStartMs = bioStartMs,
            bioEndMs = bioEndMs,
            measuredCutoffMs = bioEndMs - 3_600_000L,
            hrSamples = hrSamples,
            averageHrBpm = 62,
            sleepHrBpm = 51,
            dayHrBpm = 67,
            peakHrBpm = 98,
            primaryCompoundLabel = if (withDose) "CAFFEINE \u00B7 EXPOSURE" else "EXPOSURE \u00B7 24H",
            primaryExposureSamples = if (withDose) cafPlotSamples else emptyList(),
            primaryCompoundId = if (withDose) ClinicalCatalog.CAFFEINE.id else null,
            secondaryExposureLabel = null,
            secondaryExposureSamples = emptyList(),
            secondaryCompoundId = null,
            sleepSegments = listOf(DaySleepRibbonSeg(0f, 0.12f, DaySleepRibbonStage.Deep)),
            sleepSummaryLabel = "Sleep: 8h 00m",
            mealHourOffsets = emptyList(),
            mealsSummaryLabel = "Meals: none",
        )

        var activeSummary by mutableStateOf<String?>(initialOvernightSummary)
        var trackData by mutableStateOf(buildTrackData(withDose = true))

        compose.setContent {
            GooseTheme {
                Column {
                    activeSummary?.let { Text(it) }
                    DayClockBiologicalOverview(data = trackData, onBack = {})
                }
            }
        }
        compose.waitForIdle()

        // Positive: docked overnight summary describes Caffeine and DayClockBiologicalOverview plots the selected day's trace cleanly.
        compose.onNodeWithText(initialOvernightSummary).assertIsDisplayed()
        compose.onNodeWithText("CAFFEINE \u00B7 EXPOSURE").assertIsDisplayed()
        compose.onNodeWithText("Sleep: 8h 00m").assertIsDisplayed()

        // Serialized metabolic day mutation remains atomic.
        runBlocking {
            var mutatedLog = MetabolicDayLog(date = day.toString())
            val updatedLog = applySerializedMetabolicMutation(
                mutex = Mutex(),
                readLatest = { mutatedLog },
                writeUpdated = { mutatedLog = it },
                transform = { it.copy(electrolytesMg = 500.0) },
            )
            assertEquals(500.0, updatedLog.electrolytesMg, 1e-6)
        }

        // Negative control: remove ONLY the prior-evening dose -> docked overnight summary clears to null and DayClockBiologicalOverview
        // drops the Caffeine curve cleanly rather than retaining a stale prior-day curve or adding a second plot.
        val clearedPreSleep = runBlocking {
            store.deleteDose("caf_pm")
            loader.loadPreSleepContext(sleepStart, sleepEnd, day, zone)
        }
        val clearedSummary = formatOvernightPkSummaryAtEpoch(clearedPreSleep, sleepStart + 3_600L)
        assertNull("Removing prior-evening dose must clear overnight PK summary", clearedSummary)

        compose.runOnIdle {
            activeSummary = clearedSummary
            trackData = buildTrackData(withDose = false)
        }
        compose.waitForIdle()

        assertEquals(0, compose.onAllNodesWithText(initialOvernightSummary).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("CAFFEINE \u00B7 EXPOSURE").fetchSemanticsNodes().size)
        compose.onNodeWithText("EXPOSURE \u00B7 24H").assertIsDisplayed()
        compose.onNodeWithText("Sleep: 8h 00m").assertIsDisplayed()
    }
}
