package com.noop.ui.designsystem

import com.noop.data.WorkoutRow
import com.noop.domain.GooseLogic
import com.noop.ui.journal.strainWeekWorkoutStrain
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Strain week's workout rows print the session's strain on WHOOP's 0–21, the number Workout Detail, Today's
 * activity rows and the Day Clock print for the same session. [WorkoutRow.strain] is the stored 0–100 Effort.
 */
class StrainWeekWorkoutStrainTest {

    private fun workout(storedEffort: Double?) = WorkoutRow(
        deviceId = "strap",
        startTs = 1_764_000_000L,
        endTs = 1_764_002_400L,
        sport = "Running",
        source = "strap",
        durationS = 2_400.0,
        avgHr = 148,
        maxHr = 172,
        strain = storedEffort,
    )

    @Test
    fun `a stored Effort of 60 reads 12_6, not 21_0`() {
        assertEquals("12.6", strainWeekWorkoutStrain(workout(60.0)))
        assertEquals("6.3", strainWeekWorkoutStrain(workout(30.0)))
        assertEquals("21.0", strainWeekWorkoutStrain(workout(100.0)))
    }

    @Test
    fun `the week row agrees with every other workout surface`() {
        for (effort in listOf(0.0, 12.0, 47.6, 60.0, 99.9)) {
            val row = workout(effort)
            assertEquals("Effort $effort", GooseLogic.formatSessionStrain(row), strainWeekWorkoutStrain(row))
        }
    }

    @Test
    fun `a session with no strain reads a dash`() {
        assertEquals("—", strainWeekWorkoutStrain(workout(null)))
        assertEquals("—", strainWeekWorkoutStrain(workout(Double.NaN)))
    }
}
