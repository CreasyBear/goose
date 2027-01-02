package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.content.Context
import android.os.Looper
import com.noop.analytics.ConnectionReadout
import com.noop.analytics.ConnectionTrace
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.gatt.GattQueue
import com.noop.ble.link.LinkInput
import com.noop.ble.offload.AckDisposition
import com.noop.core.StrapActiveSelection
import com.noop.core.StrapNativeSession
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Whoop5Variant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Owns GATT connection lifecycle: handle open/close, service discovery kicks, connect handshake,
 * disconnect teardown, and target admission fencing.
 */
internal fun WhoopClientAssembly.disconnect() {
    StrapResume.ownerAction(context, stopped = true)
    disconnectSelectedLink()
}

internal fun WhoopClientAssembly.disconnectSelectedLink() {
    val request = synchronized(target.whoopTargetLock) {
        noteLocalTeardown("userDisconnect")
        invalidateSerialLink()
        DisconnectRequest(link.gatt, target.activeDirectAttachLookupToken).also { link.requestedDisconnect = it }
    }
    if (dispatchGattCallback { disconnectOnGattHandler(request) }) return
    disconnectOnGattHandler(request)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.disconnectOnGattHandler(request: DisconnectRequest) {
    if (link.gatt != null && link.gatt !== request.gatt) return
    history.capturePriority.clear()
    link.intentionalDisconnect = true
    if (history.backfilling) {
        sendBestEffortAbortHistorical("disconnect")
        history.sync.linkEnded()
        exitBackfilling("disconnect")
    } else {
        bumpOffloadGeneration()
        completePendingPostAttemptRange(rangeAfter = null, allowAutoContinue = false)
    }
    handler.removeCallbacks(link.scanTimeoutRunnable)
    cancelPendingReconnect()
    stopScan()
    disarmWriteGate()
    if (!linkController.snapshot.isDown) linkEvent(LinkInput.Disconnected("intentional"))
    history.postBondLoop.reset()
    link.bondGiveUp.reset()
    linkController.resetBondWatchdog()
    history.establishTimeout.reset()
    if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
    projection._state.update { it.copy(scanning = false, statusNote = null, reconnectGuide = null) }
    val wasConnected = projection._state.value.connected
    try {
        link.gatt?.disconnect()
    } catch (t: Throwable) {
        log("gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down directly")
        teardownAfterGattFailure()
        return
    }
    if (!wasConnected && link.gatt != null) {
        teardownAfterGattFailure()
    }
}

internal fun WhoopClientAssembly.onBluetoothRadioOff() {
    synchronized(target.whoopTargetLock) {
        link.closingGatt = link.gatt
        invalidateSerialLink()
    }
    handler.post {
        handler.removeCallbacks(link.scanTimeoutRunnable)
        cancelPendingReconnect()
        runCatching { stopScan() }
        disarmWriteGate()
        if (!linkController.snapshot.isDown) linkEvent(LinkInput.Disconnected("bluetooth-off"))
        link.intentionalDisconnect = true
        if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
        if (link.gatt != null || projection._state.value.connected) {
            log("Bluetooth radio turned off — tearing down the orphaned link (#314)")
            runCatching { link.gatt?.disconnect() }
            teardownAfterGattFailure()
        } else {
            log("Bluetooth radio off — cleared pending scan/reconnect")
        }
        projection._state.update {
            it.copy(
                connected = false, scanning = false, streamingLiveHR = false,
                statusNote = "Bluetooth is off.",
            )
        }
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.closeReleased(handle: BluetoothGatt) {
    if (link.releasedHandles.remove(handle)) runCatching { handle.close() }
}

/** Ends the link now, without waiting for Android's word on it, which may never come. */
@SuppressLint("MissingPermission")
private fun WhoopClientAssembly.dropLink() {
    val released = link.gatt ?: return
    val waitForCallback = projection._state.value.connected
    link.releasedHandles += released
    teardownAfterGattFailure()
    val requested = runCatching { released.disconnect() }.isSuccess
    if (waitForCallback && requested) handler.postDelayed({ closeReleased(released) }, 3_000L)
    else closeReleased(released)
}

/** How long the end of a link may take before the strap is not taken out of the list after all. */
private const val LET_GO_WAIT_MS = 5_000L

/**
 * The user takes the strap of [id] out of the list. What it still sends would belong to no entry, so its link ends first, and this returns
 * once nothing of it comes in any more. Goose does not come back to it by itself either: not as the last strap, and not as the one that
 * worked when the chosen one does not ([readoptWorkingStrap]). True when it was on the link. The chosen strap stays chosen.
 *
 * The user's yes to alarms on it goes too: paired again, it is asked about again.
 */
internal suspend fun WhoopClientAssembly.letGoOf(id: String, address: String?): Boolean {
    val isEnded = CompletableDeferred<Boolean>()
    var gone: String? = null
    handler.post {
        val onLink = link.lastDeviceAddress.takeIf { link.gatt != null }
        val isOnLink = link.gatt != null &&
            (projection.registryLinkOwner == id || (address != null && address.equals(onLink, ignoreCase = true)))
        if (isOnLink) {
            noteLocalTeardown("letGoOf")
            cancelPendingReconnect()
            dropLink()
            log("The strap on the link was taken out of the list, so its link ended")
        }
        val its = address ?: onLink?.takeIf { isOnLink }
        if (its != null) {
            if (its.equals(link.lastBondedAddress, ignoreCase = true)) link.lastBondedAddress = null
            if (its.equals(link.lastDeviceAddress, ignoreCase = true)) link.lastDevice = null
            if (its.equals(NoopPrefs.lastDevice(context)?.first, ignoreCase = true)) NoopPrefs.clearLastDevice(context)
            NoopPrefs.setHelloSuppressed(context, its, false)
        }
        gone = its
        isEnded.complete(isOnLink)
    }
    val wasOnLink = checkNotNull(withTimeoutOrNull(LET_GO_WAIT_MS) { isEnded.await() }) { "The strap could not be disconnected" }
    // A block of its history that came before the end can still be on its way to the store.
    if (wasOnLink) withTimeoutOrNull(LET_GO_WAIT_MS) { livePersistence.lastBackfillDrainJob?.join() }
    gone?.let { strapAlarmForgotten(it) }
    return wasOnLink
}

internal fun WhoopClientAssembly.releaseStrap() {
    val request = synchronized(target.whoopTargetLock) {
        noteLocalTeardown("releaseStrap")
        history.capturePriority.clear()
        DisconnectRequest(link.gatt, target.activeDirectAttachLookupToken, releaseGeneration = target.connectAttemptGeneration)
            .also { link.requestedDisconnect = it }
    }
    link.gattTreeDumpedFor = null
    handler.post {
        if (target.connectAttemptGeneration != request.releaseGeneration || (link.gatt != null && link.gatt !== request.gatt)) return@post
        cancelPendingReconnect()
        history.capturePriority.clear()
        val releasedAddress = link.lastDeviceAddress
        link.intentionalDisconnect = true
        handler.removeCallbacks(link.scanTimeoutRunnable)
        handler.removeCallbacks(link.scanFallbackRunnable)
        stopScan()
        target.preferredAddress = null
        link.lastDevice = null
        link.pinnedBondRefusals = 0
        link.bondRefusalStreak = 0
        link.bondGiveUp.reset()
        runCatching { NoopPrefs.setHelloSuppressed(context, releasedAddress, false) }
        link.explicitBondGiveUpLogged = false
        history.establishTimeout.reset()
        if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
        NoopPrefs.clearLastDevice(context)
        dropLink()
        projection.endHeart()
        projection._state.update { releasedLiveState(it) }
        log("Device removed — released the strap: stopped auto-reconnect, dropped the link, cleared " +
            "targeting. Put it in pairing mode (blue LEDs) to re-pair if you want it back. (#520)")
    }
}

internal fun WhoopClientAssembly.setActiveDeviceId(id: String) = setActiveDeviceId(id, StrapNativeSession.activeSelection)

internal fun WhoopClientAssembly.setActiveDeviceId(id: String, selection: StrapActiveSelection) {
    if (id.isEmpty()) return
    val changed = synchronized(target.whoopTargetLock) {
        var changedId = false
        val applied = StrapNativeSession.attributeSource(id, selection) {
            changedId = deviceId != id
            if (target.whoopTarget.id != id) target.whoopTarget = WhoopTarget(null, target.whoopTarget.address)
            publishSampleIds(id)
        }
        if (!applied) return
        changedId
    }
    sampleSourceSelected(changed)
}

internal fun WhoopClientAssembly.commitActiveSelection(id: String, isWhoop: Boolean?) {
    synchronized(target.whoopTargetLock) {
        val repoint = isWhoop ?: (target.whoopTarget.id == id)
        StrapNativeSession.followActive(id) {
            if (repoint) publishCommittedSampleIds(id)
            else projection.operationalSelection.value = StrapNativeSession.activeSelection to false
        }
    }
}

internal fun WhoopClientAssembly.publishCommittedSampleIds(id: String) {
    val changed = deviceId != id
    publishSampleIds(id)
    val epoch = StrapNativeSession.activeSelection
    projection.operationalSelection.value = epoch to capture.activeDeviceIsWhoop
    handler.post { if (deviceId == id && StrapNativeSession.activeSelection === epoch) applySampleSelection(id, changed) }
}

internal fun WhoopClientAssembly.revokeGattAdmission() {
    deviceCommands.revokedGatt = link.gatt
    handler.removeCallbacks(link.closeRevokedLink)
    handler.postDelayed(link.closeRevokedLink, 3_000L)
    link.gattOps = null
    operations.reset()
    cancelLinkRunnables()
    invalidatePendingRetryTimer()
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
    cancelBondWatchdog()
}

internal fun WhoopClientAssembly.cancelLinkRunnables() {
    deviceCommands.linkScopedRunnables.forEach(handler::removeCallbacks)
    deviceCommands.linkScopedRunnables.clear()
}

internal fun WhoopClientAssembly.runOnThisLink(delayMs: Long, action: (BluetoothGatt) -> Unit) {
    val scheduledOn = link.gatt ?: return
    val generation = history.connectGeneration
    val runnable = object : Runnable {
        override fun run() {
            deviceCommands.linkScopedRunnables.remove(this)
            if (isCurrentLink(scheduledOn, generation)) action(scheduledOn)
        }
    }
    deviceCommands.linkScopedRunnables.add(runnable)
    handler.postDelayed(runnable, delayMs)
}

internal fun WhoopClientAssembly.isCurrentLink(g: BluetoothGatt, generation: Int): Boolean =
    link.gatt === g && deviceCommands.revokedGatt !== g && history.connectGeneration == generation

internal fun WhoopClientAssembly.isStaleGatt(g: BluetoothGatt, what: String): Boolean {
    if (g === link.gatt && g !== deviceCommands.revokedGatt) return false
    if (link.staleGattLogged !== g) {
        link.staleGattLogged = g
        log("GATT: ignoring $what from a link that has already ended")
    }
    return true
}

internal inline fun WhoopClientAssembly.dispatchGattCallback(crossinline action: () -> Unit): Boolean {
    if (Looper.myLooper() == handler.looper) return false
    handler.post { action() }
    return true
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.kickServiceDiscovery(g: BluetoothGatt, expectedGeneration: Int, reason: String) {
    val ops = link.gattOps
    if (!serviceDiscoveryAttemptAllowed(
            expectedGeneration = expectedGeneration,
            currentGeneration = history.connectGeneration,
            isCurrentGatt = link.gatt === g,
            connected = projection._state.value.connected,
            hasGattOps = ops != null,
        )
    ) return
    if (operations.defer(GattOpKind.DISCOVERY) { kickServiceDiscovery(g, expectedGeneration, reason) }) return
    if (!link.serviceDiscoveryKicked.compareAndSet(false, true)) return
    log("Discovering services ($reason)")
    armBondWatchdog()
    if (!operations.submit(g, expectedGeneration, GattOpKind.DISCOVERY, null, GattQueue.TIMEOUT_MS) {
            safeGatt("discoverServices") { ops!!.discoverServicesCompat() }
        } && isCurrentLink(g, expectedGeneration)) retryDiscovery(g)
}

internal fun WhoopClientAssembly.retryDiscovery(g: BluetoothGatt) {
    if (link.discoveryRetried) {
        retireFailedSetup("service discovery failure")
        return
    }
    link.discoveryRetried = true
    link.serviceDiscoveryKicked.set(false)
    scheduleServiceDiscovery(g, history.connectGeneration, "discovery retry")
}

internal fun WhoopClientAssembly.scheduleServiceDiscovery(g: BluetoothGatt, expectedGeneration: Int, reason: String) {
    link.serviceDiscoveryRunnable?.let { handler.removeCallbacks(it) }
    val runnable = Runnable {
        link.serviceDiscoveryRunnable = null
        kickServiceDiscovery(g, expectedGeneration, reason)
    }
    link.serviceDiscoveryRunnable = runnable
    handler.postDelayed(runnable, DISCOVERY_RETRY_DELAY_MS)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectToDevice(
    device: BluetoothDevice,
    autoConnect: Boolean = false,
    alreadyAuthorised: Boolean = false,
) {
    if (disposed) return
    val expected = target.whoopTarget
    if (dispatchGattCallback { openGatt(device, autoConnect, alreadyAuthorised, expected) }) return
    openGatt(device, autoConnect, alreadyAuthorised, expected)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.openGatt(
    device: BluetoothDevice,
    autoConnect: Boolean,
    alreadyAuthorised: Boolean,
    expected: WhoopTarget,
    lookupToken: Long? = null,
): Boolean {
    if (!alreadyAuthorised && (commands.handshakeRecoveryAttempts >= 3 || StrapResume.ownerStopped(context) ||
            !whoopConnectAllowed("connect-to-device"))) return false
    val opening = synchronized(target.whoopTargetLock) {
        if (!mayOpen(expected, lookupToken)) return false
        target.connectAttemptGeneration++
        expected.copy(link = null).also { target.whoopTarget = it }
    }
    closeSupersededDiagnosticLink()
    reset()
    if (!linkConnecting(autoConnect)) return false
    link.lastDevice = device
    try { link.gatt?.close() } catch (t: Throwable) { log("prior gatt.close() threw ${t.javaClass.simpleName} (ignored)") }
    link.gatt = null
    link.gattOps = null
    capture.cmdCharacteristic = null
    history.connectAttemptStartedAtMs = diagnostics.diagnosticElapsedClock()
    val opened = synchronized(target.whoopTargetLock) {
        if (!mayOpen(opening, lookupToken)) return@synchronized null
        val g = link.platformGatt(device, autoConnect) ?: return@synchronized null
        link.gatt = g
        link.closingGatt = null
        link.requestedDisconnect = null
        val address = g.device.address
        if (expected.id != null && !address.isNullOrBlank() &&
            (address.equals(expected.address, ignoreCase = true) ||
                (expected.address == null && expected.id.equals("whoop-$address", ignoreCase = true)))
        ) {
            target.whoopTarget = opening.copy(link = BoundLinkOrigin(g, WhoopBleClient.SerialOrigin(expected.id, address)))
        }
        g
    } ?: run {
        linkEvent(LinkInput.Disconnected("open-failed"))
        return false
    }
    deviceCommands.revokedGatt = null
    operations.selectOwner(expected.id, device.address)
    link.gattOps = gattOpsFactory(opened)
    return true
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectPlatformGatt(device: BluetoothDevice, autoConnect: Boolean): BluetoothGatt? =
    device.connectGatt(
        context, autoConnect, decoder.gattCallback, BluetoothDevice.TRANSPORT_LE,
        BluetoothDevice.PHY_LE_1M_MASK, operations.callbackHandler,
    )

internal fun WhoopClientAssembly.runConnectHandshake() {
    send(CommandNumber.GET_HELLO_HARVARD)
    when (link.connectedFamily) {
        DeviceFamily.WHOOP4 -> send(CommandNumber.REPORT_VERSION_INFO)
        DeviceFamily.WHOOP5 -> send(CommandNumber.GET_HELLO)
    }
    readStrapClock()
    send(CommandNumber.SEND_R10_R11_REALTIME, byteArrayOf(0))
    send(CommandNumber.GET_DATA_RANGE)
    log("Connect handshake sent (hello/get-clock/stop-raw/get-range)")
    history.backfillStarted = true
    runOnThisLink(INITIAL_BACKFILL_DELAY_MS) { requestSync(BackfillTrigger.CONNECT) }
    startBackfillTimer()
    startKeepAlive()
    sendWaitingWishes()
    val realtimeWantNow = livePersistence.screenWantsRealtime || continuousCaptureWantsNow()
    livePersistence.wantsRealtime = realtimeWantNow
    if (realtimeWantNow && !livePersistence.realtimeArmed) {
        livePersistence.realtimeArmed = true
        decoder.realtimeArmedThisLink = true
        send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
    }
}

internal fun WhoopClientAssembly.safeGatt(reason: String, replacingClosedLink: Boolean = false, block: () -> Boolean): Boolean =
    try {
        block()
    } catch (t: Throwable) {
        if (shouldTeardownOnGattThrow(t)) {
            log("GATT op '$reason' failed (${t.javaClass.simpleName}); tearing down link")
            noteLocalTeardown("gattThrow:$reason")
            if (!replacingClosedLink || link.gatt != null) teardownAfterGattFailure()
        }
        false
    }

internal fun WhoopClientAssembly.teardownAfterGattFailure() {
    invalidatePendingRetryTimer()
    handler.removeCallbacks(commands.drainCccdRetryRunnable)
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    link.intentionalDisconnect = true
    handleDisconnect(BluetoothGatt.GATT_FAILURE)
    link.gattOps = null
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.removeOsBond(device: BluetoothDevice): Boolean = runCatching {
    device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
}.getOrDefault(false)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.handleDisconnect(status: Int) {
    val captureTarget = synchronized(target.whoopTargetLock) {
        val request = link.requestedDisconnect?.takeIf { it.gatt === link.gatt }
        if (request != null) cancelDirectAttachLookup(request.lookupToken) else invalidateSerialLink()
        link.requestedDisconnect = null
        if (request?.releaseGeneration == target.connectAttemptGeneration) null else target.whoopTarget
    }
    handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
    cancelR22EnableBurst()
    clearMgConfigReadBackCache()
    val persistedEcgLifecycle = probes.ecgCaptureStopLatch.onDisconnected(deviceId)
    projection._ecgCaptureLifecycleState.value = persistedEcgLifecycle
    if (persistedEcgLifecycle.mayBeRunning) {
        log("ECG probe: link disconnected while ${persistedEcgLifecycle.wireName} — keeping persisted latch so Stop stays offered on reconnect")
    }
    finalizeDiagnosticLinkSession(status)
    log("link down: ended=" + (if (link.intentionalDisconnect) "intentional" else "status=$status") +
        " " + disconnectStatusLabel(status) + " hadLink=" + (history.linkUpSinceMs != null))
    val helloWasUnacked = link.clientHelloWriteAtMs != null
    link.msSinceClientHello?.let { elapsed ->
        log(clientHelloOutcomeLine(false, null, elapsed, null))
        link.clientHelloWriteAtMs = null
    }
    if (helloWasUnacked && !isInsufficientAuthStatus(status)) {
        noteBondRefusalForPairingHint(status, link.lastDeviceAddress, helloUnacked = true)
    }
    flushFrameTimingSummary()
    history.linkUpSinceMs?.let { since ->
        val rssiAtDrop = history.lastRssiDbm
        val rssiAgeAtDrop = rssiAtDrop?.let { diagnostics.diagnosticElapsedClock() - history.lastRssiAtMs }
        log(ConnectionReadout.linkEpitaph(
            upMillis = diagnostics.diagnosticElapsedClock() - since,
            inboundFrames = decoder.inboundFrames, inboundBytes = decoder.inboundBytes,
            cmdChannelFrames = decoder.cmdChannelFrames, realtimeArmed = decoder.realtimeArmedThisLink,
            rssiDbm = rssiAtDrop, rssiAgeMillis = rssiAgeAtDrop,
            rssiReads = history.rssiReads, rssiWorstDbm = history.rssiWorstDbm, rssiSumDbm = history.rssiSumDbm,
            ended = if (link.intentionalDisconnect) "intentional" else "status=$status",
        ))
        log(ConnectionReadout.linkBankedSummary(
            liveHr = decoder.liveHr.get(), liveRr = decoder.liveRr.get(), offloadChunks = decoder.offloadChunks.get(),
            offloadHr = decoder.offloadHr.get(), offloadRr = decoder.offloadRr.get(),
            offloadGravity = decoder.offloadGravity.get(), offloadResp = decoder.offloadResp.get(),
            offloadSkinTemp = decoder.offloadSkinTemp.get(), offloadSpo2 = decoder.offloadSpo2.get(),
            offloadSteps = decoder.offloadSteps.get(),
        ), com.noop.testcentre.TestDomain.CONNECTION)
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            decoder.rejectTally.summaryLine()?.let { log(it, com.noop.testcentre.TestDomain.CONNECTION) }
        }
    }
    decoder.inboundFrames = 0; decoder.inboundBytes = 0; decoder.cmdChannelFrames = 0
    decoder.consoleLogPacketsThisLink = 0
    history.rssiReads = 0; history.rssiWorstDbm = null; history.rssiSumDbm = 0
    decoder.rejectTally.reset(); decoder.loggedRejectReasons.clear(); decoder.loggedPuffinWrapperRoutings.clear()
    decoder.liveHr.set(0); decoder.liveRr.set(0); decoder.offloadHr.set(0); decoder.offloadRr.set(0)
    decoder.offloadGravity.set(0); decoder.offloadResp.set(0); decoder.offloadSkinTemp.set(0)
    decoder.offloadSpo2.set(0); decoder.offloadSteps.set(0); decoder.offloadChunks.set(0)

    val heldSuffix = heldForLogSuffix()
    history.linkUpSinceMs = null
    history.lastRssiDbm = null
    history.lastRssiAtMs = 0L
    val wasConnected = projection._state.value.connected
    // Only a link that opened and then ended without a session can point at the pairing. One that never opened is a strap out
    // of range, or flat.
    val staleDirectBond = link.bondedDirectAttempt && !link.didBond && wasConnected
    link.bondedDirectAttempt = false

    val bondedAtSnapshot = history.bondedAtMs
    val msSinceBond = bondedAtSnapshot?.let { diagnostics.diagnosticElapsedClock() - it }
    val connTimedOut = status == GATT_CONN_TIMEOUT && !link.intentionalDisconnect
    if (history.postBondLoop.connectionEnded(wasBonded = bondedAtSnapshot != null, msSinceBond = msSinceBond, timedOut = connTimedOut)) {
        log("Bond-loop (#617): ${history.postBondLoop.consecutiveBondTimeouts} bond-then-timeout cycles — surfacing the re-pair guide and pausing auto-reconnect")
        linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
        standingConnectWhilePausedIfDue()
        if (projection._state.value.reconnectGuide == null) {
            projection._state.update {
                it.copy(
                    reconnectGuide = """
                Your strap keeps connecting and then dropping a second later. This is almost always a stale Bluetooth pairing - usually after a WHOOP firmware update, or the official WHOOP app holding the strap. NOOP works fine once it's re-paired:

                1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                2. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                3. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                4. Come back here and tap Connect.
                """.trimIndent(),
                )
            }
        }
    }
    history.bondedAtMs = null

    if (shouldCountNeverBondedSelfDrop(
            wasConnected = wasConnected,
            didBond = link.didBond,
            intentionalDisconnect = link.intentionalDisconnect,
            staleDirectBond = staleDirectBond,
            status = status,
            alreadyPausedForBondLoop = link.autoReconnectPausedForBondLoop,
            helloSuppressed = runCatching {
                NoopPrefs.helloSuppressed(context, link.lastDeviceAddress) &&
                    !helloOverrideActive(
                        PuffinExperiment.from(context).helloDespiteBondRefusal,
                        captureArchive.helloOverrideAttempts,
                    )
            }.getOrDefault(false),
        ) && linkController.recordBondBounce(attributable = true)
    ) {
        log("Strap connects and subscribes but never finishes pairing, then self-drops before the bond watchdog fires (${linkController.bondConsecutiveBounces} cycles) " +
            bondWatchdogContext() + " — pausing auto-reconnect and surfacing the re-pair guide (#982/#971)")
        linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
        standingConnectWhilePausedIfDue()
        if (projection._state.value.reconnectGuide == null) {
            val aclHeldNow = link.lastDeviceAddress?.let { isStrapAclHeld(it) } == true
            val heldLink = heldLinkWithoutTraffic(aclHeldNow, decoder.inboundFrames)
            log(BondRefusalGiveUp.heldLinkDiagLine(aclHeldNow, decoder.inboundFrames, heldLink))
            val guide = BondRefusalGiveUp.reconnectGuideFor(heldLink)
            projection._state.update { it.copy(reconnectGuide = guide) }
        }
    }

    if (!wasConnected && !link.intentionalDisconnect &&
        history.establishTimeout.recordFailedConnect(status == GATT_CONN_ESTABLISH_TIMEOUT)
    ) {
        log("Strap is advertising but not answering connection requests " +
            "(${history.establishTimeout.consecutiveTimeouts} establishment timeouts, status=147) — " +
            "surfacing the charge-kick/radio-restart guidance")
        projection._state.update {
            it.copy(
                statusNote = ESTABLISH_TIMEOUT_HINT_TEXT,
                reconnectGuide = it.reconnectGuide ?: """
            NOOP can see your strap, but it isn't answering connection requests, so every attempt times out. This usually means the strap's Bluetooth has locked up - it's not a pairing problem, so re-pairing won't help. To recover:

            1. Put the strap on its charger for a minute or two, then take it off.
            2. Turn your phone's Bluetooth off and on.
            3. If it still won't connect, restart your phone.
            4. Come back here and tap Connect.

            Your data is safe - the strap keeps recording to its own memory while disconnected.
            """.trimIndent(),
            )
        }
    }

    ioScope.launch { flushAllLive() }

    projection.endHeart()
    projection._state.update {
        it.linkEnded().copy(
            bonded = false, encryptedBond = false, hrLinked = false,
            backfilling = false, syncChunksThisSession = 0, historyPendingSync = false,
            charging = null, strapFirmware = null, historyLayoutVersion = null,
            pagesBehindAtConnect = null, backlogAtConnect = null,
        )
    }
    probes._connectedPeripheralAddress.value = null
    val probeCleanup = BleProbeStateMachine.onDisconnect(probes.probeState).also { cleaned ->
        probes.probeState = cleaned.nextState
        probes.writeArmingGate = WriteArmingGate.disarm()
        probes.queuedRenameArmToken = null
    }
    probes._featureFlagProbe.value = null
    probes._deviceConfigProbe.value = null
    if (probeCleanup.abandonedProbe is ActiveBleProbe.R22Disable) {
        val report = probeCleanup.abandonedProbe.report
        report.noteAbandoned("the strap disconnected mid-run")
        publishR22DisableReport(report)
    }
    if (probes.ecgGateReport != null) {
        probes.ecgGateReport?.noteReadBackTimeout((sharing.ecgGateReadBackTimeoutMs / 1000).toInt())
        finishEcgGateWrite()
    }
    if (sharing.broadcastHrGateReport != null) {
        sharing.broadcastHrGateReport?.noteReadBackTimeout((sharing.ecgGateReadBackTimeoutMs / 1000).toInt())
        finishBroadcastHrWrite()
    }
    probes._whoop5Variant.value = Whoop5Variant.UNKNOWN
    onUnbondedProbeDisconnected(status)
    if (!linkController.snapshot.isDown) {
        linkEvent(LinkInput.Disconnected(if (link.intentionalDisconnect) "intentional" else "status=$status"))
    }
    reset()

    val captureDevice = if (captureTarget != null && history.capturePriority.disconnected(link.gatt)) link.gatt?.device else null
    try { link.gatt?.takeUnless { it in link.releasedHandles }?.close() } catch (t: Throwable) {
        log("gatt.close() threw ${t.javaClass.simpleName} during teardown (ignored)")
    }
    link.gatt = null
    link.closingGatt = null
    link.gattOps = null
    capture.cmdCharacteristic = null

    if (captureTarget != null && captureDevice != null) {
        if (!link.autoReconnectPausedForBondLoop && history.capturePriority.reserved.value) {
            if (safeGatt("open replacement link", replacingClosedLink = true) { openGatt(captureDevice, false, true, captureTarget) }) {
                link.intentionalDisconnect = false
                flushStrapLogArchiveNow()
                return
            }
            if (history.capturePriority.reserved.value) link.intentionalDisconnect = false
        }
        history.capturePriority.clear()
    }
    handleReconnectAfterDisconnect(status, wasConnected, staleDirectBond, heldSuffix)
    flushStrapLogArchiveNow()
}

internal fun WhoopClientAssembly.shutdown() {
    disposed = true
    invalidateSerialLink()
    if (dispatchGattCallback { performActorShutdown() }) return
    performActorShutdown()
}

internal fun WhoopClientAssembly.shutdownAndAwaitActorTeardown(timeoutMs: Long = 2_000L): Boolean {
    disposed = true
    invalidateSerialLink()
    if (Looper.myLooper() == handler.looper) {
        performActorShutdown()
        return true
    }
    val done = CountDownLatch(1)
    val posted = handler.post {
        try { performActorShutdown() } finally { done.countDown() }
    }
    if (!posted) return false
    return runCatching { done.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
}

@SuppressLint("MissingPermission")
private fun WhoopClientAssembly.performActorShutdown() {
    disposed = true
    runCatching {
        context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(commands.experimentPrefListener)
        NoopPrefs.of(context).unregisterOnSharedPreferenceChangeListener(commands.noopPrefListener)
    }
    scanOwner.cancel()
    runCatching { stopScan() }
    handler.removeCallbacks(link.scanTimeoutRunnable)
    handler.removeCallbacks(link.scanFallbackRunnable)
    handler.removeCallbacks(target.strapListenRunnable)
    cancelPendingReconnect()
    cancelLinkRunnables()
    invalidatePendingRetryTimer()
    cancelR22EnableBurst()
    disarmWriteGate()
    cancelBondWatchdog()
    stopBackfillTimer()
    stopKeepAlive()
    cancelPeekEndQuiet()
    handler.removeCallbacks(livePersistence.backfillTimeoutRunnable)
    handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    handler.removeCallbacks(commands.drainCccdRetryRunnable)
    handler.removeCallbacks(capture.captureReplacementTimeout)
    handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
    handler.removeCallbacks(link.closeRevokedLink)
    handler.removeCallbacks(strapLog.logRevisionBumpRunnable)
    operations.reset()
    if (history.backfilling) {
        sendBestEffortAbortHistorical("shutdown")
        history.sync.linkEnded()
        exitBackfilling("shutdown")
    } else {
        bumpOffloadGeneration()
        completePendingPostAttemptRange(rangeAfter = null, allowAutoContinue = false)
    }
    commands.pendingRetry?.let {
        it.ackResult?.complete(AckDisposition.REFUSED_STALE_ATTEMPT)
        onPendingWriteDropped(it, "shutdown")
    }
    commands.pendingRetry = null
    while (true) {
        val queued = commands.writeQueue.poll() ?: break
        queued.ackResult?.complete(AckDisposition.REFUSED_STALE_ATTEMPT)
        onPendingWriteDropped(queued, "shutdown")
    }
    commands.cccdQueue.clear()
    commands.writeInFlight = false
    commands.cccdInFlight = false
    commands.cccdInFlightChar = null
    link.gatt?.let { active -> runCatching { active.disconnect() }; runCatching { active.close() } }
    link.gatt = null
    link.gattOps = null
    capture.cmdCharacteristic = null
    deviceCommands.revokedGatt?.let { revoked -> runCatching { revoked.close() } }
    deviceCommands.revokedGatt = null
    val released = link.releasedHandles.toList()
    link.releasedHandles.clear()
    for (handle in released) runCatching { handle.close() }
    ioScope.cancel()
    if (history.defaultHistoryOffloadLedgerLazy.isInitialized()) {
        runCatching { history.defaultHistoryOffloadLedgerLazy.value.close() }
    }
    runCatching {
        diagnostics.diagnosticWriter.shutdown()
        diagnostics.diagnosticWriter.awaitTermination(2, TimeUnit.SECONDS)
    }
    flushStrapLogArchiveNow()
}
