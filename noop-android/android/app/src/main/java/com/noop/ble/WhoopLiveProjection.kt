package com.noop.ble

import com.noop.biohack.format.GooseLinkState
import com.noop.ble.control.StrapOperationalTruth.Status as LinkStatus
import com.noop.ble.control.StrapOperationalTruth.Owner as LinkOwner
import com.noop.ble.control.StrapOperationalTruth
import com.noop.core.CoreLive
import com.noop.core.HeartArrival
import com.noop.core.LiveHeart
import com.noop.core.LiveHeartReadings
import com.noop.core.StrapNativeSession
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact
import com.noop.testcentre.ImuHistoryRepair
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

private const val HEART_LOOK_MS = 2_000L

/** A slow display may miss updates. A recorder takes ownership before publication and uses
 * the display updates only to wake its drain. No waiting for the core on the BLE thread. */
internal class HeartArrivalFeed {
    private val updates = MutableSharedFlow<HeartArrival>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val flow = updates.asSharedFlow()
    val subscriptionCount get() = updates.subscriptionCount
    private val recorders = CopyOnWriteArraySet<(HeartArrival, Any) -> Unit>()
    @Volatile var link = Any()
        private set

    fun endLink() { link = Any() }

    fun tryEmit(arrival: HeartArrival): Boolean {
        val source = link
        for (offer in recorders) offer(arrival, source)
        return updates.tryEmit(arrival)
    }

    suspend fun collectOrdered(offer: (HeartArrival, Any) -> Unit, drain: suspend () -> Unit) {
        try {
            flow.onSubscription { recorders.add(offer) }.collect { drain() }
        } finally {
            recorders.remove(offer)
        }
    }
}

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

    /**
     * Every live packet with the time it came. [state] has no heart rate: a number in it could not say how old it is, and a
     * strap that fell silent would look like one that beats evenly.
     */
    internal val _heartArrivals = HeartArrivalFeed()
    val heartArrivals: SharedFlow<HeartArrival> = _heartArrivals.flow

    /** What came in the last two minutes. Nobody reads it as it stands: a number in it can be old. */
    private val heart = LiveHeartReadings()

    /**
     * The live heart rate at this moment, for everything that is no page: null when the last one is too old, came with the
     * strap off the wrist or without skin contact, or belongs to a link that has ended. All but the last is the core's rule
     * (`live.read`), and no reader has one of its own. Blocking: never on the Bluetooth thread or the main thread.
     */
    internal fun liveBpm(): Int? = CoreLive.bpm(heart.last())

    /** The same with the beats that came since the readings last stopped. Blocking. */
    internal fun liveHeart(): LiveHeart = heart.read()

    /** [contact] is what the strap said about skin with this packet, or last before it when the packet itself says nothing. */
    internal fun noteHeart(bpm: Int?, rr: List<Int>, contact: StandardHrContact?) {
        if (bpm == null && rr.isEmpty()) return
        val arrival = HeartArrival(bpm, rr, System.currentTimeMillis(), worn = _state.value.wristThisLink != false, contact)
        heart.add(arrival, bpm)
        _heartArrivals.tryEmit(arrival)
    }

    /**
     * A tick for each heart rate that comes, and one more when the last of them is not live any more. For what keeps a number
     * on show and has to draw it again, such as the home-screen widget. The pause between two looks is no limit for the age:
     * the core says whether the rate is live.
     */
    internal val heartTicks: Flow<Unit> = channelFlow {
        heartArrivals.filter { it.bpm != null }.collectLatest {
            send(Unit)
            do { delay(HEART_LOOK_MS) } while (liveBpm() != null)
            send(Unit)
        }
    }.flowOn(Dispatchers.IO)

    /** The link has ended, or the strap has left the wrist. The last heart rate is over at once, and not only when it is old. */
    internal fun endHeart() {
        _heartArrivals.endLink()
        heart.clear()
    }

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
            val observed = LinkOwner(owner, a.history.connectGeneration)
            val bound = a.target.whoopTarget.link
            val selected = selection.second && selection.first === StrapNativeSession.activeSelection && owner == a.deviceId &&
                (registry == owner || (bound?.gatt === a.link.gatt && bound?.origin?.deviceId == owner) ||
                    com.noop.data.WhoopSerialIdentity.adoptedId(a.diagnostics.disSerial) == owner)
            if (live.connected && !selection.second) return@combine com.noop.ble.control.StrapOperationalTruth.Status.OTHER_DEVICE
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
            ), observed, LinkOwner(StrapNativeSession.activeSelection.id ?: a.deviceId, a.history.connectGeneration))
        }.stateIn(a.ioScope, SharingStarted.Eagerly, com.noop.ble.control.StrapOperationalTruth.Status.DISCONNECTED)
    }

    internal val transferLease = com.noop.mgcore.CaptureTransferLease()

    internal val imuHistoryRepair = ImuHistoryRepair(a.context,a.ioScope,_groundTruthImuStatus)

    internal val registryOwner = MutableStateFlow<String?>(null)

    @Volatile internal var registryLinkOwner: String? = null
        set(value) { field = value; registryOwner.value = value }

    /** Set while the device list has not said whose strap is on the link ([adoptSourceIdentity]); its live rows wait under it. */
    @Volatile internal var waitingStrap: String? = null
}

/**
 * Multi-source seam (Phase 1B): publish a live HR/R-R reading that came from a NON-WHOOP source
 * (the isolated [StandardHrSource], driven by [SourceCoordinator]) into the SAME [state] flow the
 * UI already observes, so a generic HR strap's live HR shows in the existing Live UI.
 *
 * This is a tiny ADDITIVE call site, not a change to any WHOOP logic: it is invoked ONLY while the
 * coordinator has paused WHOOP's own BLE (a non-WHOOP strap is the active device), so it can never
 * race the WHOOP scan/connect/parse/persist path. The WHOOP-active path never calls it. HR is range
 * gated exactly like [parseStandardHr], and both keep the reading through [WhoopLiveProjectionState.noteHeart]. Mirrors the Swift
 * StandardHRSource writing into the shared LiveState. Persistence is owned by the source's own
 * `persist` closure — this method touches only the live readout.
 */
internal fun WhoopClientAssembly.publishExternalLiveHr(hr: Int, rr: List<Int>, contact: StandardHrContact? = null) {
    if (rr.isNotEmpty()) projection._state.update { it.withRRIntervals(rr) }
    projection.noteHeart(hr.takeIf { it in 30..220 }, rr.filter { it > 0 }, contact)
    if (hr in 30..220) {
        // #56: a non-WHOOP source (the Oura ring, an FTMS machine, a generic HR strap) is actively
        // streaming live HR. Set streamingLiveHR so the Live console reads it as a trusted stream
        // instead of "connecting / not trusted" — this seam is invoked ONLY when WHOOP's own BLE is
        // paused, so it never sets the flag for a WHOOP. `bonded` stays false (no encrypted bond), so
        // the buzz/alarm/HRV feature gates keep keying off the WHOOP bond. Twin of iOS OuraLiveSource
        // → LiveState.streamingLiveHR (PR #56).
        val s = projection._state.value
        if (!s.connected || !s.streamingLiveHR) projection._state.update { it.copy(connected = true, streamingLiveHR = true) }
    }
}

/**
 * The link of a strap, band or machine that is no WHOOP has ended. Nothing else would take back what [publishExternalLiveHr]
 * said of it, and the pages would go on calling it connected.
 */
internal fun WhoopClientAssembly.publishExternalLinkEnded() {
    projection.endHeart()
    projection._state.update { it.linkEnded() }
}

/**
 * Surface a non-WHOOP source's battery percent ([pct], 0–100) in the SAME live [state] the UI reads,
 * so a generic strap / FTMS machine shows its charge where the WHOOP strap battery does. Additive twin
 * of [publishExternalLiveHr]; called by [SourceCoordinator] ONLY while WHOOP's own BLE is paused (a
 * non-WHOOP device is active), so it never races the WHOOP battery path. Out-of-range values are
 * ignored. Mirrors the Swift StandardHRSource→LiveState.setBattery wiring.
 */
/** The level of an active device that is no WHOOP, or null when another one has just become active and said none yet. */
internal fun WhoopClientAssembly.publishExternalBattery(pct: Int?) {
    if (pct == null || pct in 0..100) projection._state.update { it.copy(batteryPct = pct?.toDouble(), batteryIsOld = false) }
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

/** Keep the pure formatter independent of the Android BLE module. */
internal fun LinkStatus.presentation(): GooseLinkState = when (this) {
    LinkStatus.REVOKED -> GooseLinkState.REVOKED
    LinkStatus.RADIO_OFF -> GooseLinkState.RADIO_OFF
    LinkStatus.DISCONNECTED, LinkStatus.DEFERRED -> GooseLinkState.DISCONNECTED
    LinkStatus.READY, LinkStatus.OTHER_DEVICE -> GooseLinkState.READY
    LinkStatus.SYNCING -> GooseLinkState.SYNCING
    else -> GooseLinkState.CONNECTING
}
