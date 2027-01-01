package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.os.SystemClock
import com.noop.ble.link.LinkInput
import com.noop.core.CoreBle
import com.noop.prefs.NoopPrefs
import com.noop.protocol.DeviceFamily
import com.noop.protocol.WhoopGattServiceFamily
import com.noop.protocol.whoopGattScanDecision
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Coordinates WHOOP BLE scanning, direct bonded-device attachment, model family fallback, and
 * selected-model persistence.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connect(model: WhoopModel = WhoopModel.WHOOP4) =
    connectInternal(model, userInitiated = true)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectFromSystem(model: WhoopModel = WhoopModel.WHOOP4) =
    connectInternal(model, userInitiated = false)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectInternal(model: WhoopModel, userInitiated: Boolean) {
    if (disposed) return
    if (userInitiated) StrapResume.ownerAction(context, stopped = false)
    if (dispatchGattCallback { connectInternal(model, userInitiated) }) return
    if (disposed) return
    val targetState = target.whoopTarget
    if (!userInitiated && (commands.handshakeRecoveryAttempts >= 3 || StrapResume.ownerStopped(context) || !whoopConnectAllowed("connect-from-system"))) return
    link.intentionalDisconnect = false
    if (userInitiated) {
        link.helloRetryRequested = true
        commands.handshakeRecoveryAttempts = 0
    }
    resetReconnectBackoff()
    cancelPendingReconnect()
    link.selectedModel = model
    val adp = link.adapter
    if (adp == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
        log("No Bluetooth LE on this device")
        projection._state.update {
            it.copy(
                scanning = false,
                statusNote = "This device has no Bluetooth LE. NOOP has to run on a real phone with " +
                    "Bluetooth, near your strap. It can't connect from an emulator or virtual device.",
            )
        }
        return
    }
    if (!adp.isEnabled) {
        log("Bluetooth is off")
        projection._state.update { it.copy(scanning = false, statusNote = "Bluetooth is off. Turn it on, then tap Connect.") }
        return
    }
    if (link.scanner == null) {
        log("No BLE scanner available")
        projection._state.update { it.copy(statusNote = "Bluetooth isn't ready yet. Try again in a moment.") }
        return
    }
    if (link.scanning) {
        log("Scan already in progress — ignoring")
        return
    }
    link.gatt?.device?.let { held ->
        val silent = diagnostics.diagnosticElapsedClock() - livePersistence.lastDataAtMs
        if (connectKeepsExistingLink(
                genuinelyBonded = link.didBond,
                connected = projection._state.value.connected,
                sameDevice = true,
                silentMs = silent,
                stallFuseMs = liveLinkStallFuseMs(),
            )
        ) {
            link.helloRetryRequested = false
            log("Connect: already connected and bonded to ${held.name ?: "WHOOP"}, last data" +
                " ${silent / 1000}s ago — keeping the link rather than rebuilding it (#1635).")
            return
        }
    }
    val direct = getConnectedWhoopDevice() ?: bondedWhoopDevice()
    if (direct != null) {
        lookupDirectAttachModel(direct, userInitiated, targetState)
        return
    }
    link.userRequestedScan = userInitiated
    startScan(model, allowFallback = true)
}

internal fun WhoopClientAssembly.lookupDirectAttachModel(
    direct: BluetoothDevice,
    userInitiated: Boolean,
    expected: WhoopTarget,
) = synchronized(target.whoopTargetLock) {
    if (target.whoopTarget !== expected) return
    target.directAttachLookup?.cancel()
    val lookupToken = ++target.connectAttemptGeneration
    target.activeDirectAttachLookupToken = lookupToken
    target.directAttachLookup = ioScope.launch {
        val rows = runCatching { repository.pairedDevices() }.getOrNull()
        if (!isActive) return@launch
        // A list that could not be read says nothing about this strap, so the family of the last one stands. Service
        // discovery settles it: what is sent to a strap goes by the service it has, not by this.
        val resolved = if (rows == null) link.selectedModel else {
            val family = DeviceFamily.forRegistryModel(rows.firstOrNull { it.peripheralId.equals(direct.address, true) }?.model)
            if (family == DeviceFamily.WHOOP4) WhoopModel.WHOOP4 else WhoopModel.WHOOP5_MG
        }
        handler.post { attachDirectly(direct, resolved, userInitiated, expected, lookupToken) }
    }
}

internal fun WhoopClientAssembly.attachDirectly(
    direct: BluetoothDevice,
    resolved: WhoopModel,
    userInitiated: Boolean,
    target: WhoopTarget,
    lookupToken: Long,
) {
    if (!mayOpen(target, lookupToken)) return
    link.selectedModel = resolved
    log("Easy-connect: attaching directly to ${direct.name ?: "WHOOP"} (no scan needed)")
    projection._state.update {
        it.copy(
            scanning = false,
            whoop5Detected = false,
            statusNote = "Connecting to your ${resolved.displayName}…",
        )
    }
    if (openGatt(direct, autoConnect = false, alreadyAuthorised = userInitiated, expected = target, lookupToken = lookupToken)) {
        link.intentionalDisconnect = false
        link.bondedDirectAttempt = true
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.startScan(model: WhoopModel, allowFallback: Boolean) {
    if (disposed) return
    if (dispatchGattCallback { startScan(model, allowFallback) }) return
    if (!linkController.snapshot.isScanning && !linkEvent(LinkInput.ScanStarted)) return
    synchronized(target.whoopTargetLock) { target.connectAttemptGeneration++ }
    link.connectScanDeadlineMs = SystemClock.elapsedRealtime() + SCAN_TIMEOUT_MS
    handler.removeCallbacks(link.scanTimeoutRunnable)
    handler.postDelayed(link.scanTimeoutRunnable, SCAN_TIMEOUT_MS)
    scanFamily(model, allowFallback)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.scanFamily(model: WhoopModel, allowFallback: Boolean) {
    if (!linkController.snapshot.isScanning) return
    link.advertisementLogged = false
    handler.removeCallbacks(link.scanFallbackRunnable)
    stopScan()
    probes.scanningForList = false
    link.selectedModel = model
    val sc = link.scanner ?: run {
        log("No BLE scanner available")
        projection._state.update { it.copy(scanning = false, statusNote = "Bluetooth isn't ready yet. Try again in a moment.") }
        return
    }
    val filters = (listOf(model.service.toString()) + WhoopGattServiceFamily.unsupportedServiceUuidStrings)
        .distinct()
        .map { uuid -> ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(uuid))).build() }
    val scanMode = scanModeForReconnectAttempts(link.failedReconnectAttempts)
    if (scanMode != ScanSettings.SCAN_MODE_LOW_LATENCY) {
        log("Scan: backing off to lower-power mode after ${link.failedReconnectAttempts} involuntary reconnects (PR #588)")
    }
    val settings = ScanSettings.Builder().setScanMode(scanMode).build()
    log("Scanning for ${model.displayName}…")
    link.scanning = true
    projection._state.update { it.copy(scanning = true, whoop5Detected = false, statusNote = "Searching for your ${model.displayName}…") }
    val scanTarget = target.whoopTarget
    val deadlineMs = link.connectScanDeadlineMs
    scanOwner.start(
        deadlineMs = deadlineMs,
        allowed = {
            link.scanning && target.whoopTarget === scanTarget && context.hasDeferredScanPermission() &&
                link.adapter?.isEnabled == true && !probes.scanningForList && !link.intentionalDisconnect &&
                (link.userRequestedScan || whoopConnectAllowed("deferred-scan"))
        },
        denied = {
            if (SystemClock.elapsedRealtime() >= deadlineMs) link.scanTimeoutRunnable.run() else stopScan()
        },
    ) {
        try {
            val callback = newScanCallback()
            link.activeScan = callback
            link.scanCleanup += callback
            sc.startScan(filters, settings, callback)
        } catch (se: SecurityException) {
            link.activeScan = null
            link.scanning = false
            log("Scan blocked (permission): ${se.message}")
            projection._state.update {
                it.copy(
                    scanning = false,
                    statusNote = "NOOP needs the Nearby devices / Bluetooth permission. Allow it in " +
                        "Settings → Apps → NOOP → Permissions, then tap Connect.",
                )
            }
            return@start
        } catch (t: Throwable) {
            link.activeScan = null
            link.scanning = false
            log("Scan failed to start: ${t.message}")
            projection._state.update { it.copy(scanning = false, statusNote = "Couldn't start scanning: ${t.message}") }
            return@start
        }
        if (allowFallback) {
            handler.postDelayed(link.scanFallbackRunnable, SCAN_FALLBACK_DELAY_MS)
        }
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.stopScan() {
    if (dispatchGattCallback { stopScan() }) return
    scanOwner.cancel()
    handler.removeCallbacks(link.scanFallbackRunnable)
    link.activeScan = null
    target.scanGeneration++
    handler.removeCallbacks(target.strapListenRunnable)
    target.strapClaimReadInFlight = false
    target.strapListening = false
    target.entryNamesStrap = null
    target.heardStraps.clear()
    if (!link.scanning && link.scanCleanup.isEmpty()) return
    link.scanning = false
    projection._state.update { it.copy(scanning = false) }
    link.scanCleanup.removeAll { callback ->
        try {
            link.scanner?.stopScan(callback)
            true
        } catch (t: Throwable) {
            log("stopScan threw: ${t.message}")
            false
        }
    }
}

internal fun WhoopClientAssembly.prepareForModelSwitch() {
    if (dispatchGattCallback { prepareForModelSwitch() }) return
    disconnectSelectedLink()
    link.lastDevice = null
    projection._state.update {
        it.copy(
            connected = false, bonded = false, encryptedBond = false, hrLinked = false,
            streamingLiveHR = false, r22FlagsAccepted = 0, deepPacketsThisSession = 0,
        )
    }
}

internal fun WhoopClientAssembly.prepareForPresentScan(model: WhoopModel) {
    if (dispatchGattCallback { prepareForPresentScan(model) }) return
    if (shouldKeepLiveConnectionForPresentScan(projection._state.value.connected, link.selectedModel, model)) {
        log("Add-a-WHOOP scan: keeping the live ${link.selectedModel.displayName} connection (#74) - presenting nearby straps without dropping it")
        return
    }
    prepareForModelSwitch()
}

internal fun WhoopClientAssembly.persistSelectedModel(model: WhoopModel) {
    // The 5/MG-only switches stay as the user set them. Each is asked together with the family of the strap on the link,
    // so none reaches a 4.0.
    try {
        NoopPrefs.of(context).edit().putString("noop.selectedWhoopModel", model.name).apply()
    } catch (t: Throwable) {
        log("Couldn't persist selected model: ${t.message}")
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.isStrapAclHeld(address: String): Boolean = try {
    link.bluetoothManager?.getConnectedDevices(android.bluetooth.BluetoothProfile.GATT)
        ?.any { it.address.equals(address, ignoreCase = true) } == true
} catch (se: SecurityException) {
    false
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.getConnectedWhoopDevice(): BluetoothDevice? = try {
    val preferred = target.preferredAddress
    if (preferred == null) null
    else link.bluetoothManager?.getConnectedDevices(android.bluetooth.BluetoothProfile.GATT)
        ?.firstOrNull { it.address.equals(preferred, ignoreCase = true) }
} catch (se: SecurityException) {
    null
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.bondedWhoopDevice(): BluetoothDevice? = try {
    val preferred = target.preferredAddress
    if (preferred == null) null
    else link.adapter?.bondedDevices?.firstOrNull { it.address.equals(preferred, ignoreCase = true) }
} catch (se: SecurityException) {
    null
}

internal fun WhoopClientAssembly.newScanCallback(): ScanCallback = object : ScanCallback() {
    @SuppressLint("MissingPermission")
    override fun onScanResult(callbackType: Int, result: ScanResult) {
        if (this !== link.activeScan || !link.scanning) return
        val device: BluetoothDevice = result.device
        val name = result.scanRecord?.deviceName ?: device.name ?: "unknown"
        val safeName = logSafeDeviceName(name)
        if (!link.advertisementLogged && decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            link.advertisementLogged = true
            val rec = result.scanRecord
            log(
                ScanAdvertisementSummary.line(
                    flags = rec?.advertiseFlags?.takeIf { it >= 0 },
                    serviceUuids = rec?.serviceUuids?.map { it.uuid.toString() } ?: emptyList(),
                    serviceDataLengths = rec?.serviceData?.entries
                        ?.associate { it.key.uuid.toString() to (it.value?.size ?: 0) } ?: emptyMap(),
                    manufacturerDataLengths = (0 until (rec?.manufacturerSpecificData?.size() ?: 0))
                        .associate { i ->
                            val k = rec!!.manufacturerSpecificData.keyAt(i)
                            k to (rec.manufacturerSpecificData.valueAt(i)?.size ?: 0)
                        },
                    txPower = rec?.txPowerLevel?.takeIf { it != Int.MIN_VALUE },
                    localNameLength = ScanAdvertisementSummary.localNameLength(rec?.deviceName),
                    connectable = result.isConnectable,
                ),
            )
        }
        if (!link.modelStamped) {
            link.modelStamped = true
            ioScope.launch {
                val stale = repository.pairedDevices().firstOrNull { it.status == "active" && it.model == "WHOOP" }
                if (stale != null) {
                    val correct = if (link.selectedModel == WhoopModel.WHOOP4) "WHOOP 4.0" else "WHOOP 5.0 / MG"
                    repository.setDeviceModel(stale.id, correct)
                    log("Updated device model from \"WHOOP\" to \"$correct\" (#716)")
                }
            }
        }
        val advertisedServiceUuids = result.scanRecord?.serviceUuids
            ?.map { it.uuid.toString().lowercase() }
            .orEmpty()
        val scanDecision = whoopGattScanDecision(link.selectedModel.service.toString(), advertisedServiceUuids)
        if (!scanDecision.shouldConnect) {
            scanDecision.unsupportedFamily?.let { family ->
                log("Discovered $safeName (rssi ${result.rssi}) — ${family.diagnosticUnsupportedMessage}")
                projection._state.update { it.copy(statusNote = family.diagnosticUnsupportedMessage) }
                return
            }
            log("Discovered $safeName (rssi ${result.rssi}) without ${link.selectedModel.displayName} service — ignoring")
            return
        }
        if (probes.scanningForList) {
            val addr = device.address ?: return
            val list = target._discoveredWhoops.value.toMutableList()
            val item = WhoopBleClient.DiscoveredWhoop(address = addr, name = name.takeIf { it != "unknown" }, rssi = result.rssi)
            val i = list.indexOfFirst { it.address == addr }
            if (i >= 0) list[i] = item else list.add(item)
            target._discoveredWhoops.value = list
            return
        }
        val preferred = target.preferredAddress
        if (preferred != null && !device.address.equals(preferred, ignoreCase = true)) {
            log("Discovered $safeName (${device.address}) — not the preferred strap; ignoring")
            return
        }
        val addr = device.address
        if (preferred == null && addr != null && target.entryNamesStrap != true) {
            handler.removeCallbacks(link.scanTimeoutRunnable)
            handler.removeCallbacks(link.scanFallbackRunnable)
            val heard = CoreBle.Heard(addr, name.takeIf { it != "unknown" }, result.rssi)
            handler.post { if (this === link.activeScan) noteHeardStrap(device, heard, safeName) }
            return
        }
        log("Discovered $safeName (rssi ${result.rssi}) — connecting")
        handler.removeCallbacks(link.scanTimeoutRunnable)
        handler.removeCallbacks(link.scanFallbackRunnable)
        persistSelectedModel(link.selectedModel)
        projection._state.update { it.copy(statusNote = "Found $name, connecting…") }
        stopScan()
        connectToDevice(device, alreadyAuthorised = true)
    }

    override fun onScanFailed(errorCode: Int) {
        if (this !== link.activeScan) return
        link.scanning = false
        stopScan()
        handler.removeCallbacks(link.scanTimeoutRunnable)
        val failureLine = "Scan failed: ${scanFailureLabel(errorCode)}"
        projection._state.update { it.copy(scanning = false, statusNote = failureLine) }
        log(failureLine)
    }
}
