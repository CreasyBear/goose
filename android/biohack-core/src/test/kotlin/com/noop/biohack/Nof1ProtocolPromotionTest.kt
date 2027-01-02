package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Nof1ProtocolPromotionTest {

    @Test
    fun primaryMetricForJournalOutcomeMapsExactEndpointsAndRejectsTotalSleep() {
        assertEquals(PrimaryMetric.HRV_MS, Nof1ProtocolEngine.primaryMetricForJournalOutcome("HRV (ms)"))
        assertEquals(PrimaryMetric.RHR_BPM, Nof1ProtocolEngine.primaryMetricForJournalOutcome("Resting HR"))
        assertEquals(PrimaryMetric.DEEP_SLEEP_MIN, Nof1ProtocolEngine.primaryMetricForJournalOutcome("Deep Sleep"))
        assertEquals(PrimaryMetric.RECOVERY_PCT, Nof1ProtocolEngine.primaryMetricForJournalOutcome("Recovery %"))
        // M3 regression: total "Sleep (min)" must NEVER be mis-mapped to DEEP_SLEEP_MIN
        assertNull(Nof1ProtocolEngine.primaryMetricForJournalOutcome("Sleep (min)"))
        assertNull(Nof1ProtocolEngine.primaryMetricForJournalOutcome("Unknown Metric"))
    }

    @Test
    fun promoteFromJournalImpactBuildsFrozenTrialWithDirectionAndOpensBaselineGate() {
        val rankedPositive = JournalImpactRow(
            canonical = "magnesium",
            displayName = "Magnesium",
            outcome = "HRV (ms)",
            nYes = 16,
            nNo = 18,
            lagDays = 1,
            effectDelta = 5.4,
            ciLow = 2.1,
            ciHigh = 8.7,
            excludesZero = true,
            fdrSignificant = true,
            feverDaysExcluded = 1,
            status = JournalImpactStatus.Ranked,
        )

        val promoted = Nof1ProtocolEngine.promoteFromJournalImpact(
            finding = rankedPositive,
            trialId = "T-201",
            hypothesisId = "H-201",
            frozenAtEpochSec = 1_760_000_000L,
        )

        assertEquals(ProtocolState.BASELINE_GATE, promoted.state)
        assertEquals("T-201", promoted.protocol.trialId)
        assertEquals("H-201", promoted.protocol.hypothesisId)
        assertEquals("Magnesium", promoted.protocol.compound)
        assertEquals(PrimaryMetric.HRV_MS, promoted.protocol.primaryMetric)
        assertEquals(EffectDirection.INCREASE, promoted.protocol.expectedDirection)
        assertTrue(promoted.protocol.hypothesisStatement.contains("+5.4 ms"))
        assertTrue(promoted.protocol.notes.contains("magnesium"))
        assertEquals(1, promoted.transitions.size)
        // Nobody typed an amount. The 1 mg that older builds stored with such a trial is none either.
        assertEquals(0.0, promoted.protocol.doseMg, 0.0)
        assertFalse(promoted.protocol.hasDose)
        assertFalse(promoted.protocol.copy(doseMg = 1.0).hasDose)
        assertTrue(promoted.protocol.copy(doseMg = 1.0, notes = "").hasDose)

        val rankedNegative = rankedPositive.copy(
            canonical = "late_meal",
            displayName = "Late Meal",
            outcome = "Resting HR",
            lagDays = 0,
            effectDelta = -2.2,
            ciLow = -3.8,
            ciHigh = -0.6,
        )
        val decreaseTrial = Nof1ProtocolEngine.promoteFromJournalImpact(
            finding = rankedNegative,
            trialId = "T-202",
            hypothesisId = "H-202",
            frozenAtEpochSec = 1_760_000_500L,
            openBaselineGate = false,
        )
        assertEquals(ProtocolState.HYPOTHESIS, decreaseTrial.state)
        assertEquals(PrimaryMetric.RHR_BPM, decreaseTrial.protocol.primaryMetric)
        assertEquals(EffectDirection.DECREASE, decreaseTrial.protocol.expectedDirection)
    }

    @Test
    fun promoteFromJournalImpactRejectsBuildingUnderpoweredAndUnmappedOutcomes() {
        val building = JournalImpactRow(
            canonical = "sauna",
            displayName = "Sauna",
            outcome = "HRV (ms)",
            nYes = 6,
            nNo = 12,
            lagDays = 1,
            effectDelta = null,
            ciLow = null,
            ciHigh = null,
            excludesZero = false,
            fdrSignificant = false,
            feverDaysExcluded = 0,
            status = JournalImpactStatus.Building(nYes = 6, nNo = 12),
        )
        try {
            Nof1ProtocolEngine.promoteFromJournalImpact(building, "T-203", "H-203", 1_760_000_000L)
            fail("Expected Building finding promotion to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }

        // M3 regression: Ranked with nYes < 10 must be rejected
        val forgedUnderpowered = building.copy(
            effectDelta = 4.0,
            status = JournalImpactStatus.Ranked,
            nYes = 9,
            nNo = 15,
        )
        try {
            Nof1ProtocolEngine.promoteFromJournalImpact(forgedUnderpowered, "T-204", "H-204", 1_760_000_000L)
            fail("Expected underpowered finding to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }

        // M3 regression: total "Sleep (min)" must be rejected rather than defaulting to DEEP_SLEEP_MIN or HRV_MS
        val totalSleepRanked = forgedUnderpowered.copy(
            outcome = "Sleep (min)",
            nYes = 15,
            nNo = 15,
        )
        try {
            Nof1ProtocolEngine.promoteFromJournalImpact(totalSleepRanked, "T-205", "H-205", 1_760_000_000L)
            fail("Expected total Sleep (min) outcome to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun nextMonotonicIdNumberAndSupersedeActiveTrialEnforceSingleActiveAndNoCollisions() {
        // H2 regression
        val t104 = Nof1ProtocolEngine.beginBaselineGate(
            Nof1ProtocolEngine.createFrozenTrial(
                trialId = "T-104",
                hypothesisId = "H-104",
                hypothesisStatement = "Active",
                competingHypothesis = "H0",
                compound = "Mg L-Threonate",
                doseMg = 144.0,
                timingRule = "Pre-bed",
                primaryMetric = PrimaryMetric.HRV_MS,
                expectedDirection = EffectDirection.INCREASE,
                frozenAtEpochSec = 1_760_000_000L,
            ),
            1_760_000_000L,
        )
        assertEquals(105, Nof1ProtocolEngine.nextMonotonicIdNumber(listOf(t104), emptyList()))
        assertEquals(101, Nof1ProtocolEngine.nextMonotonicIdNumber(emptyList(), emptyList()))

        val closed = Nof1ProtocolEngine.supersedeActiveTrial(t104, 1_760_001_000L, "T-105")
        assertEquals(ProtocolState.INCONCLUSIVE, closed.state)
        assertFalse(closed.state.isActiveTrial)
        assertTrue(closed.state.isTerminal)
        assertTrue(closed.transitions.last().note.contains("T-105"))
    }

    @Test
    fun resolveMealTimingAutoPopulatesFromFoodLogAndSupportsManualOverride() {
        val bedtime = 1_760_050_000L
        val foodMeal = bedtime - (3.5 * 3600.0).toLong()
        val manualLateMeal = bedtime - (1.0 * 3600.0).toLong()

        assertNull(Pharmacokinetics.resolveMealTiming(null, null, bedtime))

        val autoFromFood = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = foodMeal,
            manualOverrideEpochSec = null,
            bedtimeEpochSec = bedtime,
        )
        assertNotNull(autoFromFood)
        assertEquals(MealTimingSource.FOOD_LOG, autoFromFood!!.source)
        assertEquals(foodMeal, autoFromFood.lastMealEpochSec)
        assertEquals(MealTimingClass.OPTIMAL_FASTED, autoFromFood.assessment.classification)

        val manualOverride = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = foodMeal,
            manualOverrideEpochSec = manualLateMeal,
            bedtimeEpochSec = bedtime,
        )
        assertNotNull(manualOverride)
        assertEquals(MealTimingSource.MANUAL_OVERRIDE, manualOverride!!.source)
        assertEquals(manualLateMeal, manualOverride.lastMealEpochSec)
        assertEquals(MealTimingClass.LATE_MEAL, manualOverride.assessment.classification)
        assertTrue(manualOverride.assessment.countsAsConfounder)
    }
}
