package com.noop.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Direct internal reducer coverage in `:ble-offload` (`RC-H4 Wave 2`). */
class OffloadReducerInternalTest {
    @Test
    fun ack23RequiresVerifiedFsyncAndAckEnabled() {
        val unverified = OffloadState.Ack23Decision(session = 1, chunkIndex = 1, fsyncVerified = false)
        val refused = OffloadStateMachine.step(unverified, OffloadEvent.AckEvaluated(ackEnabled = true, hasMoreChunks = false))
        assertFalse(refused.accepted)
        assertEquals("ack-evaluated-requires-fsync-verified", refused.refusal)
        assertEquals(OffloadAction.None, refused.action)

        val verified = OffloadState.Ack23Decision(session = 1, chunkIndex = 1, fsyncVerified = true)
        val acked = OffloadStateMachine.step(verified, OffloadEvent.AckEvaluated(ackEnabled = true, hasMoreChunks = false))
        assertTrue(acked.accepted)
        assertNull(acked.refusal)
        assertEquals(OffloadAction.SendAck23AndAdvanceCommitted, acked.action)
    }

    @Test
    fun fsyncFailureStallsAndRejectsSubsequentChunkEnds() {
        val fsyncing = OffloadState.RawOutboxFsyncing(session = 2, chunkIndex = 3)
        val stalled = OffloadStateMachine.step(fsyncing, OffloadEvent.RawOutboxFsyncFailed("disk-full"))
        assertTrue(stalled.accepted)
        assertEquals(OffloadAction.HaltStalled, stalled.action)
        assertTrue(stalled.nextState is OffloadState.PersistStalled)

        val refused = OffloadStateMachine.step(stalled.nextState, OffloadEvent.ChunkEnded)
        assertFalse(refused.accepted)
        assertNotNull(refused.refusal)
        assertEquals(stalled.nextState, refused.nextState)
    }
}
