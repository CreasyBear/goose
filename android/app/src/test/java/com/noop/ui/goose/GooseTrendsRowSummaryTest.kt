package com.noop.ui.goose

import com.noop.ui.trends.EMPTY_TRENDS_ROW
import com.noop.ui.trends.trendsRowSummary
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GooseTrendsRowSummaryTest {
    private val anchor = LocalDate.of(2026, 12, 3)

    @Test
    fun latestIsTheNewestValueAndDeltaIsItsDistanceFromTheSevenDaysBefore() {
        val raw = listOf(
            anchor.minusDays(2) to 60.0,
            anchor.minusDays(1) to 70.0,
            anchor to 80.0,
            anchor.plusDays(1) to 999.0, // after the anchor: ignored
            anchor.minusDays(40) to 10.0, // outside the 30 day window: ignored
        )
        val s = trendsRowSummary(raw, anchor, 65.0)
        assertEquals(80.0, s.latest!!, 0.0)
        assertEquals(anchor, s.latestDay)
        assertEquals(15.0, s.delta!!, 1e-9)
        assertEquals(listOf(60.0, 70.0, 80.0), s.spark)
    }

    @Test
    fun oneValueHasNoDeltaAndNoDataIsEmpty() {
        assertNull(trendsRowSummary(listOf(anchor to 5.0), anchor, null).delta)
        assertEquals(EMPTY_TRENDS_ROW, trendsRowSummary(emptyList(), anchor, null))
    }

    @Test
    fun sparklineKeepsTheLastFourteenValues() {
        val raw = (0L until 30L).map { anchor.minusDays(29 - it) to it.toDouble() }
        val s = trendsRowSummary(raw, anchor, 65.0)
        assertEquals(14, s.spark.size)
        assertEquals(29.0, s.spark.last()!!, 0.0)
    }
}
