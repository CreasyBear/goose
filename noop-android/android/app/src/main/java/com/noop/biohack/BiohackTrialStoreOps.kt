package com.noop.biohack

/**
 * Typed allocation, version check, and supersession outcome for N-of-1 trial writes (`DC-P3FBW-280`, `DC-P3FBW-281`).
 */
data class TrialActivationResult(
    val activated: TrialRecord,
    val trialId: String,
    val hypothesisId: String,
    val supersededTrialIds: List<String>,
    val previousActiveTrialId: String?,
)

class StaleActiveTrialException(
    val expectedActiveTrialId: String?,
    val actualActiveTrialId: String?,
) : IllegalStateException(
    "Active trial changed before commit (expected=${expectedActiveTrialId ?: "none"}, actual=${actualActiveTrialId ?: "none"}).",
)

/**
 * Store-level protocol activation helper enforcing three N-of-1 invariants across both
 * [InMemoryBiohackStore] and [CoreBiohackStore]:
 * 1. Strictly monotonic `T-N` / `H-N` identifiers across all stored trials and evidence entries
 *    (never colliding or overwriting an earlier frozen trial).
 * 2. Expected active-trial version check when [verifyExpectedActive] is true (`DC-P3FBW-280`).
 * 3. Single-active-trial invariant: any previously active trial is transitioned cleanly to
 *    [ProtocolState.INCONCLUSIVE] (`Superseded by T-N`) before activating the new trial.
 */
object BiohackTrialStoreOps {

    fun nextTrialNumber(store: BiohackStore): Int =
        Nof1ProtocolEngine.nextMonotonicIdNumber(store.listTrials(), store.listEvidence())

    fun activateNewTrialResult(
        store: BiohackStore,
        nowSec: Long,
        expectedActiveTrialId: String? = null,
        verifyExpectedActive: Boolean = false,
        buildTrial: (trialId: String, hypothesisId: String) -> TrialRecord,
    ): TrialActivationResult {
        val durable = store as? CoreBiohackStore
        val snapshot = durable?.activationSnapshot()
        val existingTrials = snapshot?.trials ?: store.listTrials()
        val currentActive = existingTrials.firstOrNull { it.state.isActiveTrial }
        val actualActiveId = currentActive?.protocol?.trialId
        if (verifyExpectedActive && actualActiveId != expectedActiveTrialId) {
            throw StaleActiveTrialException(expectedActiveTrialId = expectedActiveTrialId, actualActiveTrialId = actualActiveId)
        }
        val nextNum = Nof1ProtocolEngine.nextMonotonicIdNumber(existingTrials, store.listEvidence())
        val trialId = "T-$nextNum"
        val hypothesisId = "H-$nextNum"
        val created = buildTrial(trialId, hypothesisId)
        require(created.protocol.trialId == trialId && created.protocol.hypothesisId == hypothesisId)
        require(created.state.isActiveTrial && created.evidence == null)
        val supersededIds = existingTrials.filter { it.state.isActiveTrial }.map { it.protocol.trialId }
        when {
            durable != null && snapshot != null -> durable.activateTrial(snapshot, created, actualActiveId, nowSec)
            store is InMemoryBiohackStore -> store.activateTrial(existingTrials, created, nowSec)
            else -> error("This store cannot atomically activate a trial")
        }
        return TrialActivationResult(
            activated = created,
            trialId = trialId,
            hypothesisId = hypothesisId,
            supersededTrialIds = supersededIds,
            previousActiveTrialId = actualActiveId,
        )
    }

    fun activateNewTrial(
        store: BiohackStore,
        nowSec: Long,
        buildTrial: (trialId: String, hypothesisId: String) -> TrialRecord,
    ): TrialRecord = activateNewTrialResult(store = store, nowSec = nowSec, buildTrial = buildTrial).activated
}
