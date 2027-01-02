package com.noop.ui.goose

import com.noop.domain.ChartBand
import com.noop.domain.GooseChartRange


import com.noop.ui.trends.GooseBaselines
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.core.CoreRead
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The drilldown's strain band is the band Today and the Strain day use (`GooseBaselines.strainTarget`), not a fixed 10–14. */
class GooseStrainTargetOneSourceTest {
    private val anchor = LocalDate.of(2026, 12, 3)

    private fun band(charge: Double?): ChartBand? {
        val history = (0L until 5L).map { anchor.minusDays(4 - it) to 8.0 + it }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Strain, range = GooseChartRange.D30, anchorDate = anchor, zone = ZoneId.of("UTC"),
            revision = 1, rawPoints = history.map { CoreRead.Point(it.first.toString(), it.second) }, rawHistory = history,
            strainTargetCharge = charge,
        )
        return series.baselineBand
    }

    @Test
    fun lowChargeDayShowsTheLowTierBandNotTenToFourteen() {
        val expected = requireNotNull(GooseBaselines.strainTarget(20.0))
        val b = requireNotNull(band(20.0))
        assertEquals(expected.low, b.low, 0.0)
        assertEquals(expected.high, b.high, 0.0)
        assertEquals(0.0, b.low, 0.0)
        assertEquals(10.0, b.high, 0.0)
        assertEquals("0.0–10.0 target", b.label)
    }

    @Test
    fun highChargeDayShowsTheHighTierBand() {
        val expected = requireNotNull(GooseBaselines.strainTarget(80.0))
        val b = requireNotNull(band(80.0))
        assertEquals(expected.low, b.low, 0.0)
        assertEquals(expected.high, b.high, 0.0)
        assertEquals(14.0, b.low, 0.0)
        assertEquals(18.0, b.high, 0.0)
        assertEquals("14.0–18.0 target", b.label)
    }

    @Test
    fun unscoredDayHasNoStrainTargetBand() {
        assertNull(GooseBaselines.strainTarget(null))
        assertNull(band(null))
    }
}
