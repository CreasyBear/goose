package com.noop.readmodel

public data class BehavioursRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val union13: Boolean,
    val importedKeys: List<String>,
    val storedKeys: List<String>,
    val nativeKeys: List<String>,
    val numericAnswers: List<Double?>,
    val doseIds: List<String>,
)

public data class BehavioursProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val orderedIds: List<String>,
    val labels: List<String>,
    val hiddenIds: List<String>,
    val answers: List<Double?>,
    val answered: Int,
    val total: Int,
    val derivedIds: List<String>,
    val defaultIds: List<String>,
    val nextId: String?,
)

public data class BehavioursState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val orderedIds: List<String>,
    val labels: List<String>,
    val hiddenIds: List<String>,
    val answers: List<Double?>,
    val answered: Int,
    val total: Int,
    val derivedIds: List<String>,
    val defaultIds: List<String>,
    val nextId: String?,
)

public data class BehavioursIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class CheckInChange(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val draftId: String,
    val canonicalIds: List<String>,
)

public data class CheckInReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val committed: List<String>,
    val unapplied: List<String>,
)

/** Missing outcomes failed to load. A measured empty cohort has an explicit 0 on both sides. */
public data class BehaviourImpactPreviews(
    val answeredDays: Int?,
    val byQuestion: Map<String, Map<String, BehaviourImpactProjection>>,
)

public data class BehaviourImpactRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val questionId: String,
    val outcome: String,
    val lagDays: Int,
    val cohortIds: List<String>,
) {
    public companion object {
        public const val NIGHTS_PER_ARM: Int = 10
        public const val FOLLOWING_NIGHT: Int = 1
        public const val HISTORY_DAYS: Int = 365
        public val outcomes: List<Pair<String, String>> = listOf(
            "HRV" to "HRV (ms)",
            "Resting heart rate" to "Resting HR",
            "Recovery" to "Recovery %",
            "Sleep" to "Sleep (min)",
        )
    }
}

public data class BehaviourImpactProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val questionId: String,
    val exposed: Int,
    val comparison: Int,
    val effect: Double?,
    val confidence: Double?,
    val excluded: Int,
    val adjustedP: Double?,
    val lower: Double?,
    val upper: Double?,
    val disclosure: String?,
    val trialEligible: Boolean,
    val lagDays: Int,
    val outcome: String,
)

public data class BehaviourImpactState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val questionId: String,
    val exposed: Int,
    val comparison: Int,
    val effect: Double?,
    val confidence: Double?,
    val excluded: Int,
    val adjustedP: Double?,
    val lower: Double?,
    val upper: Double?,
    val disclosure: String?,
    val trialEligible: Boolean,
    val lagDays: Int = BehaviourImpactRequest.FOLLOWING_NIGHT,
)

public data class BehaviourImpactIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class TrialsRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val trialId: String?,
    val findingId: String?,
)

public data class TrialPhaseProgress(
    val trialId: String,
    val recorded: Int,
    val required: Int,
    val unansweredDoseDay: String? = null,
) {
    val ready: Boolean get() = recorded >= required
}

public data class TrialOutcome(val delta: Double?, val lower: Double?, val upper: Double?, val rationale: String?)

public data class TrialsProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val trialIds: List<String>,
    val eligibleDays: Int,
    val delta: Double?,
    val phases: List<String>,
    val protocolIds: List<String>,
    val dayKeys: List<String>,
    val confounders: List<String>,
    val observations: List<Double?>,
    val lower: Double?,
    val upper: Double?,
    val phaseProgress: TrialPhaseProgress? = null,
    val followingNight: Double? = null,
    val outcomes: Map<String, TrialOutcome> = emptyMap(),
)

public data class TrialsState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val trialIds: List<String>,
    val eligibleDays: Int,
    val delta: Double?,
    val phases: List<String>,
    val protocolIds: List<String>,
    val dayKeys: List<String>,
    val confounders: List<String>,
    val observations: List<Double?>,
    val lower: Double?,
    val upper: Double?,
    val phaseProgress: TrialPhaseProgress? = null,
    val followingNight: Double? = null,
    val outcomes: Map<String, TrialOutcome> = emptyMap(),
)

public data class TrialsIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class TrialCommand(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val trialId: String?,
    val protocolId: String,
    val draftId: String,
)

public data class TrialReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val trialId: String,
)
