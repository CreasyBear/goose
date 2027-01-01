package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.widget.Toast
import com.noop.protocol.CommandNames
import com.noop.protocol.Whoop5Ecg
import com.noop.protocol.Whoop5EcgProbe
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.toHexLower
import com.noop.core.CoreRuntime
import com.noop.core.CoreShadowHost
import com.noop.core.StrapNativeSession
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.ble.control.StrapOperationalTruth

internal data class CaptureAlias(val old: String, val new: String, val address: String)

/** The verdict's inputs, snapshotted on the BLE actor so the report cannot mix two runs. */
internal data class EcgVerdictSnapshot(
    val stale: Boolean,
    val steps: List<Whoop5EcgProbe.Step>,
    val packets: Int,
    val candidates: List<String>,
    val listenedSeconds: Int,
)

internal class WhoopCaptureCoordinatorState(private val a: WhoopClientAssembly) {
    /** @Volatile: set on the GATT binder thread at service discovery, but read in send() on the main
     *  thread (user actions) - the barrier makes a main-thread send see the current characteristic. */
    @Volatile internal var cmdCharacteristic: BluetoothGattCharacteristic? = null

    /** Set only around the ownerless fail-safe OFF below. Every other IMU write carries an IMU_SESSION lease token. */
    @Volatile internal var groundTruthImuCommandAllowed = false

    internal var unexpectedImuStopAtMs = 0L

    internal val aliasPrefs = a.context.getSharedPreferences("capture-alias", Context.MODE_PRIVATE)

    @Volatile internal var captureAlias = aliasPrefs.getString("old", null)?.let {
        CaptureAlias(it, aliasPrefs.getString("new", null).orEmpty(), aliasPrefs.getString("address", null).orEmpty())
    }

    // A failed preference commit can change the process-local map. Only a fresh process
    // can safely tell which side of an interrupted owner copy reached storage.
    internal var uncertainSerialCopy = false

    /**
     * Whether a WHOOP is the device the user actually selected (#1881). FAIL-OPEN: `true` unless
     * something positively says otherwise, so the single-WHOOP path and every unknown state behave
     * exactly as before — a wrong `false` here would stop the strap connecting for everyone.
     *
     * The selection stays authoritative for the lifetime of each system-driven reconnect attempt.
     */
    @Volatile
    internal var whoopIsActiveDevice = true

    /**
     * Whether a WHOOP is the ACTIVE device, for readouts that must describe the right band (#2075).
     *
     * Read-only view of the flag [setWhoopIsActiveDevice] maintains from the coordinator's own start/stop
     * closures, which derive it from `SourceIdentity.isWhoop` on the active row. Exposed so a producer on
     * a hot path can ask without a registry read: the widget push rides a collector driven by live heart
     * rate, and reading the DB there to answer a battery label would be absurd.
     */
    val activeDeviceIsWhoop: Boolean get() = whoopIsActiveDevice

    /** The last entry point [whoopConnectAllowed] turned away, so a rotation timer cannot flood the log. */
    internal var lastBlockedConnectReason: String? = null

    internal var deferredImuConnect: Pair<String, Int>? = null

    internal var imuWriteToken: Long? = null

    internal var imuWriteStopAttempt = 0L

    /** By the strap's address, like the other notes about a strap. */
    private fun rawRecordingKey(): String? =
        (a.link.lastDeviceAddress ?: com.noop.prefs.NoopPrefs.lastDevice(a.context)?.first)?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() }?.let { "strap.rawRecording.$it" }

    internal val imuSession: ImuSessionController by lazy {
        ImuSessionController(a.context, a.ioScope, claspEcg.index, a.puffinExperiment, a.projection.transferLease,
            { a.deviceId }, { a.history.connectGeneration }, { !claspEcg.blocksHistory && !historyBlocksImuStart },
            { a.ecgGatesAllow(false) }, { a.legacyImuRefusal() == null }, { a.projection._state.value.batteryPct?.toInt() },
            a::refreshConnectionPriority,
            { requested, note -> a.projection._groundTruthImuStatus.update { it.copy(requested = requested, note = note) } },
            onStopLink = { owner, action ->
                synchronized(a.target.whoopTargetLock) { a.link.linkOpenForTransfers && a.stopIdentityConsistent(owner) && action() }
            },
            onStopConfirmed = { owner, generation ->
                synchronized(a.target.whoopTargetLock) {
                    if (a.link.linkOpenForTransfers && a.stopIdentityConsistent(owner) && a.deviceId == owner &&
                        a.history.connectGeneration == generation && deferredImuConnect == (owner to generation)) {
                        deferredImuConnect = null
                        a.requestSync(BackfillTrigger.CONNECT)
                    }
                }
            },
            onAcquired = { a.history.capturePriority.dismiss(CaptureScreen.IMU) },
            rawWorld = RawRecordingWorld(
                behindSec = { a.commands.strapClock.behindSec ?: 0L },
                load = { rawRecordingKey()?.let { com.noop.prefs.NoopPrefs.of(a.context).getString(it, null) } },
                save = { note ->
                    val kept = rawRecordingKey()?.let { com.noop.prefs.NoopPrefs.of(a.context).edit().putString(it, note).commit() }
                    if (kept == false) a.log("Raw recording: the phone could not write what is known of it")
                },
                log = { a.log(it) },
            ),
            bleDispatcher = a.bleDispatcher,
        ) { token, stopAttempt, op, body ->
            imuWriteToken = token; imuWriteStopAttempt = stopAttempt
            try { a.send(requireNotNull(CommandNumber.fromRaw(op)), body, true) }
            finally { imuWriteToken = null; imuWriteStopAttempt = 0L }
        }
    }

    internal val captureReplacementReady get() = a.projection._state.value.encryptedBond && a.whoop5Variant().isMG &&
        (a.history.capturePriority.permits(CaptureScreen.ECG, a.link.gatt) || a.history.capturePriority.permits(CaptureScreen.IMU, a.link.gatt))

    internal val captureReplacementTimeout = Runnable {
        if (!a.runReadyReplacement() && a.history.capturePriority.reserved.value && !captureReplacementReady) {
            a.cancelCaptureReplacement()
            a.log("History link replacement timed out")
        }
    }

    internal val historyBlocksImuStart get() = !a.history.capturePriority.permits(CaptureScreen.IMU, a.link.gatt) || a.history.linkHasUnsettledHistoryAttempt || a.history.backfilling || a.history.unconfirmedHistoryAttemptTokens.isNotEmpty()

    internal val claspEcg: ClaspEcgController by lazy {
        ClaspEcgController(a.context, a.ioScope, { a.deviceId }, { a.history.connectGeneration }, { a.probes.ecgCaptureStopLatch },
            a.projection.transferLease, { a.historyBlocksEcgStart() || imuSession.blocks }, a::ecgGatesAllow,
            ClaspStartSender({ a.projection._state.value.encryptedBond }, a::sendClaspStart), { attempt -> a.sendClaspStop(true, attempt) },
            onAcquired = { a.history.capturePriority.dismiss(CaptureScreen.ECG) }, bleDispatcher = a.bleDispatcher,
            consent = { a.puffinExperiment.ecgEnabled })
    }

    internal val mgRecon: MgPassiveRecon by lazy {
        MgPassiveRecon(a.ioScope, claspEcg.index, { a.log(it) }, { if (a.ecgGatesAllow(false)) a.deviceId to a.history.connectGeneration else null },
            a.projection.transferLease, { ticket -> a.handler.post {
                a.commands.writeQueue.removeIf { it.reconTicket == ticket }
                if (a.commands.pendingRetry?.reconTicket == ticket) a.commands.pendingRetry = null
                a.drainWriteQueue()
            } }, a.bleDispatcher, { ticket, op, body, seq ->
                a.sendCommand(requireNotNull(CommandNumber.fromRaw(op)), body, true, reconTicket = ticket, sequenceAllocated = seq)
            })
    }

    internal val ecgStopQuietWindowRunnable = Runnable { a.evaluateEcgStopQuietWindow() }

    /**
     * Latched `RUNNING` by [ecgStartCapture], moved to `STOP_PENDING` by [ecgStopCapture], and
     * cleared to `IDLE` (`false`) ONLY upon verified cessation (all 3 OFF ACKs + R17 quiet window).
     */
    var ecgMayBeRunning: Boolean
        get() = a.probes.ecgCaptureStopLatch.mayBeRunning(a.deviceId)
            internal set(v) {
            if (v) {
                if (a.probes.ecgCaptureStopLatch.onStartRequested(a.deviceId)) {
                    a.projection._ecgCaptureLifecycleState.value = EcgCaptureLifecycleState.RUNNING
                }
            } else {
                a.projection._ecgCaptureLifecycleState.value = EcgCaptureLifecycleState.IDLE
            }
        }
}

/** Legacy IMU callers arrive on worker threads. Every IMU lease transition runs on the BLE actor looper. */
internal fun <T> WhoopClientAssembly.onBleLooper(otherwise: T, action: () -> T): T {
    if (disposed) return otherwise
    if (Looper.myLooper() == handler.looper) return action()
    val claimed = java.util.concurrent.atomic.AtomicBoolean()
    val result = java.util.concurrent.CompletableFuture<T>()
    val posted = handler.post {
        if (claimed.compareAndSet(false, true)) {
            if (disposed) {
                result.complete(otherwise)
            } else {
                try { result.complete(action()) } catch (t: Throwable) { result.completeExceptionally(t) }
            }
        }
    }
    if (!posted) return otherwise
    return try {
        result.get(5, java.util.concurrent.TimeUnit.SECONDS)
    } catch (_: java.util.concurrent.TimeoutException) {
        // A request the looper has not begun is withdrawn. One already running is awaited to its answer.
        if (claimed.compareAndSet(false, true)) otherwise else result.get()
    }
}

internal fun WhoopClientAssembly.legacyImuRefusal(): String? {
    val st = projection._state.value
    return when {
        link.gatt == null || capture.cmdCharacteristic == null -> "Band not connected / command channel not ready"
        link.connectedFamily != DeviceFamily.WHOOP5 -> "Realtime IMU unsupported for connected family: ${link.connectedFamily}"
        !st.bonded || !st.encryptedBond -> "Band not bonded / encrypted link required for realtime IMU"
        else -> null
    }
}

/**
 * Start the hardware-confirmed WHOOP 5 realtime IMU mode for an explicit ground-truth session. The
 * session takes the same lease, owner token and 81/106 pair as a native IMU session, so it is refused
 * while ECG, history or another IMU owner holds the link. [wanted] is asked on the BLE looper, so a
 * caller that ended while its request was queued there starts nothing.
 */
internal fun WhoopClientAssembly.startGroundTruthImuCapture(sessionId: String, wanted: () -> Boolean = { true }): Boolean = onBleLooper(false) {
    val refusal = legacyImuRefusal()
    if (refusal != null) projection._groundTruthImuStatus.value = GroundTruthImuStatus(sessionId = sessionId, note = refusal)
    val started = refusal == null && capture.imuSession.startLegacy(sessionId, wanted)
    if (refusal == null) log("Ground-truth realtime IMU ${if (started) "requested ON" else "refused"} (session=$sessionId)")
    started
}

/**
 * Stop [sessionId] through the owner's verified cessation: ON uses 81/106, OFF uses 82/106, both OFF replies on this link, then
 * a quiet window. A session whose start never took the lease owns nothing, and its stop writes nothing.
 */
internal fun WhoopClientAssembly.stopGroundTruthImuCapture(sessionId: String) {
    if (Looper.myLooper() == handler.looper) capture.imuSession.stopLegacy(sessionId)
    else handler.post { capture.imuSession.stopLegacy(sessionId) }
}

/** A session being exported or deleted must not keep the producer or the lease. */
internal fun WhoopClientAssembly.finishGroundTruthImuCapture(sessionId: String) = stopGroundTruthImuCapture(sessionId)

internal fun WhoopClientAssembly.aliasInFlight(owner: String) = capture.captureAlias?.let { it.old == owner || it.new == owner } == true

internal fun WhoopClientAssembly.hasCaptureAliasFor(owner: String) = capture.captureAlias?.new == owner

internal fun WhoopClientAssembly.interruptedAlias(new: String, address: String): String? =
    capture.captureAlias?.takeIf { it.new == new && it.address.equals(address, ignoreCase = true) }?.old

internal suspend fun WhoopClientAssembly.prepareCaptureSelection(aliasFrom: String?, new: String, pin: String?): Boolean {
    val pending = capture.captureAlias?.takeIf { it.new == new }
    if (pending != null && pendingSerialAlias() != null) return false
    if (pending != null && !pending.address.equals(pin, ignoreCase = true)) return false
    val from = pending?.old ?: aliasFrom ?: return true
    return pin != null && migrateVerifiedIdentity(from, new, pin)
}

internal fun WhoopClientAssembly.liveAliasAddress(old: String, new: String): String? {
    return synchronized(target.whoopTargetLock) {
        val held = link.gatt ?: return@synchronized null
        if (old == new || old != deviceId || !capture.activeDeviceIsWhoop || !projection._state.value.connected ||
            !link.linkOpenForTransfers || link.requestedDisconnect?.gatt === held) return@synchronized null
        probes.connectedPeripheralAddress.value ?: target.whoopTarget.link?.takeIf {
            it.gatt === held && it.origin.deviceId == old
        }?.origin?.peripheralAddress
    }
}

internal suspend fun WhoopClientAssembly.migrateVerifiedIdentity(old: String, new: String, address: String): Boolean {
    val alias = CaptureAlias(old, new, address.uppercase(java.util.Locale.ROOT))
    if (pendingSerialAlias() != null || !stageCaptureAlias(alias)) return false
    return moveCaptureOwners(alias)
}

/** Serial adoption stages the fence alone. A selection still needs its rollback evidence. */
internal fun WhoopClientAssembly.stageCaptureAlias(alias: CaptureAlias, serialSourceAddedAt: Long? = null): Boolean {
    val (old, new) = alias
    if (old.isBlank() || new.isBlank() || old == new || alias.address.isBlank()) return false
    if (serialSourceAddedAt != null && !alias.isSerialMove()) return false
    synchronized(target.whoopTargetLock) {
        if (capture.captureAlias?.let { it != alias } == true) return false
        capture.captureAlias = alias
    }
    val saved = capture.aliasPrefs.edit().putString("old", old).putString("new", new).putString("address", alias.address)
    if (serialSourceAddedAt != null) {
        saved.putLong("serialSourceAddedAt", serialSourceAddedAt)
    } else if (!capture.aliasPrefs.contains("old")) {
        saved.putBoolean("selection", true)
            .putString("originalEcg", probes.ecgCaptureStopLatch.stateFor(old).wireName)
            .putString("destinationEcg", probes.ecgCaptureStopLatch.stateFor(new).wireName)
            .putBoolean("destinationImuMarker", capture.imuSession.readOwner()?.substringBefore('#') == new)
            .putBoolean("destinationImuProducer", capture.imuSession.producerBelongsTo(new))
    }
    if (saved.commit()) return true
    // No registry call or owner write has begun on this path.
    if (serialSourceAddedAt != null) clearCaptureAlias(old)
    return false
}

internal suspend fun WhoopClientAssembly.moveCaptureOwners(alias: CaptureAlias): Boolean {
    if (capture.captureAlias != alias) return false
    val (old, new) = alias
    if (!probes.ecgCaptureStopLatch.migrateVerifiedIdentity(old, new) || !capture.imuSession.migrateVerifiedIdentity(old, new)) return false
    moveCaptureLease(old, new)
    return true
}

internal suspend fun WhoopClientAssembly.moveCaptureLease(from: String, to: String) {
    if (projection.transferLease.owner == null) projection.transferLease.migrateOwner(from, to)
    else withContext(bleDispatcher) { projection.transferLease.migrateOwner(from, to) }
}

/** The pin changed before publication. Keep both IDs fenced until the durable owners are restored. */
internal suspend fun WhoopClientAssembly.rollbackCaptureSelection(new: String) {
    check(!capture.aliasPrefs.contains("serialSourceAddedAt") && !capture.aliasPrefs.getBoolean("serialCommitted", false))
    val alias = checkNotNull(capture.captureAlias?.takeIf { it.new == new })
    val old = alias.old
    val original = EcgCaptureLifecycleState.fromWire(capture.aliasPrefs.getString("originalEcg", null))
    val destination = EcgCaptureLifecycleState.fromWire(capture.aliasPrefs.getString("destinationEcg", null))
    if (original != EcgCaptureLifecycleState.IDLE) {
        if (destination?.mayBeRunning == true && original != null) {
            // Forward migration merged two existing records. Restore each owner's prior Stop intent.
            restoreEcgEvidence(old, original)
            restoreEcgEvidence(new, destination)
        } else {
            check(probes.ecgCaptureStopLatch.migrateVerifiedIdentity(new, old)) { "Could not restore original ECG owner" }
        }
    }
    check(capture.imuSession.migrateVerifiedIdentity(new, old,
        moveMarker = !capture.aliasPrefs.getBoolean("destinationImuMarker", false),
        moveProducer = !capture.aliasPrefs.getBoolean("destinationImuProducer", false),
    )) { "Could not restore original IMU owner" }
    moveCaptureLease(new, old)
    check(clearCaptureAlias(old)) { "Could not clear restored capture alias" }
}

internal fun WhoopClientAssembly.restoreEcgEvidence(owner: String, state: EcgCaptureLifecycleState) {
    if (state == EcgCaptureLifecycleState.STOP_PENDING) {
        probes.ecgCaptureStopLatch.onStopRequested(owner)
        check(probes.ecgCaptureStopLatch.hasPersistedStopPending(owner))
    } else {
        check(probes.ecgCaptureStopLatch.onStartRequested(owner))
    }
}

internal fun WhoopClientAssembly.clearCaptureAlias(owner: String): Boolean {
    val alias = capture.captureAlias ?: return false
    if (owner != alias.old && owner != alias.new) return false
    val prefs = capture.aliasPrefs
    if (prefs.getString("old", null) != alias.old || prefs.getString("new", null) != alias.new ||
        prefs.getString("address", null) != alias.address) return false
    val refreshOwners = !prefs.getBoolean("selection", false) &&
        (!prefs.contains("serialSourceAddedAt") || prefs.getBoolean("serialCommitted", false))
    if (!prefs.edit().remove("old").remove("new").remove("address").remove("selection")
            .remove("serialSourceAddedAt").remove("serialCommitted")
            .remove("originalEcg").remove("destinationEcg").remove("destinationImuMarker")
            .remove("destinationImuProducer").commit()) return false
    capture.captureAlias = null
    handler.post {
        if (deviceId == owner && !aliasInFlight(owner)) {
            if (refreshOwners) {
                capture.imuSession.onDeviceSelected(owner)
                projection._ecgCaptureLifecycleState.value = probes.ecgCaptureStopLatch.stateFor(owner)
                capture.claspEcg.reflectLatch()
            }
            replayPendingImuStopIfReady()
        }
    }
    return true
}

internal fun WhoopClientAssembly.finishVerifiedAlias(new: String) {
    if (pendingSerialAlias() == null && capture.captureAlias?.new == new && deviceId == new) clearCaptureAlias(new)
}

internal fun WhoopClientAssembly.publishSampleIds(id: String) {
    deviceId = id
    history.sync.deviceId = id
}

internal fun WhoopClientAssembly.sampleSourceSelected(changed: Boolean) {
    val id = deviceId
    val epoch = StrapNativeSession.activeSelection
    projection.operationalSelection.value = epoch to capture.activeDeviceIsWhoop
    handler.post { if (deviceId == id && StrapNativeSession.activeSelection === epoch) applySampleSelection(id, changed) }
}

internal fun WhoopClientAssembly.applySampleSelection(id: String, changed: Boolean) {
    if (capture.captureAlias?.old == id) return
    capture.imuSession.onDeviceSelected(id)
    projection._ecgCaptureLifecycleState.value = probes.ecgCaptureStopLatch.stateFor(id)
    capture.claspEcg.reflectLatch()
    replayPendingImuStopIfReady()
    if (changed) {
        projection.scoringOwner.value = null
        cancelR22EnableBurst()
        clearMgConfigReadBackCache(linkReset = false)
        projection._state.update { it.copy(lastSyncAt = null, lastPeekAt = null, syncStampsRead = false) }
        seedLastSyncFromActiveStrap()
    }
    ioScope.launch { CoreShadowHost.followDevices(context, null) }
}

internal fun WhoopClientAssembly.stopIdentityConsistent(owner: String): Boolean {
    val identity = com.noop.data.WhoopSerialIdentity
    val serialKey = identity.adoptedId(owner.removePrefix("${identity.ID_PREFIX}-"))
    return owner != serialKey || owner == identity.adoptedId(diagnostics.disSerial)
}

internal fun WhoopClientAssembly.replayPendingImuStopIfReady() {
    val owner = deviceId
    if (aliasInFlight(owner)) return
    val matched = owner == projection.registryLinkOwner || owner == captureSerialOrigin(link.gatt)?.deviceId ||
        owner == com.noop.data.WhoopSerialIdentity.adoptedId(diagnostics.disSerial)
    if (matched && link.linkOpenForTransfers && stopIdentityConsistent(owner) && link.connectedFamily == DeviceFamily.WHOOP5 && link.connectHandshakeDone && link.didBond && capture.cmdCharacteristic != null &&
        WHOOP5_NOTIFY_CHARS.first() in commands.confirmedNotifyChars && projection._state.value.encryptedBond) {
        if (probes.ecgCaptureStopLatch.hasPersistedStopPending(owner)) capture.claspEcg.retryPendingStopOnReconnect(owner, history.connectGeneration)
        capture.imuSession.secureLinkReady()
    }
}

internal fun WhoopClientAssembly.reconnectSelectedStrap() {
    val epoch = StrapNativeSession.activeSelection
    val held = link.gatt ?: return
    handler.post {
        if (StrapNativeSession.activeSelection !== epoch || link.gatt !== held || !capture.activeDeviceIsWhoop ||
            projection.strapOperationalTruth.value.action != com.noop.ble.control.StrapOperationalTruth.Action.RECONNECT) return@post
        link.intentionalDisconnect = false
        resetReconnectBackoff()
        handleDisconnect(BluetoothGatt.GATT_FAILURE)
    }
}

internal fun WhoopClientAssembly.reconnectForCapture(screen: CaptureScreen) {
    if (dispatchGattCallback { reconnectForCapture(screen) }) return
    if (history.capturePriority.transferToCapture(screen, history.connectGeneration)) {
        history.pendingPartialRetry = null
    } else if (ecgGatesAllow(false)) replaceFencedLink(screen)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.replaceFencedLink(screen: CaptureScreen?) = replaceFencedLink(screen, null)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.replaceFencedLink(screen: CaptureScreen?, retry: PartialRetry?,
        trigger: BackfillTrigger = if (retry == null) BackfillTrigger.MANUAL else BackfillTrigger.AUTO_CONTINUE,
        continues: Int = diagnostics.consecutiveAutoContinues): Boolean {
    if (!history.linkHasUnsettledHistoryAttempt || history.backfilling || !projection._state.value.connected) return false
    val old = link.gatt ?: return false
    val address = old.device?.address ?: return false
    val reserved = if (screen == null && trigger != BackfillTrigger.MANUAL) {
        if (history.historySelection !== StrapNativeSession.activeSelection || history.historySampleOwner != deviceId ||
            projection.transferLease.owner != null || !projection._state.value.encryptedBond) return false
        history.capturePriority.reserveRecovery(CapturePriorityReconnect.Purpose.Recovery(trigger, deviceId,
            StrapNativeSession.activeSelection, history.connectGeneration, link.connectedFamily, whoop5Variant().isMG,
            diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.PEEK || retry != null,
            continues), address, old)
    } else if (screen == null) {
        history.capturePriority.reserveManual(link.connectedFamily, whoop5Variant().isMG, address, old, history.connectGeneration)
    } else history.capturePriority.reserve(screen, address, old, history.connectGeneration)
    if (!reserved) return false
    history.pendingPartialRetry = retry
    link.closingGatt = old
    link.intentionalDisconnect = true
    if (!safeGatt("replace fenced history link") { old.disconnect(); true }) {
        cancelCaptureReplacement(screen)
        return false
    }
    handler.removeCallbacks(capture.captureReplacementTimeout)
    handler.postDelayed(capture.captureReplacementTimeout, BACKFILL_IDLE_TIMEOUT_MS)
    return true
}

internal fun WhoopClientAssembly.cancelCaptureReplacement(screen: CaptureScreen? = null) {
    if (dispatchGattCallback { cancelCaptureReplacement(screen) }) return
    val ready = capture.captureReplacementReady
    val old = history.capturePriority.cancel(screen) ?: return
    history.pendingPartialRetry = null
    handler.removeCallbacks(capture.captureReplacementTimeout)
    if (link.gatt === old) {
        link.intentionalDisconnect = false
        handleDisconnect(BluetoothGatt.GATT_FAILURE)
    } else if (!ready && link.gatt != null) {
        // A half-open replacement also needs a route back to normal connection policy.
        handleDisconnect(BluetoothGatt.GATT_FAILURE)
    }
}

internal fun WhoopClientAssembly.runReadyReplacement(): Boolean {
    if (!history.capturePriority.reserved.value) return false
    val state = projection._state.value
    if (!link.connectHandshakeDone || !state.connected || capture.cmdCharacteristic == null) return false
    if (!state.encryptedBond) {
        if (!puffinExperiment.unbondedOffload || link.unbondedProbeEvidence != UnbondedProbeEvidence.ANSWERS_COMMANDS ||
            !state.historyReady || !state.hrLinked) return false
    }
    val retry = history.pendingPartialRetry
    val recovery = if (state.encryptedBond) {
        history.capturePriority.takeRecovery(link.gatt) { pending ->
            // On a fresh encrypted MG link, HELLO completes before DIS resolves the variant.
            // Keep the reservation intact until DIS resolves (or the replacement deadline expires)
            // when every non-variant owner/generation/bond precondition matches.
            val requiresMg = pending.requireMg || retry != null
            requiresMg &&
                whoop5Variant() == com.noop.protocol.Whoop5Variant.UNKNOWN &&
                recoveryMatchesWithoutVariant(pending) &&
                (retry == null || eligibleReplacementWithoutVariant(retry))
        }
    } else null
    if (recovery != null) {
        handler.removeCallbacks(capture.captureReplacementTimeout)
        history.pendingPartialRetry = null
        if (!recoveryMatches(recovery) || (retry != null && !eligibleReplacement(retry))) {
            log("Backfill: replacement refused for stale or unauthenticated owner")
        } else {
            diagnostics.consecutiveAutoContinues = recovery.continues
            requestSync(recovery.trigger, recovery, retry)
        }
        return true
    }
    if (!history.capturePriority.takeManual(link.gatt, link.connectedFamily, whoop5Variant().isMG)) return false
    handler.removeCallbacks(capture.captureReplacementTimeout)
    history.pendingPartialRetry = null
    requestSync(BackfillTrigger.MANUAL)
    return true
}

internal fun WhoopClientAssembly.recoveryMatchesWithoutVariant(recovery: CapturePriorityReconnect.Purpose.Recovery) =
    link.linkOpenForTransfers && recovery.owner == deviceId && recovery.selection === StrapNativeSession.activeSelection &&
        history.connectGeneration == recovery.generation + 1 && link.connectedFamily == recovery.family &&
        projection._state.value.encryptedBond

internal fun WhoopClientAssembly.recoveryMatches(recovery: CapturePriorityReconnect.Purpose.Recovery) =
    recoveryMatchesWithoutVariant(recovery) && (!recovery.requireMg || whoop5Variant().isMG)

internal fun WhoopClientAssembly.eligibleReplacementWithoutVariant(retry: PartialRetry) =
    link.linkOpenForTransfers && retry.owner == deviceId && retry.selection === StrapNativeSession.activeSelection &&
        history.connectGeneration == retry.generation + 1 && projection._state.value.encryptedBond &&
        !isFutureDatedNewest(diagnostics.strapNewestTs, diagnostics.linkClock.wallMs() / 1000)

internal fun WhoopClientAssembly.eligibleReplacement(retry: PartialRetry) =
    eligibleReplacementWithoutVariant(retry) && whoop5Variant().isMG

internal fun WhoopClientAssembly.historyBlocksEcgStart(): Boolean {
    if (history.linkHasUnsettledHistoryAttempt) {
        val reason = "Reconnect strap to clear interrupted history sync before starting ECG"
        log("ECG probe: $reason")
        Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
        return true
    }
    return !history.capturePriority.permits(CaptureScreen.ECG, link.gatt) || history.backfilling || history.unconfirmedHistoryAttemptTokens.isNotEmpty()
}

internal fun WhoopClientAssembly.evaluateEcgStopQuietWindow() {
    if (probes.ecgCaptureStopLatch.stateFor(deviceId) != EcgCaptureLifecycleState.STOP_PENDING) return
    val next = probes.ecgCaptureStopLatch.evaluateQuietWindow(deviceId, diagnostics.diagnosticElapsedClock())
    projection._ecgCaptureLifecycleState.value = next
    if (next == EcgCaptureLifecycleState.IDLE) {
        capture.claspEcg.verified(deviceId)
        log("ECG probe: verified cessation — all 3 OFF ACKs received and quiet window elapsed with zero R17 frames")
    }
}

/**
 * Pre-Round-6 builds mistakenly opened `ecgPrefs()` with `PuffinExperiment.KEY`
 * (`"noopPuffinExperiments"`) instead of `PuffinExperiment.PREFS` (`"noop_experiments"`).
 * Isolated here solely for one-time crash-recovery migration of persisted ECG latch state.
 */
private const val LEGACY_ECG_PREFS_MIGRATION_FILE = "noopPuffinExperiments"

internal fun WhoopClientAssembly.ecgPrefs(): SharedPreferences =
    context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)

internal fun WhoopClientAssembly.ecgRunningKey(deviceId: String) =
    EcgCaptureStopLatch.SharedPrefsBacking.legacyRunningKey(deviceId)

/**
 * One-time crash-recovery migration from the legacy `"noopPuffinExperiments"` store into
 * `PuffinExperiment.PREFS` (`"noop_experiments"`) for `noopEcgMayBeRunning.<deviceId>` (and its
 * paired lifecycle / unsent-start keys when present).
 *
 * Returns the existing or migrated boolean value when present, or `null` when neither store holds
 * an entry for [deviceId]. Commits synchronously to [targetPrefs] before removing legacy keys so a
 * crash mid-migration can never drop a live ECG latch.
 */
internal fun migrateLegacyEcgRunningFlag(
    context: Context,
    deviceId: String,
    targetPrefs: SharedPreferences = context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE),
): Boolean? {
    val runningKey = EcgCaptureStopLatch.SharedPrefsBacking.legacyRunningKey(deviceId)
    val lifecycleKey = EcgCaptureStopLatch.SharedPrefsBacking.lifecycleKey(deviceId)
    val unsentKey = EcgCaptureStopLatch.SharedPrefsBacking.unsentEntryKey(deviceId)
    if (targetPrefs.contains(runningKey) || targetPrefs.contains(lifecycleKey)) {
        return if (targetPrefs.contains(runningKey)) targetPrefs.getBoolean(runningKey, false) else null
    }
    val legacyPrefs = context.getSharedPreferences(LEGACY_ECG_PREFS_MIGRATION_FILE, Context.MODE_PRIVATE)
    val hasLegacyRunning = legacyPrefs.contains(runningKey)
    val legacyLifecycle = legacyPrefs.getString(lifecycleKey, null)
    val legacyUnsent = legacyPrefs.getString(unsentKey, null)
    if (!hasLegacyRunning && legacyLifecycle == null && legacyUnsent == null) return null

    val runningValue = if (hasLegacyRunning) {
        legacyPrefs.getBoolean(runningKey, false)
    } else {
        EcgCaptureLifecycleState.fromWire(legacyLifecycle)?.mayBeRunning == true
    }
    val editor = targetPrefs.edit().putBoolean(runningKey, runningValue)
    if (legacyLifecycle != null) editor.putString(lifecycleKey, legacyLifecycle)
    if (legacyUnsent != null) editor.putString(unsentKey, legacyUnsent)
    if (!editor.commit()) {
        // Durable copy failed — keep the legacy store intact so a later read can retry.
        return runningValue
    }
    val legacyEditor = legacyPrefs.edit()
    if (hasLegacyRunning) legacyEditor.remove(runningKey)
    if (legacyLifecycle != null) legacyEditor.remove(lifecycleKey)
    if (legacyUnsent != null) legacyEditor.remove(unsentKey)
    legacyEditor.apply()
    return runningValue
}

internal fun WhoopClientAssembly.readEcgMayBeRunningFlag(deviceId: String = this.deviceId): Boolean {
    val prefs = ecgPrefs()
    val key = ecgRunningKey(deviceId)
    if (!prefs.contains(key)) {
        migrateLegacyEcgRunningFlag(context, deviceId, prefs)
    }
    return prefs.getBoolean(key, false)
}

/**
 * Every gate the probe must clear. Twin of macOS `ecgGatesAllow`, including the #1635/#269 bond
 * requirement: a puffin write over the live-HR-only link silently fails, and on a suppressed MG it
 * would spend the stable link the suppression exists to buy.
 */
internal fun WhoopClientAssembly.ecgGatesAllow(requiresOptIn: Boolean = true): Boolean {
    if (aliasInFlight(deviceId)) return false
    if (requiresOptIn && !puffinExperiment.ecgEnabled) {
        log("ECG probe: ignored — the Experimental ECG opt-in is off")
        return false
    }
    if (!whoop5Variant().isMG) {
        log("ECG probe: ignored — strap is not a positively identified WHOOP MG")
        return false
    }
    if (!projection._state.value.connected) {
        log("ECG probe: ignored — not connected")
        return false
    }
    if (!projection._state.value.encryptedBond) {
        log("ECG probe: ignored — needs the full encrypted bond, not the live-HR-only link (#1635/#269)")
        return false
    }
    return true
}

/** Opcodes belonging to the WHOOP MG ECG ("Labrador") probe sequence. */
private val ECG_PROBE_RESPONSE_OPCODES = setOf(
    Whoop5Ecg.SELECT_WRIST_CMD,
    Whoop5Ecg.MAIN_CONTROL_ECG_DATA_GENERATION_CMD,
    Whoop5Ecg.TOGGLE_SAVE_RAW_ECG_CMD,
    Whoop5Ecg.TOGGLE_REALTIME_FILTERED_ECG_CMD,
)

/** One command, recorded at send time. `requestsRealtimeData` is knowable ONLY here: the reply
 *  carries neither opcode nor argument, and every verdict that reads silence as evidence needs it. */
internal fun WhoopClientAssembly.sendEcgCommand(cmd: CommandNumber, arg: Int, ecgStopAttemptId: Long? = null,
        start: ClaspStartDispatch? = null, target: BluetoothGatt? = null): Boolean {
    val label = CommandNames.label(cmd.rawValue)
    val stepIndex = probes.ecgProbeSteps.size
    probes.ecgProbeSteps.add(
        Whoop5EcgProbe.Step(
            label = label,
            outcome = Whoop5EcgProbe.CommandOutcome.NoReply,
            requestsRealtimeData = Whoop5Ecg.requestsRealtimeData(cmd.rawValue, arg),
        ),
    )
    probes.ecgProbeStepMeta.add(WhoopConfigProbesState.EcgProbeStepMeta(opcode = cmd.rawValue, seq = null))
    log("ECG probe: → $label payload=${Whoop5Ecg.commandPayload(arg).joinToString("") { "%02x".format(it) }}")
    return sendCommand(
        cmd = cmd,
        claspStart = start, validatedGatt = target,
        payload = Whoop5Ecg.commandPayload(arg).map { it.toByte() }.toByteArray(),
        withResponse = false,
        ecgStopAttemptId = ecgStopAttemptId,
        sequenceAllocated = { seq ->
            if (stepIndex < probes.ecgProbeStepMeta.size && probes.ecgProbeStepMeta[stepIndex].opcode == cmd.rawValue) {
                probes.ecgProbeStepMeta[stepIndex].seq = seq
            }
        },
    )
}

/**
 * Record a WHOOP 5/MG `COMMAND_RESPONSE` onto the matching entry in `probes.ecgProbeSteps` while
 * `probes.ecgProbeListening` is active (`RC-H4.1a`). Prefers exact `(opcode, echoedSeq)` match
 * (unanswered first), falling back to the earliest unanswered entry for `respOpcode` when a
 * sequence number was not captured.
 */
internal fun WhoopClientAssembly.recordEcgProbeResponse(frame: ByteArray): Boolean {
    if (!probes.ecgProbeListening) return false
    if (Framing.payloadLimit(frame, DeviceFamily.WHOOP5) <= Whoop5EcgProbe.RESULT_CODE_OFFSET) return false
    val respOpcode = frame[10].toInt() and 0xFF
    if (respOpcode !in ECG_PROBE_RESPONSE_OPCODES) return false
    val outcome = Whoop5EcgProbe.outcome(frame) ?: return false
    val echoedSeq = frame[11].toInt() and 0xFF
    val count = minOf(probes.ecgProbeSteps.size, probes.ecgProbeStepMeta.size)
    if (count == 0) return false
    val idx = (0 until count).firstOrNull { i ->
        probes.ecgProbeStepMeta[i].opcode == respOpcode &&
            probes.ecgProbeStepMeta[i].seq == echoedSeq &&
            probes.ecgProbeSteps[i].outcome is Whoop5EcgProbe.CommandOutcome.NoReply
    } ?: (0 until count).lastOrNull { i ->
        probes.ecgProbeStepMeta[i].opcode == respOpcode &&
            probes.ecgProbeStepMeta[i].seq == echoedSeq
    } ?: (0 until count).firstOrNull { i ->
        probes.ecgProbeStepMeta[i].opcode == respOpcode &&
            probes.ecgProbeStepMeta[i].seq == null &&
            probes.ecgProbeSteps[i].outcome is Whoop5EcgProbe.CommandOutcome.NoReply
    } ?: return false
    probes.ecgProbeSteps[idx] = probes.ecgProbeSteps[idx].copy(
        outcome = outcome,
        replyHex = frame.toHexLower(),
    )
    return true
}

/**
 * [keepingEvidence] carries a capture's collected R17 lines, packet count, start time, and START
 * command steps into the STOP run that follows it, instead of clearing them.
 *
 * Without it the stop discards exactly what this probe exists to retain. The reading completes at 38
 * to 39 s (#891) while the sheet still reads "waiting", so the natural next action is to stop a
 * session the user can tell has finished, and that wiped every candidate line, the terminal frame
 * among them. The 30 s window hid this by rendering the verdict before most people got there.
 *
 * The START TIME travels with the packets on purpose. The report states "packets seen in Ns", so
 * keeping a count from a 47 s capture under a 30 s stop window would attribute those packets to a
 * span that did not collect them.
 */
internal fun WhoopClientAssembly.beginEcgProbeRun(keepingEvidence: Boolean = false) {
    if (!keepingEvidence) {
        probes.ecgProbeSteps.clear()
        probes.ecgProbeStepMeta.clear()
        probes.ecgProbeCandidates.clear()
        probes.ecgProbePacketsSeen = 0
        probes.ecgProbeStartedAtMs = clock.elapsedMillis()
    }
    probes.ecgProbeRunToken += 1
    probes.ecgProbeTerminalExtended = false
    probes.ecgProbeTerminalLinesKept = 0
    probes.ecgProbeListening = true
}

internal fun WhoopClientAssembly.scheduleEcgProbeVerdict(windowSeconds: Int = probes.ECG_PROBE_WINDOW_SECONDS) {
    val token = probes.ecgProbeRunToken
    handler.postDelayed({
        // Token check, not removeCallbacks: a terminal frame or second user tap re-arms the run
        // on the BLE actor, so a stale post simply no-ops. Twin of the macOS run-token guard.
        val (stale, steps, packets, candidates, listened) = EcgVerdictSnapshot(
            probes.ecgProbeRunToken != token,
            probes.ecgProbeSteps.toList(),
            probes.ecgProbePacketsSeen,
            probes.ecgProbeCandidates.toList(),
            // Integer rounding rather than a Double hop: this is a whole number of seconds in
            // a report line, and it matches the Swift side's `.rounded()` for a positive span.
            ((clock.elapsedMillis() - probes.ecgProbeStartedAtMs + 500L) / 1000L).toInt(),
        )
        if (stale) return@postDelayed
        probes.ecgProbeListening = false
        // The time LISTENED, not the window asked for. The verdict text quotes this number ("no ECG
        // packet arrived in Ns"), so quoting the request would have the report claim a window it
        // did not run.
        log(Whoop5EcgProbe.report(steps, packets, candidates, listened))
    }, windowSeconds * 1000L)
}

/**
 * Turn ECG generation ON. Twin of macOS `ecgStartCapture`.
 *
 * Order is load-bearing: 139 (filtered) is the master gate, 125 enables the raw save, and 124 takes
 * an OPERATION byte where `start` is 2. A caller sending 1 here would STOP a session it just armed,
 * which is the shape of every SUCCESS-and-silence report in #891.
 *
 * Two lists, in the official order. PREPARE is `139 ON` then `125 ON` (`123` is not on Android's
 * surface at all — see its persistent wrist-selection setting). START is `20` then
 * `124 = start`: opcode 20 belongs to START, immediately ahead of the generation command, and it is
 * sent on EVERY run rather than only when an offload happens to be draining.
 */
internal fun WhoopClientAssembly.ecgStartCapture() {
    if (dispatchGattCallback { ecgStartCapture() }) return
    capture.claspEcg.start()
}

internal fun WhoopClientAssembly.claspDispatchCurrent(dispatch: ClaspStartDispatch, target: BluetoothGatt?): Boolean = synchronized(projection.transferLease) {
    CoreRuntime.withReaderScope {
        target != null && link.gatt === target && link.linkOpenForTransfers && link.requestedDisconnect?.gatt !== target &&
            capture.activeDeviceIsWhoop && !aliasInFlight(dispatch.ownerDeviceId) &&
            dispatch.matches(deviceId, history.connectGeneration) && projection.transferLease.holdsEcg(dispatch.ownerDeviceId, dispatch.leaseTicket) &&
            projection._state.value.encryptedBond
    }
}

internal fun WhoopClientAssembly.sendClaspStart(dispatch: ClaspStartDispatch): Boolean {
    val target = link.gatt ?: return false
    if (!claspDispatchCurrent(dispatch, target)) return false
    handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
    var accepted = false
    beginEcgProbeRun()
    log("ECG probe: starting the ECG turn-on sequence on an MG (experimental, unvalidated instrumentation)")
    probes.ecgProbeArmed = true
    try {
        for (command in com.noop.mgcore.ClaspEcgSessionReducer.startCommands) {
            val enqueued = if (command.opcode == CommandNumber.ABORT_HISTORICAL_TRANSMITS.rawValue)
                sendCommand(CommandNumber.ABORT_HISTORICAL_TRANSMITS, byteArrayOf(0), true, claspStart = dispatch, validatedGatt = target)
            else sendEcgCommand(requireNotNull(CommandNumber.fromRaw(command.opcode)), command.argument, start = dispatch, target = target)
            if (enqueued) {
                accepted = true
                projection._ecgCaptureLifecycleState.value = EcgCaptureLifecycleState.RUNNING
            }
        }
    } finally {
        probes.ecgProbeArmed = false
        // Scheduled in the finally, because it is what CLOSES the listen window. If a send threw,
        // an early return would leave `ecgProbeListening` true forever and the triage running on
        // every frame for the life of the process.
        scheduleEcgProbeVerdict(probes.ECG_PROBE_CAPTURE_WINDOW_SECONDS)
    }
    return accepted
}

/**
 * The explicit OFF path. Twin of macOS `ecgStopCapture`.
 *
 * `requiresOptIn = false`: the OFF path outlives the opt-in, or a wearer who switches the experiment
 * off mid-capture could never stop the strap. All three OFFs are attempted unconditionally, because
 * a partial startup leaves components enabled and there is no auto-rollback on the strap.
 *
 * Transitions the persisted lifecycle state to [EcgCaptureLifecycleState.STOP_PENDING] (keeping
 * [ecgMayBeRunning] `true` and Stop reachable) until verified cessation: all 3 OFF command
 * responses (`124`, `125`, `139`) with success status AND a quiet window with zero R17 frames.
 */
internal fun WhoopClientAssembly.ecgStopCapture(reportsResult: Boolean = true) {
    if (dispatchGattCallback { ecgStopCapture(reportsResult) }) return
    if (!ecgGatesAllow(requiresOptIn = false)) {
        if (capture.ecgMayBeRunning) {
            log("ECG probe: stop could not be sent (needs a connected MG) — the strap may still be " +
                "streaming, so Stop stays available")
        }
        return
    }
    sendClaspStop(reportsResult, probes.ecgCaptureStopLatch.onStopRequested(deviceId, history.connectGeneration))
}

internal fun WhoopClientAssembly.sendClaspStop(reportsResult: Boolean, stopAttemptId: Long) {
    capture.claspEcg.sealAfterStop()
    // Read BEFORE the run is re-armed: an open window means the capture's verdict has not rendered
    // yet, so its evidence has never been reported and must survive into this run. Once the verdict
    // has rendered the lines are already out, and a later stop is a genuinely separate run.
    val captureStillListening = probes.ecgProbeListening
    if (reportsResult) {
        beginEcgProbeRun(keepingEvidence = captureStillListening)
    } else {
        probes.ecgProbeSteps.clear()
        probes.ecgProbeStepMeta.clear()
    }
    // Latch STOP_PENDING before sends; never clear ecgMayBeRunning immediately on void writes.
    handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
    projection._ecgCaptureLifecycleState.value = probes.ecgCaptureStopLatch.stateFor(deviceId)
    log("ECG probe: stopping ECG data generation and both streams (STOP_PENDING attempt=$stopAttemptId until 3 seq-matched OFF ACKs + quiet window)")
    probes.ecgProbeArmed = true
    try {
        for (command in com.noop.mgcore.ClaspEcgSessionReducer.stopCommands)
            sendEcgCommand(requireNotNull(CommandNumber.fromRaw(command.opcode)), command.argument, stopAttemptId)
    } finally {
        probes.ecgProbeArmed = false
        // In the finally for the same reason as the start path: with `reportsResult` this already
        // opened the listen window, so a throwing send would otherwise leave it open for the life
        // of the process.
        if (reportsResult) scheduleEcgProbeVerdict()
    }
}

/**
 * Structural triage for the packet TYPE the ECG records arrive under, which no table in this repo
 * holds. A hit is a CANDIDATE, never a confirmed mapping. Twin of macOS `noteEcgProbeCandidate`.
 *
 * The classifier byte is logged as a NUMBER, never its token name: a strap log is a shareable
 * artefact and no line in it should read like a clinical finding.
 */
internal fun WhoopClientAssembly.noteEcgProbeCandidate(frame: ByteArray) {
    if (frame.size < 12) return
    val packet = Whoop5Ecg.r17FromFrame(frame) ?: return
    // A TERMINAL frame is kept even past the cap, and ends the run on a grace period rather than on
    // the frame itself. Both halves come from #891: the result, average HR and reason mask populate
    // only on that frame, so the old flat cap kept seconds 1 to 12 and discarded the one frame that
    // carried the answer; and the variability field reads 0xffff for several seconds after it, so
    // stopping on the frame would pin the unset value as the reading's own.
    probes.ecgProbePacketsSeen += 1
    val grace = Whoop5EcgProbe.terminalGraceSeconds(packet.isTerminal, probes.ecgProbeTerminalExtended)
    if (grace != null) probes.ecgProbeTerminalExtended = true
    val keep = Whoop5EcgProbe.retainsCandidate(
        linesKept = probes.ecgProbeCandidates.size,
        terminalLinesKept = probes.ecgProbeTerminalLinesKept,
        isTerminal = packet.isTerminal,
    )
    if (keep && packet.isTerminal) probes.ecgProbeTerminalLinesKept += 1
    grace?.let { seconds ->
        log(
            "ECG probe: terminal frame (state=${packet.classifierState} " +
                "progress=${packet.progress.raw}) — listening ${seconds}s more before the verdict",
        )
        // Re-arms the run: beginEcgProbeRun bumped the token at the start, and scheduling against a
        // fresh token strands the pending verdict post. Same mechanism a second user tap uses.
        probes.ecgProbeRunToken += 1
        scheduleEcgProbeVerdict(seconds)
    }
    if (!keep) return
    // The classifier byte is logged as a NUMBER, never as its token name: a strap log is a shareable
    // artefact, and no line in it should read like a clinical finding.
    //
    // `seq` and `progress` are here because the reading is a SEQUENCE, not a set of packets: a gap in
    // one or a regression in the other is what tells a contact loss apart from a clean run, and
    // neither was visible in the old line.
    val line = (
        "type=0x%02x len=%d seq=%d samples=%d quality=%d presence=%d progress=%d state=%d " +
            "hr=%d avgHr=%d var=%d classifierRaw=%d unreadable=0x%02x"
        ).format(
        packet.packetType, frame.size, packet.sequence, packet.sampleCount, packet.signalQualityRaw,
        if (packet.presence) 1 else 0, packet.progress.raw, packet.classifierState,
        packet.liveHR, packet.averageHR, packet.variabilityRaw ?: 0,
        packet.arrhythmiaCheckResultRaw, packet.unreadable.raw,
    )
    // Rendered from the record rather than left to whoever reads the hex: the flag byte and the
    // unreadable mask are the two fields that say WHY a run went the way it did, and a strap log is
    // usually all there is to go on. `terminal`/`invalid` are the strap's own end conditions.
    val state = buildList {
        if (packet.isTerminal) add("terminal")
        if (packet.isInvalid) add("invalid")
    }
    val notes = (packet.flags.tokens + packet.unreadable.reasons + state).joinToString(",")
    val reported = if (notes.isEmpty()) line else "$line [$notes]"
    probes.ecgProbeCandidates.add(reported)
    log("ECG probe: ← candidate $reported (unvalidated instrumentation, not a diagnosis)")
}
