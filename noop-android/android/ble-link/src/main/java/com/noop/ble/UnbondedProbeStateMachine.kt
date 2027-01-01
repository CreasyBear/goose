package com.noop.ble

/**
 * Pure immutable state reducer for the unbonded WHOOP 5/MG offload probe (`#1635`).
 *
 * Replaces scattered `@Volatile` probe flags across GATT binder and actor/looper callbacks with
 * deterministic transitions over an immutable [UnbondedProbeState] snapshot. Module-internal in
 * `:ble-link`; exposed to `:app` through [com.noop.ble.link.LinkController].
 */
internal enum class ProbeEvidence {
    NONE,
    SERVES_NOTIFICATIONS,
    ANSWERS_COMMANDS,
}

internal data class UnbondedProbeState(
    val startedThisLink: Boolean = false,
    val skipLogged: Boolean = false,
    val deferrals: Int = 0,
    val subscribing: Boolean = false,
    val subscribedCount: Int = 0,
    val awaitingReply: Boolean = false,
    val askedAtMs: Long = 0L,
    val evidence: ProbeEvidence = ProbeEvidence.NONE,
)

internal sealed class UnbondedProbeEvent {
    object MarkSkipLogged : UnbondedProbeEvent()
    object DeferredForDis : UnbondedProbeEvent()
    object Started : UnbondedProbeEvent()
    object BeginSubscribing : UnbondedProbeEvent()
    object SubscribedOne : UnbondedProbeEvent()
    object StopSubscribing : UnbondedProbeEvent()
    object SubscribeRefused : UnbondedProbeEvent()
    data class QuestionAsked(val atMs: Long) : UnbondedProbeEvent()
    data class FrameObserved(val evidence: ProbeEvidence) : UnbondedProbeEvent()
    object Conclude : UnbondedProbeEvent()
    data class SetEvidence(val evidence: ProbeEvidence) : UnbondedProbeEvent()
    data class SetAwaitingReply(val awaiting: Boolean) : UnbondedProbeEvent()
    object Reset : UnbondedProbeEvent()
}

internal object UnbondedProbeStateMachine {

    fun step(state: UnbondedProbeState, event: UnbondedProbeEvent): UnbondedProbeState = when (event) {
        UnbondedProbeEvent.MarkSkipLogged -> state.copy(skipLogged = true)
        UnbondedProbeEvent.DeferredForDis -> state.copy(deferrals = state.deferrals + 1)
        UnbondedProbeEvent.Started -> state.copy(startedThisLink = true)
        UnbondedProbeEvent.BeginSubscribing -> state.copy(
            subscribing = true,
            subscribedCount = 0,
            evidence = ProbeEvidence.NONE,
        )
        UnbondedProbeEvent.SubscribedOne -> if (state.subscribing) {
            state.copy(subscribedCount = state.subscribedCount + 1)
        } else {
            state
        }
        UnbondedProbeEvent.StopSubscribing -> state.copy(subscribing = false)
        UnbondedProbeEvent.SubscribeRefused -> state.copy(subscribing = false, awaitingReply = false)
        is UnbondedProbeEvent.QuestionAsked -> state.copy(
            subscribing = false,
            awaitingReply = true,
            askedAtMs = event.atMs,
        )
        is UnbondedProbeEvent.FrameObserved -> if (!state.awaitingReply) {
            state
        } else {
            val stronger = if (event.evidence.ordinal > state.evidence.ordinal) {
                event.evidence
            } else {
                state.evidence
            }
            state.copy(evidence = stronger)
        }
        UnbondedProbeEvent.Conclude -> if (!state.awaitingReply) {
            state
        } else {
            state.copy(awaitingReply = false)
        }
        is UnbondedProbeEvent.SetEvidence -> state.copy(evidence = event.evidence)
        is UnbondedProbeEvent.SetAwaitingReply -> state.copy(awaitingReply = event.awaiting)
        UnbondedProbeEvent.Reset -> UnbondedProbeState()
    }
}
