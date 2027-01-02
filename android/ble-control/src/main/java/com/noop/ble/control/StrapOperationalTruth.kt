package com.noop.ble.control

/**
 * Read-only operational truth projection for the selected strap's transport, capture, and scoring
 * surfaces. Exported by `:ble-control` (`RC-H4 Wave 2`).
 */
object StrapOperationalTruth {
    enum class Service { AVAILABLE, DEFERRED, PERMISSION_REVOKED }
    enum class Scoring { CURRENT, BACKLOG, UNKNOWN }
    enum class Action(val label: String) {
        BLUETOOTH("Open Bluetooth"),
        PERMISSIONS("Open permissions"),
        RESUME("Resume connection"),
        RECONNECT("Reconnect strap"),
        SYNC("Sync"),
        STOP_ECG("Retry ECG Stop"),
        STOP_IMU("Retry IMU Stop"),
        SCORE("Recalculate scores"),
    }

    data class Snapshot(
        val radioOn: Boolean,
        val service: Service,
        val connected: Boolean,
        val encryptedBond: Boolean,
        val handshakeComplete: Boolean,
        val subscriptionsReady: Boolean,
        val writeQueueWedged: Boolean,
        val ecgStopPending: Boolean,
        val imuStopPending: Boolean,
        val linkHasUnsettledHistoryAttempt: Boolean,
        val offloadBlocked: Boolean,
        val syncing: Boolean,
        val scoring: Scoring,
    )

    enum class Status(val badge: String, val reason: String, val action: Action?) {
        RADIO_OFF("BLUETOOTH OFF", "Bluetooth is off.", Action.BLUETOOTH),
        REVOKED("PERMISSION NEEDED", "Connection permission was revoked.", Action.PERMISSIONS),
        DEFERRED("CONNECTION DEFERRED", "Background connection is paused.", Action.RESUME),
        DISCONNECTED("DISCONNECTED", "Strap is disconnected.", Action.RECONNECT),
        UNBONDED("BOND INCOMPLETE", "Encrypted link is unavailable.", Action.RECONNECT),
        HANDSHAKE("HANDSHAKE INCOMPLETE", "Strap handshake is incomplete.", Action.RECONNECT),
        SUBSCRIPTIONS("SUBSCRIPTIONS INCOMPLETE", "Required strap channels are unavailable.", Action.RECONNECT),
        WEDGED("WRITES STALLED", "A strap write has stalled.", Action.RECONNECT),
        ECG_STOP("ECG STOP PENDING", "ECG cessation is unconfirmed.", Action.STOP_ECG),
        IMU_STOP("IMU STOP PENDING", "IMU cessation is unconfirmed.", Action.STOP_IMU),
        FENCED("SYNC FENCED", "Previous history transfer is unsettled.", Action.RECONNECT),
        BLOCKED("SYNC BLOCKED", "History offload is blocked.", Action.SYNC),
        BACKLOG("SCORING PENDING", "Synced data awaits scoring.", Action.SCORE),
        UNKNOWN("SCORING UNKNOWN", "Score freshness is unknown.", Action.SCORE),
        SYNCING("BONDED · SYNCING", "History sync is in progress.", null),
        READY("BONDED · READY", "Strap is ready to sync.", null),

        /** A heart-rate strap, a band or a machine is active and connected. None of the WHOOP's troubles is one of its. */
        OTHER_DEVICE("CONNECTED", "Another device than a WHOOP is active.", null),
    }

    data class Owner(val source: String, val generation: Int)

    fun project(s: Snapshot, observed: Owner, current: Owner): Status = when {
        observed != current || current.source.isBlank() -> Status.DISCONNECTED
        !s.radioOn -> Status.RADIO_OFF
        s.service == Service.PERMISSION_REVOKED -> Status.REVOKED
        s.service == Service.DEFERRED -> Status.DEFERRED
        !s.connected -> Status.DISCONNECTED
        !s.encryptedBond -> Status.UNBONDED
        !s.handshakeComplete -> Status.HANDSHAKE
        !s.subscriptionsReady -> Status.SUBSCRIPTIONS
        s.writeQueueWedged -> Status.WEDGED
        s.ecgStopPending -> Status.ECG_STOP
        s.imuStopPending -> Status.IMU_STOP
        s.linkHasUnsettledHistoryAttempt -> Status.FENCED
        // The error of the last sync says nothing about the one that is running.
        s.offloadBlocked && !s.syncing -> Status.BLOCKED
        s.scoring == Scoring.BACKLOG -> Status.BACKLOG
        s.scoring == Scoring.UNKNOWN -> Status.UNKNOWN
        s.syncing -> Status.SYNCING
        else -> Status.READY
    }
}
