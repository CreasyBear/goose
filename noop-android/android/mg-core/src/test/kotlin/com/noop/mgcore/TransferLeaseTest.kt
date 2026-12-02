package com.noop.mgcore

import org.junit.Assert.*
import org.junit.Test

class TransferLeaseTest {
    @Test fun recordDuringRangePreparationOrActiveTransferIsRefused() {
        val lease = CaptureTransferLease()
        assertTrue(lease.beginHistory(4))
        assertFalse(lease.beginEcg("mg"))
        assertTrue(lease.permitsKick(4))
        assertFalse(lease.beginEcg("mg"))
    }

    @Test fun queuedKickCannotCrossCaptureAndPeriodicCanReclaimAfterCessation() {
        val lease = CaptureTransferLease()
        assertTrue(lease.beginHistory(1))
        lease.endHistory()
        assertTrue(lease.beginEcg("mg"))
        var state = ClaspEcgSessionReducer.reduce(ClaspSession(),ClaspEvent.Start)
        for (event in listOf(ClaspEvent.Packet(10,100,true,5), ClaspEvent.Stop, ClaspEvent.AwaitCessation)) {
            assertTrue(state.blocksHistory)
            assertFalse(lease.permitsKick(1))
            assertFalse(lease.beginHistory(2))
            state = ClaspEcgSessionReducer.reduce(state,event)
        }
        assertEquals(CapturePhase.StopPending,state.phase)
        assertFalse(lease.beginHistory(3))
        state = ClaspEcgSessionReducer.reduce(state,ClaspEvent.CessationVerified)
        assertFalse(state.blocksHistory)
        lease.endEcg("mg")
        assertTrue(lease.beginHistory(4))
        assertFalse(lease.permitsKick(1))
        assertTrue(lease.permitsKick(4))
    }
}
