package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.content.Context
import android.os.Looper
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.gatt.GattOps
import com.noop.ble.link.LinkController
import com.noop.ble.link.LinkInput
import com.noop.ble.link.LinkSnapshot
import com.noop.ble.link.LinkTransitionResult
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.OffloadEnd
import com.noop.core.StrapReceiptOwner
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Reassembler
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class DisconnectRequest(
    val gatt: BluetoothGatt?, val lookupToken: Long, val releaseGeneration: Long? = null,
)

/**
 * Per-connection state holder (`WhoopClientAssembly.link`). Bond/handshake/priority and unbonded-probe
 * flags are stored in `:ble-link` immutable reducers via [WhoopClientAssembly.linkController] rather
 * than scattered `@Volatile` booleans.
 */
internal class WhoopLinkConnectionState(private val a: WhoopClientAssembly) {
    internal val bluetoothManager: BluetoothManager? =
        a.context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    internal val adapter: BluetoothAdapter? = bluetoothManager?.adapter
    internal val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner

    @Volatile internal var gatt: BluetoothGatt? = null
    internal var requestedDisconnect: DisconnectRequest? = null
    @Volatile internal var closingGatt: BluetoothGatt? = null
    internal val linkOpenForTransfers get() = gatt != null && gatt !== closingGatt
    internal var gattOps: GattOps? = null

    internal var connectionPriorityEnabled: Boolean
        get() = a.linkController.bondWatchdogSnapshot.connectionPriorityEnabled
        set(value) {
            a.linkController.dispatchBondWatchdog(LinkController.BondWatchdogInput.SetConnectionPriorityEnabled(value))
        }
    internal var rawCapturePriorityApplied: Boolean
        get() = a.linkController.bondWatchdogSnapshot.rawCapturePriorityApplied
        set(value) {
            a.linkController.dispatchBondWatchdog(LinkController.BondWatchdogInput.SetRawCapturePriorityApplied(value))
        }
    @Volatile internal var idleThrottleBatteryPct: Int = 0

    internal val reassemblers = mutableMapOf<UUID, Reassembler>()
    internal var reassemblyOwner: StrapReceiptOwner? = null
    internal val seq = AtomicInteger(0)

    internal var didBond: Boolean
        get() = a.linkController.bondWatchdogSnapshot.didBond
        set(value) { a.linkController.dispatchBondWatchdog(LinkController.BondWatchdogInput.SetDidBond(value)) }
    internal var connectHandshakeDone: Boolean
        get() = a.linkController.bondWatchdogSnapshot.connectHandshakeDone
        set(value) { a.linkController.dispatchBondWatchdog(LinkController.BondWatchdogInput.SetConnectHandshakeDone(value)) }
    internal var unbondedProbeSubscribing: Boolean
        get() = a.linkController.probeSnapshot.subscribing
        set(value) {
            a.linkController.dispatchProbe(
                if (value) LinkController.ProbeInput.BeginSubscribing else LinkController.ProbeInput.StopSubscribing,
            )
        }
    internal var unbondedProbeAwaitingReply: Boolean
        get() = a.linkController.probeSnapshot.awaitingReply
        set(value) { a.linkController.dispatchProbe(LinkController.ProbeInput.SetAwaitingReply(value)) }
    internal val unbondedProbeSkipLogged: Boolean
        get() = a.linkController.probeSnapshot.skipLogged
    internal val unbondedProbeStartedThisLink: Boolean
        get() = a.linkController.probeSnapshot.startedThisLink
    internal var unbondedProbeEvidence: UnbondedProbeEvidence
        get() = when (a.linkController.probeSnapshot.evidence) {
            LinkController.LinkProbeEvidence.NONE -> UnbondedProbeEvidence.NONE
            LinkController.LinkProbeEvidence.SERVES_NOTIFICATIONS -> UnbondedProbeEvidence.SERVES_NOTIFICATIONS
            LinkController.LinkProbeEvidence.ANSWERS_COMMANDS -> UnbondedProbeEvidence.ANSWERS_COMMANDS
        }
        set(value) {
            val mapped = when (value) {
                UnbondedProbeEvidence.NONE -> LinkController.LinkProbeEvidence.NONE
                UnbondedProbeEvidence.SERVES_NOTIFICATIONS -> LinkController.LinkProbeEvidence.SERVES_NOTIFICATIONS
                UnbondedProbeEvidence.ANSWERS_COMMANDS -> LinkController.LinkProbeEvidence.ANSWERS_COMMANDS
            }
            a.linkController.dispatchProbe(LinkController.ProbeInput.SetEvidence(mapped))
        }
    internal val unbondedProbeAskedAtMs: Long get() = a.linkController.probeSnapshot.askedAtMs
    internal var unbondedProbeSubscribed: Int
        get() = a.linkController.probeSnapshot.subscribedCount
        set(value) {
            if (value > a.linkController.probeSnapshot.subscribedCount) {
                a.linkController.dispatchProbe(LinkController.ProbeInput.SubscribedOne)
            }
        }
    internal val unbondedProbeVerdictRunnable = Runnable { a.concludeUnbondedProbe() }
    internal val unbondedProbeStartRunnable = Runnable { gatt?.let { a.beginUnbondedOffloadProbe(it) } }
    internal var disChainInFlight = false
    internal var explicitBondGiveUpLogged = false

    internal val unbondedProbeSilentLinks: Int
        get() = runCatching { PuffinExperiment.from(a.context).unbondedProbeSilentLinks(lastDeviceAddress) }.getOrDefault(0)
    internal val unbondedProbeInconclusiveLinks: Int
        get() = runCatching { PuffinExperiment.from(a.context).unbondedProbeInconclusiveLinks(lastDeviceAddress) }.getOrDefault(0)

    @Volatile internal var intentionalDisconnect = false
    internal var selectedModel = WhoopModel.WHOOP4
    internal var advertisementLogged = false
    internal var modelStamped = false
    internal var lastDevice: BluetoothDevice? = null
    val lastDeviceAddress: String? get() = lastDevice?.address
    internal val establishedModel: WhoopModel?
        get() = establishedWhoopModel(familyEstablished, connectedFamily)

    @Volatile internal var loggedFirmwareGate: String? = null
    @Volatile internal var clientHelloWriteAtMs: Long? = null
    @Volatile internal var helloWrittenThisLink = false
    internal val helloDeferredKey = "ble.helloDeferredConsecutive"
    @Volatile internal var helloDeferredGuidanceLogged = false
    @Volatile internal var backfillDeferralsThisLink = 0
    @Volatile internal var lastStandardHrNotifyLogMs = 0L
    @Volatile internal var lastBatteryEventAtMs: Long? = null
    @Volatile internal var negotiatedTxPhy: Int? = null
    @Volatile internal var negotiatedRxPhy: Int? = null
    @Volatile internal var phy2mRequestedThisLink: Boolean = false
    @Volatile internal var phy2mDeclinedThisLink: Boolean = false

    val msSinceClientHello: Long?
        get() = clientHelloWriteAtMs?.let { a.diagnostics.diagnosticElapsedClock() - it }

    @Volatile internal var linkTransitionObserver: ((LinkTransitionResult) -> Unit)? = null
    @Volatile internal var familyEstablished = false
    @Volatile internal var connectedFamily = DeviceFamily.WHOOP4
    internal var scanning = false
    @Volatile internal var activeScan: ScanCallback? = null
    internal val scanCleanup = mutableSetOf<ScanCallback>()
    internal var userRequestedScan = false
    internal var connectScanDeadlineMs = 0L

    internal val scanTimeoutRunnable = Runnable {
        if (scanning && !a.probes.scanningForList) {
            a.stopScan()
            if (!a.projection._state.value.connected && !a.linkController.snapshot.isDown) {
                a.linkEvent(LinkInput.Disconnected("scan-timeout"))
            }
            a.log("No WHOOP strap found within ${SCAN_TIMEOUT_MS / 1000}s")
            a.projection._state.update {
                it.copy(
                    scanning = false,
                    statusNote = "No strap found. Check it's charged and on your wrist, and that the " +
                        "official WHOOP app isn't connected to it (a strap will only pair with one app " +
                        "at a time). Then tap Connect again.",
                )
            }
        }
    }
    internal val scanFallbackRunnable = Runnable {
        if (scanning && !a.projection._state.value.connected) {
            val fallback = selectedModel.fallbackScanModel
            a.log("No ${selectedModel.displayName} found yet — trying ${fallback.displayName}")
            a.scanFamily(fallback, allowFallback = false)
        }
    }

    internal val releasedHandles = mutableSetOf<BluetoothGatt>()
    internal val closeRevokedLink = Runnable {
        if (gatt != null && gatt === a.deviceCommands.revokedGatt) a.handleDisconnect(BluetoothGatt.GATT_FAILURE)
    }
    internal var staleGattLogged: BluetoothGatt? = null
    internal var bondedDirectAttempt = false
    internal var staleDirectFailures = 0
    internal var staleBondRemoved = false
    @Volatile internal var lastLocalTeardown: String? = null
    @Volatile internal var connectedAtMs = 0L
    @Volatile internal var gattTreeDumpedFor: String? = null
    @Volatile internal var explicitBondRequestedThisLink = false
    @Volatile internal var explicitBondRequestedAtMs = 0L
    @Volatile internal var sawBondTransitionThisLink = false
    @Volatile internal var helloRetryRequested = false
    internal var passiveReconnectSinceMs: Long? = null
    internal var failedReconnectAttempts = 0
    @Volatile internal var lastDisconnectWasAclHeld = false
    @Volatile internal var pendingReconnectRunnable: Runnable? = null
    internal val bondWatchdogRunnable = Runnable { a.onBondWatchdog() }
    @Volatile internal var lastBondedAddress: String? = null
    @Volatile internal var pinnedBondRefusals = 0
    @Volatile internal var bondRefusalStreak = 0
    internal val bondGiveUp = BondRefusalGiveUp()
    @Volatile internal var autoReconnectPausedForBondLoop = false
    internal val serviceDiscoveryKicked = AtomicBoolean(false)
    @Volatile internal var serviceDiscoveryRunnable: Runnable? = null
    internal var lastMtuValue = -1
    internal var lastMtuAtMs = 0L
    @Volatile internal var mtuRequestedAtMs = 0L
    internal var discoveryRetried = false
    internal var platformGatt: (BluetoothDevice, Boolean) -> BluetoothGatt? = a::connectPlatformGatt
}

internal fun WhoopClientAssembly.linkEvent(event: LinkInput): Boolean {
    val prevDown = linkController.snapshot.isDown
    val entry = linkController.dispatch(event)
    val n = entry.snapshot
    if (n.isDown && !prevDown && link.gatt != null) revokeGattAdmission()
    link.autoReconnectPausedForBondLoop = n.pauseAt != null
    if (entry.accepted && (event is LinkInput.HandshakeReady || event is LinkInput.EncryptedResult ||
            event is LinkInput.OsBondState || n.isDown || n.isConnecting)
    ) {
        linkController.dispatchBondWatchdog(
            LinkController.BondWatchdogInput.LinkSettled(
                didBond = n.protocolAcknowledged,
                connectHandshakeDone = n.handshakeReady,
            ),
        )
        val secure = n.osBonded && n.encryptedOk
        projection._state.update {
            it.copy(linkState = n.stateLabel, historyReady = n.handshakeReady, encryptedBond = secure, bonded = secure)
        }
        if (event is LinkInput.HandshakeReady && n.handshakeReady) {
            refreshPersistedSyncHold()
        }
    } else {
        projection._state.update { if (it.linkState == n.stateLabel) it else it.copy(linkState = n.stateLabel) }
    }
    if (entry.accepted) {
        when (event) {
            is LinkInput.DataStalled -> diagnostics.activeLinkSession?.recordGap(1)
            is LinkInput.BondRequested -> diagnostics.activeLinkSession?.setBondState("BOND_BONDING")
            is LinkInput.BondRefused -> {
                diagnostics.activeLinkSession?.setBondState("BOND_REFUSED")
                diagnostics.activeLinkSession?.setBondRefusal(com.noop.ble.ledger.LinkIdentity.BOND_REFUSAL_SMP_AUTH)
            }
            else -> Unit
        }
    }
    link.linkTransitionObserver?.invoke(entry)
    return entry.accepted
}

internal fun WhoopClientAssembly.currentLinkState(): LinkSnapshot = linkController.snapshot
internal fun WhoopClientAssembly.linkLedger(): List<LinkTransitionResult> = linkController.ledger()
internal fun WhoopClientAssembly.linkStateNow(): LinkSnapshot = linkController.snapshot

internal fun WhoopClientAssembly.linkConnecting(standing: Boolean): Boolean {
    val s = linkStateNow()
    if (!s.isDown && !s.isScanning) linkEvent(LinkInput.Disconnected("superseded"))
    return linkEvent(if (linkController.snapshot.isScanning) LinkInput.ConnectRequested else LinkInput.DirectConnect(standing))
}

internal fun WhoopClientAssembly.linkDataFlowing() {
    val s = linkStateNow()
    if (s.isBondedEncrypted || s.isDegraded) linkEvent(LinkInput.DataFlowing)
}

internal fun WhoopClientAssembly.onOptionalOperationTimeout(handle: BluetoothGatt, generation: Int, kind: GattOpKind) {
    if (isCurrentLink(handle, generation)) {
        log("${kind.name} timed out — releasing GATT queue slot without retiring link")
    }
}

internal fun WhoopClientAssembly.onOperationTimeout(handle: BluetoothGatt, generation: Int) {
    if (isCurrentLink(handle, generation)) {
        val operationsKind = checkNotNull(operations.activeKind)
        when (operationsKind) {
            GattOpKind.BATTERY, GattOpKind.RSSI ->
                log("${operationsKind.name} timed out — releasing GATT queue slot without retiring link")
            GattOpKind.DISCOVERY, GattOpKind.MTU -> retireFailedSetup(operationsKind.name)
            else -> retireTimedOutOperation(operationsKind.name)
        }
    }
}

internal fun WhoopClientAssembly.reset() {
    capture.mgRecon.onDisconnected(deviceId, history.connectGeneration)
    handler.removeCallbacks(link.closeRevokedLink)
    cancelLinkRunnables()
    link.discoveryRetried = false
    operations.reset()
    commands.expectedWrite = null
    disarmWriteGate()
    link.explicitBondRequestedThisLink = false
    link.sawBondTransitionThisLink = false
    handler.removeCallbacks(link.unbondedProbeStartRunnable)
    handler.removeCallbacks(link.unbondedProbeVerdictRunnable)
    linkController.dispatchProbe(LinkController.ProbeInput.Reset)
    linkController.dispatchBondWatchdog(LinkController.BondWatchdogInput.ResetForLink)
    link.disChainInFlight = false
    link.helloWrittenThisLink = false
    link.backfillDeferralsThisLink = 0
    link.familyEstablished = false
    link.loggedFirmwareGate = null
    cancelR22EnableBurst()
    clearMgConfigReadBackCache()
    link.clientHelloWriteAtMs = null
    link.seq.set(0)
    commands.strapClock.linkEnded()
    bumpOffloadGeneration()
    commands.pendingRetry?.let { onPendingWriteDropped(it, "link-reset") }
    while (true) {
        val queued = commands.writeQueue.poll() ?: break
        queued.ackResult?.complete(AckDisposition.REFUSED_STALE_ATTEMPT)
        onPendingWriteDropped(queued, "link-reset")
    }
    commands.cccdQueue.clear()
    commands.writeInFlight = false
    handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
    commands.pendingRetry = null
    commands.writeRetries = 0
    commands.bondWriteOutstanding = false
    handler.removeCallbacks(commands.drainCccdRetryRunnable)
    livePersistence.resubscribedSinceData = false
    livePersistence.hrCccdRecovered = false
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    commands.cccdInFlight = false
    operations.wake()
    commands.cccdInFlightChar = null
    commands.cccdRetriesByChar.clear()
    commands.confirmedNotifyChars.clear()
    projection._state.update { it.copy(subscriptionsReady = false, writeStalled = false) }
    commands.sessionStarted = false
    commands.rawDumpedRespCmds.clear()
    link.serviceDiscoveryRunnable?.let { handler.removeCallbacks(it) }
    link.serviceDiscoveryRunnable = null
    link.lastMtuValue = -1
    link.lastMtuAtMs = 0L
    link.mtuRequestedAtMs = 0L
    link.lastBatteryEventAtMs = null
    val lostPhyLabel = offloadPhyLabel(link.negotiatedTxPhy, link.negotiatedRxPhy, deviceCommands.fastLinkPhyEnabled)
    link.negotiatedTxPhy = null
    link.negotiatedRxPhy = null
    link.phy2mRequestedThisLink = false
    link.phy2mDeclinedThisLink = false
    livePersistence.realtimeArmed = false
    commands.realtimeAcceptedOnWireThisLink = false
    history.activeRecovery = null
    history.activePartialRetry = null
    history.backfillStarted = false
    history.disRead = false
    history.disLanded.clear()
    diagnostics.disSerial = null
    diagnostics.disHwRev = null
    diagnostics.disModelNumber = null
    synchronized(livePersistence.collectorLock) { livePersistence.lastBanked2a19Pct = null }
    livePersistence.contactThisLink = null
    if (history.backfilling && history.backfillStartedAtMs > 0L) {
        log("Backfill: ${offloadThroughputLine(history.offloadFramesThisSession,
            diagnostics.diagnosticElapsedClock() - history.backfillStartedAtMs)} (interrupted)")
    }
    completePendingPostAttemptRange(rangeAfter = null, allowAutoContinue = false)
    val lostAttemptId = history.activeOffloadAttemptId
    if (history.backfilling && lostAttemptId > 0L) {
        rememberHistoryObservation()
        history.activeOffloadAttemptId = 0L
        val lostRangeBefore = diagnostics.activeOffloadRangeBefore
        diagnostics.activeOffloadRangeBefore = null
        finalizeOffloadAttempt(
            attemptId = lostAttemptId,
            deviceKey = diagnostics.activeOffloadDeviceKey,
            firmware = diagnostics.activeOffloadFirmware ?: projection._state.value.strapFirmware,
            mode = diagnostics.activeOffloadMode,
            end = OffloadEnd.LINK_LOST,
            startedAtMs = diagnostics.activeOffloadStartedAtMs,
            endedAtMs = diagnostics.diagnosticWallClock(),
            rangeBefore = lostRangeBefore,
            rangeAfter = null,
            recordsDecoded = history.sync.totals.records,
            frames = maxOf(history.offloadFramesThisSession, history.sync.totals.frames),
            bytes = history.sync.totals.bytes,
            chunks = history.sync.totals.blocks,
            endRepeats = history.sync.endRepeats,
            msSinceLastEnd = history.sync.msSinceLastEnd(),
            acksSent = history.ackedChunksThisSession,
            liveHrSeen = diagnostics.liveHrSeenThisLink,
            connPriority = if (link.connectionPriorityEnabled) "HIGH" else "BALANCED",
            phy = lostPhyLabel,
        )
    }
    diagnostics.liveHrSeenThisLink = false
    history.backfilling = false
    history.unconfirmedHistoryAttemptTokens.clear()
    history.linkHasUnsettledHistoryAttempt = false
    commands.submittedAcks.clear()
    commands.submittedAckDeadlineMs.clear()
    commands.quarantinedAckSeqs.clear()
    projection.transferLease.endHistory()
    projection.registryLinkOwner = null
    projection.waitingStrap = null
    capture.deferredImuConnect = null
    capture.imuSession.linkChanged(up = false)
    livePersistence.backfillDrain.reset()
    history.sync.linkEnded()
    history.waitsForCore = 0
    livePersistence.wristEventThisLink = null
    if (projection._state.value.wristThisLink != null) projection._state.update { it.copy(wristThisLink = null) }
    diagnostics.strapNewestTs = null
    diagnostics.strapOldestTs = null
    diagnostics.lastStructuredRange = null
    diagnostics.offloadRangeBeforeSeq = null
    diagnostics.offloadRangeBeforeGeneration = null
    history.sync.rangeAtStart = null
    history.offloadFramesThisSession = 0
    history.recordFramesThisSession = 0
    history.lastOffloadFrameAtMs = 0L
    history.historicalKickSent = false
    history.whoop5HistoryAttempts = 0
    historyController.resetWhoop5EmptyOffload()
    diagnostics.consecutiveAutoContinues = 0
    diagnostics.lastSessionEndTrim = null
    closeWhoop5BackfillCapture(flushSummary = false)
    cancelPeekEndQuiet()
    handler.removeCallbacks(livePersistence.backfillTimeoutRunnable)
    stopBackfillTimer()
    stopKeepAlive()
    cancelBondWatchdog()
    link.reassemblers.clear()
    link.reassemblyOwner = null
}

@Suppress("UNCHECKED_CAST")
internal fun WhoopClientAssembly.intArrayValue(v: Any?): List<Int>? = when (v) {
    is List<*> -> v.mapNotNull { (it as? Number)?.toInt() }
    is IntArray -> v.toList()
    else -> null
}

internal fun WhoopClientAssembly.doubleValue(v: Any?): Double? = (v as? Number)?.toDouble()
