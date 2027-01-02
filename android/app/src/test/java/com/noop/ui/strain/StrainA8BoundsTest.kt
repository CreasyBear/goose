package com.noop.ui.strain

import com.noop.domain.GooseLogic

import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** REAL-NOOPBAK A8: strain stored with 16 decimals, and up to 22 workout rows per day before de-duplication. */
class StrainA8BoundsTest {

    @Test
    fun `a 16-decimal strain shows one decimal`() {
        assertEquals("13.4", GooseLogic.formatStrain(13.4123456789012345))
        assertEquals("21.0", GooseLogic.formatStrain(23.999999999999996))
        val fromEffort = GooseLogic.formatStrainFromEffort(7.123456789012345)
        assertTrue(fromEffort, Regex("""\d{1,2}\.\d""").matches(fromEffort))
    }

    @Test
    fun `22 rows of 11 sessions recorded by the strap and by Health Connect show as 11`() {
        val dayStart = 1_796_000_000L
        val rows = (0 until 11).flatMap { i ->
            val start = dayStart + i * 3_600L
            listOf(
                WorkoutRow("my-whoop", start, start + 1_800L, "Running", "whoop", durationS = 1_800.0, avgHr = 150, maxHr = 172, strain = 10.0 + i + 0.123456789012345),
                // Health Connect's copy of the same run: a minute late, thinner, the same sport.
                WorkoutRow("health-connect", start + 60L, start + 1_740L, "Running", "health-connect", durationS = 1_680.0),
            )
        }
        assertEquals(22, rows.size)

        val shown = strainDayWorkouts(rows)
        assertEquals(11, shown.size)
        // The richer strap row is the one kept, so the list and its count agree on the same sessions.
        assertTrue(shown.all { it.source == "whoop" })
        assertEquals(shown, strainDayWorkouts(shown))
    }

    @Test
    fun `two different sessions on one day are both kept`() {
        val start = 1_796_000_000L
        val rows = listOf(
            WorkoutRow("my-whoop", start, start + 1_800L, "Running", "whoop"),
            WorkoutRow("health-connect", start + 7_200L, start + 9_000L, "Running", "health-connect"),
            WorkoutRow("health-connect", start + 60L, start + 1_700L, "Cycling", "health-connect"),
        )
        assertEquals(3, strainDayWorkouts(rows).size)
    }
}
