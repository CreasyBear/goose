package com.noop.ui.strain

import com.noop.data.WorkoutRow
import com.noop.prefs.UnitSystem
import com.noop.ui.GooseSnapshotKeyInputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.LocalDate

/** R5-05 A2: the detail snapshot caches splits computed in one distance unit, so the unit must be in its key. */
class WorkoutDetailSnapshotKeyTest {

    private val inputs = GooseSnapshotKeyInputs("UTC", "strap", 7L, 1L, 1L, 1L)
    private val workout = WorkoutRow("my-whoop", 1_796_000_000L, 1_796_003_600L, "Running", "whoop")
    private val day = LocalDate.of(2026, 12, 6)

    private fun key(unit: UnitSystem) =
        workoutDetailCacheKey(inputs, workout, day, day.plusDays(2).toEpochDay(), day.plusDays(2), false, 190, "p", unit)

    @Test
    fun `switching km and miles misses the cached splits`() {
        assertNotEquals(key(UnitSystem.METRIC), key(UnitSystem.IMPERIAL))
        assertEquals(key(UnitSystem.IMPERIAL), key(UnitSystem.IMPERIAL))
    }
}
