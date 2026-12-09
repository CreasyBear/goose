package com.noop.ui.goose


import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.ui.trends.TrendsRowSummary
import com.noop.ui.trends.compactBand
import com.noop.ui.trends.trendsFigureCells
import com.noop.ui.trends.trendsLegendText
import com.noop.ui.trends.trendsRowSummary
import com.noop.ui.trends.trendsRowValueText
import com.noop.ui.trends.sleepDebtText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class GooseTrendsSecondPassTest {
    private val day = LocalDate.of(2026, 12, 2)

    private fun series(values: List<Double>, secondary: String? = null, style: ChartMarkStyle = ChartMarkStyle.BAR) =
        GooseChartSeries(
            datasetKey = DatasetKey("core", "charge", "7d", "UTC", 1L),
            kicker = "CHARGE",
            title = "Recovery & HRV",
            unit = "%",
            markStyle = style,
            colorRole = GooseChartColorRole.RECOVERY,
            points = values.mapIndexed { i, v ->
                ChartPoint(xKey = "d$i", xFraction = i / 6.0, day = day.minusDays((values.size - 1 - i).toLong()), value = v, startFraction = 0.0, endFraction = 0.0)
            },
            secondaryLabel = secondary,
            baselineBand = ChartBand(33.0, 55.0, "usual"),
        )

    @Test
    fun deltaThatReadsLikeTheValueIsPrintedOnce() {
        val s = TrendsRowSummary(latest = -0.2, latestDay = day, delta = -0.2, spark = emptyList())
        assertEquals("−0.2 °C vs usual", trendsRowValueText(GooseMetricKey.SkinTemp, s, null, UnitSystem.METRIC, TemperatureUnit.CELSIUS))
        val fDev = TrendsRowSummary(latest = -0.5, latestDay = day, delta = -0.5, spark = emptyList())
        assertEquals("−0.9 °F vs usual", trendsRowValueText(GooseMetricKey.SkinTemp, fDev, null, UnitSystem.METRIC, TemperatureUnit.FAHRENHEIT))
        val other = TrendsRowSummary(latest = 62.0, latestDay = day, delta = 3.0, spark = emptyList())
        assertEquals("62 ms  +3 ms vs prior 7d", trendsRowValueText(GooseMetricKey.Hrv, other, null, UnitSystem.METRIC, TemperatureUnit.CELSIUS))
    }

    @Test
    fun aSelectedRowStillHasItsValueAndNoDataIsADash() {
        // The row text no longer depends on selection: there is nothing to blank.
        val s = TrendsRowSummary(latest = 43.0, latestDay = day, delta = null, spark = emptyList())
        assertEquals("43%", trendsRowValueText(GooseMetricKey.Charge, s, null, UnitSystem.METRIC, TemperatureUnit.CELSIUS))
        assertEquals("—", trendsRowValueText(GooseMetricKey.Sri, null, null, UnitSystem.METRIC, TemperatureUnit.CELSIUS))
    }

    @Test
    fun sleepDebtRowQuotesTheSleepTabBalance() {
        val s = TrendsRowSummary(latest = -57.0, latestDay = day, delta = 5.0, spark = emptyList())
        assertEquals("48m debt", sleepDebtText(-48.0))
        assertEquals("On target", sleepDebtText(12.0))
        assertEquals("48m debt", trendsRowValueText(GooseMetricKey.SleepDebt, s, "48m debt", UnitSystem.METRIC, TemperatureUnit.CELSIUS))
    }

    @Test
    fun skinTempRowAndHistoryPageReadTheSameCatalogText() {
        val row = TrendsRowSummary(latest = 36.5, latestDay = day, delta = 0.3, spark = emptyList())
        val rowText = trendsRowValueText(GooseMetricKey.SkinTemp, row, null, UnitSystem.METRIC, TemperatureUnit.FAHRENHEIT)
        assertEquals("97.7 °F  +0.5 °F vs prior 7d", rowText)
        assertEquals("97.7 °F", GooseMetricKey.SkinTemp.formatValue(36.5, system = UnitSystem.METRIC, temp = TemperatureUnit.FAHRENHEIT))
        assertEquals("+0.5 °F", GooseMetricKey.SkinTemp.formatDelta(0.3, UnitSystem.METRIC, TemperatureUnit.FAHRENHEIT))
    }

    @Test
    fun figuresRowHasLowestHighestAndUsual() {
        val cells = trendsFigureCells(GooseMetricKey.Charge, series(listOf(26.0, 54.0, 43.0)), UnitSystem.METRIC, TemperatureUnit.CELSIUS)
        assertEquals(listOf("Lowest" to "26%", "Highest" to "54%", "Usual" to "33–55%"), cells.map { it.label to it.value })
        assertEquals(emptyList<GooseStatCell>(), trendsFigureCells(GooseMetricKey.Charge, series(emptyList()), UnitSystem.METRIC, TemperatureUnit.CELSIUS))
        assertEquals("62–78 ms", compactBand("62 ms", "78 ms"))
        assertEquals("6h 27m–7h 12m", compactBand("6h 27m", "7h 12m"))
    }

    @Test
    fun legendNamesTheSecondSeriesOnlyWhenThereIsOne() {
        assertEquals("Recovery %, with HRV line", trendsLegendText(GooseMetricKey.Charge, series(listOf(40.0), secondary = "HRV")))
        assertEquals(
            "Recovery %, with HRV line · 14d avg 80 ms",
            trendsLegendText(GooseMetricKey.Charge, series(listOf(40.0), secondary = "HRV").copy(restLegendText = "HRV 80 ms avg"), GooseChartRange.D14),
        )
        assertNull(trendsLegendText(GooseMetricKey.Charge, series(listOf(40.0))))
    }

    @Test
    fun aMetricWithoutACoreSeriesGetsTheSameSevenDayDeltaOnTrendsAndTheHistoryPage() = kotlinx.coroutines.runBlocking {
        val raw = (0..8).map { day.minusDays((8 - it).toLong()) to (100.0 + it) }
        val base = GooseMetricSeriesLoader.sevenDayBaselineFor(GooseMetricKey.CaloriesBurned, raw, day)
        // Prior 7 days of 101..107, the shown day (108) left out.
        assertEquals(104.0, base!!, 1e-9)
        assertEquals(4.0, trendsRowSummary(raw, day, base).delta!!, 1e-9)
    }
}
