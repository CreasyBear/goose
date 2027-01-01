package com.noop.biohack

import android.content.Context
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.notUndone
import java.time.ZoneId

/**
 * Explicit runtime identity mode for any [BiohackStore] handle (`v03-core-unification-spec.md` §2.1).
 *
 * Replaces legacy concrete-store runtime identity checks in `JournalStore`, `GooseStoreGateway`,
 * and `IntakeCommitExecutor`. Writes fail closed on [READ_ONLY] and [SAMPLE].
 */
enum class BiohackStoreMode {
    LIVE,
    SAMPLE,
    READ_ONLY,
}

/**
 * Explicit immutable identity descriptor attached to every admitted [BiohackStore] handle.
 */
data class BiohackStoreHandle(
    val mode: BiohackStoreMode,
    val dbPath: String,
    val zoneId: ZoneId,
    val generation: Long,
    val ownerContext: Context? = null,
) {
    val isLive: Boolean get() = mode == BiohackStoreMode.LIVE
    val isSample: Boolean get() = mode == BiohackStoreMode.SAMPLE
    val isReadOnly: Boolean get() = mode == BiohackStoreMode.READ_ONLY

    fun requireLiveWritable(operation: String) {
        when (mode) {
            BiohackStoreMode.LIVE -> Unit
            BiohackStoreMode.SAMPLE ->
                throw IllegalStateException("$operation refused: handle is in SAMPLE mode.")
            BiohackStoreMode.READ_ONLY ->
                throw IllegalStateException("$operation refused: handle is in READ_ONLY mode.")
        }
    }
}

/** Implemented by stores that expose an explicit [BiohackStoreHandle]. */
interface BiohackHandleAware {
    val storeHandle: BiohackStoreHandle
}

/** What the core answers to an Undo of a save of doses (`v03-core-unification-spec.md` §2.4). */
enum class StackUndoStatus {
    UNDONE,
    EXPIRED,
    ALREADY_UNDONE,
    OWNERSHIP_MISMATCH,
    STALE_GENERATION,
    CORRUPT_OR_MISSING_RECEIPT,
    /** Nothing was taken back: one of the doses was changed, deleted or given a note since ([StackUndoOutcome.inTheWay]). */
    CHANGED_SINCE,
}

/** Structured result of a backend millisecond-authoritative Undo call (`biohack.undoStackBatch`). */
data class StackUndoOutcome(
    val status: StackUndoStatus,
    val removedCount: Int,
    val removedDoseIds: List<String>,
    /** What came after the save, with [StackUndoStatus.CHANGED_SINCE]. */
    val inTheWay: UndoAnswer.ChangedSince? = null,
)

/** Why the save was not taken back, for the wearer, when something came after it. Null when nothing did. */
internal fun StackUndoOutcome.whyNotUndone(zone: ZoneId): String? =
    inTheWay?.let { GooseFormatter.notUndone(it.name, it.atMs / 1_000, zone) }

/** Explicit receipt returned by Swift `biohack.confirmScheduledStack`. */
data class StackConfirmReceiptWire(
    val stackCaptureId: String,
    val requestId: String? = null,
    val payloadHash: String? = null,
    val operationId: String,
    val expectedGeneration: Long? = null,
    val insertedDoseIds: List<String>,
    val retakeDoseIds: List<String> = emptyList(),
    val commitUtcMs: Long,
    val undoDeadlineUtcMs: Long,
    val status: String,
)
