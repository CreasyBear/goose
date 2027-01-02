package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class Nof1ProtocolEngineTest {

    private fun buildTrial(
        direction: EffectDirection = EffectDirection.INCREASE,
        washoutDays: Int = 5,
    ): TrialRecord = Nof1ProtocolEngine.createFrozenTrial(
        trialId = "T-201",
        hypothesisId = "H-201",
        hypothesisStatement = "144 mg Magnesium L-Threonate improves HRV by >= 3 ms",
        competingHypothesis = "H0: Drift or placebo explains HRV variance",
        compound = "Magnesium L-Threonate",
        doseMg = 144.0,
        timingRule = "45 min pre-bed",
        primaryMetric = PrimaryMetric.HRV_MS,
        expectedDirection = direction,
        baselineDaysRequired = 10,
        activeDaysRequired = 10,
        washoutDays = washoutDays,
        minAdherencePct = 80.0,
        maxConfounderOverlapPct = 25.0,
        frozenAtEpochSec = 1_700_000_000L,
    )

    private fun syntheticHistory(
        startDate: LocalDate,
        days: Int,
        baseValue: Double = 65.0,
    ): List<DatedMetric> = (0 until days).map { i ->
        val noise = ((i * 7) % 5 - 2) * 0.6
        DatedMetric(startDate.plusDays(i.toLong()).toString(), baseValue + noise)
    }

    @Test
    fun fullLifecycleTransitionsToConfirmed() {
        val start = LocalDate.of(2026, 1, 1)
        val preHistory = syntheticHistory(start, 40, baseValue = 65.0)
        var trial = buildTrial(washoutDays = 5)
        assertEquals(ProtocolState.HYPOTHESIS, trial.state)

        trial = Nof1ProtocolEngine.beginBaselineGate(trial, 1_700_000_100L)
        assertEquals(ProtocolState.BASELINE_GATE, trial.state)

        // Baseline gate enforces minimum days
        for (i in 0 until 9) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(40L + i).toString(), 65.0 + (i % 3 - 1) * 0.5, doseTaken = false),
            )
        }
        assertFalse(trial.canAdvanceFromBaseline)
        val gateError = runCatching { Nof1ProtocolEngine.startActiveStack(trial, 1_700_000_200L) }.exceptionOrNull()
        assertTrue(gateError is IllegalStateException)

        // 10th baseline day unlocks active stack
        trial = Nof1ProtocolEngine.recordObservation(
            trial,
            DailyTrialObservation(start.plusDays(49L).toString(), 65.2, doseTaken = false),
        )
        assertTrue(trial.canAdvanceFromBaseline)
        trial = Nof1ProtocolEngine.startActiveStack(trial, 1_700_000_300L)
        assertEquals(ProtocolState.ACTIVE_STACK, trial.state)

        // 10 active days with +8.0 ms true HRV lift and 100% adherence
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(50L + i).toString(), 73.0 + (i % 3 - 1) * 0.5, doseTaken = true),
            )
        }
        assertEquals(100.0, trial.adherencePct, 0.01)

        // Cannot skip washout straight to VERDICT_AUDIT
        val skipWashoutErr = runCatching { Nof1ProtocolEngine.enterVerdictAudit(trial, 1_700_000_400L) }.exceptionOrNull()
        assertTrue(skipWashoutErr is IllegalStateException)

        trial = Nof1ProtocolEngine.beginWashout(trial, 1_700_000_400L)
        assertEquals(ProtocolState.WASHOUT, trial.state)

        // 5 clean washout days
        for (i in 0 until 5) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(60L + i).toString(), 65.0, doseTaken = false),
            )
        }
        assertTrue(trial.canAdvanceFromWashout)
        trial = Nof1ProtocolEngine.enterVerdictAudit(trial, 1_700_000_500L)
        assertEquals(ProtocolState.VERDICT_AUDIT, trial.state)

        trial = Nof1ProtocolEngine.finalizeVerdict(
            trial = trial,
            evidenceId = "E-201",
            fullHistorySeries = preHistory,
            nowSec = 1_700_000_600L,
            seed = 77L,
        )
        assertEquals(ProtocolState.CONFIRMED, trial.state)
        val ev = trial.evidence
        assertNotNull(ev)
        assertEquals("E-201", ev!!.evidenceId)
        assertEquals("T-201", ev.trialId)
        assertEquals("H-201", ev.hypothesisId)
        assertTrue(ev.effect.pointEstimate > 6.0)
        assertTrue(ev.effect.ciLower95 > 0.0)
        assertFalse(ev.isPreservedNegative)
    }

    @Test
    fun washoutBreachResetsCleanStreakAndBlocksAuditUntilCleanWindowCompletes() {
        val start = LocalDate.of(2026, 3, 1)
        var trial = Nof1ProtocolEngine.beginBaselineGate(buildTrial(washoutDays = 4), 100L)
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(i.toLong()).toString(), 60.0, doseTaken = false),
            )
        }
        trial = Nof1ProtocolEngine.startActiveStack(trial, 200L)
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(10L + i).toString(), 66.0, doseTaken = true),
            )
        }
        trial = Nof1ProtocolEngine.beginWashout(trial, 300L)

        // 2 clean days, then accidental dose breach on day 3!
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(20L).toString(), 61.0, doseTaken = false))
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(21L).toString(), 60.5, doseTaken = false))
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(22L).toString(), 64.0, doseTaken = true))
        assertEquals(1, trial.washoutBreachCount)
        assertEquals(0, trial.consecutiveCleanWashoutDays)
        assertFalse(trial.canAdvanceFromWashout)

        // 3 clean days still insufficient (need 4 consecutive)
        for (i in 0 until 3) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(23L + i).toString(), 60.0, doseTaken = false),
            )
        }
        assertEquals(3, trial.consecutiveCleanWashoutDays)
        assertTrue(runCatching { Nof1ProtocolEngine.enterVerdictAudit(trial, 400L) }.isFailure)

        // 4th consecutive clean day unlocks audit
        trial = Nof1ProtocolEngine.recordObservation(
            trial,
            DailyTrialObservation(start.plusDays(26L).toString(), 60.0, doseTaken = false),
        )
        assertEquals(4, trial.consecutiveCleanWashoutDays)
        trial = Nof1ProtocolEngine.enterVerdictAudit(trial, 500L)
        assertEquals(ProtocolState.VERDICT_AUDIT, trial.state)
    }

    @Test
    fun confounderOverlapOverridesLargeApparentEffectToConfounded() {
        val start = LocalDate.of(2026, 4, 1)
        val preHistory = syntheticHistory(start, 35, baseValue = 62.0)
        var trial = Nof1ProtocolEngine.beginBaselineGate(buildTrial(washoutDays = 3), 100L)
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(35L + i).toString(), 62.0, doseTaken = false),
            )
        }
        trial = Nof1ProtocolEngine.startActiveStack(trial, 200L)
        // 4 out of 10 active days confounded (40% > 25% cap), despite +10 ms apparent jump
        for (i in 0 until 10) {
            val confs = when (i) {
                1, 2 -> setOf(ConfounderType.ALCOHOL)
                5 -> setOf(ConfounderType.FEVER)
                7 -> setOf(ConfounderType.EXTREME_STRAIN, ConfounderType.LATE_MEAL)
                else -> emptySet()
            }
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(45L + i).toString(), 72.0, doseTaken = true, confounders = confs),
            )
        }
        trial = Nof1ProtocolEngine.beginWashout(trial, 300L)
        for (i in 0 until 3) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(55L + i).toString(), 62.0, doseTaken = false),
            )
        }
        trial = Nof1ProtocolEngine.enterVerdictAudit(trial, 400L)
        trial = Nof1ProtocolEngine.finalizeVerdict(trial, "E-CONF-1", preHistory, 500L, seed = 42L)

        assertEquals(ProtocolState.CONFOUNDED, trial.state)
        assertEquals(40.0, trial.confounderOverlapPct, 0.01)
        assertNotNull(trial.evidence)
        assertEquals(ProtocolState.CONFOUNDED, trial.evidence!!.verdict)
        assertTrue(ConfounderType.FEVER in trial.evidence!!.observedConfounders)
        assertTrue(ConfounderType.ALCOHOL in trial.evidence!!.observedConfounders)
    }

    @Test
    fun negativeResultIsPreservedInEvidenceLedger() {
        val start = LocalDate.of(2026, 5, 1)
        val preHistory = syntheticHistory(start, 35, baseValue = 70.0)
        var trial = Nof1ProtocolEngine.beginBaselineGate(buildTrial(washoutDays = 3), 100L)
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(35L + i).toString(), 70.0 + (i % 2) * 0.4, doseTaken = false),
            )
        }
        trial = Nof1ProtocolEngine.startActiveStack(trial, 200L)
        // True null / slight negative shift (-1.0 ms) when hypothesis predicted INCREASE >= +3 ms
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(45L + i).toString(), 69.0 + (i % 2) * 0.4, doseTaken = true),
            )
        }
        trial = Nof1ProtocolEngine.beginWashout(trial, 300L)
        for (i in 0 until 3) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(55L + i).toString(), 70.0, doseTaken = false),
            )
        }
        trial = Nof1ProtocolEngine.enterVerdictAudit(trial, 400L)
        trial = Nof1ProtocolEngine.finalizeVerdict(trial, "E-NEG-1", preHistory, 500L, seed = 42L)

        assertEquals(ProtocolState.NEGATIVE, trial.state)
        val ev = trial.evidence!!
        assertTrue(ev.isPreservedNegative)
        assertEquals("E-NEG-1", ev.evidenceId)

        val store = InMemoryBiohackStore()
        store.saveTrial(trial)
        assertEquals(1, store.listEvidence().size)
        assertEquals(ProtocolState.NEGATIVE, store.listEvidence().first().verdict)
    }

    @Test
    fun baselineConfounderOverlapSymmetricallyRejectsTrialToConfounded() {
        val start = LocalDate.of(2026, 6, 1)
        val preHistory = syntheticHistory(start, 35, baseValue = 64.0)
        var trial = Nof1ProtocolEngine.beginBaselineGate(buildTrial(washoutDays = 3), 100L)

        // 4 of 10 baseline days confounded (40% > 25% cap), while active phase is 0% confounded!
        for (i in 0 until 10) {
            val confs = if (i in listOf(0, 2, 5, 8)) setOf(ConfounderType.ALCOHOL) else emptySet()
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(35L + i).toString(), 60.0, doseTaken = false, confounders = confs),
            )
        }
        trial = Nof1ProtocolEngine.startActiveStack(trial, 200L)
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(45L + i).toString(), 72.0, doseTaken = true, confounders = emptySet()),
            )
        }
        trial = Nof1ProtocolEngine.beginWashout(trial, 300L)
        for (i in 0 until 3) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(55L + i).toString(), 64.0, doseTaken = false),
            )
        }
        trial = Nof1ProtocolEngine.enterVerdictAudit(trial, 400L)
        trial = Nof1ProtocolEngine.finalizeVerdict(trial, "E-BASE-CONF", preHistory, 500L, seed = 42L)

        assertEquals(40.0, trial.baselineConfounderOverlapPct, 0.01)
        assertEquals(0.0, trial.activeConfounderOverlapPct, 0.01)
        assertEquals(ProtocolState.CONFOUNDED, trial.state)
        assertEquals(ProtocolState.CONFOUNDED, trial.evidence!!.verdict)
        assertTrue(ConfounderType.ALCOHOL in trial.evidence!!.observedConfounders)
    }

    @Test
    fun washoutRequiresExplicitDoseTakenFalseOnConsecutiveCalendarDays() {
        val start = LocalDate.of(2026, 7, 1)
        var trial = Nof1ProtocolEngine.beginBaselineGate(buildTrial(washoutDays = 3), 100L)
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(i.toLong()).toString(), 62.0, doseTaken = false),
            )
        }
        trial = Nof1ProtocolEngine.startActiveStack(trial, 200L)
        for (i in 0 until 10) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation(start.plusDays(10L + i).toString(), 68.0, doseTaken = true),
            )
        }
        trial = Nof1ProtocolEngine.beginWashout(trial, 300L)

        // Null doseTaken must NOT count as clean washout
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(20L).toString(), 62.0, doseTaken = false))
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(21L).toString(), 62.0, doseTaken = null))
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(22L).toString(), 62.0, doseTaken = false))
        assertEquals(1, trial.consecutiveCleanWashoutDays)
        assertFalse(trial.canAdvanceFromWashout)

        // Skipping day 23 breaks consecutive calendar streak even when doseTaken == false
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(24L).toString(), 62.0, doseTaken = false))
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(25L).toString(), 62.0, doseTaken = false))
        assertEquals(2, trial.consecutiveCleanWashoutDays)
        assertFalse(trial.canAdvanceFromWashout)

        // Third consecutive calendar day with explicit doseTaken == false completes washout
        trial = Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(start.plusDays(26L).toString(), 62.0, doseTaken = false))
        assertEquals(3, trial.consecutiveCleanWashoutDays)
        assertTrue(trial.canAdvanceFromWashout)
    }

    @Test
    fun singleAbBlockFlagsRequiresCrossoverWhileAbabClearsFlag() {
        val start = LocalDate.of(2026, 8, 1)
        val preHistory = syntheticHistory(start, 35, baseValue = 65.0)

        // Default crossoverBlocks = 1 (single A-B block) -> singleBlockWarning & requiresCrossover == true
        var single = Nof1ProtocolEngine.beginBaselineGate(buildTrial(washoutDays = 3), 100L)
        assertTrue(single.protocol.singleBlockWarning)
        assertTrue(single.protocol.requiresCrossover)
        for (i in 0 until 10) {
            single = Nof1ProtocolEngine.recordObservation(single, DailyTrialObservation(start.plusDays(35L + i).toString(), 65.0, doseTaken = false))
        }
        single = Nof1ProtocolEngine.startActiveStack(single, 200L)
        for (i in 0 until 10) {
            single = Nof1ProtocolEngine.recordObservation(single, DailyTrialObservation(start.plusDays(45L + i).toString(), 73.0, doseTaken = true))
        }
        single = Nof1ProtocolEngine.beginWashout(single, 300L)
        for (i in 0 until 3) {
            single = Nof1ProtocolEngine.recordObservation(single, DailyTrialObservation(start.plusDays(55L + i).toString(), 65.0, doseTaken = false))
        }
        single = Nof1ProtocolEngine.enterVerdictAudit(single, 400L)
        single = Nof1ProtocolEngine.finalizeVerdict(single, "E-AB-1", preHistory, 500L, seed = 42L)
        assertTrue(single.evidence!!.singleBlockWarning)
        assertTrue(single.evidence!!.requiresCrossover)

        // Replicated ABAB (crossoverBlocks = 2) -> flags cleared
        var abab = Nof1ProtocolEngine.createFrozenTrial(
            trialId = "T-ABAB",
            hypothesisId = "H-ABAB",
            hypothesisStatement = "Replicated ABAB magnesium trial",
            competingHypothesis = "H0",
            compound = "Magnesium",
            doseMg = 200.0,
            timingRule = "Pre-bed",
            primaryMetric = PrimaryMetric.HRV_MS,
            expectedDirection = EffectDirection.INCREASE,
            baselineDaysRequired = 10,
            activeDaysRequired = 10,
            washoutDays = 3,
            frozenAtEpochSec = 100L,
            crossoverBlocks = 2,
        )
        assertFalse(abab.protocol.singleBlockWarning)
        assertFalse(abab.protocol.requiresCrossover)
        abab = Nof1ProtocolEngine.beginBaselineGate(abab, 100L)
        for (i in 0 until 10) {
            abab = Nof1ProtocolEngine.recordObservation(abab, DailyTrialObservation(start.plusDays(35L + i).toString(), 65.0, doseTaken = false))
        }
        abab = Nof1ProtocolEngine.startActiveStack(abab, 200L)
        for (i in 0 until 10) {
            abab = Nof1ProtocolEngine.recordObservation(abab, DailyTrialObservation(start.plusDays(45L + i).toString(), 73.0, doseTaken = true))
        }
        abab = Nof1ProtocolEngine.beginWashout(abab, 300L)
        for (i in 0 until 3) {
            abab = Nof1ProtocolEngine.recordObservation(abab, DailyTrialObservation(start.plusDays(55L + i).toString(), 65.0, doseTaken = false))
        }
        abab = Nof1ProtocolEngine.enterVerdictAudit(abab, 400L)
        abab = Nof1ProtocolEngine.finalizeVerdict(abab, "E-ABAB-1", preHistory, 500L, seed = 42L)
        assertFalse(abab.evidence!!.singleBlockWarning)
        assertFalse(abab.evidence!!.requiresCrossover)
    }
}
