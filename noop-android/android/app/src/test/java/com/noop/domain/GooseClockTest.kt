package com.noop.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class GooseClockTest {

    @Test
    fun logicalDayRollsOverAtFourAmLocal() {
        val zone = ZoneId.of("UTC")
        val day = LocalDate.of(2026, 6, 15)

        val atMidnight = ZonedDateTime.of(2026, 6, 15, 0, 0, 0, 0, zone).toInstant()
        val at0359 = ZonedDateTime.of(2026, 6, 15, 3, 59, 59, 0, zone).toInstant()
        val at0400 = ZonedDateTime.of(2026, 6, 15, 4, 0, 0, 0, zone).toInstant()
        val at2359 = ZonedDateTime.of(2026, 6, 15, 23, 59, 0, 0, zone).toInstant()

        assertEquals(day.minusDays(1), GooseSessionClocks.fixed(atMidnight, zone).capture().logicalDay)
        assertEquals(day.minusDays(1), GooseSessionClocks.fixed(at0359, zone).capture().logicalDay)
        assertEquals(day, GooseSessionClocks.fixed(at0400, zone).capture().logicalDay)
        assertEquals(day, GooseSessionClocks.fixed(at2359, zone).capture().logicalDay)
    }

    @Test
    fun logicalDayHandlesSpringForwardAndFallBackDstBoundaries() {
        val ny = ZoneId.of("America/New_York")

        // 2026-03-08: spring forward (02:00 -> 03:00, 23-hour day)
        val spring0359 = ZonedDateTime.of(2026, 3, 8, 3, 59, 0, 0, ny).toInstant()
        val spring0400 = ZonedDateTime.of(2026, 3, 8, 4, 0, 0, 0, ny).toInstant()
        assertEquals(LocalDate.of(2026, 3, 7), GooseSessionClocks.fixed(spring0359, ny).capture().logicalDay)
        assertEquals(LocalDate.of(2026, 3, 8), GooseSessionClocks.fixed(spring0400, ny).capture().logicalDay)

        val (springStart, springEnd) = localDayBoundsEpoch(LocalDate.of(2026, 3, 8), ny)
        assertEquals(23L * 3600L, springEnd - springStart)

        // 2026-11-01: fall back (01:00 repeated, 25-hour day)
        val fall0130First = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ny).withEarlierOffsetAtOverlap().toInstant()
        val fall0130Second = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ny).withLaterOffsetAtOverlap().toInstant()
        val fall0359 = ZonedDateTime.of(2026, 11, 1, 3, 59, 0, 0, ny).toInstant()
        val fall0400 = ZonedDateTime.of(2026, 11, 1, 4, 0, 0, 0, ny).toInstant()

        assertEquals(LocalDate.of(2026, 10, 31), GooseSessionClocks.fixed(fall0130First, ny).capture().logicalDay)
        assertEquals(LocalDate.of(2026, 10, 31), GooseSessionClocks.fixed(fall0130Second, ny).capture().logicalDay)
        assertEquals(LocalDate.of(2026, 10, 31), GooseSessionClocks.fixed(fall0359, ny).capture().logicalDay)
        assertEquals(LocalDate.of(2026, 11, 1), GooseSessionClocks.fixed(fall0400, ny).capture().logicalDay)

        val (fallStart, fallEnd) = localDayBoundsEpoch(LocalDate.of(2026, 11, 1), ny)
        assertEquals(25L * 3600L, fallEnd - fallStart)
    }

    @Test
    fun localDayBoundsEpochHandlesHalfHourDstZoneAndNowMatchesInstant() {
        val lordHowe = ZoneId.of("Australia/Lord_Howe")
        val spring = localDayBoundsEpoch(LocalDate.of(2026, 10, 4), lordHowe)
        val fall = localDayBoundsEpoch(LocalDate.of(2026, 4, 5), lordHowe)
        assertEquals(23L * 3600L + 1800L, spring.second - spring.first)
        assertEquals(24L * 3600L + 1800L, fall.second - fall.first)

        val clock = GooseSessionClocks.fixed(Instant.parse("2026-10-04T03:59:59Z"))
        val before = clock.now()
        val actual = GooseSessionClocks.withScoped(clock) { logicalDayNow(ZoneId.of("UTC")) }
        val expected = logicalDay(before, ZoneId.of("UTC"))
        val after = logicalDay(clock.now(), ZoneId.of("UTC"))
        assertEquals(LocalDate.of(2026, 10, 3), actual)
        assertEquals(expected, actual)
        assertEquals(after, actual)
    }
}
