package com.noop.ui.recovery

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.noop.analytics.Baselines
import com.noop.analytics.DaytimeStress
import com.noop.core.CoreRead
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.TimedDatum
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R4RecoveryAxisAndRestModeTest {

    @get:Rule val compose = createComposeRule()

    @Test
    fun stressDaySeriesUsesHourLabelsFromInjectedFormats() {
        val date = LocalDate.of(2026, 12, 5)
        val start = date.atTime(0, 0).toEpochSecond(ZoneOffset.UTC)
        val series = stressDaySeries(
            key = DatasetKey("strap", "stress", date.toString(), "UTC", 1L),
            date = date,
            zone = ZoneOffset.UTC,
            dates = GooseDateFormats(is24Hour = false, locale = Locale.US),
            stress = listOf(DaytimeStress.HourPoint(hour = 1, startTs = start + 3600L, level = 1.2, meanHr = 72.0, rmssd = null)),
            hr = listOf(TimedDatum(start + 3600L, 72.0)),
        )
        assertEquals(listOf("12 AM", "6 AM", "12 PM", "6 PM"), series.xTicks.map { it.label })
    }

    @Test
    fun recoveryMajorDisplaysExplicitDualAxisUnitsAndRestModeDisplaysDescription() {
        val anchor = LocalDate.of(2026, 12, 5)
        val dates = List(7) { i -> anchor.minusDays((6 - i).toLong()) }
        val charges = listOf(62.0, 68.0, 74.0, 71.0, 79.0, 82.0, 86.0)
        val rawHistory = dates.zip(charges)
        val points = rawHistory.map { (d, v) -> CoreRead.Point(d.toString(), v) }
        val hrvPoints = dates.mapIndexed { i, d -> CoreRead.Point(d.toString(), 55.0 + i * 4.0) }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Charge,
            range = GooseChartRange.D14,
            anchorDate = anchor,
            zone = ZoneOffset.UTC,
            revision = 1L,
            rawPoints = points,
            rawHistory = rawHistory,
            secondaryRawPoints = hrvPoints,
        )
        val payload = RecoveryTrendsPayload(
            key = series.datasetKey,
            range = GooseChartRange.D14,
            series = series,
            days = dates,
            provByDay = emptyMap(),
            hrvValues = hrvPoints.map { it.value },
            rhrValues = charges.map { 58.0 },
            sleepValues = charges.map { 440.0 },
            tempValues = charges.map { 0.1 },
        )
        val state = RecoveryHistoryState(GooseChartRange.D14, payload)
        val headline = RecoveryHeadlineModel(
            number = "86",
            unit = "%",
            state = GooseGlossary.RECOVERY_PRIMED,
            comparison = "+8 pts vs prior 7d",
            tone = RecoveryHeadlineTone.HIGH,
            context = null,
        )
        // Verify Recovery tier constant uses slice-1 canonical value "Moderate"
        assertEquals("Moderate", GooseGlossary.RECOVERY_STEADY)
        assertEquals("br/min", GooseGlossary.BREATHS_PER_MIN_UNIT)
        assertEquals("Recovery %, with HRV line · 14d avg 67 ms", recoveryChartLegend("HRV 67 ms avg", GooseChartRange.D14))

        compose.setContent {
            GooseTheme {
                RecoveryMajor(
                    headline = headline,
                    state = state,
                    source = null,
                    onRangeChanged = {},
                    onJumpToDay = {},
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("HRV (ms)").assertExists()
        compose.onNodeWithText("Recovery (%)").assertExists()
    }

    @Test
    fun restModeSwitchShowsConciseDescriptionSubtitle() {
        compose.setContent {
            GooseTheme {
                GooseRestModeToggleContent(
                    active = false,
                    enabled = true,
                    failed = false,
                    onCheckedChange = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Rest mode").assertExists()
        compose.onNodeWithText("Pauses daily strain targets while resting or recovering").assertExists()
    }
}
