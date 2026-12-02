package com.noop.ble

import com.noop.ble.control.StrapOperationalTruth
import com.noop.core.StrapNativeSession
import com.noop.protocol.DeviceFamily
import com.noop.testcentre.ImuHistoryRepair
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

internal class WhoopLiveProjectionState(private val a: WhoopClientAssembly) {
    // MARK: Published state — the single source of truth the UI observes. Seeded with the PERSISTED
    // last-sync time (PR #556 reimpl) so a freshly-recreated client doesn't show "Never" when this
    // install has actually synced before; a 0 (never) leaves it null, unchanged.
    //
    // Deliberately seeded with NOTHING. The value belongs to the ACTIVE strap, and resolving which strap
    // that is needs the registry, which is suspend — so [seedLastSyncFromActiveStrap] fills it in a moment
    // later and the screens show no last-sync until it does.
    //
    // The obvious cheap seed, NoopPrefs.lastDevice, is the trap: it records the last strap to BOND, which
    // on a two-strap install is whichever one was worn most recently, not the one the screens are scoped
    // to. Seeding from it would put the 4.0's sync time on a 5/MG's Today screen — the exact bug this
    // change exists to remove, surviving inside the fix for it. A blank moment is honest; another strap's
    // timestamp is not.
    internal val _state = MutableStateFlow(LiveState())

    val state: StateFlow<LiveState> = _state.asStateFlow()

    internal val _groundTruthImuStatus = MutableStateFlow(GroundTruthImuStatus())

    val groundTruthImuStatus: StateFlow<GroundTruthImuStatus> = _groundTruthImuStatus.asStateFlow()

    /** Monotonic event for the in-memory/exportable strap log. Test Centre panels collect it only while
     * active and coalesce bursts, so a new tagged line refreshes its readout without mutating LiveState. */
    internal val _logRevision = MutableStateFlow(0L)

    val logRevision: StateFlow<Long> = _logRevision.asStateFlow()

    internal val _ecgCaptureLifecycleState = MutableStateFlow(a.probes.ecgCaptureStopLatch.stateFor(a.deviceId))

    /** Observable MG ECG capture lifecycle state (`IDLE`, `RUNNING`, `STOP_PENDING`) for UI pills. */
    val ecgCaptureLifecycleState: StateFlow<EcgCaptureLifecycleState> = _ecgCaptureLifecycleState.asStateFlow()

    internal val operationalSelection = MutableStateFlow(StrapNativeSession.activeSelection to a.capture.activeDeviceIsWhoop)

    internal val scoringOwner = MutableStateFlow<Pair<String, com.noop.ble.control.StrapOperationalTruth.Scoring>?>(null)

    internal val environment = MutableStateFlow(true to com.noop.ble.control.StrapOperationalTruth.Service.AVAILABLE)

    internal val strapOperationalTruth: StateFlow<com.noop.ble.control.StrapOperationalTruth.Status> by lazy {
        val owners = combine(operationalSelection, scoringOwner, registryOwner) { selection, score, registry -> Triple(selection, score, registry) }
        val ecgPhase = combine(ecgCaptureLifecycleState, a.capture.claspEcg.state) { lifecycle, session ->
            if (lifecycle == EcgCaptureLifecycleState.STOP_PENDING) com.noop.mgcore.CapturePhase.StopPending else session.phase
        }
        combine(state, environment, ecgPhase, a.capture.imuSession.state, owners) { live, (radio, service), phase, imu, ownerState ->
            val (selection, score, registry) = ownerState
            val owner = selection.first.id ?: a.deviceId
            val bound = a.target.whoopTarget.link
            val selected = selection.second && selection.first === StrapNativeSession.activeSelection && owner == a.deviceId &&
                (registry == owner || (bound?.gatt === a.link.gatt && bound?.origin?.deviceId == owner) ||
                    com.noop.data.WhoopSerialIdentity.adoptedId(a.diagnostics.disSerial) == owner)
            val ecgBlocksHistory = selected && a.capture.claspEcg.blocksHistory
            val recording = phase == com.noop.mgcore.CapturePhase.Arming || phase == com.noop.mgcore.CapturePhase.Recording
            com.noop.ble.control.StrapOperationalTruth.project(com.noop.ble.control.StrapOperationalTruth.Snapshot(
                radioOn = radio, service = service, connected = selected && live.connected,
                encryptedBond = live.encryptedBond, handshakeComplete = live.historyReady,
                subscriptionsReady = if (a.link.connectedFamily == DeviceFamily.WHOOP5) live.subscriptionsReady else live.historyReady,
                writeQueueWedged = live.writeStalled,
                ecgStopPending = ecgBlocksHistory && !recording,
                imuStopPending = imu.pending && a.capture.imuSession.pendingOwner == a.deviceId,
                linkHasUnsettledHistoryAttempt = live.historyCaptureBlocked,
                offloadBlocked = live.lastSyncError != null || (ecgBlocksHistory && recording),
                syncing = live.backfilling, scoring = score?.takeIf { it.first == a.deviceId }?.second ?: com.noop.ble.control.StrapOperationalTruth.Scoring.UNKNOWN,
            ))
        }.stateIn(a.ioScope, SharingStarted.Eagerly, com.noop.ble.control.StrapOperationalTruth.Status.DISCONNECTED)
    }

    internal val transferLease = com.noop.mgcore.CaptureTransferLease()

    internal val imuHistoryRepair = ImuHistoryRepair(a.context,a.ioScope,_groundTruthImuStatus)

    internal val registryOwner = MutableStateFlow<String?>(null)

    @Volatile internal var registryLinkOwner: String? = null
        set(value) { field = value; registryOwner.value = value }
}

/**
 * Multi-source seam (Phase 1B): publish a live HR/R-R reading that came from a NON-WHOOP source
 * (the isolated [StandardHrSource], driven by [SourceCoordinator]) into the SAME [state] flow the
 * UI already observes, so a generic HR strap's live HR shows in the existing Live UI.
 *
 * This is a tiny ADDITIVE call site, not a change to any WHOOP logic: it is invoked ONLY while the
 * coordinator has paused WHOOP's own BLE (a non-WHOOP strap is the active device), so it can never
 * race the WHOOP scan/connect/parse/persist path. The WHOOP-active path never calls it. HR is range
 * gated exactly like [parseStandardHr]; R-R rides [LiveState.withRRIntervals] (rolling buffer + fresh
 * packet), matching how the WHOOP standard-HR notification surfaces live data. Mirrors the Swift
 * StandardHRSource writing into the shared LiveState. Persistence is owned by the source's own
 * `persist` closure — this method touches only the live readout.
 */
internal fun WhoopClientAssembly.publishExternalLiveHr(hr: Int, rr: List<Int>) {
    if (rr.isNotEmpty()) projection._state.update { it.withRRIntervals(rr) }
    if (hr in 30..220) {
        // #56: a non-WHOOP source (the Oura ring, an FTMS machine, a generic HR strap) is actively
        // streaming live HR. Set streamingLiveHR so the Live console reads it as a trusted stream
        // instead of "connecting / not trusted" — this seam is invoked ONLY when WHOOP's own BLE is
        // paused, so it never sets the flag for a WHOOP. `bonded` stays false (no encrypted bond), so
        // the buzz/alarm/HRV feature gates keep keying off the WHOOP bond. Twin of iOS OuraLiveSource
        // → LiveState.streamingLiveHR (PR #56).
        // Skip the per-frame it.copy() once HR is steady AND both flags are already set — StateFlow drops
        // the equal state anyway, so this only avoids the throwaway LiveState allocation. The guard still
        // fires whenever ANY of the three isn't at its target, so the connected/streamingLiveHR
        // transitions are never missed (matches the WHOOP live-HR paths).
        val s = projection._state.value
        if (s.heartRate != hr || !s.connected || !s.streamingLiveHR) {
            projection._state.update { it.copy(heartRate = hr, connected = true, streamingLiveHR = true) }
        }
    }
}

/**
 * Surface a non-WHOOP source's battery percent ([pct], 0–100) in the SAME live [state] the UI reads,
 * so a generic strap / FTMS machine shows its charge where the WHOOP strap battery does. Additive twin
 * of [publishExternalLiveHr]; called by [SourceCoordinator] ONLY while WHOOP's own BLE is paused (a
 * non-WHOOP device is active), so it never races the WHOOP battery path. Out-of-range values are
 * ignored. Mirrors the Swift StandardHRSource→LiveState.setBattery wiring.
 */
internal fun WhoopClientAssembly.publishExternalBattery(pct: Int) {
    if (pct in 0..100) projection._state.update { it.copy(batteryPct = pct.toDouble()) }
}

internal fun WhoopClientAssembly.noteScore(owner: String, status: com.noop.ble.control.StrapOperationalTruth.Scoring) {
    if (owner == deviceId) projection.scoringOwner.value = owner to status
}

internal fun WhoopClientAssembly.refreshOperationalEnvironment() {
    val permitted = StrapResume.permitted(context)
    val service = when {
        !permitted -> com.noop.ble.control.StrapOperationalTruth.Service.PERMISSION_REVOKED
        StrapResume.pending(context) -> com.noop.ble.control.StrapOperationalTruth.Service.DEFERRED
        else -> com.noop.ble.control.StrapOperationalTruth.Service.AVAILABLE
    }
    projection.environment.value = (!permitted || WhoopConnectionService.isBluetoothEnabled(context)) to service
}
