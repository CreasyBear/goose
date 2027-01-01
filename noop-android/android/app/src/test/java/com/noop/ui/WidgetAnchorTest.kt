package com.noop.ui

import com.noop.biohack.widgetRow
import com.noop.data.DailyMetric
import com.noop.domain.GooseLogic
import com.noop.widget.widgetStrainText
import com.noop.widget.widgetStrainTenths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TODAY-066: the widget shows the day Today is on, on Today's scales. */
class WidgetAnchorTest {
    private fun day(key: String, recovery: Double?, strain: Double? = null) =
        DailyMetric(deviceId = "my-whoop", day = key, recovery = recovery, strain = strain)

    @Test
    fun aScoredDayShowsItsOwnNumbers() {
        val days = listOf(day("2026-06-18", 72.0), day("2026-06-19", 55.0, strain = 60.0))
        val row = widgetRow(days, logicalKey = "2026-06-19")
        assertEquals(55.0, row?.recovery)
        assertEquals("the number Today's Strain tile prints", GooseLogic.formatStrainFromEffort(60.0), widgetStrainText(widgetStrainTenths(row?.strain)!!))
        assertEquals("12.6", widgetStrainText(widgetStrainTenths(60.0)!!))
    }

    @Test
    fun anUnscoredDayNeverShowsAnotherDaysRecovery() {
        val days = listOf(day("2026-06-18", 72.0), day("2026-06-19", null, strain = 20.0), day("2026-07-12", 80.0))
        val row = widgetRow(days, logicalKey = "2026-06-19")
        assertNull(row?.recovery)
        assertEquals("today's own strain still shows", 42, widgetStrainTenths(row?.strain))
        assertNull(widgetRow(days, logicalKey = "2026-06-20"))
        assertNull(widgetStrainTenths(null))
    }
}
