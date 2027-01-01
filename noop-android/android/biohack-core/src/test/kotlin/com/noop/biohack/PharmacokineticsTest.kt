package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM verification of meal-to-bedtime autonomic classification in `:biohack-core`.
 * Caffeine decay and bedtime assessment assertions live in `NoopCoreTests/CorePkTests.swift` and `:app` `CorePkTest.kt`.
 */
class PharmacokineticsTest {

    @Test
    fun mealToBedtimeClassificationAndNocturnalRhrNadirAlignment() {
        val bedtime = 1_700_050_000L

        val optimal = Pharmacokinetics.classifyMealTiming(
            lastMealEpochSec = bedtime - (3.5 * 3600.0).toLong(),
            bedtimeEpochSec = bedtime,
            rhrNadirOffsetHours = 3.2,
        )
        assertEquals(MealTimingClass.OPTIMAL_FASTED, optimal.classification)
        assertEquals(3.5, optimal.lastMealToBedtimeHours, 0.01)
        assertFalse(optimal.countsAsConfounder)
        assertEquals(false, optimal.nadirDelayed)

        val borderline = Pharmacokinetics.classifyMealTiming(
            lastMealEpochSec = bedtime - (2.4 * 3600.0).toLong(),
            bedtimeEpochSec = bedtime,
        )
        assertEquals(MealTimingClass.BORDERLINE, borderline.classification)
        assertFalse(borderline.countsAsConfounder)

        val late = Pharmacokinetics.classifyMealTiming(
            lastMealEpochSec = bedtime - (1.2 * 3600.0).toLong(),
            bedtimeEpochSec = bedtime,
            rhrNadirOffsetHours = 5.4,
        )
        assertEquals(MealTimingClass.LATE_MEAL, late.classification)
        assertTrue(late.countsAsConfounder)
        assertEquals(true, late.nadirDelayed)
        assertTrue(late.summary.contains("delayed RHR nadir"))
    }
}
