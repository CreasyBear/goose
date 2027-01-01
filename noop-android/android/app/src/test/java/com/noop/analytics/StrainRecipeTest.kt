package com.noop.analytics

import com.noop.data.HrSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R5-14c `effort.curve2438.v2` on the JVM twin (`EffortScore`): v1's curve, plus day readings below 50 %HRR outside
 * workouts at 0.30 of their weight. 1 Hz, RHR 50, HRmax 186. Synthetic.
 */
class StrainRecipeTest {
    private fun trace(vararg segments: Pair<Int, Int>): List<HrSample> {
        var ts = 0L
        return segments.flatMap { (seconds, bpm) -> (0 until seconds).map { HrSample("synthetic", ts++, bpm) } }
    }

    private fun score(hr: List<HrSample>, li: EffortScore.LowIntensity) =
        EffortScore.score(hr, maxHR = 186.0, restingHR = 50.0, lowIntensity = li)

    private fun strain21(r: EffortScore.EffortResult) = EffortScore.effortScore21(r.load!!)
    private val day = EffortScore.LowIntensity.CountedIn(emptyList())

    @Test
    fun recipeIsV2WithTheStaticSubFloorWeight() {
        assertEquals("effort.curve2438.v2", EffortScore.EFFORT_RECIPE_ID)
        assertEquals(0.30, EffortScore.effortOutsideWorkoutSubFloorWeight, 0.0)
    }

    @Test
    fun anOrdinaryDayIsNotAFalseZero() {
        val desk = score(trace(8 * 3600 to 48, 16 * 3600 to 70), day)
        assertEquals(1.657, strain21(desk), 0.005)
        assertEquals(86_400, desk.uncountedLowIntensity)
        val walk = score(trace(8 * 3600 to 48, 7 * 3600 to 70, 2 * 3600 to 115, 7 * 3600 to 70), day)
        assertEquals(6.469, strain21(walk), 0.005)
    }

    /** A workout reads every reading in full, as v1 did: its load is v1's, written out, bit for bit. */
    @Test
    fun aWorkoutIsV1BitForBit() {
        val hr = trace(900 to 150, 900 to 160, 900 to 170)
        var v1 = 0.0
        for (s in hr) v1 += EffortScore.effortWeight(StrainScorer.pctHRR(s.bpm.toDouble(), 50.0, 136.0)) * (1.0 / 60.0)
        val r = score(hr, EffortScore.LowIntensity.Counted)
        assertEquals(v1.toRawBits(), r.load!!.toRawBits())
        assertEquals(15.533, strain21(r), 0.0005)
    }

    @Test
    fun reorderingSubFloorSegmentsMovesNothing() {
        val a = score(trace(3600 to 60, 3600 to 70, 3600 to 80, 3600 to 90), day)
        val b = score(trace(3600 to 90, 3600 to 60, 3600 to 80, 3600 to 70), day)
        assertEquals(a.value!!, b.value!!, 0.0)
        assertEquals(a.load!!, b.load!!, 1e-9)
    }

    @Test
    fun onlyLiftingIsStrength() {
        assertTrue(EffortScore.isStrengthLifting("Weightlifting"))
        assertTrue(EffortScore.isStrengthLifting("Strength Trainer"))
        for (sport in listOf("Yoga", "Plank hold", "Running", "Functional fitness", "Sailing")) {
            assertTrue(sport, !EffortScore.isStrengthLifting(sport))
        }
    }
}
