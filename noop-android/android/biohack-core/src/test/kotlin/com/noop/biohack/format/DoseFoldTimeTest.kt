package com.noop.biohack.format

import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class DoseFoldTimeTest {
    private val denver = ZoneId.of("America/Denver")
    private val day = LocalDate.of(2026, 11, 1)
    private val first = 1_793_518_200L
    private val second = 1_793_521_800L
    private val amount = GooseFormatter.amount(0.25, DoseUnit.MG)
    private val dose = GooseSavedDose(amount, "Semaglutide", Route.SUBCUTANEOUS)

    @Test fun previewNamesTheChosenOccurrenceBeforeAndAfterRecordingTheOffset() {
        for ((instant, ordinal) in listOf(first to "first", second to "second")) {
            val offset = denver.rules.getOffset(java.time.Instant.ofEpochSecond(instant)).totalSeconds
            for (saved in listOf(null, offset)) {
                val preview = GooseFormatter.savedSentence(listOf(dose), instant, denver, day, saved).single()
                assertTrue(preview, preview.endsWith(", Sun 1 Nov, 01:30 (the $ordinal time)"))
            }
        }
    }

    @Test fun takenAndDeleteRetainTheOccurrenceOfTheExactDose() {
        for ((instant, ordinal) in listOf(first to "first", second to "second")) {
            val offset = denver.rules.getOffset(java.time.Instant.ofEpochSecond(instant)).totalSeconds
            val clock = "01:30 (the $ordinal time)"
            assertEquals("$clock, subcutaneous", GooseFormatter.takenDetail(instant, dose.route, true, true, denver, offset))
            assertEquals("Delete 0.25 mg, Sun 1 Nov, $clock", GooseFormatter.deleteDoseButton(amount, instant, denver, day, offset))
        }
    }

    @Test fun aHalfHourOverlapUsesTheTwoActualInstants() {
        val zone = ZoneId.of("Australia/Lord_Howe")
        val local = LocalDate.of(2026, 4, 5).atTime(1, 45, 37)
        val instants = zone.rules.getValidOffsets(local).map { local.toEpochSecond(it) }.sorted()
        assertEquals(1_800L, instants.last() - instants.first())
        assertEquals(
            listOf("01:45 (the first time), oral", "01:45 (the second time), oral"),
            instants.map { GooseFormatter.takenDetail(it, Route.ORAL, false, true, zone) },
        )
    }

    @Test fun ordinaryTravelAndUnlocatedClocksKeepTheirLabels() {
        val perth = ZoneOffset.ofHours(8).totalSeconds
        assertEquals("02:30, oral", GooseFormatter.takenDetail(second + 3600, Route.ORAL, false, true, denver))
        assertEquals("15:30 Perth time, oral", GooseFormatter.takenDetail(first, Route.ORAL, false, true, denver, perth, "Perth"))
        assertEquals("15:30 local time, oral", GooseFormatter.takenDetail(first, Route.ORAL, false, true, denver, perth))
        assertEquals("01:30, oral", GooseFormatter.takenDetail(first, Route.ORAL, false, true, ZoneOffset.ofHours(-6)))
        assertEquals("Sun 1 Nov, 01:30", GooseFormatter.dateTime(first, denver, day))
    }
}
