package com.noop.ui.goose


import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.formatOvernightPkSummaryAtEpoch
import com.noop.ui.recovery.stressReadout
import com.noop.ui.today.GooseDayChartMath
import com.noop.ui.today.GooseUnifiedDayProfileMath
import com.noop.ui.today.UnifiedDayLens
import com.noop.analytics.DaytimeStress
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.Route
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import com.noop.ui.today.UNIFIED_LEFT_GUTTER_DP
import com.noop.ui.today.UNIFIED_LOWER_HEIGHT_DP
import com.noop.ui.today.UNIFIED_RIGHT_GUTTER_DP
import com.noop.ui.today.UNIFIED_SEAM_HEIGHT_DP
import com.noop.ui.today.UNIFIED_UPPER_HEIGHT_DP

class GooseUnifiedDayProfileChartTest {

    private class StubTelemetry(
        private val sleep: PkNocturnalSleepRaw? = null,
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = sleep
    }

    private fun locateGooseDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui/goose directory"
        }
    }

    @Test
    fun plotXAlignmentSharesExact34DpLeftAndRightGuttersAndRejectsNarrowWidths() {
        val px = GooseUnifiedDayProfileMath.computePlotX(
            totalWidthPx = 400f,
            leftGutterPx = UNIFIED_LEFT_GUTTER_DP,
            rightGutterPx = UNIFIED_RIGHT_GUTTER_DP,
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
    fun lowerRailCollapsesToZeroDpWhenUnloggedAndExpandsTo26DpWith4DpSeamWhenLogged() = runBlocking {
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

        // Meal-only logged -> lower rail expands to 26dp + 4dp seam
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
                spec = PkCompoundCatalog.TIRZEPATIDE_SC,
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
        assertNull(withDepot.pkStrip)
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
                spec = PkCompoundCatalog.CAFFEINE,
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
    fun overnightDockedPkSummaryAndLaneASubtractiveArchitectureGuardsPass() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val sleepStart = day.minusDays(1).atTime(23, 0).atZone(zone).toEpochSecond()
        val sleepEnd = day.atTime(7, 0).atZone(zone).toEpochSecond()

        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "caf_pm",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(110.0, DoseUnit.MG),
                takenAtEpochSec = day.minusDays(1).atTime(16, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val preSleep = loader.loadPreSleepContext(sleepStart, sleepEnd, day, zone)
        val overnightSummary = formatOvernightPkSummaryAtEpoch(preSleep, sleepStart + 3_600L)
        assertNotNull(overnightSummary)
        assertTrue("Expected Caffeine overnight estimate, got $overnightSummary", overnightSummary!!.contains("Caffeine"))

        // Subtractive architecture guards: deleted legacy charts & zero vertical gradients
        val gooseDir = locateGooseDir()
        val uiDir = requireNotNull(gooseDir.parentFile)
        assertFalse("GoosePkTimelineChart.kt must be deleted", File(gooseDir, "GoosePkTimelineChart.kt").exists())

        val unifiedSrc = File(uiDir, "today/DayClockChart.kt").readText(Charsets.UTF_8)
        assertFalse("Zero vertical gradients on unified chart", unifiedSrc.contains("verticalGradient"))
        assertFalse("Zero Canvas allocation on unified chart", unifiedSrc.contains("Canvas("))
        assertTrue("Day clock chart must delegate to GooseScrubbableChart", unifiedSrc.contains("GooseScrubbableChart("))
        assertTrue("Day clock chart must use shared scrub holder", unifiedSrc.contains("rememberGooseScrubState(datasetKey)"))

        val panelSrc = waveDSource(gooseDir, "GoosePkSurfaceContextPanels.kt")
        assertFalse("Standalone GooseSleepPkOvernightPanel card must be deleted", panelSrc.contains("fun GooseSleepPkOvernightPanel("))
        assertTrue("Card-free SleepOvernightSummary expected", panelSrc.contains("fun SleepOvernightSummary("))

        val timingSrc = File(gooseDir.parentFile, "biohack/GooseTimingComponents.kt").readText(Charsets.UTF_8)
        assertFalse("GoosePharmacokineticEveningRibbon must be deleted", timingSrc.contains("GoosePharmacokineticEveningRibbon"))
        assertFalse("CaffeineDecaySparkline must be deleted", timingSrc.contains("CaffeineDecaySparkline"))
        assertFalse("Zero vertical gradients in GooseTimingComponents", timingSrc.contains("verticalGradient"))

        assertFalse(File(gooseDir, "GoosePkRibbonChart.kt").exists())
        assertTrue(waveDSource(gooseDir, "GoosePkLuminanceStrip.kt").contains("drawPkLuminanceStrip("))
        assertFalse(unifiedSrc.contains("PK_OVER_HR"))
    }
}
