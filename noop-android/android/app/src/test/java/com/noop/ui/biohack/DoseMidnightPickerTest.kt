package com.noop.ui.biohack

import com.noop.biohack.logicalDay
import com.noop.ui.capture.boundEditedDoseEpochSec
import com.noop.ui.capture.resolvePickedWallTimeState
import com.noop.ui.capture.validateCaptureSaveEpochSec
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Verifies BUG-01 (PT-1): civil date preservation across `00:00..04:00` in [resolvePickedWallTimeState]
 * for both new (`editing = false`) and edited (`editing = true`) doses.
 */
class DoseMidnightPickerTest {

    private val laZone: ZoneId = ZoneId.of("America/Los_Angeles")
    private val dec7: LocalDate = LocalDate.of(2026, 12, 7)

    private fun at(date: LocalDate, hour: Int, minute: Int): Long =
        ZonedDateTime.of(date, java.time.LocalTime.of(hour, minute), laZone).toEpochSecond()

    private fun resolvePickedDoseTimeEpochSec(
        epoch: Long,
        hour: Int,
        minute: Int,
        zone: ZoneId,
        editing: Boolean,
        nowEpochSec: Long,
    ): Long? {
        val state = resolvePickedWallTimeState(epoch, hour, minute, zone, editing)
        val candidate = validateCaptureSaveEpochSec(state, zone) ?: return null
        return if (editing) boundEditedDoseEpochSec(candidate, epoch, nowEpochSec) else candidate
    }

    @Test
    fun pickingEarlyMorningHoursOnCivilDateNeverRollsPlusOneDayWhenCreating() {
        val currentDec7Afternoon = at(dec7, 14, 0)
        val nowDec7Evening = at(dec7, 20, 0)

        for ((h, m) in listOf(0 to 0, 0 to 30, 3 to 59, 4 to 0)) {
            val picked = resolvePickedDoseTimeEpochSec(
                epoch = currentDec7Afternoon,
                hour = h,
                minute = m,
                zone = laZone,
                editing = false,
                nowEpochSec = nowDec7Evening,
            )
            assertEquals(
                "Expected Dec 7 $h:$m without +1d rollover",
                at(dec7, h, m),
                picked,
            )
        }
    }

    @Test
    fun pickingEarlyMorningHoursWhenEditingPreservesCivilDateWithoutClampingOrShifting() {
        val currentDec7Afternoon = at(dec7, 14, 0)
        val nowDec7Evening = at(dec7, 20, 0)

        for ((h, m) in listOf(0 to 0, 0 to 30, 3 to 59, 4 to 0)) {
            val picked = resolvePickedDoseTimeEpochSec(
                epoch = currentDec7Afternoon,
                hour = h,
                minute = m,
                zone = laZone,
                editing = true,
                nowEpochSec = nowDec7Evening,
            )
            assertEquals(
                "Expected editing Dec 7 dose to $h:$m stay on Dec 7",
                at(dec7, h, m),
                picked,
            )
        }

        // Starting directly from 00:30 Dec 7 and picking 04:00 Dec 7 must remain Dec 7 (never pull back to Dec 6).
        val currentDec7AfterMidnight = at(dec7, 0, 30)
        assertEquals(
            at(dec7, 4, 0),
            resolvePickedDoseTimeEpochSec(
                epoch = currentDec7AfterMidnight,
                hour = 4,
                minute = 0,
                zone = laZone,
                editing = true,
                nowEpochSec = at(dec7, 4, 15),
            ),
        )
        assertEquals(
            at(dec7, 4, 0),
            resolvePickedDoseTimeEpochSec(
                epoch = currentDec7AfterMidnight,
                hour = 4,
                minute = 0,
                zone = laZone,
                editing = false,
                nowEpochSec = at(dec7, 4, 15),
            ),
        )
    }

    @Test
    fun tenPastMidnightBelongsToThePreviousLogicalDay() {
        // A new dose at 00:10 is anchored on logicalDay(00:10) = Dec 6. (The quick-step helpers were never wired
        // to a live screen and are gone.)
        val dec6 = LocalDate.of(2026, 12, 6)
        val captureLogicalDay = logicalDay(LocalDateTime.of(2026, 12, 7, 0, 10).atZone(laZone))
        assertEquals(dec6, captureLogicalDay)
    }
}
