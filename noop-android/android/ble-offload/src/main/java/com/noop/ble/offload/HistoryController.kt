package com.noop.ble.offload

import com.noop.ble.BackfillPolicy
import com.noop.ble.BackfillTrigger
import com.noop.ble.EmptySyncTracker
import com.noop.ble.OffloadAction
import com.noop.ble.OffloadEvent
import com.noop.ble.OffloadState
import com.noop.ble.OffloadStateMachine
import com.noop.ble.Whoop5EmptyOffloadTracker
import com.noop.ble.clock.LinkClock
import com.noop.core.StrapNativeSession

/** Public port implemented by `:app`'s `WhoopHistoryStore` for durable history chunk persistence. */
interface HistoryStore {
    fun persistHistoryFrame(frame: ByteArray, attemptId: Long, generation: Int)
    fun persistHistoryEnd(frame: ByteArray, attemptId: Long, generation: Int, receipt: Long): Boolean
}

/** Public inputs to the history offload reducer port. */
sealed class HistoryOffloadInput {
    data class StartSession(val session: Int, val trigger: String = "backfill") : HistoryOffloadInput()
    object ChunkOpened : HistoryOffloadInput()
    object FrameBuffered : HistoryOffloadInput()
    object ChunkEnded : HistoryOffloadInput()
    object RawOutboxFsyncSucceeded : HistoryOffloadInput()
    data class RawOutboxFsyncFailed(val reason: String) : HistoryOffloadInput()
    data class ProtocolWithheld(val reason: String, val hasMoreChunks: Boolean = true) : HistoryOffloadInput()
    data class AckEvaluated(val ackEnabled: Boolean, val hasMoreChunks: Boolean) : HistoryOffloadInput()
    object NextChunkRequested : HistoryOffloadInput()
    data class AbortOrReset(val reason: String) : HistoryOffloadInput()
}

/** Public action kinds emitted by [HistoryController.stepOffload]. */
enum class HistoryOffloadActionKind(val label: String) {
    NONE("none"),
    PERSIST_RAW_OUTBOX("persist-raw-outbox"),
    SEND_ACK23_AND_ADVANCE_COMMITTED("send-ack23-and-advance-committed"),
    ADVANCE_PEEK_CURSOR_ONLY("advance-peek-cursor-only"),
    WITHHOLD_CHUNK_NO_CURSOR_ADVANCE("withhold-chunk-no-cursor-advance"),
    REQUEST_NEXT_CHUNK("request-next-chunk"),
    HALT_STALLED("halt-stalled"),
    FINISH_SESSION("finish-session"),
}

/** Immutable snapshot of offload state machine facts. */
data class HistoryOffloadSnapshot(
    val label: String,
    val isIdle: Boolean,
    val isDrainLeased: Boolean,
    val isChunkOpen: Boolean,
    val isRawOutboxFsyncing: Boolean,
    val isAck23Decision: Boolean,
    val isPacingNextChunk: Boolean,
    val isComplete: Boolean,
    val isPersistStalled: Boolean,
    val session: Int?,
    val trigger: String?,
    val chunkIndex: Int?,
    val chunksCompleted: Int?,
    val rawFramesBuffered: Int?,
    val fsyncVerified: Boolean?,
    val peekOnly: Boolean?,
    val stallReason: String?,
)

/** Public transition result exposing sequence, labels, action, refusal, and snapshot. */
data class HistoryOffloadStepResult(
    val seq: Int,
    val event: String,
    val from: String,
    val to: String,
    val action: HistoryOffloadActionKind,
    val actionLabel: String,
    val refused: String?,
    val snapshot: HistoryOffloadSnapshot,
) {
    val accepted: Boolean get() = refused == null
}

/**
 * Public history offload controller exported by `:ble-offload` (`RC-H4 Wave 2`).
 *
 * Owns offload reducer transitions, backfill rate-limit policy, empty-sync trackers, and
 * scoped native END proof handles while keeping concrete reducers and trackers module-internal.
 */
interface HistoryController {
    val offloadSnapshot: HistoryOffloadSnapshot
    val consecutiveEmptySyncs: Int
    val whoop5ConsecutiveEmpty: Int
    val whoop5HistoryEmpty: Boolean

    fun stepOffload(input: HistoryOffloadInput): HistoryOffloadStepResult
    fun clearOpenChunkFrames()
    fun resetOffload(reason: String = "reset"): HistoryOffloadStepResult
    fun runOffloadSequence(inputs: List<HistoryOffloadInput>): List<HistoryOffloadStepResult>

    fun shouldRunBackfill(
        trigger: BackfillTrigger,
        nowSeconds: Double,
        lastBackfillAtSeconds: Double?,
        emptyStreak: Int = 0,
        clockUntrusted: Boolean = false,
    ): Boolean

    fun recordCompletedSync(
        bankedSensorRecords: Boolean,
        consoleOnly: Boolean,
        strapOffWrist: Boolean = false,
    ): Boolean

    fun recordWhoop5Offload(bankedRecords: Boolean): Boolean
    fun resetWhoop5EmptyOffload()

    fun nextNativeHandle(): Long
    fun confirmCoreEnd(attempt: Long, offer: (Long) -> Boolean, await: (Long, Long) -> Boolean): Boolean
    fun confirmCoreEndNative(
        attempt: Long,
        endFrame: ByteArray,
        timeoutMs: Long,
        isOwnerCurrent: () -> Boolean,
    ): Boolean

    companion object {
        const val PERIODIC_FLOOR_SECONDS = BackfillPolicy.PERIODIC_FLOOR_SECONDS
        const val EVENT_FLOOR_SECONDS = BackfillPolicy.EVENT_FLOOR_SECONDS
        const val EMPTY_BACKOFF_THRESHOLD = BackfillPolicy.EMPTY_BACKOFF_THRESHOLD
        const val MAX_EMPTY_BACKOFF = BackfillPolicy.MAX_EMPTY_BACKOFF

        fun create(
            clock: LinkClock,
            emptySyncThreshold: Int = 3,
            whoop5QuietThreshold: Int = 2,
        ): HistoryController = DefaultHistoryController(clock, emptySyncThreshold, whoop5QuietThreshold)

        fun shouldRunBackfill(
            trigger: BackfillTrigger,
            nowSeconds: Double,
            lastBackfillAtSeconds: Double?,
            emptyStreak: Int = 0,
            clockUntrusted: Boolean = false,
        ): Boolean = BackfillPolicy.shouldRun(trigger, nowSeconds, lastBackfillAtSeconds, emptyStreak, clockUntrusted)

        fun runOffloadScript(inputs: List<HistoryOffloadInput>): List<HistoryOffloadStepResult> {
            var state: OffloadState = OffloadState.Idle
            return inputs.mapIndexed { index, input ->
                val ev = input.toInternal()
                val t = OffloadStateMachine.step(state, ev)
                val from = state.label
                state = t.nextState
                HistoryOffloadStepResult(
                    seq = index + 1,
                    event = ev.label,
                    from = from,
                    to = t.nextState.label,
                    action = t.action.toPublic(),
                    actionLabel = t.action.label,
                    refused = t.refusal,
                    snapshot = t.nextState.toSnapshot(),
                )
            }
        }

        fun nextNativeHandle(): Long = HistoryCoreEndProof.nextHandle()

        fun confirmCoreEnd(
            attempt: Long,
            offer: (Long) -> Boolean,
            await: (Long, Long) -> Boolean,
        ): Boolean = HistoryCoreEndProof.confirm(attempt, offer, await)
    }
}

private class DefaultHistoryController(
    @Suppress("unused") private val clock: LinkClock,
    emptySyncThreshold: Int,
    whoop5QuietThreshold: Int,
) : HistoryController {
    private val lock = Any()
    private var state: OffloadState = OffloadState.Idle
    private var seq = 0
    private val emptySync = EmptySyncTracker(emptySyncThreshold)
    private val whoop5Empty = Whoop5EmptyOffloadTracker(whoop5QuietThreshold)

    override val offloadSnapshot: HistoryOffloadSnapshot
        get() = synchronized(lock) { state.toSnapshot() }

    override val consecutiveEmptySyncs: Int
        get() = synchronized(lock) { emptySync.consecutiveEmptySyncs }

    override val whoop5ConsecutiveEmpty: Int
        get() = synchronized(lock) { whoop5Empty.consecutiveEmpty }

    override val whoop5HistoryEmpty: Boolean
        get() = synchronized(lock) { whoop5Empty.historyEmpty }

    override fun stepOffload(input: HistoryOffloadInput): HistoryOffloadStepResult = synchronized(lock) {
        val ev = input.toInternal()
        val from = state.label
        val t = OffloadStateMachine.step(state, ev)
        state = t.nextState
        seq += 1
        HistoryOffloadStepResult(
            seq = seq,
            event = ev.label,
            from = from,
            to = t.nextState.label,
            action = t.action.toPublic(),
            actionLabel = t.action.label,
            refused = t.refusal,
            snapshot = t.nextState.toSnapshot(),
        )
    }

    override fun clearOpenChunkFrames() = synchronized(lock) {
        val cur = state
        if (cur is OffloadState.ChunkOpen && cur.rawFramesBuffered != 0) {
            state = cur.copy(rawFramesBuffered = 0)
        }
    }

    override fun resetOffload(reason: String): HistoryOffloadStepResult =
        stepOffload(HistoryOffloadInput.AbortOrReset(reason))

    override fun runOffloadSequence(inputs: List<HistoryOffloadInput>): List<HistoryOffloadStepResult> =
        inputs.map(::stepOffload)

    override fun shouldRunBackfill(
        trigger: BackfillTrigger,
        nowSeconds: Double,
        lastBackfillAtSeconds: Double?,
        emptyStreak: Int,
        clockUntrusted: Boolean,
    ): Boolean = BackfillPolicy.shouldRun(trigger, nowSeconds, lastBackfillAtSeconds, emptyStreak, clockUntrusted)

    override fun recordCompletedSync(
        bankedSensorRecords: Boolean,
        consoleOnly: Boolean,
        strapOffWrist: Boolean,
    ): Boolean = synchronized(lock) {
        emptySync.recordCompletedSync(bankedSensorRecords, consoleOnly, strapOffWrist)
    }

    override fun recordWhoop5Offload(bankedRecords: Boolean): Boolean = synchronized(lock) {
        whoop5Empty.recordOffload(bankedRecords)
    }

    override fun resetWhoop5EmptyOffload() = synchronized(lock) { whoop5Empty.reset() }

    override fun nextNativeHandle(): Long = HistoryCoreEndProof.nextHandle()

    override fun confirmCoreEnd(
        attempt: Long,
        offer: (Long) -> Boolean,
        await: (Long, Long) -> Boolean,
    ): Boolean = HistoryCoreEndProof.confirm(attempt, offer, await)

    override fun confirmCoreEndNative(
        attempt: Long,
        endFrame: ByteArray,
        timeoutMs: Long,
        isOwnerCurrent: () -> Boolean,
    ): Boolean = HistoryCoreEndProof.confirm(
        attempt = attempt,
        offer = { receipt ->
            isOwnerCurrent() && StrapNativeSession.offerAttemptEnd(attempt, receipt, endFrame)
        },
        await = { handle, receipt ->
            StrapNativeSession.awaitReceipt(handle, receipt, timeoutMs)
        },
    )
}

private fun HistoryOffloadInput.toInternal(): OffloadEvent = when (this) {
    is HistoryOffloadInput.StartSession -> OffloadEvent.StartSession(session, trigger)
    HistoryOffloadInput.ChunkOpened -> OffloadEvent.ChunkOpened
    HistoryOffloadInput.FrameBuffered -> OffloadEvent.FrameBuffered
    HistoryOffloadInput.ChunkEnded -> OffloadEvent.ChunkEnded
    HistoryOffloadInput.RawOutboxFsyncSucceeded -> OffloadEvent.RawOutboxFsyncSucceeded
    is HistoryOffloadInput.RawOutboxFsyncFailed -> OffloadEvent.RawOutboxFsyncFailed(reason)
    is HistoryOffloadInput.ProtocolWithheld -> OffloadEvent.ProtocolWithheld(reason, hasMoreChunks)
    is HistoryOffloadInput.AckEvaluated -> OffloadEvent.AckEvaluated(ackEnabled, hasMoreChunks)
    HistoryOffloadInput.NextChunkRequested -> OffloadEvent.NextChunkRequested
    is HistoryOffloadInput.AbortOrReset -> OffloadEvent.AbortOrReset(reason)
}

private fun OffloadAction.toPublic(): HistoryOffloadActionKind = when (this) {
    OffloadAction.None -> HistoryOffloadActionKind.NONE
    OffloadAction.PersistRawOutbox -> HistoryOffloadActionKind.PERSIST_RAW_OUTBOX
    OffloadAction.SendAck23AndAdvanceCommitted -> HistoryOffloadActionKind.SEND_ACK23_AND_ADVANCE_COMMITTED
    OffloadAction.AdvancePeekCursorOnly -> HistoryOffloadActionKind.ADVANCE_PEEK_CURSOR_ONLY
    OffloadAction.WithholdChunkNoCursorAdvance -> HistoryOffloadActionKind.WITHHOLD_CHUNK_NO_CURSOR_ADVANCE
    OffloadAction.RequestNextChunk -> HistoryOffloadActionKind.REQUEST_NEXT_CHUNK
    OffloadAction.HaltStalled -> HistoryOffloadActionKind.HALT_STALLED
    OffloadAction.FinishSession -> HistoryOffloadActionKind.FINISH_SESSION
}

private fun OffloadState.toSnapshot(): HistoryOffloadSnapshot = when (this) {
    OffloadState.Idle -> HistoryOffloadSnapshot(
        label = label,
        isIdle = true, isDrainLeased = false, isChunkOpen = false, isRawOutboxFsyncing = false,
        isAck23Decision = false, isPacingNextChunk = false, isComplete = false, isPersistStalled = false,
        session = null, trigger = null, chunkIndex = null, chunksCompleted = null,
        rawFramesBuffered = null, fsyncVerified = null, peekOnly = null, stallReason = null,
    )
    is OffloadState.DrainLeased -> HistoryOffloadSnapshot(
        label = label,
        isIdle = false, isDrainLeased = true, isChunkOpen = false, isRawOutboxFsyncing = false,
        isAck23Decision = false, isPacingNextChunk = false, isComplete = false, isPersistStalled = false,
        session = session, trigger = trigger, chunkIndex = null, chunksCompleted = chunksCompleted,
        rawFramesBuffered = null, fsyncVerified = null, peekOnly = null, stallReason = null,
    )
    is OffloadState.ChunkOpen -> HistoryOffloadSnapshot(
        label = label,
        isIdle = false, isDrainLeased = false, isChunkOpen = true, isRawOutboxFsyncing = false,
        isAck23Decision = false, isPacingNextChunk = false, isComplete = false, isPersistStalled = false,
        session = session, trigger = null, chunkIndex = chunkIndex, chunksCompleted = null,
        rawFramesBuffered = rawFramesBuffered, fsyncVerified = null, peekOnly = null, stallReason = null,
    )
    is OffloadState.RawOutboxFsyncing -> HistoryOffloadSnapshot(
        label = label,
        isIdle = false, isDrainLeased = false, isChunkOpen = false, isRawOutboxFsyncing = true,
        isAck23Decision = false, isPacingNextChunk = false, isComplete = false, isPersistStalled = false,
        session = session, trigger = null, chunkIndex = chunkIndex, chunksCompleted = null,
        rawFramesBuffered = null, fsyncVerified = null, peekOnly = null, stallReason = null,
    )
    is OffloadState.Ack23Decision -> HistoryOffloadSnapshot(
        label = label,
        isIdle = false, isDrainLeased = false, isChunkOpen = false, isRawOutboxFsyncing = false,
        isAck23Decision = true, isPacingNextChunk = false, isComplete = false, isPersistStalled = false,
        session = session, trigger = null, chunkIndex = chunkIndex, chunksCompleted = null,
        rawFramesBuffered = null, fsyncVerified = fsyncVerified, peekOnly = null, stallReason = null,
    )
    is OffloadState.PacingNextChunk -> HistoryOffloadSnapshot(
        label = label,
        isIdle = false, isDrainLeased = false, isChunkOpen = false, isRawOutboxFsyncing = false,
        isAck23Decision = false, isPacingNextChunk = true, isComplete = false, isPersistStalled = false,
        session = session, trigger = null, chunkIndex = null, chunksCompleted = chunksCompleted,
        rawFramesBuffered = null, fsyncVerified = null, peekOnly = null, stallReason = null,
    )
    is OffloadState.Complete -> HistoryOffloadSnapshot(
        label = label,
        isIdle = false, isDrainLeased = false, isChunkOpen = false, isRawOutboxFsyncing = false,
        isAck23Decision = false, isPacingNextChunk = false, isComplete = true, isPersistStalled = false,
        session = session, trigger = null, chunkIndex = null, chunksCompleted = chunksCompleted,
        rawFramesBuffered = null, fsyncVerified = null, peekOnly = peekOnly, stallReason = null,
    )
    is OffloadState.PersistStalled -> HistoryOffloadSnapshot(
        label = label,
        isIdle = false, isDrainLeased = false, isChunkOpen = false, isRawOutboxFsyncing = false,
        isAck23Decision = false, isPacingNextChunk = false, isComplete = false, isPersistStalled = true,
        session = session, trigger = null, chunkIndex = chunkIndex, chunksCompleted = null,
        rawFramesBuffered = null, fsyncVerified = null, peekOnly = null, stallReason = reason,
    )
}
