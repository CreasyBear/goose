package com.noop.ui.goose

import com.noop.domain.GooseChartRange


import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.prefs.TemperatureUnit
import com.noop.analytics.ChargeTermBaselineProvenance
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.ChargeTermSensitivity
import com.noop.core.CoreRead
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.trends.stackedStagesMaxMinutes
import com.noop.ui.trends.stackedStagesWindowLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import com.noop.ui.daytimeline.computeIntradayCardiacSummary
import com.noop.ui.today.isTodayNoStrapData

class GooseTodayDrilldownUiTest {

    @Test
    fun aDayWithNoWearIsNotADayWithNoStrain() {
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
        assertEquals(GooseMetricKey.SleepMinutes, RecoveryPart.Sleep.history)
        assertEquals(GooseMetricKey.Hrv, RecoveryPart.Hrv.history)

        // Move D: Breathe biofeedback delta strip stays hidden < 30s and formats BPM + RMSSD >= 30s
        assertNull(formatBreatheBiofeedbackDelta(29L, 74, 66, 38.0, 52.0))
        assertEquals(
            "HR 74→66 bpm (-8)  ·  HRV 38→52 ms (+14)",
            formatBreatheBiofeedbackDelta(30L, 74, 66, 38.0, 52.0),
        )
    }

    @Test
    fun stackedStagesChartAndCorrelationBars_calibrateAccurately() {
        val stacks = listOf(
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 90.0, 100.0, 230.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 21), 85.0, 95.0, 240.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 22), 110.0, 120.0, 270.0),
        )
        assertTrue(stackedStagesMaxMinutes(stacks) >= 500.0 * 1.07)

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
    }
}
