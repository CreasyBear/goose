package com.noop.ble.offload

import com.noop.protocol.DeviceFamily

/** One capability per begin, retained from frame ingress to the final GATT dispatch. */
class HistoryAttemptIdentity internal constructor(val id: Long, val generation: Int, val session: Int, val family: DeviceFamily)

/**
 * The five durability barriers required before a chunk may be minted as a [CommittedChunk]
 * eligible for `HISTORICAL_DATA_RESULT (23)` acknowledgement.
 */
enum class DurabilityStep {
    DECODED_ROWS,
    REJECTED_ARCHIVE,
    RAW_ARCHIVE,
    LEDGER_ROW,
    END_CURSOR,
}

sealed interface StepResult {
    data object Durable : StepResult
    data object NotApplicable : StepResult
    data object NotConfigured : StepResult
    data class Failed(val reason: String) : StepResult
}

data class DurabilityReceipts(
    val results: Map<DurabilityStep, StepResult>,
    val raw: RawArchiveReceipt? = null,
)

/** Outcome of [ChunkCommitter.commit]: either a non-forgeable [CommittedChunk] or [WithheldChunk]. */
sealed interface ChunkCommitResult {
    val owner: HistoryAttemptIdentity
    val attemptId get() = owner.id
    val generation get() = owner.generation
    val chunkIndex: Int
    val receipts: DurabilityReceipts
}

// File-private minters: cannot be named or invoked outside this file, while letting
// CommittedChunk and WithheldChunk keep strictly `private constructor` with zero `copy()`.
private var mintCommittedChunk: (
    (HistoryAttemptIdentity, Int, EndToken, Int, Int, DurabilityReceipts) -> CommittedChunk
)? = null

private var mintWithheldChunk: (
    (HistoryAttemptIdentity, Int, EndToken?, DurabilityStep?, String, DurabilityReceipts) -> WithheldChunk
)? = null

/**
 * Non-forgeable proof that every required durability step for one `HISTORY_END` chunk completed
 * under the active `(attemptId, generation)`.
 *
 * Has a `private constructor` and NO `copy()` method; the sole minting entry point in the entire
 * codebase is [ChunkCommitter.commit].
 */
class CommittedChunk private constructor(
    override val owner: HistoryAttemptIdentity,
    override val chunkIndex: Int,
    val token: EndToken,
    val frameCount: Int,
    val rejectedCount: Int,
    override val receipts: DurabilityReceipts,
) : ChunkCommitResult {

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is CommittedChunk &&
                owner === other.owner &&
                chunkIndex == other.chunkIndex &&
                token == other.token &&
                frameCount == other.frameCount &&
                rejectedCount == other.rejectedCount &&
                receipts == other.receipts
            )

    override fun hashCode(): Int {
        var r = owner.hashCode()
        r = 31 * r + chunkIndex
        r = 31 * r + token.hashCode()
        r = 31 * r + frameCount
        r = 31 * r + rejectedCount
        r = 31 * r + receipts.hashCode()
        return r
    }

    override fun toString(): String =
        "CommittedChunk(attemptId=$attemptId, generation=$generation, chunkIndex=$chunkIndex, " +
            "token=${token.hex}, frames=$frameCount, rejected=$rejectedCount)"

    companion object {
        init {
            mintCommittedChunk = ::CommittedChunk
        }
    }
}

/**
 * Non-forgeable proof that a chunk was withheld from acknowledgement, carrying the failing
 * [failedStep] (if a durability step failed) and a machine-readable [reason].
 *
 * Has a `private constructor` and NO `copy()` method; the sole minting entry point in the entire
 * codebase is [ChunkCommitter.commit].
 */
class WithheldChunk private constructor(
    override val owner: HistoryAttemptIdentity,
    override val chunkIndex: Int,
    val token: EndToken?,
    val failedStep: DurabilityStep?,
    val reason: String,
    override val receipts: DurabilityReceipts,
) : ChunkCommitResult {

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is WithheldChunk &&
                owner === other.owner &&
                chunkIndex == other.chunkIndex &&
                token == other.token &&
                failedStep == other.failedStep &&
                reason == other.reason &&
                receipts == other.receipts
            )

    override fun hashCode(): Int {
        var r = owner.hashCode()
        r = 31 * r + chunkIndex
        r = 31 * r + (token?.hashCode() ?: 0)
        r = 31 * r + (failedStep?.hashCode() ?: 0)
        r = 31 * r + reason.hashCode()
        r = 31 * r + receipts.hashCode()
        return r
    }

    override fun toString(): String =
        "WithheldChunk(attemptId=$attemptId, generation=$generation, chunkIndex=$chunkIndex, " +
            "failedStep=$failedStep, reason=$reason)"

    companion object {
        init {
            mintWithheldChunk = ::WithheldChunk
        }
    }
}

/**
 * Sole minting authority for [CommittedChunk] and [WithheldChunk]. Enforces all five durability
 * barriers fail-closed.
 */
object ChunkCommitter {
    init {
        // Trigger companion <clinit> so the file-private minters are registered before any commit().
        CommittedChunk
        WithheldChunk
    }
    fun commit(
        owner: HistoryAttemptIdentity,
        activeOwner: HistoryAttemptIdentity?,
        activeGeneration: Int,
        chunkIndex: Int,
        token: EndToken?,
        frameCount: Int,
        rejectedCount: Int,
        receipts: DurabilityReceipts,
        expectedCountVerdict: ExpectedCountVerdict = ExpectedCountVerdict.Unavailable,
    ): ChunkCommitResult {
        fun withhold(step: DurabilityStep?, reason: String): WithheldChunk =
            checkNotNull(mintWithheldChunk)(owner, chunkIndex, token, step, reason, receipts)

        if (token == null) {
            return withhold(null, "invalid-end-token")
        }
        if (owner !== activeOwner || owner.id <= 0L || owner.generation < 0 || owner.generation != activeGeneration) {
            return withhold(null, "stale-attempt-or-generation")
        }
        if (frameCount < 0 || rejectedCount < 0 || chunkIndex <= 0) {
            return withhold(null, "invalid-chunk-counts")
        }
        if (expectedCountVerdict is ExpectedCountVerdict.Shortfall) {
            return withhold(
                null,
                "expected-count-shortfall(${expectedCountVerdict.received}/${expectedCountVerdict.expected}," +
                    "attempt=${expectedCountVerdict.attemptNumber}/${expectedCountVerdict.budget})",
            )
        }

        // All 5 durability steps must be present and satisfied according to fail-closed rules.
        for (step in DurabilityStep.entries) {
            val result = receipts.results[step]
                ?: return withhold(step, "missing-step:${step.name}")

            when (result) {
                is StepResult.Failed -> return withhold(step, "step-failed:${step.name}:${result.reason}")
                is StepResult.NotConfigured -> return withhold(step, "step-not-configured:${step.name}")
                is StepResult.NotApplicable -> {
                    val allowed = when (step) {
                        DurabilityStep.RAW_ARCHIVE -> frameCount == 0
                        DurabilityStep.REJECTED_ARCHIVE -> rejectedCount == 0
                        DurabilityStep.DECODED_ROWS,
                        DurabilityStep.LEDGER_ROW,
                        DurabilityStep.END_CURSOR,
                        -> false
                    }
                    if (!allowed) {
                        return withhold(step, "step-not-applicable-disallowed:${step.name}")
                    }
                }
                is StepResult.Durable -> {
                    if (step == DurabilityStep.RAW_ARCHIVE && frameCount > 0) {
                        val raw = receipts.raw ?: return withhold(step, "raw-archive-receipt-missing")
                        if (!raw.matches(frameCount)) {
                            return withhold(step, "raw-archive-receipt-invalid")
                        }
                    }
                }
            }
        }

        return checkNotNull(mintCommittedChunk)(
            owner,
            chunkIndex,
            token,
            frameCount,
            rejectedCount,
            receipts,
        )
    }
}
