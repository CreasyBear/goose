package com.noop.ble

import com.noop.ble.control.StrapOperationalTruth
import com.noop.ble.control.StrapOperationalTruth.Scoring
import com.noop.ble.control.StrapOperationalTruth.Service
import com.noop.ble.control.StrapOperationalTruth.Snapshot
import com.noop.ble.control.StrapOperationalTruth.Status
import org.junit.Assert.*
import org.junit.Test

class StrapOperationalTruthTest {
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

    @Test fun sixtyHeartbeatsPreserveNotificationKeyButEveryTruthTransitionChangesIt() {
        val live = LiveState(batteryPct = 72.0)
        fun key(state: LiveState, status: Status) = StrapNotificationKey.from(state, status, 70.0, "en-AU")
        val initial = key(live, Status.READY)
        repeat(60) { assertEquals(initial, key(live.copy(rrSeq = it + 1L), Status.READY)) }
        for (status in Status.values().filter { it != Status.READY }) assertNotEquals(initial, key(live, status))
    }

    @Test fun eachBlockerOverridesReadyAndSyncingWithSpecificCopyAndRecovery() {
        data class Example(val facts: Snapshot, val badge: String, val reason: String, val action: String)
        val cases = listOf(
            Example(ready.copy(radioOn=false), "BLUETOOTH OFF", "Bluetooth is off.", "Open Bluetooth"),
            Example(ready.copy(service=Service.PERMISSION_REVOKED), "PERMISSION NEEDED", "Connection permission was revoked.", "Open permissions"),
            Example(ready.copy(service=Service.DEFERRED), "CONNECTION DEFERRED", "Background connection is paused.", "Resume connection"),
            Example(ready.copy(connected=false), "DISCONNECTED", "Strap is disconnected.", "Reconnect strap"),
            Example(ready.copy(encryptedBond=false), "BOND INCOMPLETE", "Encrypted link is unavailable.", "Reconnect strap"),
            Example(ready.copy(handshakeComplete=false), "HANDSHAKE INCOMPLETE", "Strap handshake is incomplete.", "Reconnect strap"),
            Example(ready.copy(subscriptionsReady=false), "SUBSCRIPTIONS INCOMPLETE", "Required strap channels are unavailable.", "Reconnect strap"),
            Example(ready.copy(writeQueueWedged=true), "WRITES STALLED", "A strap write has stalled.", "Reconnect strap"),
            Example(ready.copy(ecgStopPending=true), "ECG STOP PENDING", "ECG cessation is unconfirmed.", "Retry ECG Stop"),
            Example(ready.copy(imuStopPending=true), "IMU STOP PENDING", "IMU cessation is unconfirmed.", "Retry IMU Stop"),
            Example(ready.copy(linkHasUnsettledHistoryAttempt=true), "SYNC FENCED", "Previous history transfer is unsettled.", "Reconnect strap"),
            Example(ready.copy(offloadBlocked=true), "SYNC BLOCKED", "History offload is blocked.", "Sync"),
            Example(ready.copy(scoring=Scoring.BACKLOG), "SCORING PENDING", "Synced data awaits scoring.", "Recalculate scores"),
            Example(ready.copy(scoring=Scoring.UNKNOWN), "SCORING UNKNOWN", "Score freshness is unknown.", "Recalculate scores"),
        )
        for (case in cases) for (syncing in listOf(false,true)) {
            val result = project(case.facts.copy(syncing = syncing))
            // The last sync failed and another one runs: that is a sync, and not a blocked one.
            if (syncing && case.facts.offloadBlocked) {
                assertEquals("BONDED · SYNCING", result.badge)
                continue
            }
            assertEquals(case.badge, result.badge)
            assertEquals(case.reason, result.reason)
            assertEquals(case.action, result.action?.label)
        }
        assertEquals("BONDED · READY", project(ready).badge)
        assertEquals("BONDED · SYNCING", project(ready.copy(syncing=true)).badge)
    }

    @Test fun unreachableStopFirstRestoresTransportThenOffersStopBeforeManualSync() {
        val blocked = ready.copy(ecgStopPending=true, linkHasUnsettledHistoryAttempt=true, scoring=Scoring.UNKNOWN)
        assertEquals(Status.RADIO_OFF, project(blocked.copy(radioOn=false)))
        assertEquals(Status.WEDGED, project(blocked.copy(writeQueueWedged=true)))
        assertEquals(Status.ECG_STOP, project(blocked))
        assertEquals(Status.FENCED, project(blocked.copy(ecgStopPending=false)))
    }
}
