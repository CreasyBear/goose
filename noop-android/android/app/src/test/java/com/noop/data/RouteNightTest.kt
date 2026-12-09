package com.noop.data

import com.noop.core.CoreRead
import com.noop.ui.goose.EpochWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteNightTest {
    private fun night(start: Long, end: Long) = CoreRead.Night(start, end, null, null, null, false, emptyList())

    private val a = night(1_000, 30_000)
    private val b = night(40_000, 44_000)

    @Test fun anEditedNightIsFoundFromItsOriginalTimes() {
        val edited = night(1_000, 27_000)
        assertEquals(edited, listOf(edited, b).routeNight(EpochWindow(1_000, 30_000)))
    }

    @Test fun aDeletedNightIsNull() {
        assertNull(listOf(b).routeNight(EpochWindow(1_000, 30_000)))
    }

    @Test fun aSplitWakeDateNeverReturnsTheOtherNight() {
        assertEquals(a, listOf(a, b).routeNight(EpochWindow(1_000, 30_000)))
        assertEquals(b, listOf(a, b).routeNight(EpochWindow(40_000, 44_000)))
    }

    @Test fun noIntervalTakesTheLongestNight() {
        assertEquals(a, listOf(b, a).routeNight(null))
    }
}
