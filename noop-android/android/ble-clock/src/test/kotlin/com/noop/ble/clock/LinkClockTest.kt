package com.noop.ble.clock

import org.junit.Assert.assertEquals
import org.junit.Test

class LinkClockTest {
    @Test
    fun monotonicFakeAdvancesIndependentlyOfWallClock() {
        var nowMs = 1_000L
        val clock = LinkClock { nowMs }
        assertEquals(1_000L, clock.elapsedMillis())
        nowMs += 250L
        assertEquals(1_250L, clock.elapsedMillis())
    }
}
