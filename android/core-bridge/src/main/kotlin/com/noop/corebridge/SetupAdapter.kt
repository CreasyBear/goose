package com.noop.corebridge

/** The native owner supplies the decision it already has. No store, JNI or settings read at launch. */
data class SetupQuery(
    val generation: Long,
    val termsVersion: String,
    val consentAccepted: Boolean,
    val completed: Boolean,
    val checked: Boolean,
    val recovery: RecoverySnapshot? = null,
)

enum class SetupAction { Sample, LiveSource, Skip, AcceptTerms, Complete }
enum class SetupDecision { Refused, NeedsConsent, RecordConsent, Proceed }

class SetupRead internal constructor(val request: SetupQuery) {
    val requiresSetup get() = !request.consentAccepted || !request.completed

    /** After RecordConsent obtain a fresh read from the committed preferences before acting. */
    fun decision(action: SetupAction, generation: Long, termsVersion: String): SetupDecision {
        if (generation < 0 || request.generation != generation || request.recovery != null ||
            termsVersion.isEmpty() || termsVersion != request.termsVersion
        ) return SetupDecision.Refused
        when (action) {
            SetupAction.Sample -> return SetupDecision.Proceed
            SetupAction.Complete -> return if (request.consentAccepted) SetupDecision.Proceed else SetupDecision.Refused
            SetupAction.LiveSource, SetupAction.Skip -> if (!request.checked) return SetupDecision.NeedsConsent
            SetupAction.AcceptTerms -> Unit
        }
        return if (request.consentAccepted) SetupDecision.Proceed else SetupDecision.RecordConsent
    }
}

object SetupAdapter {
    fun setup(request: SetupQuery) = SetupRead(request)
}

/** Compare a displayed action with a fresh snapshot, including the kind within the same generation. */
fun RecoveryRead.admits(current: RecoverySnapshot?): Boolean =
    current != null && generation >= 0 && !nativeHold && !current.busy &&
        current.generation == generation && current.kind == kind && (canRetry || canRestart)
