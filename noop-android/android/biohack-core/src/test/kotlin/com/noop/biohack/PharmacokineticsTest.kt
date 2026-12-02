package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PharmacokineticsTest {

    @Test
    fun caffeineHalfLifeDecayFollowsExact5Point5HourCurve() {
        val t0 = 1_700_000_000L
        val halfLifeSec = (5.5 * 3600.0).toLong()

        assertEquals(0.0, Pharmacokinetics.residualFromSingleDose(200.0, t0, t0 - 60L, 5.5), 1e-9)
        assertEquals(200.0, Pharmacokinetics.residualFromSingleDose(200.0, t0, t0, 5.5), 1e-9)
        assertEquals(100.0, Pharmacokinetics.residualFromSingleDose(200.0, t0, t0 + halfLifeSec, 5.5), 1e-6)
        assertEquals(50.0, Pharmacokinetics.residualFromSingleDose(200.0, t0, t0 + 2 * halfLifeSec, 5.5), 1e-6)
        assertEquals(25.0, Pharmacokinetics.residualFromSingleDose(200.0, t0, t0 + 3 * halfLifeSec, 5.5), 1e-6)
    }

    @Test
    fun multiDoseCaffeineBedtimeAssessmentClassifiesRiskTiersAndMonotonicDecay() {
        val morning8am = 1_700_000_000L
        val afternoon2pm = morning8am + 6 * 3600L
        val late5pm = morning8am + 9 * 3600L
        val bedtime1030pm = morning8am + (14.5 * 3600.0).toLong()

        val morningOnly = listOf(
            DoseEvent("c1", "caffeine", "Caffeine", 150.0, morning8am, Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS),
        )
        val lowRisk = Pharmacokinetics.assessCaffeineAtBedtime(morningOnly, bedtime1030pm)
        assertEquals(CaffeineRiskTier.LOW, lowRisk.riskTier)
        assertTrue(lowRisk.residualMgAtBedtime < 50.0)

        val afternoonStacked = morningOnly + DoseEvent(
            "c2",
            "caffeine",
            "Caffeine",
            120.0,
            afternoon2pm,
            Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
        )
        val moderateRisk = Pharmacokinetics.assessCaffeineAtBedtime(afternoonStacked, bedtime1030pm)
        assertEquals(CaffeineRiskTier.MODERATE, moderateRisk.riskTier)
        assertTrue(moderateRisk.residualMgAtBedtime in 50.0..100.0)

        val lateEspresso = afternoonStacked + DoseEvent(
            "c3",
            "caffeine",
            "Caffeine",
            120.0,
            late5pm,
            Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
        )
        val highRisk = Pharmacokinetics.assessCaffeineAtBedtime(lateEspresso, bedtime1030pm)
        assertEquals(CaffeineRiskTier.HIGH, highRisk.riskTier)
        assertTrue(highRisk.residualMgAtBedtime >= 100.0)

        // Decay curve after final dose is strictly non-increasing
        val curve = Pharmacokinetics.decayCurve(lateEspresso, late5pm, bedtime1030pm, stepMinutes = 30, compoundIdFilter = "caffeine")
        assertTrue(curve.size >= 10)
        for (i in 1 until curve.size) {
            assertTrue(curve[i].remainingMg <= curve[i - 1].remainingMg + 1e-9)
        }
    }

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
