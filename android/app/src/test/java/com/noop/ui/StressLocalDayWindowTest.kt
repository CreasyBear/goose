package com.noop.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class StressLocalDayWindowTest {
    private val berlin = ZoneId.of("Europe/Berlin")

    /** The clocks go forward at 02:00 on the 29th, which is still the day of the 28th. */
    @Test
    fun theDayTheClocksGoForwardHasTwentyThreeHours() {
        val window = stressLocalDayWindow(LocalDate.of(2026, 3, 28), berlin)

        assertEquals(Instant.parse("2026-03-28T03:00:00Z").epochSecond, window.fromEpochSecond)
        assertEquals(Instant.parse("2026-03-29T01:59:59Z").epochSecond, window.toEpochSecondInclusive)
        assertEquals(23 * 60 * 60L, window.durationSeconds)
        assertEquals(60 * 60, window.offsetSeconds)
    }

    @Test
    fun theDayTheClocksGoBackHasTwentyFiveHours() {
        val window = stressLocalDayWindow(LocalDate.of(2026, 10, 24), berlin)

        assertEquals(Instant.parse("2026-10-24T02:00:00Z").epochSecond, window.fromEpochSecond)
        assertEquals(Instant.parse("2026-10-25T02:59:59Z").epochSecond, window.toEpochSecondInclusive)
        assertEquals(25 * 60 * 60L, window.durationSeconds)
        assertEquals(2 * 60 * 60, window.offsetSeconds)
    }

    @Test
    fun ordinaryDayRemainsTwentyFourHours() {
        val window = stressLocalDayWindow(LocalDate.of(2026, 2, 10), berlin)

        assertEquals(24 * 60 * 60L, window.durationSeconds)
    }

    @Test
    fun containingWindowUsesTheSuppliedDeviceZoneAndFourAmRollover() {
        // 2026-03-29T22:30:00Z is 2026-03-30 00:30 CEST (pre-04:00 -> logical day 2026-03-29)
        val preRollover = Instant.parse("2026-03-29T22:30:00Z")
        val preWindow = stressLocalDayWindowContaining(preRollover.epochSecond, berlin)
        assertEquals(LocalDate.of(2026, 3, 29), preWindow.day)
        assertEquals(ZonedDateTime.of(2026, 3, 29, 4, 0, 0, 0, berlin).toEpochSecond(), preWindow.fromEpochSecond)
        assertEquals(ZonedDateTime.of(2026, 3, 30, 3, 59, 59, 0, berlin).toEpochSecond(), preWindow.toEpochSecondInclusive)
        assertTrue(preRollover.epochSecond in preWindow.fromEpochSecond..preWindow.toEpochSecondInclusive)

        // 2026-03-30T02:30:00Z is 2026-03-30 04:30 CEST (post-04:00 -> logical day 2026-03-30)
        val postRollover = Instant.parse("2026-03-30T02:30:00Z")
        val postWindow = stressLocalDayWindowContaining(postRollover.epochSecond, berlin)
        assertEquals(LocalDate.of(2026, 3, 30), postWindow.day)
        assertEquals(ZonedDateTime.of(2026, 3, 30, 4, 0, 0, 0, berlin).toEpochSecond(), postWindow.fromEpochSecond)
        assertEquals(ZonedDateTime.of(2026, 3, 31, 3, 59, 59, 0, berlin).toEpochSecond(), postWindow.toEpochSecondInclusive)
        assertTrue(postRollover.epochSecond in postWindow.fromEpochSecond..postWindow.toEpochSecondInclusive)

        // Explicit 02:30 AWST check: window day == D-1 AND window contains 02:30 epochSecond.
        val perth = ZoneId.of("Australia/Perth")
        val earlyMorning = ZonedDateTime.of(2026, 5, 2, 2, 30, 0, 0, perth).toEpochSecond()
        val earlyWindow = stressLocalDayWindowContaining(earlyMorning, perth)
        assertEquals(LocalDate.of(2026, 5, 1), earlyWindow.day)
        assertTrue(earlyMorning in earlyWindow.fromEpochSecond..earlyWindow.toEpochSecondInclusive)
    }
}
