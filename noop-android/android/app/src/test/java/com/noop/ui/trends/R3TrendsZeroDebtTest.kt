package com.noop.ui.trends

import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.analytics.LowConfidenceCauses
import com.noop.core.CoreRead
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.recovery.VitalRangeMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

class R3TrendsZeroDebtTest {

    @Test
    fun metricChartSeriesUsesSentenceCaseLabels() {
        val anchor = LocalDate.of(2026, 12, 3)
        val zone = ZoneId.of("UTC")
        val history = (0L until 10L).map { anchor.minusDays(9L - it) to (60.0 + it) }
        val points = history.map { CoreRead.Point(it.first.toString(), it.second) }

        val lowConfProv = ChargeProvenance(
            day = anchor.toString(),
            state = "stored",
            modelVersion = "recovery-v1",
            modelOrdinal = 1,
            constantsFingerprint = null,
            scoreRaw = 65.0,
            preCapRaw = null,
            displayInt = 65,
            band = "medium",
            reason = ChargeReason.SCORED.wire,
            reasonCode = ChargeReason.SCORED.storageCode,
            reasonDetail = null,
            confidence = "low",
            confidenceCode = 4,
            lowCausesMask = LowConfidenceCauses.BASELINE_STALE,
            lowCauses = emptyList(),
            flagsMask = 0,
            flags = emptyList(),
            compositeZ = null,
            anchorDay = null,
            hrvEpochDay = null,
            recoveryEpochDay = null,
            evidence = ChargeEvidence.EMPTY,
            terms = emptyList(),
            challengers = null,
        )
        val chargeSeries = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Charge,
            range = GooseChartRange.D30,
            anchorDate = anchor,
            zone = zone,
            revision = 1L,
            rawPoints = points,
            rawHistory = history,
            provByDay = mapOf(anchor to lowConfProv),
        )
        assertEquals("Low confidence · Baseline stale", chargeSeries.points.last().qualityTag)

        val spo2Summary = VitalRangeMath.VitalRangeSummary(
            evaluations = emptyList(),
            latestPersonalBand = null,
            populationRange = 95.0..100.0,
            isWarmingUp = false,
            warmupNights = 14,
            daysOutsideCount = 0,
        )
        val spo2Series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.SpO2,
            range = GooseChartRange.D30,
            anchorDate = anchor,
            zone = zone,
            revision = 1L,
            rawPoints = points.map { it.copy(value = 98.0) },
            rawHistory = history.map { it.first to 98.0 },
            vitalRange = spo2Summary,
        )
        assertEquals("95–100% range", spo2Series.baselineBand?.label)

        val hrvSummary = VitalRangeMath.VitalRangeSummary(
            evaluations = emptyList(),
            latestPersonalBand = 55.0 to 75.0,
            populationRange = 40.0..120.0,
            isWarmingUp = false,
            warmupNights = 14,
            daysOutsideCount = 2,
        )
        val hrvSeries = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Hrv,
            range = GooseChartRange.D30,
            anchorDate = anchor,
            zone = zone,
            revision = 1L,
            rawPoints = points,
            rawHistory = history,
            vitalRange = hrvSummary,
        )
        assertEquals("Personal range", hrvSeries.restLegendText)
        assertEquals("Range 55 ms–75 ms · 2 days outside · 30D", hrvSeries.rangeStripLabel)

        val partialYearSeries = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Hrv,
            range = GooseChartRange.Y1,
            anchorDate = anchor,
            zone = zone,
            revision = 1L,
            rawPoints = points.takeLast(2),
            rawHistory = history.takeLast(2),
        )
        val partialTag = partialYearSeries.points.firstOrNull { it.qualityTag?.contains(" of ") == true }?.qualityTag
        assertTrue("Expected lowercase 'of ... nights' partial coverage tag, got ${partialYearSeries.points.map { it.qualityTag }}", partialTag?.endsWith(" nights") == true)
    }

    @Test
    fun stackedStagesWindowAndReadoutAreSentenceCase() {
        val day = LocalDate.of(2026, 11, 20)
        assertEquals("0 nights", stackedStagesWindowLabel(emptyList(), GooseChartRange.D30))
        assertEquals("0 nights · 30d cap", stackedStagesWindowLabel(emptyList(), GooseChartRange.D90))
        val one = listOf(GooseMetricSeriesLoader.SleepStageDayStack(day, 90.0, 100.0, 230.0))
        assertEquals("1 scored night", stackedStagesWindowLabel(one, GooseChartRange.D30))

        val missing = formatStackedStageSlotReadout(day, null)
        assertEquals("No stage data", missing.contextLabel)
        assertEquals("Unscored", missing.deltaOrTag)
        assertEquals("Open day ›", missing.actionLabel)

        val scored = formatStackedStageReadout(one.first())
        assertEquals("Total", scored.deltaOrTag)
        assertTrue(scored.contextLabel.startsWith("Deep "))
        assertTrue(scored.contextLabel.contains(" · REM "))
        assertTrue(scored.contextLabel.contains(" · Light "))
        assertEquals("Open day ›", scored.actionLabel)
    }

    @Test
    fun metricHistoryScreenHoistsReadoutAndHealthMonitorModelsDropsUnusedUnitImports() {
        val trendsDir = listOf(
            "src/main/java/com/noop/ui/trends",
            "app/src/main/java/com/noop/ui/trends",
            "noop-android/android/app/src/main/java/com/noop/ui/trends",
        ).map(::File).first { it.isDirectory }

        val screenSrc = File(trendsDir, "MetricHistoryScreen.kt").readText()
        assertTrue(screenSrc.contains("rememberGooseScrubState("))
        assertTrue(screenSrc.contains("GooseMajorChartReadout("))
        assertTrue(screenSrc.contains("showReadout = false"))
        assertTrue(screenSrc.contains("showRangeStrip = false"))
        assertTrue(screenSrc.contains("expandToFillParent = true"))

        val healthModelsSrc = File(trendsDir, "HealthMonitorModels.kt").readText()
        assertFalse(healthModelsSrc.contains("androidx.compose.ui.unit.dp"))
        assertFalse(healthModelsSrc.contains("androidx.compose.ui.unit.sp"))
        assertFalse(healthModelsSrc.contains("androidx.compose.foundation.layout.size"))
    }
}
