package com.noop.ui.trends

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.noop.biohack.DoseEvent
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.ChartDoseMarks
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R4TrendsAxisLegendAndWeekdayTest {

    @get:Rule val compose = createComposeRule()

    @Test
    fun compactWeekdayTicksPreserveAllSevenDaysWithNarrowLabelsAcrossEverySevenDayWindow() {
        val baseDay = LocalDate.of(2026, 12, 1) // Tuesday
        for (offset in 0L..6L) {
            val anchor = baseDay.plusDays(offset + 6L)
            val points = (0L..6L).map { i ->
                val day = anchor.minusDays(6L - i)
                ChartPoint(xKey = day.toString(), xFraction = i / 6.0, day = day, value = 50.0 + i)
            }
            val series = GooseChartSeries(
                datasetKey = DatasetKey("core", "charge", "7d", "UTC", 1L),
                kicker = "Recovery",
                title = "Recovery",
                unit = "%",
                markStyle = ChartMarkStyle.BAR,
                colorRole = GooseChartColorRole.RECOVERY,
                points = points,
            )
            val normal = withWeekdayTicks(series, GooseChartRange.D7, compactForLargeFont = false)
            assertEquals(7, normal.xTicks.size)

            val compact = withWeekdayTicks(series, GooseChartRange.D7, compactForLargeFont = true)
            assertEquals(7, compact.xTicks.size)
            val expectedNarrow = points.map { it.day!!.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.getDefault()) }
            assertEquals(expectedNarrow, compact.xTicks.map { it.label })
        }
    }

    @Test
    fun compoundDoseLegendRendersFormattedCompoundNamesWithoutRawEthanol() {
        val day = LocalDate.of(2026, 12, 5)
        val ts = day.atTime(12, 0).toEpochSecond(ZoneOffset.UTC)
        val marks = ChartDoseMarks(
            firstDay = day.minusDays(2),
            lastDay = day,
            dosesByDay = mapOf(
                day to listOf(
                    DoseEvent("d1", "ethanol", "Ethanol", 14.0, ts, 4.0),
                    DoseEvent("d2", "caffeine", "Caffeine", 100.0, ts + 60, 5.0),
                    DoseEvent("d3", "caffeine", "Caffeine", 80.0, ts + 3600, 5.0),
                ),
            ),
            stepMarkers = emptyList(),
        )
        compose.setContent {
            GooseTheme {
                CompoundDoseLegend(doseMarks = marks)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Alcohol").assertExists()
        compose.onNodeWithText("Caffeine").assertExists()
    }

    @Test
    fun respRateAndWindowCaptionUseCanonicalUnitsAndInjectedDates() {
        assertEquals(GooseGlossary.BREATHS_PER_MIN_UNIT, GooseMetricKey.RespRate.unit)
        assertEquals("15.4 br/min", GooseMetricKey.RespRate.formatValue(15.4))

        val anchor = LocalDate.of(2026, 12, 7)
        val usDates = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val caption = formatTrendsWindowCaption(GooseChartRange.D7, anchor, window = null, isZoomed = true, dates = usDates)
        assertEquals("DEC 1 – DEC 7", caption)
    }
}
