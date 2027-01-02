package com.noop.biohack

import com.noop.biohack.format.GooseMissing
import com.noop.biohack.pk.DoseUnit
import java.time.LocalDate

/**
 * Formal N-of-1 trial lifecycle grounded in `AyushRajSinghParihar/weaponized-curiosity`
 * (MIT, commit `0b6d2d300d75af92326ee7c7555494855384d3e3`):
 * Evidence Ledger (`E-ID`), Competing Hypotheses (`H-ID`), Frozen Trial Protocols (`T-ID`),
 * strict holdout/washout discipline, symmetric confounder overlap guards, and negative result preservation.
 */
enum class ProtocolState(val label: String, val stepperIndex: Int) {
    HYPOTHESIS("HYPOTHESIS", 0),
    BASELINE_GATE("BASELINE", 1),
    ACTIVE_STACK("ACTIVE", 2),
    WASHOUT("WASHOUT", 3),
    VERDICT_AUDIT("VERDICT", 4),
    CONFIRMED("CONFIRMED", 4),
    INCONCLUSIVE("INCONCLUSIVE", 4),
    NEGATIVE("NEGATIVE", 4),
    CONFOUNDED("CONFOUNDED", 4),
    ;

    val isTerminal: Boolean
        get() = this == CONFIRMED || this == INCONCLUSIVE || this == NEGATIVE || this == CONFOUNDED

    val isActiveTrial: Boolean
        get() = !isTerminal
}

enum class ConfounderType(val label: String) {
    FEVER("Fever"),
    ALCOHOL("Alcohol"),
    EXTREME_STRAIN("Extreme Strain"),
    LATE_MEAL("Late Meal"),
    TRAVEL("Travel / Jet Lag"),
    ILLNESS("Illness"),
}

/**
 * Immutable pre-registered trial protocol (`T-ID`) locked before baseline collection begins.
 * Never mutated mid-trial so p-hacking / post-hoc endpoint switching is structurally impossible.
 */
data class FrozenTrialProtocol(
    val trialId: String,
    val hypothesisId: String,
    val hypothesisStatement: String,
    val competingHypothesis: String,
    val compound: String,
    /** 0 when the wearer gave none. Ask [hasDose] before it is printed. */
    /** In [doseUnit]. The name is from when every dose here was in mg. */
    val doseMg: Double,
    val timingRule: String,
    val primaryMetric: PrimaryMetric,
    val expectedDirection: EffectDirection,
    val baselineDaysRequired: Int = 14,
    val activeDaysRequired: Int = 14,
    val washoutDays: Int = 7,
    val minAdherencePct: Double = 80.0,
    val maxConfounderOverlapPct: Double = 25.0,
    val frozenAtEpochSec: Long,
    val notes: String = "",
    /** Number of A-B crossover blocks (`1` = single non-repeating A-B; `>= 2` = ABAB crossover). */
    val crossoverBlocks: Int = 1,
    val doseUnit: DoseUnit = DoseUnit.MG,
) {
    /** True when the trial uses a single non-repeating A-B block lacking ABAB crossover replication. */
    val requiresCrossover: Boolean
        get() = crossoverBlocks < 2

    val singleBlockWarning: Boolean
        get() = requiresCrossover

    /**
     * Whether the wearer gave this trial a dose. One made from a finding of the journal has none. Until 24 December 2026 it was stored
     * with 1 mg that nobody had typed, and that is none either (Swift `FrozenTrialProtocol.dose`).
     */
    val hasDose: Boolean
        get() = doseMg > 0.0 && !(doseMg == 1.0 && notes.startsWith(PROMOTED_NOTES))

    companion object {
        /** How the notes of a trial begin that was made from a finding of the journal. */
        const val PROMOTED_NOTES = "Promoted from Journal Impact:"
    }

    init {
        require(trialId.isNotBlank()) { "trialId must not be blank" }
        require(hypothesisId.isNotBlank()) { "hypothesisId must not be blank" }
        require(compound.isNotBlank()) { "compound must not be blank" }
        require(doseMg >= 0.0) { "doseMg must not be negative" }
        require(baselineDaysRequired >= 3) { "baselineDaysRequired must be >= 3" }
        require(activeDaysRequired >= 3) { "activeDaysRequired must be >= 3" }
        require(washoutDays >= 0) { "washoutDays must be >= 0" }
        require(minAdherencePct in 1.0..100.0) { "minAdherencePct must be in 1..100" }
        require(maxConfounderOverlapPct in 0.0..100.0) { "maxConfounderOverlapPct must be in 0..100" }
        require(crossoverBlocks >= 1) { "crossoverBlocks must be >= 1" }
    }
}

data class DailyTrialObservation(
    val date: String,
    val metricValue: Double,
    val doseTaken: Boolean? = null,
    val confounders: Set<ConfounderType> = emptySet(),
)

data class ProtocolTransition(
    val from: ProtocolState,
    val to: ProtocolState,
    val timestampSec: Long,
    val note: String,
)

/**
 * Permanent Evidence Ledger record (`E-ID`). Preserves CONFIRMED, NEGATIVE, INCONCLUSIVE, and
 * CONFOUNDED verdicts identically so negative findings are never lost to selection bias.
 */
data class EvidenceEntry(
    val evidenceId: String,
    val trialId: String,
    val hypothesisId: String,
    val compound: String,
    /** In [doseUnit], as in the trial's plan. */
    val doseMg: Double,
    val primaryMetric: PrimaryMetric,
    val expectedDirection: EffectDirection,
    val verdict: ProtocolState,
    val effect: BlockBootstrapResult,
    val adherencePct: Double,
    val confounderOverlapPct: Double,
    val observedConfounders: Set<ConfounderType>,
    val washoutCleanDays: Int,
    val auditedAtEpochSec: Long,
    val rationale: String,
    /** Explicit flag for single non-repeating A-B blocks lacking ABAB crossover replication. */
    val singleBlockWarning: Boolean = false,
    val requiresCrossover: Boolean = singleBlockWarning,
    /** Days of the two phases whose night is a rest or sick day, so they are on neither side. */
    val leftOut: Int = 0,
    val doseUnit: DoseUnit = DoseUnit.MG,
) {
    val isPreservedNegative: Boolean
        get() = verdict == ProtocolState.NEGATIVE
}

/** The rest and sick days could not be read, so there is no comparison (Swift `DaysNotLoaded`). */
class DaysNotLoaded : IllegalStateException(GooseMissing.NotLoaded.text)

data class TrialRecord(
    val protocol: FrozenTrialProtocol,
    val state: ProtocolState = ProtocolState.HYPOTHESIS,
    val baselineObservations: List<DailyTrialObservation> = emptyList(),
    val activeObservations: List<DailyTrialObservation> = emptyList(),
    val washoutObservations: List<DailyTrialObservation> = emptyList(),
    val washoutBreachCount: Int = 0,
    val evidence: EvidenceEntry? = null,
    val transitions: List<ProtocolTransition> = emptyList(),
) {
    /** Active-phase dosing adherence % (days with `doseTaken == true` / total active days). */
    val adherencePct: Double
        get() {
            if (activeObservations.isEmpty()) return 0.0
            val taken = activeObservations.count { it.doseTaken == true }
            return (taken.toDouble() / activeObservations.size.toDouble()) * 100.0
        }

    /** Baseline-phase confounder overlap % (baseline days with >=1 confounder / total baseline days). */
    val baselineConfounderOverlapPct: Double
        get() {
            if (baselineObservations.isEmpty()) return 0.0
            val confounded = baselineObservations.count { it.confounders.isNotEmpty() }
            return (confounded.toDouble() / baselineObservations.size.toDouble()) * 100.0
        }

    /** Active-phase confounder overlap % (active days with >=1 confounder / total active days). */
    val activeConfounderOverlapPct: Double
        get() {
            if (activeObservations.isEmpty()) return 0.0
            val confounded = activeObservations.count { it.confounders.isNotEmpty() }
            return (confounded.toDouble() / activeObservations.size.toDouble()) * 100.0
        }

    /** Worst-phase confounder overlap % across both baseline and active phases. */
    val confounderOverlapPct: Double
        get() = maxOf(baselineConfounderOverlapPct, activeConfounderOverlapPct)

    /** Consecutive calendar days with explicit `doseTaken == false` from the end of washoutObservations. */
    val consecutiveCleanWashoutDays: Int
        get() {
            if (washoutObservations.isEmpty()) return 0
            val sorted = washoutObservations.sortedBy { it.date }
            var clean = 0
            var expectedDate: LocalDate? = null
            for (obs in sorted.asReversed()) {
                if (obs.doseTaken != false) break
                val parsed = runCatching { LocalDate.parse(obs.date) }.getOrNull() ?: break
                if (expectedDate != null && parsed != expectedDate) break
                clean++
                expectedDate = parsed.minusDays(1)
            }
            return clean
        }

    internal val allObservedConfounders: Set<ConfounderType>
        get() = (baselineObservations + activeObservations + washoutObservations)
            .flatMap { it.confounders }
            .toSet()

    val canAdvanceFromBaseline: Boolean
        get() = state == ProtocolState.BASELINE_GATE &&
            baselineObservations.size >= protocol.baselineDaysRequired

    val canAdvanceFromActive: Boolean
        get() = state == ProtocolState.ACTIVE_STACK &&
            activeObservations.size >= protocol.activeDaysRequired

    val canAdvanceFromWashout: Boolean
        get() = state == ProtocolState.WASHOUT &&
            consecutiveCleanWashoutDays >= protocol.washoutDays
}

/**
 * Pure deterministic state-machine engine for N-of-1 trials.
 */
object Nof1ProtocolEngine {

    fun createFrozenTrial(
        trialId: String,
        hypothesisId: String,
        hypothesisStatement: String,
        competingHypothesis: String,
        compound: String,
        doseMg: Double,
        timingRule: String,
        primaryMetric: PrimaryMetric,
        expectedDirection: EffectDirection,
        baselineDaysRequired: Int = 14,
        activeDaysRequired: Int = 14,
        washoutDays: Int = 7,
        minAdherencePct: Double = 80.0,
        maxConfounderOverlapPct: Double = 25.0,
        frozenAtEpochSec: Long,
        notes: String = "",
        crossoverBlocks: Int = 1,
    ): TrialRecord {
        val protocol = FrozenTrialProtocol(
            trialId = trialId,
            hypothesisId = hypothesisId,
            hypothesisStatement = hypothesisStatement,
            competingHypothesis = competingHypothesis,
            compound = compound,
            doseMg = doseMg,
            timingRule = timingRule,
            primaryMetric = primaryMetric,
            expectedDirection = expectedDirection,
            baselineDaysRequired = baselineDaysRequired,
            activeDaysRequired = activeDaysRequired,
            washoutDays = washoutDays,
            minAdherencePct = minAdherencePct,
            maxConfounderOverlapPct = maxConfounderOverlapPct,
            frozenAtEpochSec = frozenAtEpochSec,
            notes = notes,
            crossoverBlocks = crossoverBlocks,
        )
        return TrialRecord(protocol = protocol, state = ProtocolState.HYPOTHESIS)
    }

    /**
     * Maps a [JournalImpactEngine] outcome label onto a pre-registerable [PrimaryMetric].
     * Strictly maps only exact matching physiological endpoints (e.g. total `"Sleep (min)"` is NOT
     * silently mapped to `DEEP_SLEEP_MIN`). Returns `null` for unsupported outcomes.
     */
    fun primaryMetricForJournalOutcome(outcome: String): PrimaryMetric? {
        val norm = outcome.trim().lowercase(java.util.Locale.US)
        return when {
            "hrv" in norm -> PrimaryMetric.HRV_MS
            "resting hr" in norm || "rhr" in norm -> PrimaryMetric.RHR_BPM
            "deep" in norm -> PrimaryMetric.DEEP_SLEEP_MIN
            "recovery" in norm || "charge" in norm -> PrimaryMetric.RECOVERY_PCT
            else -> null
        }
    }

    /**
     * Computes the next strictly monotonic numeric suffix for `T-<N>` / `H-<N>` / `E-<N>` across
     * all stored trials and evidence ledger records so a new or promoted protocol can never collide
     * with or silently overwrite an existing frozen trial.
     */
    fun nextMonotonicIdNumber(
        trials: List<TrialRecord>,
        evidence: List<EvidenceEntry>,
        floor: Int = 101,
    ): Int {
        var maxNum = floor - 1
        fun scanId(id: String) {
            val digits = id.trim().substringAfterLast('-', missingDelimiterValue = "").toIntOrNull()
            if (digits != null && digits > maxNum) maxNum = digits
        }
        for (t in trials) {
            scanId(t.protocol.trialId)
            scanId(t.protocol.hypothesisId)
            t.evidence?.let { e ->
                scanId(e.evidenceId)
                scanId(e.trialId)
                scanId(e.hypothesisId)
            }
        }
        for (e in evidence) {
            scanId(e.evidenceId)
            scanId(e.trialId)
            scanId(e.hypothesisId)
        }
        return maxNum + 1
    }

    /**
     * Closes a still-active trial into a terminal [ProtocolState.INCONCLUSIVE] state before a
     * replacement trial is frozen, preserving all frozen protocol fields and observations while
     * maintaining the single-active-trial invariant.
     */
    fun supersedeActiveTrial(
        trial: TrialRecord,
        nowSec: Long,
        replacedByTrialId: String,
    ): TrialRecord {
        if (trial.state.isTerminal) return trial
        require(replacedByTrialId.isNotBlank()) { "replacedByTrialId must not be blank" }
        return trial.transitionTo(
            ProtocolState.INCONCLUSIVE,
            nowSec,
            "Superseded by $replacedByTrialId before verdict audit",
        )
    }

    /**
     * Promotes a ranked observational [JournalImpactRow] (`status == Ranked`, `min(nYes, nNo) >= 10`)
     * into a frozen pre-registered N-of-1 [TrialRecord] (`T-ID` / `H-ID`).
     *
     * Refuses `Building` candidates, underpowered cohorts, and unmapped outcomes so observational
     * associations cannot bypass statistical gating or silently substitute an unrelated endpoint.
     *
     * The trial has no dose: the finding is about a yes or a no of the journal, and nobody has typed an amount.
     */
    fun promoteFromJournalImpact(
        finding: JournalImpactRow,
        trialId: String,
        hypothesisId: String,
        frozenAtEpochSec: Long,
        timingRule: String? = null,
        baselineDaysRequired: Int = 14,
        activeDaysRequired: Int = 14,
        washoutDays: Int = 7,
        openBaselineGate: Boolean = true,
    ): TrialRecord {
        require(finding.status == JournalImpactStatus.Ranked && finding.effectDelta != null) {
            "Only Ranked journal findings (min(nYes, nNo) >= ${JournalImpactEngine.MIN_GROUP_SIZE}) may be promoted"
        }
        require(minOf(finding.nYes, finding.nNo) >= JournalImpactEngine.MIN_GROUP_SIZE) {
            "Journal finding group size (${finding.nYes}/${finding.nNo}) is below minimum ${JournalImpactEngine.MIN_GROUP_SIZE}"
        }
        val delta = finding.effectDelta
        require(delta.isFinite()) { "Journal finding effectDelta must be finite" }
        val metric = requireNotNull(primaryMetricForJournalOutcome(finding.outcome)) {
            "Unsupported journal outcome for N-of-1 promotion: '${finding.outcome}'"
        }
        val direction = if (delta >= 0.0) EffectDirection.INCREASE else EffectDirection.DECREASE
        val intervention = finding.displayName.trim().ifEmpty { finding.canonical }
        val signedDelta = formatSigned(delta, metric.unit)
        val lagLabel = if (finding.lagDays == 0) "same day" else "lag +${finding.lagDays}d"
        val resolvedTiming = timingRule?.trim()?.takeIf { it.isNotEmpty() } ?: "Journal behavior ($lagLabel)"
        val trial = createFrozenTrial(
            trialId = trialId,
            hypothesisId = hypothesisId,
            hypothesisStatement = "$intervention ($lagLabel) shifts ${metric.displayName} (journal obs $signedDelta, n=${finding.nYes}/${finding.nNo})",
            competingHypothesis = "H0: Observational journal association reflects confounding or seasonal drift",
            compound = intervention,
            doseMg = 0.0,
            timingRule = resolvedTiming,
            primaryMetric = metric,
            expectedDirection = direction,
            baselineDaysRequired = baselineDaysRequired,
            activeDaysRequired = activeDaysRequired,
            washoutDays = washoutDays,
            frozenAtEpochSec = frozenAtEpochSec,
            notes = "${FrozenTrialProtocol.PROMOTED_NOTES} ${finding.canonical} -> ${finding.outcome} ($lagLabel, Δ=$signedDelta, fdr=${finding.fdrSignificant})",
        )
        return if (openBaselineGate) beginBaselineGate(trial, frozenAtEpochSec) else trial
    }

    fun beginBaselineGate(trial: TrialRecord, nowSec: Long): TrialRecord {
        check(trial.state == ProtocolState.HYPOTHESIS) {
            "Cannot enter BASELINE_GATE from ${trial.state}"
        }
        return trial.transitionTo(ProtocolState.BASELINE_GATE, nowSec, "Protocol frozen; baseline gate opened")
    }

    fun recordObservation(trial: TrialRecord, obs: DailyTrialObservation): TrialRecord = when (trial.state) {
        ProtocolState.BASELINE_GATE -> {
            val updated = upsertByDate(trial.baselineObservations, obs)
            trial.copy(baselineObservations = updated)
        }
        ProtocolState.ACTIVE_STACK -> {
            val updated = upsertByDate(trial.activeObservations, obs)
            trial.copy(activeObservations = updated)
        }
        ProtocolState.WASHOUT -> {
            val updated = upsertByDate(trial.washoutObservations, obs)
            trial.copy(
                washoutObservations = updated,
                washoutBreachCount = updated.count { it.doseTaken == true },
            )
        }
        else -> throw IllegalStateException("Cannot record observation while in state ${trial.state}")
    }

    fun startActiveStack(trial: TrialRecord, nowSec: Long): TrialRecord {
        check(trial.state == ProtocolState.BASELINE_GATE) {
            "Cannot enter ACTIVE_STACK from ${trial.state}"
        }
        check(trial.baselineObservations.size >= trial.protocol.baselineDaysRequired) {
            "Baseline gate unmet: ${trial.baselineObservations.size}/${trial.protocol.baselineDaysRequired} days"
        }
        return trial.transitionTo(
            ProtocolState.ACTIVE_STACK,
            nowSec,
            "Baseline gate passed (${trial.baselineObservations.size} days)",
        )
    }

    fun beginWashout(trial: TrialRecord, nowSec: Long): TrialRecord {
        check(trial.state == ProtocolState.ACTIVE_STACK) {
            "Cannot enter WASHOUT from ${trial.state}"
        }
        check(trial.activeObservations.size >= trial.protocol.activeDaysRequired) {
            "Active phase incomplete: ${trial.activeObservations.size}/${trial.protocol.activeDaysRequired} days"
        }
        return trial.transitionTo(
            ProtocolState.WASHOUT,
            nowSec,
            "Active phase finished (${trial.activeObservations.size} days, adherence ${"%.0f".format(trial.adherencePct)}%)",
        )
    }

    fun enterVerdictAudit(trial: TrialRecord, nowSec: Long): TrialRecord {
        check(trial.state == ProtocolState.WASHOUT) {
            "Cannot enter VERDICT_AUDIT from ${trial.state}; washout discipline is mandatory"
        }
        check(trial.consecutiveCleanWashoutDays >= trial.protocol.washoutDays) {
            "Washout incomplete: ${trial.consecutiveCleanWashoutDays}/${trial.protocol.washoutDays} consecutive clean days"
        }
        return trial.transitionTo(
            ProtocolState.VERDICT_AUDIT,
            nowSec,
            "Washout complete (${trial.consecutiveCleanWashoutDays} clean days)",
        )
    }

    /**
     * Evaluates a trial in [ProtocolState.VERDICT_AUDIT], enforcing confounder overlap and adherence
     * gates before statistical verdict assignment, and emits a permanent [EvidenceEntry] (`E-ID`).
     *
     * If [fullHistorySeries] is supplied (e.g. multi-month/900-day series), strictly causal 30-day
     * rolling median detrending runs over the full series; otherwise it runs over the trial's own
     * combined baseline + active + washout series.
     */
    fun finalizeVerdict(
        trial: TrialRecord,
        evidenceId: String,
        fullHistorySeries: List<DatedMetric> = emptyList(),
        nowSec: Long,
        seed: Long = 42L,
        bootstrapIterations: Int = BlockBootstrapStats.DEFAULT_ITERATIONS,
        /** The core's rest and sick days. Null when they could not be read: it throws [DaysNotLoaded] and the trial waits. */
        leftOut: Set<String>? = emptySet(),
    ): TrialRecord {
        check(trial.state == ProtocolState.VERDICT_AUDIT) {
            "Cannot finalize verdict from ${trial.state}; must be in VERDICT_AUDIT"
        }
        require(evidenceId.isNotBlank()) { "evidenceId must not be blank" }
        if (leftOut == null) throw DaysNotLoaded()

        val trialSeries = (trial.baselineObservations + trial.activeObservations + trial.washoutObservations)
            .associate { it.date to it.metricValue }
        val mergedSeries = LinkedHashMap<String, Double>()
        fullHistorySeries.sortedBy { it.date }.forEach { mergedSeries[it.date] = it.value }
        trialSeries.forEach { (d, v) -> mergedSeries[d] = v }

        val combined = mergedSeries.entries
            .map { DatedMetric(it.key, it.value) }
            .sortedBy { it.date }

        val baselineDates = trial.baselineObservations.map { it.date }.toSet()
        val activeDates = trial.activeObservations.map { it.date }.toSet()
        // A day of the trial is named after its dose, and the night that answers it is filed a day later.
        val nightLeftOut = combined.map { it.date }.filter { date ->
            runCatching { java.time.LocalDate.parse(date).plusDays(1).toString() in leftOut }.getOrDefault(false)
        }.toSet()
        val notCounted = nightLeftOut + (trial.baselineObservations + trial.activeObservations + trial.washoutObservations)
            .filter { ConfounderType.FEVER in it.confounders }
            .map { it.date }

        val detrended = BlockBootstrapStats.detrendCausalTrailingMedian(
            series = combined,
            excludedBaselineDates = activeDates + notCounted,
        )
        val baseRes = detrended.filter { !it.abstained && it.date in baselineDates && it.date !in notCounted }.map { it.residual }
        val actRes = detrended.filter { !it.abstained && it.date in activeDates && it.date !in notCounted }.map { it.residual }

        val stats = if (baseRes.isNotEmpty() && actRes.isNotEmpty()) {
            BlockBootstrapStats.movingBlockBootstrap(
                baselineResiduals = baseRes,
                activeResiduals = actRes,
                metric = trial.protocol.primaryMetric,
                seed = seed,
                iterations = bootstrapIterations,
            )
        } else {
            BlockBootstrapResult(
                metric = trial.protocol.primaryMetric,
                pointEstimate = 0.0,
                ciLower95 = 0.0,
                ciUpper95 = 0.0,
                baselineMeanResidual = 0.0,
                activeMeanResidual = 0.0,
                baselineCount = baseRes.size,
                activeCount = actRes.size,
                blockLengthDays = BlockBootstrapStats.DEFAULT_BLOCK_LENGTH_DAYS,
                bootstrapIterations = bootstrapIterations,
                practicalThreshold = trial.protocol.primaryMetric.practicalThreshold,
            )
        }

        val adherence = trial.adherencePct
        val baselineOverlap = trial.baselineConfounderOverlapPct
        val activeOverlap = trial.activeConfounderOverlapPct
        val confounderOverlap = maxOf(baselineOverlap, activeOverlap)
        val observedConfounders = (trial.baselineObservations + trial.activeObservations)
            .flatMap { it.confounders }
            .toSet()
        val singleBlock = trial.protocol.requiresCrossover

        val (verdict, rationale) = when {
            baselineOverlap > trial.protocol.maxConfounderOverlapPct -> {
                ProtocolState.CONFOUNDED to
                    "Baseline confounder overlap ${"%.1f".format(baselineOverlap)}% exceeded ${"%.0f".format(trial.protocol.maxConfounderOverlapPct)}% cap (${observedConfounders.joinToString { it.label }})."
            }
            activeOverlap > trial.protocol.maxConfounderOverlapPct -> {
                ProtocolState.CONFOUNDED to
                    "Active confounder overlap ${"%.1f".format(activeOverlap)}% exceeded ${"%.0f".format(trial.protocol.maxConfounderOverlapPct)}% cap (${observedConfounders.joinToString { it.label }})."
            }
            adherence < trial.protocol.minAdherencePct -> {
                ProtocolState.CONFOUNDED to
                    "Adherence ${"%.1f".format(adherence)}% fell below ${"%.0f".format(trial.protocol.minAdherencePct)}% pre-registered floor."
            }
            baseRes.isEmpty() || actRes.isEmpty() -> {
                ProtocolState.INCONCLUSIVE to
                    "Insufficient non-abstained baseline or active nights for detrended inference."
            }
            stats.isConfirmedFor(trial.protocol.expectedDirection) -> {
                ProtocolState.CONFIRMED to
                    "Detrended effect ${formatSigned(stats.pointEstimate, trial.protocol.primaryMetric.unit)} " +
                    "(95% CI [${formatSigned(stats.ciLower95)}, ${formatSigned(stats.ciUpper95)}]) exceeded practical threshold."
            }
            stats.isNegativeFor(trial.protocol.expectedDirection) -> {
                ProtocolState.NEGATIVE to
                    "Preserved negative result: detrended effect ${formatSigned(stats.pointEstimate, trial.protocol.primaryMetric.unit)} " +
                    "(95% CI [${formatSigned(stats.ciLower95)}, ${formatSigned(stats.ciUpper95)}]) failed to support ${trial.protocol.hypothesisId}."
            }
            else -> {
                ProtocolState.INCONCLUSIVE to
                    "95% CI [${formatSigned(stats.ciLower95)}, ${formatSigned(stats.ciUpper95)}] straddles null or practical threshold; insufficient precision."
            }
        }

        val evidence = EvidenceEntry(
            evidenceId = evidenceId,
            trialId = trial.protocol.trialId,
            hypothesisId = trial.protocol.hypothesisId,
            compound = trial.protocol.compound,
            doseMg = if (trial.protocol.hasDose) trial.protocol.doseMg else 0.0,
            doseUnit = trial.protocol.doseUnit,
            primaryMetric = trial.protocol.primaryMetric,
            expectedDirection = trial.protocol.expectedDirection,
            verdict = verdict,
            effect = stats,
            adherencePct = adherence,
            confounderOverlapPct = confounderOverlap,
            observedConfounders = observedConfounders,
            washoutCleanDays = trial.consecutiveCleanWashoutDays,
            auditedAtEpochSec = nowSec,
            rationale = rationale,
            singleBlockWarning = singleBlock,
            requiresCrossover = singleBlock,
            leftOut = (baselineDates + activeDates).count { it in nightLeftOut },
        )

        return trial.transitionTo(verdict, nowSec, rationale).copy(evidence = evidence)
    }

    private fun upsertByDate(
        list: List<DailyTrialObservation>,
        obs: DailyTrialObservation,
    ): List<DailyTrialObservation> {
        val byDate = LinkedHashMap<String, DailyTrialObservation>()
        list.forEach { byDate[it.date] = it }
        byDate[obs.date] = obs
        return byDate.values.sortedBy { it.date }
    }

    private fun TrialRecord.transitionTo(
        target: ProtocolState,
        nowSec: Long,
        note: String,
    ): TrialRecord = copy(
        state = target,
        transitions = transitions + ProtocolTransition(state, target, nowSec, note),
    )

    private fun formatSigned(value: Double, unit: String = ""): String {
        val sign = if (value >= 0.0) "+" else ""
        val num = String.format(java.util.Locale.US, "%s%.1f", sign, value)
        return if (unit.isEmpty()) num else "$num $unit"
    }
}
