package com.noop.ui.biohack

import com.noop.core.CoreBiohackException
import com.noop.data.CheckInNotWhole
import com.noop.data.CheckInPart
import com.noop.data.CheckInWrite
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** `data-26`: a check-in that stops half way says what is stored and what is not, and never prints the error. */
class CheckInNotWholeTest {
    private val whole = listOf(CheckInPart.Caffeine, CheckInPart.MealTime, CheckInPart.Answers)
    private val ofSqlite = CoreBiohackException("biohack.metabolicWrite: SQLite error 11: database disk image is malformed")

    private fun words(failsAt: CheckInPart, error: Exception): String? {
        val written = mutableListOf<CheckInPart>()
        val checkIn = CheckInWrite(whole)
        val said = assertThrows(CheckInNotWhole::class.java) {
            runBlocking { for (part in whole) checkIn.write(part) { if (part == failsAt) throw error else written += part } }
        }
        assertEquals("nothing is written after the part that failed", whole.takeWhile { it != failsAt }, written)
        return said.message
    }

    @Test fun nothingIsStoredWhenTheFirstPartFails() =
        assertEquals("Not saved. Goose could not write this to your dose journal. Try again", words(CheckInPart.Caffeine, ofSqlite))

    @Test fun theDosesAreNamedWhenTheMealTimeFails() = assertEquals(
        "Saved: caffeine. Not saved: meal time and answers. Goose could not write this to your dose journal. Try again",
        words(CheckInPart.MealTime, ofSqlite),
    )

    @Test fun theAnswersAreNotInTheDoseJournal() = assertEquals(
        "Saved: caffeine and meal time. Not saved: answers. Try again",
        words(CheckInPart.Answers, IllegalStateException("disk I/O error")),
    )
}
