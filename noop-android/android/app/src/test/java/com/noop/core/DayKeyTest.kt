package com.noop.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class DayKeyTest {

    @Test
    fun formatsUtcVsExplicitZoneAcrossMidnightBoundary() {
        // 2026-07-12T02:30:00Z is 2026-07-12 in UTC and Tokyo (+9), but 2026-07-11 in New York (-4 EDT).
        val instant = Instant.parse("2026-07-12T02:30:00Z")
        val epochMs = instant.toEpochMilli()
        val epochSec = instant.epochSecond

        assertEquals("2026-07-12", DayKey.formatUtc(epochMs))
        assertEquals("2026-07-12", DayKey.formatUtcEpochSec(epochSec))
        assertEquals("2026-07-12", DayKey.format(epochMs, ZoneId.of("Asia/Tokyo")))
        assertEquals("2026-07-11", DayKey.format(epochMs, ZoneId.of("America/New_York")))
        assertEquals("2026-07-11", DayKey.formatEpochSec(epochSec, ZoneId.of("America/New_York")))
    }

    @Test
    fun formatsLocalDateAndToday() {
        val date = LocalDate.of(2026, 2, 28)
        assertEquals("2026-02-28", DayKey.format(date))
        assertTrue(Regex("""\d{4}-\d{2}-\d{2}""").matches(DayKey.today()))
        assertTrue(Regex("""\d{4}-\d{2}-\d{2}""").matches(DayKey.todayUtc()))
    }

    @Test
    fun parsesValidDayKeysAndRejectsInvalidInputs() {
        assertEquals(LocalDate.of(2026, 7, 12), DayKey.parseOrNull("2026-07-12"))
        assertEquals(LocalDate.of(2024, 2, 29), DayKey.parseOrNull("2024-02-29"))

        assertNull(DayKey.parseOrNull(""))
        assertNull(DayKey.parseOrNull("not-a-date"))
        assertNull(DayKey.parseOrNull("2026-13-01"))
        assertNull(DayKey.parseOrNull("2026-02-30"))
        assertNull(DayKey.parseOrNull("2025-02-29"))
        assertNull(DayKey.parseOrNull("2026/07/12"))
        assertNull(DayKey.parseOrNull("2026-7-2"))
    }

    @Test
    fun parsesEpochMsInUtcAndExplicitZone() {
        val utcMs = DayKey.parseUtcEpochMsOrNull("2026-07-12")
        assertEquals(Instant.parse("2026-07-12T00:00:00Z").toEpochMilli(), utcMs)

        val nyZone = ZoneId.of("America/New_York")
        val nyMs = DayKey.parseEpochMsOrNull("2026-07-12", nyZone)
        assertEquals(Instant.parse("2026-07-12T04:00:00Z").toEpochMilli(), nyMs)

        assertNull(DayKey.parseEpochMsOrNull("invalid", ZoneOffset.UTC))
    }

    @Test
    fun concurrentMultiThreadStressSafety() {
        val threads = 8
        val iterations = 1_000
        val pool = Executors.newFixedThreadPool(threads)
        val baseDate = LocalDate.of(2024, 1, 1)
        try {
            val tasks = (0 until threads).map { worker ->
                Callable {
                    for (i in 0 until iterations) {
                        val expectedDate = baseDate.plusDays(((worker * 31 + i) % 900).toLong())
                        val formatted = DayKey.format(expectedDate)
                        val parsed = DayKey.parseOrNull(formatted)
                        if (parsed != expectedDate) {
                            throw AssertionError("Mismatch on thread $worker iter $i: expected=$expectedDate parsed=$parsed formatted=$formatted")
                        }
                        val utcMs = DayKey.parseUtcEpochMsOrNull(formatted)
                            ?: throw AssertionError("Null utcMs for $formatted")
                        val roundTrip = DayKey.formatUtc(utcMs)
                        if (roundTrip != formatted) {
                            throw AssertionError("Round-trip mismatch: $formatted != $roundTrip")
                        }
                    }
                    true
                }
            }
            val futures = pool.invokeAll(tasks)
            for (f in futures) {
                assertTrue(f.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
