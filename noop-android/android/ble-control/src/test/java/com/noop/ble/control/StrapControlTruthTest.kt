package com.noop.ble.control

import com.noop.ble.control.StrapOperationalTruth.Scoring
import com.noop.ble.control.StrapOperationalTruth.Service
import com.noop.ble.control.StrapOperationalTruth.Snapshot
import com.noop.ble.control.StrapOperationalTruth.Status
import org.junit.Assert.assertEquals
import org.junit.Test

class StrapControlTruthTest {
    private val ready = Snapshot(
        radioOn = true, service = Service.AVAILABLE, connected = true, encryptedBond = true,
        handshakeComplete = true, subscriptionsReady = true, writeQueueWedged = false,
        ecgStopPending = false, imuStopPending = false, linkHasUnsettledHistoryAttempt = false,
        offloadBlocked = false, syncing = false, scoring = Scoring.CURRENT,
    )

    @Test
    fun eachBlockerOverridesReadyAndSyncingWithSpecificCopyAndRecovery() {
        val result = StrapOperationalTruth.project(ready.copy(radioOn = false, syncing = true))
        assertEquals(Status.RADIO_OFF, result)
        assertEquals("BONDED · READY", StrapOperationalTruth.project(ready).badge)
        assertEquals("BONDED · SYNCING", StrapOperationalTruth.project(ready.copy(syncing = true)).badge)
    }

    @Test
    fun unreachableStopFirstRestoresTransportThenOffersStopBeforeManualSync() {
        val blocked = ready.copy(ecgStopPending = true, linkHasUnsettledHistoryAttempt = true, scoring = Scoring.UNKNOWN)
        assertEquals(Status.RADIO_OFF, StrapOperationalTruth.project(blocked.copy(radioOn = false)))
        assertEquals(Status.WEDGED, StrapOperationalTruth.project(blocked.copy(writeQueueWedged = true)))
        assertEquals(Status.ECG_STOP, StrapOperationalTruth.project(blocked))
        assertEquals(Status.FENCED, StrapOperationalTruth.project(blocked.copy(ecgStopPending = false)))
    }
}
