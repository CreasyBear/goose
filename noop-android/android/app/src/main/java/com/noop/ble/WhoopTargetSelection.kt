package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.Manifest
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.os.ParcelUuid
import com.noop.NoopApplication
import com.noop.core.StrapNativeSession
import com.noop.core.CoreBle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class BoundLinkOrigin(val gatt: BluetoothGatt, val origin: WhoopBleClient.SerialOrigin)

// Publish the selection and the GATT attesting it together. A pending open can only install
// its link on the exact selection that authorised it, even across a disconnect to the same ID.
internal data class WhoopTarget(val id: String?, val address: String?, val link: BoundLinkOrigin? = null)

internal class WhoopTargetSelectionState(private val a: WhoopClientAssembly) {
    internal val whoopTargetLock = Any()

    @Volatile internal var whoopTarget = WhoopTarget(a.deviceId, null)

    // A fresh scan, registry lookup, or GATT open supersedes an older posted release.
    @Volatile internal var connectAttemptGeneration = 0L

    @Volatile internal var activeDirectAttachLookupToken = 0L

    internal var directAttachLookup: Job? = null

    /** A pin alone selects a peripheral without certifying which registry row owns it. */
    var preferredAddress: String?
        get() = whoopTarget.address
        set(value) {
            val previous = a.getAndUpdateWhoopTarget { target ->
                if (value.equals(target.address, ignoreCase = true)) target else WhoopTarget(null, value)
            }
            if (!value.equals(previous.address, ignoreCase = true)) {
                a.history.capturePriority.selectionChanged(value)
                a.commands.handshakeRecoveryAttempts = 0
                a.link.pinnedBondRefusals = 0
            }
        }

    internal val _discoveredWhoops = MutableStateFlow<List<WhoopBleClient.DiscoveredWhoop>>(emptyList())

    /** WHOOP straps seen while [scanningForList] is true (the Add-a-device wizard's present-scan), WITHOUT
     *  auto-connecting. Cleared at the start of each [scanForWhoops]. Empty/unused on the default path. */
    val discoveredWhoops: StateFlow<List<WhoopBleClient.DiscoveredWhoop>> = _discoveredWhoops.asStateFlow()

    /** What this scan heard, by lowercased address. Touched on the scan callback and on the main looper;
     *  the registry read posts its answer back to that same looper. */
    internal val heardStraps = LinkedHashMap<String, Pair<BluetoothDevice, CoreBle.Heard>>()

    /** Null until this scan has read whether the active entry names a strap; see [resolveStrapClaim]. */
    internal var entryNamesStrap: Boolean? = null

    /** Which scan the heard straps belong to. Both answers this path waits for — the registry read and the
     *  core's verdict — come back after a hop, and a family rotation or a fresh Connect in between starts a
     *  different scan; without this, a verdict could connect to a strap heard during a scan that is over. */
    internal var scanGeneration = 0

    internal var strapClaimReadInFlight = false

    internal var strapListening = false

    internal val _strapChoice = MutableStateFlow<WhoopBleClient.StrapQuestion?>(null)

    /** The question to put to the wearer, or null when there is nothing to ask. */
    val strapChoice: StateFlow<WhoopBleClient.StrapQuestion?> = _strapChoice.asStateFlow()

    internal val strapListenRunnable = Runnable { a.resolveHeardStraps() }
}

internal inline fun WhoopClientAssembly.getAndUpdateWhoopTarget(change: (WhoopTarget) -> WhoopTarget): WhoopTarget =
    synchronized(target.whoopTargetLock) {
        val previous = target.whoopTarget
        target.whoopTarget = change(previous)
        previous
    }

internal fun WhoopClientAssembly.mayOpen(expected: WhoopTarget, lookupToken: Long?) =
    target.whoopTarget === expected && (lookupToken == null || lookupToken == target.activeDirectAttachLookupToken)

internal fun WhoopClientAssembly.selectWhoopTarget(id: String, address: String?, repointSamples: Boolean) {
    val pin = address?.trim()?.takeIf { it.isNotEmpty() }
    val previous = getAndUpdateWhoopTarget { target ->
        when {
            target.id != id -> WhoopTarget(id, pin)
            pin.equals(target.address, ignoreCase = true) -> target
            target.address.isNullOrBlank() && pin != null && target.link?.origin?.deviceId == id &&
                pin.equals(target.link.origin.peripheralAddress, ignoreCase = true) -> target.copy(address = pin)
            else -> WhoopTarget(id, pin)
        }
    }
    if (previous.id != id || !pin.equals(previous.address, true)) commands.handshakeRecoveryAttempts = 0
    if (previous.id != id) history.capturePriority.clear()
    else if (!pin.equals(previous.address, ignoreCase = true)) history.capturePriority.selectionChanged(pin)
    if (!pin.equals(previous.address, ignoreCase = true)) link.pinnedBondRefusals = 0
    if (repointSamples) setActiveDeviceId(id)
}

internal fun WhoopClientAssembly.invalidateSerialLink() = synchronized(target.whoopTargetLock) {
    target.whoopTarget = target.whoopTarget.copy(link = null)
    cancelDirectAttachLookup(target.activeDirectAttachLookupToken)
}

internal fun WhoopClientAssembly.cancelDirectAttachLookup(throughLookupToken: Long) {
    if (target.activeDirectAttachLookupToken > throughLookupToken) return
    target.directAttachLookup?.cancel()
    target.directAttachLookup = null
}

/** True when [dev] is the strap we're pinned to — or when no pin is set (single-WHOOP default, any
 *  WHOOP acceptable). The involuntary-reconnect fast paths consult this so they can never re-attach to a
 *  non-pinned strap, mirroring macOS/iOS BLEManager.isPreferredPeripheral (multi-WHOOP parity). */
internal fun WhoopClientAssembly.isPreferred(dev: BluetoothDevice): Boolean {
    val p = target.preferredAddress ?: return true
    return dev.address.equals(p, ignoreCase = true)
}

/** Drop a pending question, e.g. once a strap has been picked and the entry names one. */
internal fun WhoopClientAssembly.clearStrapChoice() { target._strapChoice.value = null }

/** A sighting from the scan callback, now on the main looper. Opens the question on the first one
 *  and keeps the later ones until the window closes. */
internal fun WhoopClientAssembly.noteHeardStrap(device: BluetoothDevice, heard: CoreBle.Heard, safeName: String) {
    if (target.entryNamesStrap == true) return          // settled while this sighting was in the queue
    if (target._strapChoice.value != null) return       // the wearer is being asked; nothing answers for them
    target.heardStraps[heard.address.lowercase()] = device to heard
    if (target.entryNamesStrap == null) {
        log("Discovered $safeName (rssi ${heard.rssi}) — checking which strap this install names")
        resolveStrapClaim()
    } else if (!target.strapListening) {
        // The window closed on an earlier answer and this is a later advertisement: decide again
        // rather than leaving the strap sitting in the map unanswered.
        target.strapListening = true
        handler.postDelayed(target.strapListenRunnable, CoreBle.LISTEN_MS)
    }
}

/**
 * First sighting of a scan with no pin: find out whether the WHOOP entry already names a strap, then
 * either connect straight away (it does — today's behaviour, and the bond-refusal escape) or open the
 * listening window (it does not). One registry read per scan, off the callback thread.
 */
internal fun WhoopClientAssembly.resolveStrapClaim() {
    if (target.strapClaimReadInFlight) return
    target.strapClaimReadInFlight = true
    val generation = target.scanGeneration
    ioScope.launch {
        val named = runCatching {
            repository.pairedDevices().firstOrNull { it.status == "active" }?.peripheralId
        }.getOrNull()
        handler.post {
            if (generation != target.scanGeneration) return@post
            target.strapClaimReadInFlight = false
            target.entryNamesStrap = !named.isNullOrEmpty()
            val first = target.heardStraps.values.firstOrNull() ?: return@post
            if (target.entryNamesStrap == true) {
                target.heardStraps.clear()
                connectHeard(first.first, first.second)
            } else if (!target.strapListening) {
                target.strapListening = true
                log("This install names no strap yet — listening ${CoreBle.LISTEN_MS} ms for other " +
                        "straps before connecting")
                handler.postDelayed(target.strapListenRunnable, CoreBle.LISTEN_MS)
            }
        }
    }
}

/** Close the listening window and ask the core; its verdict is acted on back on the main looper. */
internal fun WhoopClientAssembly.resolveHeardStraps() {
    target.strapListening = false
    val heard = target.heardStraps.values.toList()
    target.heardStraps.clear()
    if (heard.isEmpty()) return
    val generation = target.scanGeneration
    ioScope.launch {
        val choice = CoreBle.strapChoice(heard.map { it.second }, claimed = null)
        handler.post { if (generation == target.scanGeneration) applyStrapChoice(heard, choice) }
    }
}

internal fun WhoopClientAssembly.applyStrapChoice(heard: List<Pair<BluetoothDevice, CoreBle.Heard>>, choice: CoreBle.Choice?) {
    if (choice == null) {
        // No core in this build: fall back to what the app always did rather than invent a rule here.
        connectHeard(heard.first().first, heard.first().second)
        return
    }
    when (choice.verdict) {
        CoreBle.VERDICT_CONNECT ->
            heard.firstOrNull { it.second.address.equals(choice.address, ignoreCase = true) }
                ?.let { connectHeard(it.first, it.second) }
        CoreBle.VERDICT_ASK -> {
            stopScan()
            target._strapChoice.value = WhoopBleClient.StrapQuestion(link.selectedModel,
                choice.choices.map { WhoopBleClient.DiscoveredWhoop(it.address, it.name, it.rssi) })
            // Always-on, not Test Centre: this is a rare event, it costs nothing when it never
            // happens, and it is exactly what is missing from a log that says "connected to the
            // wrong strap". Names are collapsed to the model, as every other scan line is.
            log("Heard ${choice.choices.size} WHOOPs and this install names none — " +
                    "asking which one is the wearer's: " +
                    choice.choices.joinToString { "${logSafeDeviceName(it.name ?: "unknown")} ${it.rssi}" })
            projection._state.update { it.copy(scanning = false, statusNote = "More than one WHOOP nearby") }
        }
        else -> Unit
    }
}

/** Connect to a strap the scan settled on, from the point [onScanResult] would have. */
internal fun WhoopClientAssembly.connectHeard(device: BluetoothDevice, heard: CoreBle.Heard) {
    handler.removeCallbacks(link.scanTimeoutRunnable)
    handler.removeCallbacks(link.scanFallbackRunnable)
    persistSelectedModel(link.selectedModel)
    log("Connecting to ${logSafeDeviceName(heard.name ?: "unknown")} (rssi ${heard.rssi})")
    projection._state.update { it.copy(statusNote = "Found ${heard.name ?: "WHOOP"}, connecting…") }
    stopScan()
    connectToDevice(device, alreadyAuthorised = true)
}

/**
 * Record whether a WHOOP is the active device (#1881). Called from the SAME closures the
 * [SourceCoordinator] already uses to stop and start the WHOOP, so it inherits their semantics —
 * including any deliberate exception that calls neither.
 */
internal fun WhoopClientAssembly.setWhoopIsActiveDevice(active: Boolean) {
    synchronized(target.whoopTargetLock) {
        if (capture.whoopIsActiveDevice == active) return
        capture.whoopIsActiveDevice = active
        projection.operationalSelection.value = StrapNativeSession.activeSelection to active
        if (!active) projection.scoringOwner.value = null
    }
    // A battery level belongs to the device that said it. The next one says its own.
    projection._state.update { it.copy(batteryPct = null, batteryMv = null, packSocPct = null, charging = null) }
    log(
        if (active) "WHOOP is the active device again — scanning and reconnecting are allowed"
        else "WHOOP is no longer the active device — not scanning or connecting until it is again (#1881)"
    )
}

/** The one gate every WHOOP scan/connect entry point passes through (#1881). Swift twin: `BLEManager`. */
internal fun WhoopClientAssembly.whoopConnectAllowed(reason: String): Boolean {
    if (capture.whoopIsActiveDevice) return true
    // The flag is a CACHE of a registry fact, and the registry is the authority. Re-validate so the
    // gate can never latch: it is set from the coordinator's stop/start closures and seeded at
    // startup, and if those ever disagree a stale `false` would stop the strap connecting for the
    // whole session.
    //
    // Asynchronously, unlike the Swift twin's inline read: the Room registry is `suspend` and this
    // runs on the BLE handler thread, where `runBlocking` would be a worse bug than the one it fixes.
    // So the re-validation lands for the NEXT attempt rather than this one — which is enough, because
    // every caller here retries (the family rotation, the reconnect backoff, the radio-on re-arm).
    revalidateWhoopIsActive()
    if (capture.lastBlockedConnectReason != reason) {
        capture.lastBlockedConnectReason = reason
        log("Not connecting the WHOOP ($reason): a different device is active (#1881)")
    }
    return false
}

/** Re-read whether a WHOOP is active and un-block the gate if it is. See [whoopConnectAllowed]. */
internal fun WhoopClientAssembly.revalidateWhoopIsActive() {
    val registry = (context.applicationContext as? com.noop.NoopApplication)?.deviceRegistry ?: return
    ioScope.launch {
        val activeId = runCatching { registry.activeDeviceId() }.getOrNull() ?: return@launch
        val rows = runCatching { registry.all() }.getOrNull() ?: return@launch
        val row = rows.firstOrNull { it.id == activeId }
        if (row == null || SourceIdentity.isWhoop(row)) setWhoopIsActiveDevice(true)
    }
}

/** How long the device list gets after a read that failed. The store that refused it refuses the readings too. */
private const val IDENTITY_RETRY_MS = 2_000L

/** Rows of a strap nobody has named yet wait under this and its address, and are not stored. */
private const val WAITING_STRAP = "waiting:"

internal fun isWaitingStrap(owner: String) = owner.startsWith(WAITING_STRAP)

internal fun waitingStrapId(address: String) = "$WAITING_STRAP$address"

/** The entry of the strap whose rows an earlier start of the app left under [waiting]. Null while no entry has its address. */
internal fun ownerOfWaitingStrap(waiting: String, rows: List<com.noop.data.PairedDeviceRow>): String? =
    SourceIdentity.resolve(waiting.removePrefix(WAITING_STRAP), rows, currentId = "")

/**
 * Whose readings the link brings: the one answer for every row and frame that is filed. It is the active strap, unless
 * the device list says that another one of the user's is on the link. The app follows that one where it may
 * ([setActiveDeviceId]). Where the user chose another strap it may not, and then this keeps the two apart.
 */
internal fun WhoopClientAssembly.linkedStrapId(): String {
    val listed = projection.registryLinkOwner ?: return deviceId
    val onLink = link.gatt
    val address = onLink?.device?.address
    val chosen = target.whoopTarget
    // One strap can have two entries, and gets another id when its serial is read. Then the active one is right.
    val isActive = listed == deviceId ||
        (chosen.id == deviceId && !address.isNullOrBlank() && address.equals(chosen.address, ignoreCase = true)) ||
        (chosen.link?.gatt === onLink && chosen.link?.origin?.deviceId == deviceId) ||
        com.noop.data.WhoopSerialIdentity.adoptedId(diagnostics.disSerial) == deviceId
    return if (isActive) deviceId else listed
}

/** Resolve the physical strap off-thread, then apply on the GATT handler while the same link and
 * application selection still own the read. A list that cannot be read is asked again until it answers: until then the
 * live rows of this link wait, and none is filed under the active strap on a guess. */
internal fun WhoopClientAssembly.adoptSourceIdentity(
    g: BluetoothGatt,
    readRows: suspend () -> List<com.noop.data.PairedDeviceRow>,
): Job {
    val address = runCatching { g.device?.address }.getOrNull()
    val generation = history.connectGeneration
    val expectedTarget = target.whoopTarget
    val selection = StrapNativeSession.activeSelection
    val waiting = address?.takeIf { it.isNotBlank() }?.let(::waitingStrapId)
    projection.waitingStrap = waiting
    return ioScope.launch {
        var rows: List<com.noop.data.PairedDeviceRow>? = null
        while (rows == null) {
            rows = try {
                readRows()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("Strap identity: the device list could not be read (${t.javaClass.simpleName}); asking again")
                delay(IDENTITY_RETRY_MS)
                null
            }
        }
        val matched = SourceIdentity.resolve(address, rows, currentId = "")
        handler.post {
            synchronized(target.whoopTargetLock) {
                if (matched != null && target.whoopTarget === expectedTarget && isCurrentLink(g, generation) &&
                    projection._state.value.connected && link.requestedDisconnect?.gatt !== g) {
                    projection.registryLinkOwner = matched
                    if (deviceId != matched) setActiveDeviceId(matched, selection)
                    if (deviceId != matched) log("Strap identity: the strap on the link is not the active one; its readings are filed under its own entry")
                    replayPendingImuStopIfReady()
                }
            }
            if (waiting != null) {
                // Rows of a link that has ended belong to its strap all the same.
                val owner = if (isCurrentLink(g, generation)) linkedStrapId() else matched ?: deviceId
                if (projection.waitingStrap == waiting && isCurrentLink(g, generation)) projection.waitingStrap = null
                nameWaitingRows(waiting, owner)
                nameWaitingClock(waiting, owner)
            }
        }
    }
}

/**
 * Add-a-device wizard present-scan (MW-4): scan the given WHOOP family's service and surface every
 * nearby strap in [discoveredWhoops] WITHOUT auto-connecting. Turns on [scanningForList] so
 * [onScanResult] accumulates rather than connecting, and clears the list for a fresh presentation. It
 * does NOT disturb an existing connection (it never touches [gatt]/bond state) — but it does take over
 * the single LE scanner, so the wizard MUST call [stopWhoopScan] before any normal connect resumes.
 * Respects the runtime BLUETOOTH_SCAN/CONNECT grant exactly like [startScan]. Port of macOS
 * `BLEManager.scanForWhoops`.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.scanForWhoops(model: WhoopModel) {
    if (disposed) return
    if (dispatchGattCallback { scanForWhoops(model) }) return
    // Before the first reason to stop: the straps of an earlier scan are not what is near now, nor of this model.
    target._discoveredWhoops.value = emptyList()
    val adp = link.adapter
    if (adp == null || !adp.isEnabled) {
        log("Add-a-WHOOP scan: Bluetooth not ready")
        return
    }
    val sc = link.scanner
    if (sc == null) {
        log("Add-a-WHOOP scan: no BLE scanner available")
        return
    }
    synchronized(target.whoopTargetLock) { target.connectAttemptGeneration++ }
    // Cancel the auto-connect scan's not-found/fallback timers — neither should fire during a
    // present-scan — and stop whatever LE scan is running before re-arming our own.
    handler.removeCallbacks(link.scanTimeoutRunnable)
    handler.removeCallbacks(link.scanFallbackRunnable)
    stopScan()
    link.selectedModel = model
    probes.scanningForList = true
    // Also list a WHOOP 5/MG the OS already holds connected, so the wizard can add a band that is not
    // advertising (rssi 0 marks a connected, non-advertised entry). The scan below still adds any
    // advertising straps.
    getConnectedWhoopDevice()?.let { d ->
        val n = try { d.name } catch (se: SecurityException) { null }
        target._discoveredWhoops.value = listOf(WhoopBleClient.DiscoveredWhoop(address = d.address, name = n, rssi = 0))
    }
    val filters = listOf(
        ScanFilter.Builder().setServiceUuid(ParcelUuid(model.service)).build(),
    )
    // LOW_LATENCY for a snappy wizard; the in-callback accumulation refreshes RSSI as straps move.
    val settings = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        .build()
    link.scanning = true
    projection._state.update { it.copy(scanning = true, statusNote = null) }
    val scanTarget = target.whoopTarget
    scanOwner.start(
        allowed = {
            link.scanning && target.whoopTarget === scanTarget && context.hasDeferredScanPermission() &&
                link.adapter?.isEnabled == true && probes.scanningForList
        },
        denied = { stopScan() },
    ) {
        try {
            val callback = newScanCallback()
            link.activeScan = callback
            link.scanCleanup += callback
            sc.startScan(filters, settings, callback)
            log("Add-a-WHOOP scan: presenting nearby ${model.displayName} straps")
        } catch (se: SecurityException) {
            link.activeScan = null
            link.scanning = false
            probes.scanningForList = false
            projection._state.update { it.copy(scanning = false) }
            log("Add-a-WHOOP scan blocked (permission): ${se.message}")
        } catch (t: Throwable) {
            link.activeScan = null
            link.scanning = false
            probes.scanningForList = false
            projection._state.update { it.copy(scanning = false) }
            log("Add-a-WHOOP scan failed to start: ${t.message}")
        }
    }
}

/**
 * End the Add-a-device present-scan: stop scanning and clear [scanningForList] so [onScanResult]
 * returns to its normal auto-connect behaviour. Idempotent — safe to call when not presenting. Port of
 * macOS `BLEManager.stopWhoopScan`.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.stopWhoopScan() {
    if (dispatchGattCallback { stopWhoopScan() }) return
    if (!probes.scanningForList) return
    probes.scanningForList = false
    stopScan()
    log("Add-a-WHOOP scan: stopped")
}

/**
 * Reconnect DIRECTLY to a previously-bonded strap by its address — no scan — for auto-reconnect on
 * app launch (#67). No-op if already connecting/connected, the address can't be resolved, or the
 * runtime Bluetooth permission isn't granted yet (the user will connect manually / next launch).
 * Uses connectGatt(autoConnect=true) so the OS connects as soon as the strap is reachable.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.reconnectToAddress(address: String, model: WhoopModel) {
    if (disposed) return
    if (dispatchGattCallback { reconnectToAddress(address, model) }) return
    if (commands.handshakeRecoveryAttempts >= 3 || StrapResume.ownerStopped(context)) return
    if (link.gatt != null || projection._state.value.connected) return
    val adp = link.adapter ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    val device = runCatching { adp.getRemoteDevice(address) }.getOrNull() ?: return
    link.selectedModel = model
    link.intentionalDisconnect = false
    log("Auto-reconnecting to your saved ${model.displayName}…")
    // #1030 (ryanbr): a targeted reconnect supersedes any pending involuntary backoff timer.
    cancelPendingReconnect()
    connectToDevice(device, autoConnect = true)
}
