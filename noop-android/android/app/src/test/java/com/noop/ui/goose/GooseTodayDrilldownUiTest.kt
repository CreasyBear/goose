package com.noop.ui.goose


import com.noop.ui.StrainTargetBand
import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.prefs.TemperatureUnit
import com.noop.analytics.ChargeTermBaselineProvenance
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.ChargeTermSensitivity
import com.noop.analytics.EffortScore
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.trends.buildStackedStageCalendarAxis
import com.noop.ui.trends.buildStackedStageXTicks
import com.noop.ui.trends.formatStackedStageReadout
import com.noop.ui.trends.formatStackedStageSlotReadout
import com.noop.ui.trends.stackedStagesMaxMinutes
import com.noop.ui.trends.stackedStagesWindowLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.ui.today.buildTodayPkSummaryRow
import com.noop.ui.today.carriedCompoundCount
import com.noop.ui.today.chargeComparisonLine
import com.noop.ui.today.computeIntradayCardiacSummary
import com.noop.ui.today.formatTodayDueStatus
import com.noop.ui.today.formatTodayQuietMeterDeltas
import com.noop.ui.today.isTodayNoStrapData

class GooseTodayDrilldownUiTest {

    @Test
    fun todayQuietMeterDeltas_computeReal7dSleepAndStrainDeltas() {
        val day = CoreRead.Day(
            day = "2026-11-26",
            charge = 78.0,
            effort = 60.0, // 12.6 on 0..21 scale
            rest = 92.0,
            sleepMinutes = 465.0,
            deepMinutes = 95.0,
            remMinutes = 110.0,
            lightMinutes = 260.0,
            efficiency = 91.0,
            restingHr = 49,
            hrv = 74.0,
            respRate = 14.4,
            spo2 = 98.0,
            skinTempDev = 0.1,
            steps = 8400,
        )
        val baselines = mapOf(
            CoreRead.Metric.Rest to 85.0,
            CoreRead.Metric.Effort to 10.5, // already 0..21 (display units)
        )
        val deltas = formatTodayQuietMeterDeltas(day, baselines)
        assertEquals("7d 85%", deltas.sleepBaselineLabel)
        assertEquals("+7% vs prior 7d", deltas.sleepDelta7d)
        assertEquals("7d 10.5", deltas.strainBaselineLabel)
        assertEquals("+2.1 vs prior 7d", deltas.strainDelta7d)

        val emptyDeltas = formatTodayQuietMeterDeltas(day, emptyMap())
        assertNull(emptyDeltas.sleepDelta7d)
        assertNull(emptyDeltas.strainDelta7d)

        val noWearZeroEffort = CoreRead.Day(
            day = "2026-12-08",
            charge = null,
            effort = 0.0,
            rest = null,
            sleepMinutes = null,
            deepMinutes = null,
            remMinutes = null,
            lightMinutes = null,
            efficiency = null,
            restingHr = null,
            hrv = null,
            respRate = null,
            spo2 = null,
            skinTempDev = null,
            steps = null,
        )
        assertTrue(isTodayNoStrapData(noWearZeroEffort, dayWorkoutsCount = 0))
        val noWearDeltas = formatTodayQuietMeterDeltas(noWearZeroEffort, baselines, dayWorkoutsCount = 0)
        assertNull(noWearDeltas.strainDelta7d)
        assertEquals("7d 10.5", noWearDeltas.strainBaselineLabel)

        // One Body load row: logged doses are entries above and never named again; carried compounds appear once.
        assertNull(buildTodayPkSummaryRow(emptyList(), null))
        val d1 = GoosePkActivityRowModel(
            doseId = "d1",
            compoundId = "caffeine",
            takenAtEpochSec = 1000L,
            title = "Caffeine",
            subtitle = "08:00 · 120 mg",
            anchoredTrailingValue = "18 mg now",
        )
        val d2 = d1.copy(doseId = "d2", compoundId = "creatine", title = "Creatine", takenAtEpochSec = 2000L)
        // Logged doses are entries; the row names only what is carried, so doses alone make no row.
        assertNull(buildTodayPkSummaryRow(listOf(d1, d2), null))
        val withCarryover = buildTodayPkSummaryRow(listOf(d1, d2), "Caffeine 3.4–43 mg now")!!
        assertEquals("On board", withCarryover.title)
        assertEquals("Caffeine 3.4–43 mg now", withCarryover.subtitle)
        assertEquals("1 carried", withCarryover.trailingText)
        assertEquals("Yesterday 44% · prior 7d 43%", chargeComparisonLine(44.2, 43.0))
        assertEquals("prior 7d 43%", chargeComparisonLine(null, 43.0))
        assertNull(chargeComparisonLine(null, null))
        assertEquals(2, carriedCompoundCount("Tirzepatide Day 6 · 4.2 mg est. · Alcohol 0.02 g/dL now"))
        assertEquals(0, carriedCompoundCount(null))
    }

    @Test
    fun intradayCardiacSummary_splitsSleepAndDayHrHonestly() {
        val night = CoreRead.Night(
            startTs = 1_000L,
            endTs = 2_000L,
            efficiency = 92.0,
            restingHr = 50,
            hrv = 70.0,
            edited = false,
            stages = emptyList(),
        )
        val hrPoints = listOf(
            CoreRead.HeartPoint(1_200L, 52.0),
            CoreRead.HeartPoint(1_800L, 48.0),
            CoreRead.HeartPoint(3_000L, 80.0),
            CoreRead.HeartPoint(3_600L, 140.0),
            CoreRead.HeartPoint(4_200L, Double.NaN),
        )
        val summary = computeIntradayCardiacSummary(hrPoints, night, restingHr = 49)
        assertEquals(50, summary.sleepHrBpm)
        assertEquals(110, summary.dayHrBpm)
        assertEquals(140, summary.peakBpm)
        assertEquals(49, summary.rhrBpm)
        assertTrue(summary.isSplitBySleep)
        assertEquals("Day HR", summary.secondaryHrLabel)

        // Without night window, sleepHrBpm stays null and 2nd cell labels Average HR (never Day HR)
        val noNight = computeIntradayCardiacSummary(hrPoints, night = null, restingHr = null)
        assertNull(noNight.sleepHrBpm)
        assertEquals(80, noNight.dayHrBpm)
        assertEquals(140, noNight.peakBpm)
        assertNull(noNight.rhrBpm)
        assertFalse(noNight.isSplitBySleep)
        assertEquals("Average HR", noNight.secondaryHrLabel)
    }

    @Test
    fun usualRangeBoundsAndProvenanceDrawerRows_formatCleanly() {
        assertEquals("52 ms", formatUsualRangeBound("hrv", 52.4, temp = TemperatureUnit.CELSIUS))
        assertEquals("48 bpm", formatUsualRangeBound("rhr", 47.6, temp = TemperatureUnit.CELSIUS))
        assertEquals("14.3 rpm", formatUsualRangeBound("resp", 14.32, temp = TemperatureUnit.CELSIUS))
        assertEquals("86%", formatUsualRangeBound("sleep", 85.9, temp = TemperatureUnit.CELSIUS))

        val term = ChargeTermProvenance(
            id = "hrv",
            unit = "ms",
            quality = "measured",
            qualityCode = 0,
            value = 74.0,
            baseline = ChargeTermBaselineProvenance(
                meanFold = 4.16,
                meanDisplay = 64.0,
                spread = 0.12,
                sigmaFold = 0.12,
                sigmaDisplayPlus = 8.0,
                domain = "ln",
                nightsUsed = 28,
                ageDays = 0,
                status = "ready",
            ),
            rawZ = 1.25,
            saturatedZ = 1.25,
            nominalWeight = 0.45,
            effectiveWeight = 0.45,
            sensitivity = ChargeTermSensitivity(plus1Sigma = 7.2, minus1Sigma = -7.8),
        )
        // The scoring working is the glossary's plain rows, one tap below the driver.
        val working = com.noop.ui.glossary.GooseMethodWorking.recoveryDriver(term, com.noop.prefs.TemperatureUnit.CELSIUS)
        assertEquals("Measured", working.rows.first { it.first == "Input" }.second)
        assertEquals("64 ± 8 ms · 28 nights", working.rows.first { it.first == "Your baseline" }.second)
        assertEquals("45%", working.rows.first { it.first == "Weight in Recovery" }.second)
        assertEquals(GooseMetricKey.SleepMinutes, metricKeyForContributorTerm("rest"))
        assertEquals(GooseMetricKey.Hrv, metricKeyForContributorTerm("hrv"))

        // Move D: Breathe biofeedback delta strip stays hidden < 30s and formats BPM + RMSSD >= 30s
        assertNull(formatBreatheBiofeedbackDelta(29L, 74, 66, 38.0, 52.0))
        assertEquals(
            "HR 74→66 bpm (-8)  ·  HRV 38→52 ms (+14)",
            formatBreatheBiofeedbackDelta(30L, 74, 66, 38.0, 52.0),
        )
    }

    @Test
    fun driverTrendValue_followsTheScrubbedDay() {
        val vals = listOf(62.0, null, 75.4)
        val fmt: (Double) -> String = { "${Math.round(it)} ms" }
        assertEquals("75 ms", driverTrendValue(vals, activeIndex = null, format = fmt))
        assertEquals("62 ms", driverTrendValue(vals, activeIndex = 0, format = fmt))
        assertEquals("—", driverTrendValue(vals, activeIndex = 1, format = fmt))
    }

    @Test
    fun strainTargetWindowAndSummary_computeRealMetrics() {
        val target = StrainTargetBand(10.0, 14.0, "Steady training load")
        val (lo, hi) = strainTargetWindowFractions(target)
        assertEquals(10f / 21f, lo, 0.001f)
        assertEquals(14f / 21f, hi, 0.001f)

        val workout = WorkoutRow(
            deviceId = "strap-1",
            startTs = 10_000L,
            endTs = 12_700L, // 45m
            sport = "Running",
            source = "manual",
            strain = 50.0, // 10.5 on 0..21 scale
            durationS = 2700.0,
        )
        val effort = EffortScore.EffortResult(
            recipeId = "v1",
            value = 60.0, // 12.6
            refusal = null,
            load = 120.0,
            hrMax = 190.0,
            hrMaxSource = "profile",
            restingHR = 50.0,
            restingHRSource = "night",
            samplesTotal = 1000,
            samplesDistinct = 1000,
            samplesUsed = 950,
            rejectedKnown = 0,
            excludedUnknown = 0,
            ungatedSamples = 0,
            rejected = emptyMap(),
            uncountedLowIntensity = 0,
            creditedSeconds = 5400L,
            coveredSeconds = 80000L,
            windowSeconds = 86400L,
            creditedMinutes = 90.0,
            coveredMinutes = 1333.0,
            gapCount = 0,
            uncreditedGapSeconds = 0L,
            uncreditedGapMinutes = 0.0,
            coverage = 0.93,
            lowCoverage = false,
            zoneScheme = "hrr50",
            zoneSeconds = null,
            zoneMinutes = null,
        )
        val summary = summarizeDayStrainMetrics(
            dayEffortScore = 60.0,
            dayEffortResult = effort,
            dayWorkouts = listOf(workout),
            zoneTotalMinutes = 70.0,
            dayWindow = EpochWindow(0L, 86_400L),
            nowEpochSec = 200_000L,
        )
        assertEquals("1h 30m", summary.activeDurationText)
        // 90 credited minutes of a finished 24 h day, not of the span between the first and last sample.
        assertEquals("6% of day", summary.activeSubText)
        val midday = summarizeDayStrainMetrics(60.0, effort, listOf(workout), 70.0, EpochWindow(0L, 86_400L), 54_000L)
        assertEquals("10% of day so far", midday.activeSubText)
        assertEquals("45m", summary.workoutDurationText)
        assertEquals("1 session", summary.workoutSubText)
        assertEquals("10.5", summary.strainValueText)
        assertEquals("", summary.strainSubText) // the day total is the page headline, not repeated in the cell
    }

    @Test
    fun stackedStagesChartAndCorrelationBars_calibrateAccurately() {
        val stacks = listOf(
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 90.0, 100.0, 230.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 21), 85.0, 95.0, 240.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 22), 110.0, 120.0, 270.0),
        )
        assertTrue(stackedStagesMaxMinutes(stacks) >= 500.0 * 1.07)

        val slots = buildStackedStageCalendarAxis(stacks)
        assertEquals(3, slots.size)
        val ticks = buildStackedStageXTicks(slots)
        assertEquals(3, ticks.size)
        assertEquals(novDay(20), ticks[0].label)
        assertEquals(novDay(21), ticks[1].label)
        assertEquals(novDay(22), ticks[2].label)

        // M1: Missing calendar days between Nov 20 and Nov 24 are NOT compressed
        val sparseStacks = listOf(
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 90.0, 100.0, 230.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 24), 100.0, 110.0, 250.0),
        )
        val sparseSlots = buildStackedStageCalendarAxis(sparseStacks)
        assertEquals(5, sparseSlots.size)
        assertEquals(LocalDate.of(2026, 11, 20), sparseSlots[0].day)
        assertEquals(0.1, sparseSlots[0].centerFraction, 0.0001)
        assertNull(sparseSlots[1].stack)
        assertNull(sparseSlots[2].stack)
        assertNull(sparseSlots[3].stack)
        assertEquals(LocalDate.of(2026, 11, 24), sparseSlots[4].day)
        assertEquals(0.9, sparseSlots[4].centerFraction, 0.0001)
        val sparseTicks = buildStackedStageXTicks(sparseSlots)
        assertEquals(listOf(novDay(20), novDay(22), novDay(24)), sparseTicks.map { it.label })

        // M1: Never conflate scored sample count with elapsed calendar span or 30D cap
        val sparse12Across28Days = (0 until 11).map { i ->
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 1).plusDays(i * 2L), 80.0, 90.0, 220.0)
        } + GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 28), 80.0, 90.0, 220.0)
        assertEquals("12 nights · 28d span", stackedStagesWindowLabel(sparse12Across28Days, GooseChartRange.D30))
        assertEquals("12 nights · 28d / 30d cap", stackedStagesWindowLabel(sparse12Across28Days, GooseChartRange.D90))
        assertEquals("12 nights · 28d / 30d cap", stackedStagesWindowLabel(sparse12Across28Days, GooseChartRange.ALL))

        val sparse12Across20Days = (0 until 11).map { i ->
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 1).plusDays(i.toLong()), 80.0, 90.0, 220.0)
        } + GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 80.0, 90.0, 220.0)
        assertEquals("12 nights · 20d / 30d cap", stackedStagesWindowLabel(sparse12Across20Days, GooseChartRange.D90))

        val singleNight = listOf(
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 80.0, 90.0, 220.0),
        )
        assertEquals("1 scored night · 30d cap", stackedStagesWindowLabel(singleNight, GooseChartRange.D90))
        assertEquals("1 scored night", stackedStagesWindowLabel(singleNight, GooseChartRange.D30))

        val contiguous7 = (0 until 7).map { i ->
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20).plusDays(i.toLong()), 80.0, 90.0, 220.0)
        }
        assertEquals("7 nights", stackedStagesWindowLabel(contiguous7, GooseChartRange.D7))

        // H3: Explicit window preserves leading & trailing all-missing edge nights as blank unscored slots
        val edgeWindowSlots = buildStackedStageCalendarAxis(
            stacks = listOf(
                GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 22), 90.0, 100.0, 230.0),
            ),
            windowStart = LocalDate.of(2026, 11, 20),
            windowEndInclusive = LocalDate.of(2026, 11, 24),
        )
        assertEquals(5, edgeWindowSlots.size)
        assertNull(edgeWindowSlots.first().stack)
        assertNull(edgeWindowSlots.last().stack)
        val leadingReadout = formatStackedStageSlotReadout(edgeWindowSlots.first().day, edgeWindowSlots.first().stack)
        assertEquals("No stage data", leadingReadout.contextLabel)
        assertEquals("Unscored", leadingReadout.deltaOrTag)
        assertEquals("—", leadingReadout.valueText)
        assertTrue(leadingReadout.isGapOrMissing)

        // Measured stage night readout
        val readout = formatStackedStageReadout(stacks[0])
        assertEquals("7h 00m", readout.valueText)
        assertEquals("Total", readout.deltaOrTag)
        assertFalse(readout.isGapOrMissing)
        assertTrue(readout.contextLabel.contains("Deep 1h 30m"))
        assertTrue(readout.contextLabel.contains("REM 1h 40m"))
        assertTrue(readout.contextLabel.contains("Light 3h 50m"))
        assertEquals("Open day ›", readout.actionLabel)

        // H3: Partial night renders unknown REM stage as "REM —" (never "REM 0m") and tags Partial
        val partialStageStack = GooseMetricSeriesLoader.SleepStageDayStack(
            day = LocalDate.of(2026, 11, 23),
            deepMin = 80.0,
            remMin = 0.0,
            lightMin = 210.0,
            deepKnown = true,
            remKnown = false,
            lightKnown = true,
        )
        val partialReadout = formatStackedStageReadout(partialStageStack)
        assertEquals("4h 50m", partialReadout.valueText)
        assertEquals("Partial", partialReadout.deltaOrTag)
        assertFalse(partialReadout.isGapOrMissing)
        assertTrue(partialReadout.contextLabel.contains("REM —"))
        assertFalse(partialReadout.contextLabel.contains("REM 0m"))

        // H3: Explicitly known-zero night stays consistently scored ("0m" / "Total", isGapOrMissing = false)
        val knownZeroStageStack = GooseMetricSeriesLoader.SleepStageDayStack(
            day = LocalDate.of(2026, 11, 23),
            deepMin = 0.0,
            remMin = 0.0,
            lightMin = 0.0,
            deepKnown = true,
            remKnown = true,
            lightKnown = true,
        )
        val knownZeroReadout = formatStackedStageReadout(knownZeroStageStack)
        assertEquals("0m", knownZeroReadout.valueText)
        assertEquals("Deep 0m · REM 0m · Light 0m", knownZeroReadout.contextLabel)
        assertEquals("Total", knownZeroReadout.deltaOrTag)
        assertFalse(knownZeroReadout.isGapOrMissing)

        // H3: Truly all-missing night (all known == false or null stack) reports No stage data / Unscored
        val emptyStageStack = GooseMetricSeriesLoader.SleepStageDayStack(
            day = LocalDate.of(2026, 11, 23),
            deepMin = 0.0,
            remMin = 0.0,
            lightMin = 0.0,
            deepKnown = false,
            remKnown = false,
            lightKnown = false,
        )
        val emptyReadout = formatStackedStageReadout(emptyStageStack)
        assertEquals("—", emptyReadout.valueText)
        assertEquals("No stage data", emptyReadout.contextLabel)
        assertEquals("Unscored", emptyReadout.deltaOrTag)
        assertTrue(emptyReadout.isGapOrMissing)
        assertFalse(emptyReadout.contextLabel.contains("0m"))

        val (posS, posE) = divergingBarSpan(0.6)
        assertEquals(0.5f, posS, 0.0001f)
        assertEquals(0.8f, posE, 0.0001f)

        val (negS, negE) = divergingBarSpan(-0.4)
        assertEquals(0.3f, negS, 0.0001f)
        assertEquals(0.5f, negE, 0.0001f)

        val (nanS, nanE) = divergingBarSpan(Double.NaN)
        assertEquals(0.5f, nanS, 0.0001f)
        assertEquals(0.5f, nanE, 0.0001f)

        // A CI whisker maps each end on its own: an interval that does not cross zero never reaches the centre tick.
        for ((ci, want) in listOf((0.2..0.6) to (0.6f to 0.8f), (-0.6..-0.2) to (0.2f to 0.4f), (-0.3..0.4) to (0.35f to 0.7f))) {
            val (lo, hi) = divergingWhiskerSpan(ci)!!
            assertEquals("$ci start", want.first, lo, 0.0001f)
            assertEquals("$ci end", want.second, hi, 0.0001f)
        }
        assertNull(divergingWhiskerSpan(Double.NaN..0.4))
        assertNull(divergingWhiskerSpan(-0.3..Double.POSITIVE_INFINITY))
    }

    /** "20 NOV" or "NOV 20": the date order follows the phone's locale, as on the page header. */
    private fun novDay(day: Int) =
        GooseDateFormats(is24Hour = true).dayMonth(java.time.LocalDate.of(2026, 11, day)).uppercase(java.util.Locale.getDefault())

    @Test
    fun formatTodayDueStatusMatchesOverdueVsUpcoming() {
        val scheduled = 1_765_000_000L
        val item = PkPendingScheduleItem(
            scheduleId = "sched-1",
            slotKey = "creatine@1765000000",
            compoundId = "creatine",
            compoundName = "Creatine",
            doseQuantity = DoseQuantity(5.0, DoseUnit.G),
            scheduledEpochSec = scheduled,
            stepIndex = 0,
            stepLabel = "Daily",
            isWeeklyOrMultiDay = false,
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = 0.0,
        )
        assertEquals("Overdue 8:00 AM", formatTodayDueStatus(item, nowEpochSec = scheduled + 3_600L, timeLabel = "8:00 AM"))
        assertEquals("Due 8:00 AM", formatTodayDueStatus(item, nowEpochSec = scheduled, timeLabel = "8:00 AM"))
        assertEquals("overdue 8:00 AM", formatTodayDueStatus(item, nowEpochSec = scheduled + 1L, timeLabel = "8:00 AM", capitalize = false))
    }
}
