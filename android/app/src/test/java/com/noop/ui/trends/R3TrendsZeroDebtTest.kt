package com.noop.ui.trends

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.noop.analytics.VitalBands
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.MetricPageIntent
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseTheme
import com.noop.vitals.Spo2HonestyGuard
import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.analytics.LowConfidenceCauses
import com.noop.core.CoreRead
import com.noop.domain.GooseChartRange
import com.noop.ui.recovery.VitalBandsBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R3TrendsZeroDebtTest {
    @get:Rule val compose = createComposeRule()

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

        val spo2Summary = VitalBandsBridge.VitalRangeSummary(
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

        val hrvSummary = VitalBandsBridge.VitalRangeSummary(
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

        val scored = formatStackedStageSlotReadout(one.first().day, one.first())
        assertEquals("Total", scored.deltaOrTag)
        assertTrue(scored.contextLabel.startsWith("Deep "))
        assertTrue(scored.contextLabel.contains(" · REM "))
        assertTrue(scored.contextLabel.contains(" · Light "))
        assertEquals("Open day ›", scored.actionLabel)
    }

    @Test
    fun metricHistoryCursorOpensTheDayAndValueUnderTheFingerIncludingGaps() {
        val through = LocalDate.of(2026, 12, 22)
        val slots = (6L downTo 0L).map { offset ->
            val day = through.minusDays(offset)
            val number = when (offset) {
                6L -> "0.0"
                0L -> "1.5"
                else -> null
            }
            MetricHistoryRead.Slot(day, day.toString(), number?.toDouble(), number, number?.let { "$it /3" }, "", false)
        }
        val read = MetricHistoryRead(
            MetricId.Stress, "Day stress", "/3", through.toString(), through, false, 7, listOf(7),
            MetricHistoryRead.State.Ready, slots,
        )
        val opened = mutableListOf<MetricPageIntent>()
        compose.setContent { GooseTheme { MetricPage(read) { opened.add(it) } } }

        fun pick(index: Int, value: String) {
            val day = slots[index].day
            compose.onNodeWithTag("metric_history_major").performTouchInput {
                click(Offset(width * (index + 0.5f) / slots.size, centerY))
            }
            compose.onNodeWithContentDescription("Open $day")
                .assertTextEquals("$day   $value")
                .performClick()
        }
        pick(0, "0.0 /3")
        pick(3, "No reading")
        pick(6, "1.5 /3")
        compose.runOnIdle {
            assertEquals(listOf(through.minusDays(6), through.minusDays(3), through).map { MetricPageIntent.Day(it) }, opened)
        }
    }

    @Test
    fun metricHistoryScreenHoistsReadoutAndHealthMonitorModelsDropsUnusedUnitImports() {
        val anchor = LocalDate.of(2026, 12, 22)
        val hrvRead = MetricHistoryRead(
            metric = MetricId.Hrv,
            title = "HRV",
            unit = "ms",
            date = "Dec 22",
            through = anchor,
            canAdvance = false,
            days = 14,
            ranges = listOf(7, 14, 30),
            state = MetricHistoryRead.State.Ready,
            slots = listOf(
                MetricHistoryRead.Slot(anchor.minusDays(1), "Dec 21", 68.0, "68", "68 ms", "From your strap", false),
                MetricHistoryRead.Slot(anchor, "Dec 22", 74.0, "74", "74 ms", "From your strap", false),
            ),
        )
        val rhrRead = MetricHistoryRead(
            metric = MetricId.RestingHr,
            title = "Resting HR",
            unit = "bpm",
            date = "Dec 22",
            through = anchor,
            canAdvance = false,
            days = 14,
            ranges = listOf(7, 14, 30),
            state = MetricHistoryRead.State.Ready,
            slots = listOf(
                MetricHistoryRead.Slot(anchor.minusDays(1), "Dec 21", 53.0, "53", "53 bpm", "From your strap", false),
                MetricHistoryRead.Slot(anchor, "Dec 22", 51.0, "51", "51 bpm", "From your strap", false),
            ),
        )

        val hrvVital = Vital(
            key = "hrv",
            label = "HRV",
            unit = "ms",
            value = 74.0,
            format = { it.toInt().toString() },
            deltaText = "+4 ms",
            readingDay = anchor.toString(),
            rangeCaption = "Usual 64–76 ms",
            missingCaption = "Wear your strap overnight to measure HRV.",
            banding = VitalBands.Result(VitalBands.Band.IN_RANGE, VitalBands.Basis.PERSONAL, 14),
            metricColor = GooseDarkTokens.signalSleep,
            direction = VitalDirection.IN_RANGE,
            isEstimate = false,
        )
        val rhrVital = Vital(
            key = "rhr",
            label = "Resting HR",
            unit = "bpm",
            value = 51.0,
            format = { it.toInt().toString() },
            deltaText = "-2 bpm",
            readingDay = anchor.toString(),
            rangeCaption = "Usual 49–55 bpm",
            missingCaption = "Wear your strap overnight to measure resting heart rate.",
            banding = VitalBands.Result(VitalBands.Band.IN_RANGE, VitalBands.Basis.PERSONAL, 14),
            metricColor = GooseDarkTokens.signalDestructive,
            direction = VitalDirection.IN_RANGE,
            isEstimate = false,
        )

        var selectedMetric by mutableStateOf(MetricId.Hrv)
        var unrelatedPrefTick by mutableIntStateOf(0)
        var vitalModelComputations = 0

        compose.setContent {
            GooseTheme {
                val pref = unrelatedPrefTick
                val currentRead = if (selectedMetric == MetricId.Hrv) hrvRead else rhrRead
                val currentVital = if (selectedMetric == MetricId.Hrv) hrvVital else rhrVital
                val displayModel = remember(currentVital) {
                    vitalModelComputations++
                    resolveHealthMonitorVitalDisplay(
                        vital = currentVital,
                        captionOverride = null,
                        spo2State = Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED,
                    )
                }
                Column {
                    Text("Pref generation $pref")
                    Text("${displayModel.title}: ${displayModel.valueText}")
                    MetricPage(currentRead) {}
                }
            }
        }
        compose.waitForIdle()

        // Positive: selected HRV metric renders "74 ms" and unit "ms"; recomposing with an unrelated preference change
        // reuses the resolved vital model (computations stays 1) without flashing a loading state.
        assertEquals(1, vitalModelComputations)
        compose.onNodeWithText("HRV").assertIsDisplayed()
        compose.onNodeWithContentDescription("74 ms").assertIsDisplayed()
        compose.onNodeWithText("HRV: 74 ms").assertIsDisplayed()

        compose.runOnIdle { unrelatedPrefTick++ }
        compose.waitForIdle()
        compose.onNodeWithText("Pref generation 1").assertIsDisplayed()
        assertEquals("Unchanged metric inputs must reuse resolved model across unrelated recompositions", 1, vitalModelComputations)
        assertEquals(0, compose.onAllNodesWithText("Loading readings").fetchSemanticsNodes().size)
        compose.onNodeWithContentDescription("74 ms").assertIsDisplayed()

        // Negative control: switch to second metric (Resting HR) -> readout, unit, and vital display update together to "51 bpm" with zero stale "74 ms".
        compose.runOnIdle { selectedMetric = MetricId.RestingHr }
        compose.waitForIdle()
        assertEquals(2, vitalModelComputations)
        compose.onNodeWithText("Resting HR").assertIsDisplayed()
        compose.onNodeWithContentDescription("51 bpm").assertIsDisplayed()
        compose.onNodeWithText("Resting HR: 51 bpm").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithContentDescription("74 ms").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("HRV: 74 ms").fetchSemanticsNodes().size)
    }
}
