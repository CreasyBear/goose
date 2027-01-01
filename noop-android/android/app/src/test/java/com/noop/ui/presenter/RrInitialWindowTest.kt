package com.noop.ui.presenter

import com.noop.core.SampleVariant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class RrInitialWindowTest {
    private val day = LocalDate.of(2026, 12, 22)
    private val zone = ZoneId.of("Australia/Perth")
    private fun at(hour: Int, minute: Int = 0): Long = day.atTime(hour, minute).atZone(zone).toEpochSecond()

    @Test fun sameDaySourceChangesRebaseTheWindowEvenWithTheSameNight() {
        // A 23:00–07:00 night would open at 01:00 on a live strap.
        fun start(source: SampleVariant?) = rrInitialWindowStart(
            day, zone, source, at(0) - 3_600, at(7), at(21),
        )
        assertEquals(at(1), start(null))
        assertEquals(at(2), start(SampleVariant.base))
        assertEquals(1_797_897_600L, start(SampleVariant.area5))
        assertEquals(at(2), start(SampleVariant.base))
        assertEquals(at(1), start(null))
    }

    @Test fun admittedSampleDoesNotMoveWhenTheNightLoadsOrTheClockIsEarly() {
        for ((source, hour) in listOf(SampleVariant.base to 2, SampleVariant.area5 to 8)) {
            val initial = rrInitialWindowStart(day, zone, source, null, null, at(1))
            assertEquals(at(hour), initial)
            assertEquals(initial, rrInitialWindowStart(day, zone, source, at(1), at(7), at(21)))
        }
    }

    @Test fun liveWindowKeepsTheMinimumNightLengthAndTimeLimit() {
        assertEquals(at(2), rrInitialWindowStart(day, zone, null, at(5), at(5, 30), at(21)))
        assertEquals(at(5), rrInitialWindowStart(day, zone, null, at(5), at(5, 30) + 1, at(21)))
        assertEquals(at(1), rrInitialWindowStart(day, zone, null, null, null, at(3, 59)))
    }
}
