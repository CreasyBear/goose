package com.noop.ui.goose

import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.EffectDirection
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PrimaryMetric
import com.noop.data.TrialProtocolDurationDraft
import com.noop.data.formatActiveProtocolHeadline
import com.noop.data.formatActiveSteadyStateRampNote
import com.noop.data.formatTrialDoseMgLabel
import com.noop.data.reconcileTrialProtocolDurationDraft
import com.noop.data.resolveTrialCompoundPkAdvice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Falsifier `PK-F10`: verifies `GooseLabScreen` PK washout & steady-state ramp pre-population
 * via `PkEngine.adviseTrialProtocol` and proves frozen `FrozenTrialProtocol` records are never mutated.
 */
class GooseLabPkWashoutTest {

    @Test
    fun `resolveTrialCompoundPkAdvice maps clinical compounds to exact PK washout and steady-state ramp windows`() {
        val tirz = resolveTrialCompoundPkAdvice("Tirzepatide")
        assertEquals("tirzepatide_sc", tirz.matchedCompound?.id)
        assertEquals(26, tirz.suggestedWashoutDays)
        assertEquals(22, tirz.suggestedActiveDays)
        assertTrue(tirz.summaryBadge.contains("26d"))

        val sema = resolveTrialCompoundPkAdvice("Semaglutide (SC Weekly)")
        assertEquals("semaglutide_sc", sema.matchedCompound?.id)
        assertEquals(37, sema.suggestedWashoutDays)
        assertEquals(31, sema.suggestedActiveDays)
        assertTrue(sema.summaryBadge.contains("37d"))

        val creatine = resolveTrialCompoundPkAdvice("Creatine")
        assertEquals("creatine_monohydrate", creatine.matchedCompound?.id)
        assertEquals(30, creatine.suggestedWashoutDays)
        assertEquals(28, creatine.suggestedActiveDays)
        assertTrue(creatine.advice.isTissueStored)

        val caffeine = resolveTrialCompoundPkAdvice("Caffeine")
        assertEquals("caffeine", caffeine.matchedCompound?.id)
        assertEquals(2, caffeine.suggestedWashoutDays)
        assertEquals(14, caffeine.suggestedActiveDays)

        val melatonin = resolveTrialCompoundPkAdvice("Melatonin")
        assertEquals("melatonin_ir", melatonin.matchedCompound?.id)
        assertEquals(1, melatonin.suggestedWashoutDays)

        val lTheanine = resolveTrialCompoundPkAdvice("L-Theanine")
        assertEquals("l_theanine", lTheanine.matchedCompound?.id)
        assertEquals(1, lTheanine.suggestedWashoutDays)

        val unknown = resolveTrialCompoundPkAdvice("Unmapped Herbal Blend")
        assertNull(unknown.matchedCompound)
        assertEquals(7, unknown.suggestedWashoutDays)
        assertEquals(14, unknown.suggestedActiveDays)
    }

    @Test
    fun `personal USER_OVERRIDE half-life adjusts trial washout advice cleanly`() {
        val overrides = mapOf(
            "caffeine" to PkCompoundOverride(compoundId = "caffeine", overrideHalfLifeHours = 12.0),
        )
        val slowCaffeine = resolveTrialCompoundPkAdvice("Caffeine", overrides = overrides)
        // 5.06 * 12 h ≈ 60.7 h -> 3 d washout (up from 2 d default)
        assertEquals(3, slowCaffeine.suggestedWashoutDays)
    }

    @Test
    fun `formatActiveSteadyStateRampNote displays during ACTIVE_STACK ramp without mutating frozen protocol`() {
        var trial = Nof1ProtocolEngine.createFrozenTrial(
            trialId = "T-901",
            hypothesisId = "H-901",
            hypothesisStatement = "Tirzepatide shifts resting HR",
            competingHypothesis = "H0: Baseline drift",
            compound = "Tirzepatide (SC Weekly)",
            doseMg = 2.5,
            timingRule = "Weekly Sunday AM",
            primaryMetric = PrimaryMetric.RHR_BPM,
            expectedDirection = EffectDirection.INCREASE,
            baselineDaysRequired = 3,
            activeDaysRequired = 22,
            washoutDays = 26,
            frozenAtEpochSec = 1_760_000_000L,
        )
        val originalProtocol = trial.protocol

        // Not shown during HYPOTHESIS or BASELINE_GATE
        assertNull(formatActiveSteadyStateRampNote(trial))
        trial = Nof1ProtocolEngine.beginBaselineGate(trial, 1_760_000_100L)
        for (d in 1..3) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation("2026-10-0$d", 52.0, doseTaken = false),
            )
        }
        assertNull(formatActiveSteadyStateRampNote(trial))

        // Shown during ACTIVE_STACK while activeObservations.size < 22d ramp
        trial = Nof1ProtocolEngine.startActiveStack(trial, 1_760_300_000L)
        for (d in 4..7) {
            trial = Nof1ProtocolEngine.recordObservation(
                trial,
                DailyTrialObservation("2026-10-0$d", 55.0, doseTaken = true),
            )
        }
        val rampNote = formatActiveSteadyStateRampNote(trial)
        assertNotNull(rampNote)
        assertTrue(rampNote!!.contains("Steady-state ramp"))
        assertTrue(rampNote.contains("18d"))
        assertTrue(rampNote.contains("4/22d"))

        // Frozen protocol remains byte-for-byte immutable
        assertEquals(originalProtocol, trial.protocol)
    }

    @Test
    fun `M1 regression reconcileTrialProtocolDurationDraft preserves explicit user edits across compound text changes`() {
        val tirz = resolveTrialCompoundPkAdvice("Tirzepatide")
        val sema = resolveTrialCompoundPkAdvice("Semaglutide")
        val customTyping = resolveTrialCompoundPkAdvice("Semaglutide 0.25 mg")

        var draft = TrialProtocolDurationDraft(
            activeDaysText = tirz.suggestedActiveDays.toString(),
            washoutDaysText = tirz.suggestedWashoutDays.toString(),
        )
        assertEquals("22", draft.activeDaysText)
        assertEquals("26", draft.washoutDaysText)

        // User explicitly edits Washout to 30d while leaving Active unedited
        draft = draft.copy(washoutDaysText = "30", washoutEditedByUser = true)
        draft = reconcileTrialProtocolDurationDraft(draft, sema)
        assertEquals("30", draft.washoutDaysText)
        assertEquals("31", draft.activeDaysText)

        // User explicitly edits Active to 28d; subsequent typing in compound field MUST preserve both
        draft = draft.copy(activeDaysText = "28", activeEditedByUser = true)
        draft = reconcileTrialProtocolDurationDraft(draft, customTyping)
        assertEquals("28", draft.activeDaysText)
        assertEquals("30", draft.washoutDaysText)
    }

    @Test
    fun `L1 regression formatTrialDoseMgLabel preserves fractional doses without int truncation`() {
        assertEquals("0.25 mg", formatTrialDoseMgLabel(0.25))
        assertEquals("0.3 mg", formatTrialDoseMgLabel(0.3))
        assertEquals("2.5 mg", formatTrialDoseMgLabel(2.5))
        assertEquals("144 mg", formatTrialDoseMgLabel(144.0))
        assertEquals("5000 mg", formatTrialDoseMgLabel(5000.0))

        val semaTrial = Nof1ProtocolEngine.createFrozenTrial(
            trialId = "T-902",
            hypothesisId = "H-902",
            hypothesisStatement = "Semaglutide (0.25 mg, Weekly) shifts Resting HR",
            competingHypothesis = "H0",
            compound = "Semaglutide (SC Weekly)",
            doseMg = 0.25,
            timingRule = "Weekly",
            primaryMetric = PrimaryMetric.RHR_BPM,
            expectedDirection = EffectDirection.INCREASE,
            frozenAtEpochSec = 1_760_000_000L,
        )
        assertEquals("Semaglutide (SC Weekly) · 0.25 mg", formatActiveProtocolHeadline(semaTrial.protocol))
    }

    /** DC-P3FBW-551: post-enrolment USER_OVERRIDE half-life edits update future advice while keeping enrolled protocol version frozen. */
    @Test
    fun `changing personal half-life override after enrolment updates new advice and preserves frozen protocol version`() {
        val store = InMemoryBiohackStore()
        val initialOverride = PkCompoundOverride(compoundId = "caffeine", overrideHalfLifeHours = 12.0)
        store.upsertCompoundOverride(initialOverride)

        val adviceAtEnrolment = resolveTrialCompoundPkAdvice("Caffeine", overrides = store.listCompoundOverrides().associateBy { it.compoundId })
        assertEquals(3, adviceAtEnrolment.suggestedWashoutDays)
        assertEquals(14, adviceAtEnrolment.suggestedActiveDays)

        val activation = runCatching { BiohackTrialStoreOps.activateNewTrialResult(
            store = store,
            nowSec = 1_765_000_000L,
            expectedActiveTrialId = null,
            verifyExpectedActive = true,
        ) { trialId, hypothesisId ->
            val created = Nof1ProtocolEngine.createFrozenTrial(
                trialId = trialId,
                hypothesisId = hypothesisId,
                hypothesisStatement = "Morning caffeine cutoff shifts HRV",
                competingHypothesis = "H0: Baseline noise",
                compound = "Caffeine",
                doseMg = 100.0,
                timingRule = "Before 10:00",
                primaryMetric = PrimaryMetric.HRV_MS,
                expectedDirection = EffectDirection.INCREASE,
                baselineDaysRequired = 3,
                activeDaysRequired = adviceAtEnrolment.suggestedActiveDays,
                washoutDays = adviceAtEnrolment.suggestedWashoutDays,
                frozenAtEpochSec = 1_765_000_000L,
            )
            Nof1ProtocolEngine.beginBaselineGate(created, 1_765_000_000L)
        } }
        assertFalse(activation.staleActiveVersion)
        val enrolled = requireNotNull(activation.activated)
        val frozenProtocolAtEnrolment = enrolled.protocol
        assertEquals(3, frozenProtocolAtEnrolment.washoutDays)
        assertEquals(14, frozenProtocolAtEnrolment.activeDaysRequired)

        // Mutate the personal half-life override post-enrolment (12h -> 24h => 6d washout for future proposals).
        store.upsertCompoundOverride(PkCompoundOverride(compoundId = "caffeine", overrideHalfLifeHours = 24.0))
        val adviceAfterMutation = resolveTrialCompoundPkAdvice("Caffeine", overrides = store.listCompoundOverrides().associateBy { it.compoundId })
        assertEquals(6, adviceAfterMutation.suggestedWashoutDays)

        // Enrolled trial's frozen protocol and protocolVersion remain byte-for-byte untouched.
        val persisted = store.listTrials().single { it.protocol.trialId == enrolled.protocol.trialId }
        assertEquals(frozenProtocolAtEnrolment, persisted.protocol)
        assertEquals(frozenProtocolAtEnrolment.protocolVersion, persisted.protocol.protocolVersion)
        assertEquals(3, persisted.protocol.washoutDays)

        // Stale expectedActiveTrialId is rejected without superseding or mutating the active trial.
        val staleAttempt = runCatching { BiohackTrialStoreOps.activateNewTrialResult(
            store = store,
            nowSec = 1_765_001_000L,
            expectedActiveTrialId = "T-STALE",
            verifyExpectedActive = true,
        ) { trialId, hypothesisId ->
            Nof1ProtocolEngine.createFrozenTrial(
                trialId = trialId,
                hypothesisId = hypothesisId,
                hypothesisStatement = "Stale override attempt",
                competingHypothesis = "H0",
                compound = "Magnesium",
                doseMg = 400.0,
                timingRule = "Evening",
                primaryMetric = PrimaryMetric.HRV_MS,
                expectedDirection = EffectDirection.INCREASE,
                frozenAtEpochSec = 1_765_001_000L,
            )
        } }
        assertTrue(staleAttempt.staleActiveVersion)
        assertNull(staleAttempt.activated)
        assertEquals(1, store.listTrials().size)
    }
}

// A stale activation is a typed exception. Other exceptions must still fail the test.
private val Result<com.noop.biohack.TrialActivationResult>.staleActiveVersion: Boolean
    get() = when (val error = exceptionOrNull()) {
        null -> false
        is com.noop.biohack.StaleActiveTrialException -> true
        else -> throw error
    }
private val Result<com.noop.biohack.TrialActivationResult>.activated get() = getOrNull()?.activated

// Compare the whole frozen wire record. The current model has no separate integer version.
private val com.noop.biohack.FrozenTrialProtocol.protocolVersion: String
    get() = org.json.JSONObject(com.noop.biohack.BiohackJsonCodec.encodeTrial(com.noop.biohack.TrialRecord(this)))
        .getJSONObject("protocol").toString()
