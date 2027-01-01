package com.noop.ui.goose


import com.noop.domain.logicalDay
import com.noop.biohack.captureInstantSec
import com.noop.biohack.captureWindowSec
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.parseCaptureTimeState
import com.noop.ui.capture.resolveDefaultCaptureEpochSec
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** A log made in the small hours is stored at the real instant and filed under the logical day that started the evening before. */
class CaptureLogicalDayTest {
    /** A typed "HH:mm" on [date]'s page, as the capture sheet resolves it (the earlier instant of a repeated hour). */
    private fun pickedEpochSec(hm: String, date: LocalDate, zone: java.time.ZoneId, logical: Boolean = true): Long? {
        val window = captureWindowSec(date, zone, logical)
        return when (val state = parseCaptureTimeState(hm, date, zone, logical)) {
            is CaptureTimeState.Resolved -> state.instant.epochSecond.coerceIn(window)
            is CaptureTimeState.Repeated -> state.earlierInstant.epochSecond.coerceIn(window)
            else -> null
        }
    }

    private val sydney = ZoneId.of("Australia/Sydney")
    private val logicalPage = LocalDate.of(2027, 4, 3) // Sun 4 Apr 02:00 still shows Sat 3 Apr
    private fun at(h: Int, m: Int, day: Int = 4) = ZonedDateTime.of(2027, 4, day, h, m, 0, 0, sydney)

    @Test
    fun nowAt0200_isStoredAsTheRealInstant_notTwentyFourHoursEarly() {
        val now = at(2, 0)
        assertEquals(now.toEpochSecond(), resolveDefaultCaptureEpochSec(logicalPage, now.toInstant(), sydney))
    }


    @Test
    fun aPickedEarlyHourOnTheLogicalDaysPage_meansTheMorningAfterThatEvening() {
        assertEquals(at(2, 0).toEpochSecond(), pickedEpochSec("02:00", logicalPage, sydney))
        assertEquals(at(2, 30).toEpochSecond(), pickedEpochSec("02:30", logicalPage, sydney))
        assertEquals(at(22, 0, day = 3).toEpochSecond(), pickedEpochSec("22:00", logicalPage, sydney))
    }

    @Test
    fun theLogicalDayRunsFourToFour_andOnTheFallBackNightEndsWhereLogicalDayRolls() {
        val plain = LocalDate.of(2027, 3, 20)
        val w = captureWindowSec(plain, sydney)
        assertEquals(ZonedDateTime.of(2027, 3, 20, 4, 0, 0, 0, sydney).toEpochSecond(), w.first)
        assertEquals(ZonedDateTime.of(2027, 3, 21, 4, 0, 0, 0, sydney).toEpochSecond() - 1L, w.last)
        assertEquals(ZonedDateTime.of(2027, 3, 21, 2, 0, 0, 0, sydney).toEpochSecond(), captureInstantSec(plain, java.time.LocalTime.of(2, 0), sydney))
        // The window's last second and the next second belong to different pages, by the app's own logicalDay.
        val night = captureWindowSec(logicalPage, sydney)
        assertEquals(logicalPage, com.noop.domain.logicalDay(java.time.Instant.ofEpochSecond(night.last).atZone(sydney)))
        assertEquals(logicalPage.plusDays(1), com.noop.domain.logicalDay(java.time.Instant.ofEpochSecond(night.last + 1).atZone(sydney)))
    }

    @Test
    fun aDayViewedLater_keepsTheWallClockTimeOnThatDay() {
        val past = LocalDate.of(2027, 3, 20)
        assertEquals(ZonedDateTime.of(2027, 3, 20, 9, 15, 0, 0, sydney).toEpochSecond(),
            resolveDefaultCaptureEpochSec(past, ZonedDateTime.of(2027, 4, 4, 9, 15, 0, 0, sydney).toInstant(), sydney))
    }

    /** The page is whatever the app's own logicalDay says, so no date is hard-coded for the night under test. */
    private fun defaultOnPageOf(now: ZonedDateTime) =
        resolveDefaultCaptureEpochSec(com.noop.domain.logicalDay(now), now.toInstant(), sydney)

    @Test
    fun everyHalfHourAcrossBothDaylightSavingNights_storesTheRealInstant() {
        listOf(ZonedDateTime.of(2027, 4, 3, 20, 0, 0, 0, sydney), ZonedDateTime.of(2027, 10, 2, 20, 0, 0, 0, sydney)).forEach { start ->
            var t = start.toInstant()
            val end = start.plusHours(16).toInstant()
            while (t < end) {
                assertEquals("at $t", t.epochSecond, defaultOnPageOf(t.atZone(sydney)))
                t = t.plusSeconds(1_800)
            }
        }
    }

    @Test
    fun theDefaultIsNeverInTheFuture() {
        // A page one calendar date ahead of the logical day (reachable by "next day" at 02:00) must not push now 24 h on.
        val now = at(2, 0)
        val nextPage = LocalDate.of(2027, 4, 4)
        assertEquals(now.toEpochSecond(), resolveDefaultCaptureEpochSec(nextPage, now.toInstant(), sydney))
    }

    @Test
    fun editingAFoodEntryAt0200_staysOnItsCalendarDay() {
        val sun = LocalDate.of(2027, 4, 4)
        assertEquals(at(2, 0).toEpochSecond(), pickedEpochSec("02:00", sun, sydney, logical = false))
    }
}
