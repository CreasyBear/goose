package com.noop.ble

/**
 * Pure, typed history-offload state machine (`SM-03`). Module-internal in `:ble-offload` (`RC-H4 Wave 2`).
 */
internal sealed class OffloadState(val label: String) {
    object Idle : OffloadState("idle")

    data class DrainLeased(
        val session: Int,
        val trigger: String,
        val chunksCompleted: Int = 0,
    ) : OffloadState("drain-leased(s=$session,trigger=$trigger,chunks=$chunksCompleted)")

    data class ChunkOpen(
        val session: Int,
        val chunkIndex: Int,
        val rawFramesBuffered: Int = 0,
    ) : OffloadState("chunk-open(s=$session,chunk=$chunkIndex,frames=$rawFramesBuffered)")

    data class RawOutboxFsyncing(
        val session: Int,
        val chunkIndex: Int,
    ) : OffloadState("raw-outbox-fsyncing(s=$session,chunk=$chunkIndex)")

    data class Ack23Decision(
        val session: Int,
        val chunkIndex: Int,
        val fsyncVerified: Boolean,
    ) : OffloadState("ack23-decision(s=$session,chunk=$chunkIndex,fsync=$fsyncVerified)")

    data class PacingNextChunk(
        val session: Int,
        val chunksCompleted: Int,
    ) : OffloadState("pacing-next-chunk(s=$session,chunks=$chunksCompleted)")

    data class Complete(
        val session: Int,
        val chunksCompleted: Int,
        val peekOnly: Boolean,
    ) : OffloadState("complete(s=$session,chunks=$chunksCompleted,peekOnly=$peekOnly)")

    data class PersistStalled(
        val session: Int,
        val chunkIndex: Int,
        val reason: String,
    ) : OffloadState("persist-stalled(s=$session,chunk=$chunkIndex,reason=$reason)")
}

internal sealed class OffloadEvent(val label: String) {
    data class StartSession(
        val session: Int,
        val trigger: String = "backfill",
    ) : OffloadEvent("start-session(s=$session,trigger=$trigger)")

    object ChunkOpened : OffloadEvent("chunk-opened")
    object FrameBuffered : OffloadEvent("frame-buffered")
    object ChunkEnded : OffloadEvent("chunk-ended")
    object RawOutboxFsyncSucceeded : OffloadEvent("raw-outbox-fsync-succeeded")
    data class RawOutboxFsyncFailed(val reason: String) : OffloadEvent("raw-outbox-fsync-failed($reason)")
    data class ProtocolWithheld(
        val reason: String,
        val hasMoreChunks: Boolean = true,
    ) : OffloadEvent("protocol-withheld($reason,more=$hasMoreChunks)")

    data class AckEvaluated(
        val ackEnabled: Boolean,
        val hasMoreChunks: Boolean,
    ) : OffloadEvent("ack-evaluated(ack=$ackEnabled,more=$hasMoreChunks)")

    object NextChunkRequested : OffloadEvent("next-chunk-requested")
    data class AbortOrReset(val reason: String) : OffloadEvent("abort-or-reset($reason)")
}

internal sealed class OffloadAction(val label: String) {
    object None : OffloadAction("none")
    object PersistRawOutbox : OffloadAction("persist-raw-outbox")
    object SendAck23AndAdvanceCommitted : OffloadAction("send-ack23-and-advance-committed")
    object AdvancePeekCursorOnly : OffloadAction("advance-peek-cursor-only")
    object WithholdChunkNoCursorAdvance : OffloadAction("withhold-chunk-no-cursor-advance")
    object RequestNextChunk : OffloadAction("request-next-chunk")
    object HaltStalled : OffloadAction("halt-stalled")
    object FinishSession : OffloadAction("finish-session")
}

internal data class OffloadTransition(
    val nextState: OffloadState,
    val action: OffloadAction = OffloadAction.None,
    val refusal: String? = null,
) {
    val accepted: Boolean get() = refusal == null
}

internal object OffloadStateMachine {

    fun step(state: OffloadState, event: OffloadEvent): OffloadTransition {
        fun accept(next: OffloadState, action: OffloadAction = OffloadAction.None) =
            OffloadTransition(nextState = next, action = action, refusal = null)

        fun refuse(why: String) =
            OffloadTransition(nextState = state, action = OffloadAction.None, refusal = why)

        return when (event) {
            is OffloadEvent.StartSession ->
                if (state is OffloadState.Idle) {
                    accept(
                        OffloadState.DrainLeased(
                            session = event.session,
                            trigger = event.trigger,
                            chunksCompleted = 0,
                        ),
                    )
                } else {
                    refuse("start-session-requires-idle")
                }

            is OffloadEvent.ChunkOpened ->
                if (state is OffloadState.DrainLeased) {
                    accept(
                        OffloadState.ChunkOpen(
                            session = state.session,
                            chunkIndex = state.chunksCompleted + 1,
                            rawFramesBuffered = 0,
                        ),
                    )
                } else {
                    refuse("chunk-opened-requires-drain-leased")
                }

            is OffloadEvent.FrameBuffered ->
                if (state is OffloadState.ChunkOpen) {
                    accept(state.copy(rawFramesBuffered = state.rawFramesBuffered + 1))
                } else {
                    refuse("frame-buffered-requires-chunk-open")
                }

            is OffloadEvent.ChunkEnded ->
                if (state is OffloadState.ChunkOpen) {
                    accept(
                        next = OffloadState.RawOutboxFsyncing(
                            session = state.session,
                            chunkIndex = state.chunkIndex,
                        ),
                        action = OffloadAction.PersistRawOutbox,
                    )
                } else {
                    refuse("chunk-ended-requires-chunk-open")
                }

            is OffloadEvent.RawOutboxFsyncSucceeded ->
                if (state is OffloadState.RawOutboxFsyncing) {
                    accept(
                        OffloadState.Ack23Decision(
                            session = state.session,
                            chunkIndex = state.chunkIndex,
                            fsyncVerified = true,
                        ),
                    )
                } else {
                    refuse("fsync-succeeded-requires-fsyncing")
                }

            is OffloadEvent.RawOutboxFsyncFailed ->
                if (state is OffloadState.RawOutboxFsyncing) {
                    accept(
                        next = OffloadState.PersistStalled(
                            session = state.session,
                            chunkIndex = state.chunkIndex,
                            reason = event.reason,
                        ),
                        action = OffloadAction.HaltStalled,
                    )
                } else {
                    refuse("fsync-failed-requires-fsyncing")
                }

            is OffloadEvent.ProtocolWithheld ->
                if (state is OffloadState.RawOutboxFsyncing) {
                    val next = if (event.hasMoreChunks) {
                        OffloadState.PacingNextChunk(
                            session = state.session,
                            chunksCompleted = state.chunkIndex,
                        )
                    } else {
                        OffloadState.Complete(
                            session = state.session,
                            chunksCompleted = state.chunkIndex,
                            peekOnly = true,
                        )
                    }
                    accept(next = next, action = OffloadAction.WithholdChunkNoCursorAdvance)
                } else {
                    refuse("protocol-withheld-requires-fsyncing")
                }

            is OffloadEvent.AckEvaluated -> when {
                state !is OffloadState.Ack23Decision ->
                    refuse("ack-evaluated-requires-ack23-decision")
                !state.fsyncVerified ->
                    refuse("ack-evaluated-requires-fsync-verified")
                else -> {
                    val action = if (event.ackEnabled) {
                        OffloadAction.SendAck23AndAdvanceCommitted
                    } else {
                        OffloadAction.AdvancePeekCursorOnly
                    }
                    val next = if (event.hasMoreChunks) {
                        OffloadState.PacingNextChunk(
                            session = state.session,
                            chunksCompleted = state.chunkIndex,
                        )
                    } else {
                        OffloadState.Complete(
                            session = state.session,
                            chunksCompleted = state.chunkIndex,
                            peekOnly = !event.ackEnabled,
                        )
                    }
                    accept(next = next, action = action)
                }
            }

            is OffloadEvent.NextChunkRequested ->
                if (state is OffloadState.PacingNextChunk) {
                    accept(
                        next = OffloadState.ChunkOpen(
                            session = state.session,
                            chunkIndex = state.chunksCompleted + 1,
                            rawFramesBuffered = 0,
                        ),
                        action = OffloadAction.RequestNextChunk,
                    )
                } else {
                    refuse("next-chunk-requires-pacing")
                }

            is OffloadEvent.AbortOrReset ->
                if (state is OffloadState.Idle) {
                    refuse("already-idle")
                } else {
                    accept(
                        next = OffloadState.Idle,
                        action = OffloadAction.FinishSession,
                    )
                }
        }
    }
}
