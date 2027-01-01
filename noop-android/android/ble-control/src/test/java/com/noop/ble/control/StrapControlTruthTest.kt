package com.noop.ble.control

import com.noop.ble.control.StrapOperationalTruth.Scoring
import com.noop.ble.control.StrapOperationalTruth.Service
import com.noop.ble.control.StrapOperationalTruth.Snapshot
import com.noop.ble.control.StrapOperationalTruth.Status
import org.junit.Assert.assertEquals
import org.junit.Test

class StrapControlTruthTest {
    private val selected = StrapOperationalTruth.Owner("synthetic", 4)
    private fun project(snapshot: Snapshot) = StrapOperationalTruth.project(snapshot, selected, selected)

    @Test fun previousConnectionCannotAdvertiseReadiness() {
        assertEquals(Status.DISCONNECTED, StrapOperationalTruth.project(ready, selected.copy(generation = 3), selected))
        assertEquals(Status.DISCONNECTED, StrapOperationalTruth.project(ready, selected.copy(source = "other"), selected))
    }

    private val ready = Snapshot(
        radioOn = true, service = Service.AVAILABLE, connected = true, encryptedBond = true,
        handshakeComplete = true, subscriptionsReady = true, writeQueueWedged = false,
        ecgStopPending = false, imuStopPending = false, linkHasUnsettledHistoryAttempt = false,
        offloadBlocked = false, syncing = false, scoring = Scoring.CURRENT,
    )

    @Test
    fun eachBlockerOverridesReadyAndSyncingWithSpecificCopyAndRecovery() {
        val result = project(ready.copy(radioOn = false, syncing = true))
        assertEquals(Status.RADIO_OFF, result)
        assertEquals("BONDED · READY", project(ready).badge)
        assertEquals("BONDED · SYNCING", project(ready.copy(syncing = true)).badge)
    }

    @Test
    fun unreachableStopFirstRestoresTransportThenOffersStopBeforeManualSync() {
        val blocked = ready.copy(ecgStopPending = true, linkHasUnsettledHistoryAttempt = true, scoring = Scoring.UNKNOWN)
        assertEquals(Status.RADIO_OFF, project(blocked.copy(radioOn = false)))
        assertEquals(Status.WEDGED, project(blocked.copy(writeQueueWedged = true)))
        assertEquals(Status.ECG_STOP, project(blocked))
        assertEquals(Status.FENCED, project(blocked.copy(ecgStopPending = false)))
    }
}
