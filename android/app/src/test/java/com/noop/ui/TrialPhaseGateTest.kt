package com.noop.ui

import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.ConfounderType
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.DatedMetric
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.ProtocolState
import com.noop.biohack.ProtocolTransition
import com.noop.biohack.TrialRecord
import com.noop.core.CoreStoreError
import com.noop.corebridge.BehavioursAdapter
import com.noop.readmodel.TrialCommand
import com.noop.readmodel.TrialsRequest
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Exercise the same revisioned read / update commands as the Trials host, with a disposable wire record. */
class TrialPhaseGateTest {
    private var revision = 0L
    private var stored: String? = null
    private var writes = 0
    private var failWrite = false
    private var exclusions: String? = "[]"
    private var history: String? = "[]"
    private val windows = mutableMapOf<String, Pair<String, String>>()
    private var measuredNight: String? = null
    private val record get() = BiohackJsonCodec.decodeTrial(checkNotNull(stored))

    @Before fun install() {
        BehavioursAdapter.resetForTest()
        BehavioursAdapter.hostGenerationProvider = { 3L }
        BehavioursAdapter.hostJournalPathProvider = { "/tmp/synthetic-trial.sqlite" }
        BehavioursAdapter.runtimeAvailableOverride = { true }
        BehavioursAdapter.runtimeCallOverride = runtime@{ op, raw ->
            val args = JSONObject(raw)
            val reply = JSONObject()
            when (op) {
                "biohack.journalRevision" -> Unit
                "biohack.metabolicRead" -> reply.put("payloadJson", JSONObject.NULL)
                "read.day" -> {
                    measuredNight = args.getString("day")
                    reply.put("hrv", 61.0)
                }
                "read.daysLeftOut", "read.dailyRows" -> {
                    windows[op] = args.getString("from") to args.getString("to")
                    return@runtime if (op == "read.dailyRows") history else exclusions
                }
                "biohack.trialRead" -> reply.put("payloadsJson", JSONArray().apply {
                    if (args.getString("op") == "listTrials") stored?.let { put(it) }
                })
                "biohack.trialWrite" -> {
                    writes++
                    assertEquals(revision, args.getLong("expectedRevision"))
                    if (failWrite) reply.put("error", "storage")
                    else {
                        stored = args.getString("payloadJson")
                        revision++
                        reply.put("ok", true).put("changed", true)
                    }
                }
                else -> error("Unexpected call $op")
            }
            reply.put("journalRevision", revision).toString()
        }
    }

    @After fun reset() = BehavioursAdapter.resetForTest()

    private fun command(draft: String) = TrialCommand("live", 3L, "2026-12-22", "UTC", "step-$revision",
        revision, stored?.let { record.protocol.trialId }, stored?.let { record.protocol.trialId } ?: "T-101", draft)

    private suspend fun freeze(washout: Int = 2): TrialRecord {
        val draft = "freeze:Orchid|dose=200|baseline=3|active=4|washout=$washout|metric=HRV_MS"
        assertTrue(BehavioursAdapter.applyTrial(command(draft)).isOk)
        return record
    }

    private fun day(n: Int, taken: Boolean? = null) = DailyTrialObservation("2026-12-$n", 61.0, taken)

    private suspend fun refused(trial: TrialRecord) {
        stored = BiohackJsonCodec.encodeTrial(trial)
        val before = Triple(stored, revision, writes)
        for (action in listOf("advance_phase", "advance")) {
            val result = BehavioursAdapter.applyTrial(command(action))
            assertEquals(before, Triple(stored, revision, writes))
            assertEquals(CoreStoreError.Refused, result.errorOrNull())
        }
    }

    private suspend fun advancesOnce(trial: TrialRecord, next: ProtocolState) {
        stored = BiohackJsonCodec.encodeTrial(trial)
        val action = command("advance_phase")
        val before = writes
        val receipt = checkNotNull(BehavioursAdapter.applyTrial(action).getOrNull())
        assertEquals(action.expectedRevision + 1, receipt.revision)
        assertEquals(trial.protocol, record.protocol)
        assertEquals(next, record.state)
        assertEquals(trial.transitions.size + 1, record.transitions.size)
        assertEquals(trial.state, record.transitions.last().from)
        assertEquals(next, record.transitions.last().to)
        assertEquals(CoreStoreError.Stale, BehavioursAdapter.applyTrial(action).errorOrNull())
        assertEquals(before + 1, writes)
    }

    @Test fun frozenBaselineAndActiveCountTheirOwnDays() = runBlocking {
        val baseline = freeze()
        refused(baseline)
        refused(baseline.copy(baselineObservations = listOf(day(10), day(11))))
        advancesOnce(baseline.copy(baselineObservations = (10..12).map { day(it) }), ProtocolState.ACTIVE_STACK)
        val active = record
        refused(active.copy(activeObservations = (13..15).map { day(it) }))
        advancesOnce(active.copy(activeObservations = (13..16).map { day(it) }), ProtocolState.WASHOUT)
    }

    @Test fun newImplicitBaselineUsesTheEngineDefault() = runBlocking {
        val draft = "freeze:Orchid|dose=200|active=14|washout=7|metric=HRV_MS"
        assertTrue(BehavioursAdapter.applyTrial(command(draft)).isOk)
        assertEquals(14, record.protocol.baselineDaysRequired)
        refused(record.copy(baselineObservations = (10..12).map { day(it) }))
    }

    @Test fun recordingANightTwiceDoesNotConfirmWashoutOrCountItTwice() = runBlocking {
        val washout = freeze().copy(state = ProtocolState.WASHOUT)
        stored = BiohackJsonCodec.encodeTrial(washout)
        repeat(2) { assertTrue(BehavioursAdapter.applyTrial(command("record_observation")).isOk) }
        assertNull(record.washoutObservations.single().doseTaken)
        refused(record)
        assertTrue(BehavioursAdapter.applyTrial(command("record_clean")).isOk)
        assertTrue(BehavioursAdapter.applyTrial(command("record_observation")).isOk)
        assertEquals(false, record.washoutObservations.single().doseTaken)
        assertEquals(1, record.consecutiveCleanWashoutDays)
        refused(record)
    }

    @Test fun projectedStreakExcludesAnEarlierPhaseAndProtectsAKnownDose() = runBlocking {
        val trial = freeze().copy(state = ProtocolState.WASHOUT, baselineObservations = listOf(day(10)),
            washoutObservations = listOf(day(20, false), day(21, false), day(22, true)))
        stored = BiohackJsonCodec.encodeTrial(trial)
        val request = TrialsRequest(3L, "live", revision, 1_797_944_400L, "2026-12-22", "UTC", "T-101", null)
        val projection = checkNotNull(BehavioursAdapter.trials(request).getOrNull())
        assertEquals(0, projection.phaseProgress?.recorded)
        assertEquals(2, projection.phaseProgress?.required)
        val before = writes
        for (action in listOf("record_clean", "observe:61:2026-12-10")) {
            assertEquals(CoreStoreError.Refused, BehavioursAdapter.applyTrial(command(action)).errorOrNull())
        }
        assertEquals(before, writes)
        assertEquals(trial, record)
    }

    @Test fun washoutNeedsConsecutiveExplicitCleanDaysAtTheEnd() = runBlocking {
        val washout = freeze().copy(state = ProtocolState.WASHOUT)
        for (last in listOf(day(20), day(20, true), day(21, false))) {
            val trial = washout.copy(washoutObservations = listOf(day(18, false), day(19, false), last))
            assertFalse(trial.canAdvanceFromWashout)
            refused(trial)
        }
        val ready = washout.copy(washoutObservations = listOf(day(20, false), day(18, true), day(19, false)))
        assertTrue(ready.canAdvanceFromWashout)
        advancesOnce(ready, ProtocolState.VERDICT_AUDIT)
    }

    @Test fun zeroLengthWashoutStillTakesOneStepPerAction() = runBlocking {
        val active = freeze(0).copy(state = ProtocolState.ACTIVE_STACK, activeObservations = (13..16).map { day(it) })
        advancesOnce(active, ProtocolState.WASHOUT)
        advancesOnce(record, ProtocolState.VERDICT_AUDIT)
    }

    @Test fun explicitEndAndStoreFailureAreDifferentFromAnIncompletePhase() = runBlocking {
        val baseline = freeze()
        assertEquals(CoreStoreError.Invalid, BehavioursAdapter.applyTrial(command("end:CONFIRMED")).errorOrNull())
        failWrite = true
        assertEquals(CoreStoreError.Storage, BehavioursAdapter.applyTrial(command("end")).errorOrNull())
        assertEquals(baseline, record)
        failWrite = false
        assertTrue(BehavioursAdapter.applyTrial(command("end")).isOk)
        assertEquals(ProtocolState.INCONCLUSIVE, record.state)
        assertNull(record.evidence)
    }

    private suspend fun strongChange(): TrialRecord {
        val trial = freeze()
        return trial.copy(
            protocol = trial.protocol.copy(baselineDaysRequired = 10, activeDaysRequired = 8),
            state = ProtocolState.VERDICT_AUDIT,
            baselineObservations = (1..10).map {
                DailyTrialObservation("2026-12-" + it.toString().padStart(2, '0'), 50.0 + it % 3, false)
            },
            activeObservations = (11..18).map { day(it, true).copy(metricValue = 85.0 + it % 5) },
            washoutObservations = listOf(day(19, false), day(20, false)),
        )
    }

    private suspend fun audit(trial: TrialRecord, expected: ProtocolState, omitted: Set<String> = emptySet(),
                              prior: List<DatedMetric> = emptyList()) {
        stored = BiohackJsonCodec.encodeTrial(trial)
        exclusions = JSONArray(omitted.toList()).toString()
        val before = writes
        val action = command("finalize_verdict")
        assertTrue(BehavioursAdapter.applyTrial(action).isOk)
        val saved = record
        val evidence = checkNotNull(saved.evidence)
        val reference = Nof1ProtocolEngine.finalizeVerdict(
            trial, if (trial.protocol.trialId == "T-618") "E-619" else "E-102",
            fullHistorySeries = prior, nowSec = evidence.auditedAtEpochSec, leftOut = omitted,
        )
        assertEquals(expected, saved.state)
        assertEquals(reference.evidence, evidence)
        assertEquals(trial.activeObservations, saved.activeObservations)
        assertEquals(trial.baselineObservations, saved.baselineObservations)
        assertEquals(trial.transitions.size + 1, saved.transitions.size)
        assertEquals(expected, saved.transitions.last().to)
        assertEquals(CoreStoreError.Stale, BehavioursAdapter.applyTrial(action).errorOrNull())
        assertEquals(CoreStoreError.Invalid, BehavioursAdapter.applyTrial(command("advance_phase")).errorOrNull())
        assertEquals(before + 1, writes)
    }

    private suspend fun shortBaseline(): TrialRecord = freeze().copy(
        state = ProtocolState.VERDICT_AUDIT,
        baselineObservations = (10..12).map { day(it, false).copy(metricValue = 50.0) },
        activeObservations = (13..16).map { day(it, true).copy(metricValue = 90.0) },
        washoutObservations = listOf(day(17, false), day(18, false)),
    )

    @Test fun shortBaselineUsesSevenEarlierNightsOnTheirDoseDates() = runBlocking {
        val trial = shortBaseline()
        val firstNight = LocalDate.parse("2026-12-04")
        val prior = List(7) { index ->
            DatedMetric(firstNight.plusDays(index.toLong()).minusDays(1).toString(), 48.0 + index)
        }
        history = JSONArray().apply {
            for (entry in prior) put(JSONObject().put("day", LocalDate.parse(entry.date).plusDays(1).toString())
                .put("avgHrv", entry.value).put("recovery", 99.0))
            put(JSONObject().put("day", "2026-12-03").put("avgHrv", JSONObject.NULL))
            // The recorded trial value for Dec 10 wins over this later wearable correction.
            put(JSONObject().put("day", "2026-12-11").put("avgHrv", 108.0))
        }.toString()
        audit(trial, ProtocolState.CONFIRMED, setOf("2026-12-17"), prior)
        val range = "2026-10-11" to "2026-12-19"
        assertEquals(range, windows["read.dailyRows"])
        assertEquals(range, windows["read.daysLeftOut"])
        assertEquals(3, record.evidence?.effect?.baselineCount)
        assertEquals(3, record.evidence?.effect?.activeCount)
    }

    @Test fun shortBaselineAbstainsWithAnEmptyHistoryButWaitsOnReadFailure() = runBlocking {
        val trial = shortBaseline()
        stored = BiohackJsonCodec.encodeTrial(trial)
        val before = Triple(stored, revision, writes)
        for (failed in listOf(null, """{"error":"storage"}""", """[{"day":"2026-12-04","avgHrv":"bad"}]""")) {
            history = failed
            assertFalse(BehavioursAdapter.applyTrial(command("finalize_verdict")).isOk)
            assertEquals(before, Triple(stored, revision, writes))
        }
        history = "[]"
        audit(trial, ProtocolState.INCONCLUSIVE)
        assertEquals(0, record.evidence?.effect?.baselineCount)
    }

    @Test fun cedarT618CannotConfirmFortyPointChangeWithNoKnownDoses() = runBlocking {
        val first = LocalDate.parse("2026-11-22")
        fun days(start: Int, count: Int, level: Double, taken: Boolean?) = List(count) { i ->
            DailyTrialObservation(first.plusDays((start + i).toLong()).toString(), level + i % 3, taken)
        }
        val trial = Nof1ProtocolEngine.createFrozenTrial(
            "T-618", "H-618", "Cedar shifts HRV_MS", "H0: No systematic shift beyond day-to-day variation",
            "Cedar", 200.0, "Daily", com.noop.biohack.PrimaryMetric.HRV_MS, com.noop.biohack.EffectDirection.INCREASE,
            frozenAtEpochSec = 1_795_276_800L,
        ).copy(
            state = ProtocolState.VERDICT_AUDIT,
            baselineObservations = days(0, 14, 50.0, null), activeObservations = days(14, 14, 90.0, null),
            washoutObservations = days(28, 7, 50.0, false),
            transitions = listOf(
                ProtocolTransition(ProtocolState.HYPOTHESIS, ProtocolState.BASELINE_GATE, 1_795_276_800L, "Enrolled baseline gate"),
                ProtocolTransition(ProtocolState.BASELINE_GATE, ProtocolState.ACTIVE_STACK, 1_796_486_400L, "Synthetic completed phase"),
                ProtocolTransition(ProtocolState.ACTIVE_STACK, ProtocolState.WASHOUT, 1_797_696_000L, "Synthetic completed phase"),
                ProtocolTransition(ProtocolState.WASHOUT, ProtocolState.VERDICT_AUDIT, 1_798_300_800L, "Synthetic completed phase"),
            ),
        )
        audit(trial, ProtocolState.CONFOUNDED)
        val saved = checkNotNull(record.evidence)
        assertEquals(0.0, saved.adherencePct, 0.0)
        assertTrue(saved.rationale.contains("Adherence 0.0% fell below 80%"))
        val request = TrialsRequest(3L, "live", revision, saved.auditedAtEpochSec, "2026-12-28", "UTC", "T-618", null)
        val reopened = checkNotNull(BehavioursAdapter.trials(request).getOrNull())
        assertEquals(listOf("CONFOUNDED"), reopened.phases)
        assertEquals(saved.rationale, reopened.outcomes["T-618"]?.rationale)
    }

    @Test fun adherenceExactlyAtEightyPercentIsEligible() = runBlocking {
        val trial = strongChange()
        val active = (11..20).map { day(it, it <= 18).copy(metricValue = 90.0) }
        audit(trial.copy(activeObservations = active, washoutObservations = listOf(day(21, false), day(22, false))),
            ProtocolState.CONFIRMED)
        assertEquals(80.0, checkNotNull(record.evidence).adherencePct, 0.0)
    }

    @Test fun strongChangeCannotConfirmZeroKnownDosesOrAnInterruptedCourse() = runBlocking {
        val trial = strongChange()
        val active = trial.activeObservations
        audit(trial.copy(activeObservations = active.map { it.copy(doseTaken = null) }), ProtocolState.CONFOUNDED)
        audit(trial.copy(activeObservations = active.map { it.copy(doseTaken = false) }), ProtocolState.CONFOUNDED)
        audit(trial.copy(protocol = trial.protocol.copy(minAdherencePct = 90.0),
            activeObservations = active.mapIndexed { i, d -> if (i == 3) d.copy(doseTaken = null) else d }),
            ProtocolState.CONFOUNDED)
    }

    @Test fun baselineAndActiveConfoundersHaveSeparateFrozenCaps() = runBlocking {
        val trial = strongChange()
        fun affected(days: List<DailyTrialObservation>) = days.mapIndexed { i, obs ->
            if (i < 3) obs.copy(confounders = setOf(ConfounderType.TRAVEL)) else obs
        }
        audit(trial.copy(baselineObservations = affected(trial.baselineObservations)), ProtocolState.CONFOUNDED)
        audit(trial.copy(activeObservations = affected(trial.activeObservations)), ProtocolState.CONFOUNDED)
    }

    @Test fun positiveVerdictPersistsEngineBootstrapAndFollowingNightExclusions() = runBlocking {
        val trial = strongChange()
        audit(trial, ProtocolState.CONFIRMED, setOf("2026-12-19"))
        assertEquals(1, record.evidence?.leftOut)
        assertEquals(7, record.evidence?.effect?.activeCount)
    }

    @Test fun auditRequiresReadableExclusionsAndCompleteDistinctPhases() = runBlocking {
        val trial = strongChange()
        val before = writes
        stored = BiohackJsonCodec.encodeTrial(trial)
        exclusions = null
        assertEquals(CoreStoreError.Storage, BehavioursAdapter.applyTrial(command("advance_phase")).errorOrNull())
        exclusions = "[]"
        for (invalid in listOf(
            trial.copy(activeObservations = trial.activeObservations.dropLast(1)),
            trial.copy(washoutObservations = listOf(day(19, false), day(20))),
            trial.copy(activeObservations = trial.activeObservations.dropLast(1) + trial.activeObservations.first()),
            trial.copy(activeObservations = trial.activeObservations.dropLast(1) + day(10, true)),
        )) refused(invalid)
        assertEquals(before, writes)
        stored = BiohackJsonCodec.encodeTrial(trial)
        assertTrue(BehavioursAdapter.applyTrial(command("end")).isOk)
        assertNull(record.evidence)
        assertEquals(trial.activeObservations, record.activeObservations)
    }

    @Test fun datedActiveAnswerPreservesTheMeasuredNightAndCannotReplaceAnAnswer() = runBlocking {
        val trial = freeze().copy(state = ProtocolState.ACTIVE_STACK)
        stored = BiohackJsonCodec.encodeTrial(trial)
        assertTrue(BehavioursAdapter.applyTrial(command("record_observation:2026-12-20")).isOk)
        assertEquals("2026-12-21", measuredNight)
        assertEquals(day(20), record.activeObservations.single())
        assertTrue(BehavioursAdapter.applyTrial(command("observe:73.25:2026-12-21")).isOk)
        measuredNight = null
        assertTrue(BehavioursAdapter.applyTrial(command("active_taken:2026-12-20")).isOk)
        assertTrue(BehavioursAdapter.applyTrial(command("active_missed:2026-12-21")).isOk)
        assertNull(measuredNight)
        val answered = listOf(day(20, true), day(21, false).copy(metricValue = 73.25))
        assertEquals(answered, record.activeObservations)
        val before = writes
        for (draft in listOf("active_missed:2026-12-20", "active_taken:2026-12-21", "active_taken:2026-12-22")) {
            assertEquals(CoreStoreError.Refused, BehavioursAdapter.applyTrial(command(draft)).errorOrNull())
        }
        assertEquals(before, writes)
        assertTrue(BehavioursAdapter.applyTrial(command("record_observation:2026-12-20")).isOk)
        assertEquals(answered, record.activeObservations)
    }
}
