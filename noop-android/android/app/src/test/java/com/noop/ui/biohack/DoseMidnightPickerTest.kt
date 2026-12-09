package com.noop.ui.biohack

import com.noop.ui.logicalDay
import com.noop.ui.today.stepCaptureEpochSec
import com.noop.ui.today.stepEditedDoseEpochSec
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Verifies BUG-01 (PT-1): civil date preservation across `00:00..04:00` in [resolvePickedDoseTimeEpochSec]
 * for both new (`editing = false`) and edited (`editing = true`) doses, plus `-15m` / `-30m` stepping across midnight.
 */
class DoseMidnightPickerTest {

    private val laZone: ZoneId = ZoneId.of("America/Los_Angeles")
    private val dec7: LocalDate = LocalDate.of(2026, 12, 7)

    private fun at(date: LocalDate, hour: Int, minute: Int): Long =
        ZonedDateTime.of(date, java.time.LocalTime.of(hour, minute), laZone).toEpochSecond()

    @Test
    fun pickingEarlyMorningHoursOnCivilDateNeverRollsPlusOneDayWhenCreating() {
        val currentDec7Afternoon = at(dec7, 14, 0)
        val nowDec7Evening = at(dec7, 20, 0)

        for ((h, m) in listOf(0 to 0, 0 to 30, 3 to 59, 4 to 0)) {
            val picked = resolvePickedDoseTimeEpochSec(
                currentEpochSec = currentDec7Afternoon,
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
                currentEpochSec = currentDec7Afternoon,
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
                currentEpochSec = currentDec7AfterMidnight,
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
                currentEpochSec = currentDec7AfterMidnight,
                hour = 4,
                minute = 0,
                zone = laZone,
                editing = false,
                nowEpochSec = at(dec7, 4, 15),
            ),
        )
    }

    @Test
    fun steppingMinus15AndMinus30MinutesAcrossMidnightWorksForBothEditAndNew() {
        val dec6 = LocalDate.of(2026, 12, 6)
        val dec7At0010 = at(dec7, 0, 10)
        val nowDec7At0030 = at(dec7, 0, 30)

        // Edited dose step across midnight
        assertEquals(at(dec6, 23, 55), stepEditedDoseEpochSec(dec7At0010, -900L, nowDec7At0030))
        assertEquals(at(dec6, 23, 40), stepEditedDoseEpochSec(dec7At0010, -1_800L, nowDec7At0030))

        // New dose step across midnight anchored on logicalDay(00:10) = Dec 6
        val captureLogicalDay = logicalDay(LocalDateTime.of(2026, 12, 7, 0, 10).atZone(laZone))
        assertEquals(dec6, captureLogicalDay)
        assertEquals(at(dec6, 23, 55), stepCaptureEpochSec(dec7At0010, -900L, captureLogicalDay, laZone))
        assertEquals(at(dec6, 23, 40), stepCaptureEpochSec(dec7At0010, -1_800L, captureLogicalDay, laZone))
    }
}
