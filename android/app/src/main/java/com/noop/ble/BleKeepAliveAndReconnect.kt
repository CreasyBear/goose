package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.os.Looper
import com.noop.analytics.ConnectionTrace
import com.noop.ble.companion.CompanionBackends
import com.noop.ble.link.LinkCccdRecovery
import com.noop.ble.link.LinkInput
import com.noop.ble.link.LinkReconnectBond
import com.noop.ble.link.LinkReconnectDecision
import com.noop.core.StrapNativeSession
import com.noop.prefs.NoopPrefs
import com.noop.prefs.NotifPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Whoop5Ecg
import com.noop.protocol.Whoop5RawImu
import kotlinx.coroutines.flow.update

/**
 * Coordinates keep-alive liveness ticks, realtime HR stream reconciliation, companion presence
 * wakes, reconnect backoff scheduling, and raw-IMU fail-safes.
 */
internal fun WhoopClientAssembly.stopUnexpectedRealtimeImu(frame: ByteArray, replayedOffload: Boolean) {
    if (link.connectedFamily != DeviceFamily.WHOOP5 || replayedOffload || !Whoop5RawImu.hasShape(frame)) return
    val type = frame[8].toInt() and 0xFF
    if (type != 43 && type != 51) return
    if (capture.imuSession.pendingOwner != deviceId) return
    if (Whoop5Ecg.r17FromFrame(frame) != null) return
    val now = diagnostics.diagnosticElapsedClock()
    if (now - capture.unexpectedImuStopAtMs < 30_000L) return
    capture.unexpectedImuStopAtMs = now
    replayPendingImuStopIfReady()
    log("Raw IMU fail-safe: checked authenticated pending Stop")
}

internal fun WhoopClientAssembly.captureReceiptOwner() = StrapNativeSession.captureReceiptOwner { linkedStrapId() }

internal fun WhoopClientAssembly.onCompanionAppeared(
    address: String,
    model: WhoopModel,
    stillAllowed: () -> Boolean,
    onAttemptStarted: () -> Unit = {},
) {
    if (projection._state.value.connected) return
    handler.post {
        if (StrapResume.ownerStopped(context) || !whoopConnectAllowed("companion-presence")) return@post
        if (link.gatt != null || projection._state.value.connected || projection._state.value.scanning) return@post
        if (link.intentionalDisconnect || link.autoReconnectPausedForBondLoop) return@post
        val targetAddr = CompanionBackends.normalizedAddress(address) ?: return@post
        val pin = target.preferredAddress
        if (pin != null && !targetAddr.equals(pin, ignoreCase = true)) return@post
        if (!stillAllowed() || !CompanionBackends.isBonded(context, targetAddr)) return@post
        runCatching { reconnectToAddress(targetAddr, model) }.onFailure {
            log("Companion: reconnect failed")
        }
        if (link.gatt != null) {
            log("Companion: appeared — reconnecting")
            onAttemptStarted()
        }
    }
}

internal fun WhoopClientAssembly.salvageProbeIfBondLoopPaused() {
    handler.post {
        if (link.intentionalDisconnect || link.gatt != null || link.scanning || !link.autoReconnectPausedForBondLoop) return@post
        if (!linkEvent(LinkInput.Probe(diagnostics.diagnosticElapsedClock(), standing = false))) return@post
        log("Bond-loop pause: one salvage probe (the strap may have been freed since the give-up) - the give-up stays latched")
        link.intentionalDisconnect = false
        val dev = link.lastDevice
        if (dev != null && isPreferred(dev)) connectToDevice(dev, autoConnect = true)
        else connectFromSystem(link.selectedModel)
    }
}

internal fun WhoopClientAssembly.standingConnectWhilePausedIfDue() {
    handler.post {
        if (link.intentionalDisconnect || link.gatt != null || link.scanning || !link.autoReconnectPausedForBondLoop) return@post
        val dev = link.lastDevice ?: return@post
        if (commands.handshakeRecoveryAttempts >= 3 || !isPreferred(dev) || !linkEvent(LinkInput.Probe(diagnostics.diagnosticElapsedClock(), standing = true))) return@post
        log("Bond-loop pause: parking a standing connect so the strap is claimed the moment it is reachable (#1539) - the give-up stays latched")
        link.intentionalDisconnect = false
        connectToDevice(dev, autoConnect = true)
    }
}

internal fun WhoopClientAssembly.noteLocalTeardown(origin: String) {
    link.closingGatt = link.gatt
    invalidateSerialLink()
    link.lastLocalTeardown = origin
}

internal fun WhoopClientAssembly.decideReconnect(
    status: Int,
    bond: LinkReconnectBond,
    aclHeld: Boolean = false,
): LinkReconnectDecision {
    val silenceMs = if (livePersistence.lastDataAtMs == 0L) 0L else (diagnostics.diagnosticElapsedClock() - livePersistence.lastDataAtMs).coerceAtLeast(0L)
    val d = linkController.decideReconnect(status, bond, silenceMs, link.failedReconnectAttempts, aclHeld)
    if (d.countsAttempt) link.failedReconnectAttempts++
    return d
}

internal fun WhoopClientAssembly.resetReconnectBackoff() {
    link.failedReconnectAttempts = 0
    link.lastDisconnectWasAclHeld = false
}

internal fun WhoopClientAssembly.scheduleReconnect(delayMs: Long, action: () -> Unit) {
    cancelPendingReconnect()
    val r = Runnable {
        link.pendingReconnectRunnable = null
        if (link.intentionalDisconnect || link.autoReconnectPausedForBondLoop) return@Runnable
        if (link.gatt != null || projection._state.value.connected) return@Runnable
        action()
    }
    link.pendingReconnectRunnable = r
    handler.postDelayed(r, delayMs)
}

internal fun WhoopClientAssembly.cancelPendingReconnect() {
    link.pendingReconnectRunnable?.let { handler.removeCallbacks(it) }
    link.pendingReconnectRunnable = null
    link.passiveReconnectSinceMs = null
}

internal fun WhoopClientAssembly.runIfConnectionSurvives(delayMs: Long, action: () -> Unit) {
    val gen = history.connectGeneration
    handler.postDelayed({
        if (projection._state.value.connected && history.connectGeneration == gen) action()
    }, delayMs)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.handleReconnectAfterDisconnect(
    status: Int,
    wasConnected: Boolean,
    staleDirectBond: Boolean,
    heldSuffix: String,
) {
    if (link.autoReconnectPausedForBondLoop) {
        log("Disconnected ${disconnectStatusLabel(status)}; auto-reconnect paused (strap keeps refusing to pair; tap Connect once it's free)")
        standingConnectWhilePausedIfDue()
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            log("connect down (uptime ends)", com.noop.testcentre.TestDomain.CONNECTION)
            log("reconnect paused=bondLoop (strap refusing bond)", com.noop.testcentre.TestDomain.CONNECTION)
        }
        return
    }
    if (link.intentionalDisconnect) {
        log("Disconnected (intentional)")
        history.connReconnectCount = 0
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            log("connect down (intentional)", com.noop.testcentre.TestDomain.CONNECTION)
        }
        return
    }
    if (wasConnected) history.connReconnectCount += 1
    if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
        val reason = connectionDownReason(status, link.lastLocalTeardown)
        if (wasConnected) {
            val heldMs = if (link.connectedAtMs > 0L) diagnostics.diagnosticElapsedClock() - link.connectedAtMs else -1L
            log("connect down (uptime ends${ConnectionTrace.sessionHeldSuffix(heldMs)})", com.noop.testcentre.TestDomain.CONNECTION)
            log("reconnect n=${history.connReconnectCount} reason=$reason", com.noop.testcentre.TestDomain.CONNECTION)
        } else {
            log("reconnect n=${history.connReconnectCount} failedConnect reason=$reason", com.noop.testcentre.TestDomain.CONNECTION)
        }
    }
    if (staleDirectBond) {
        link.staleDirectFailures++
        val staleDevice = link.lastDevice
        if (staleDevice != null && shouldRemoveStaleBond(
                optedIn = puffinExperiment.clearStaleBond,
                isWhoop5 = link.connectedFamily == DeviceFamily.WHOOP5,
                osBonded = runCatching { staleDevice.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED }.getOrDefault(false),
                consecutiveStaleFailures = link.staleDirectFailures,
                alreadyRemovedThisRun = link.staleBondRemoved,
            )
        ) {
            link.staleBondRemoved = true
            log(staleBondRemovalLine(link.staleDirectFailures, removeOsBond(staleDevice)))
        }
        log("Disconnected ${disconnectStatusLabel(status)} before the bonded fast-path reached a session — stale OS bond (attempt ${link.staleDirectFailures}); falling back to a scan")
        link.lastDevice = null
        if (link.staleDirectFailures >= 2) {
            projection._state.update {
                it.copy(
                    reconnectGuide = """
                    Your strap connects and drops again before pairing is done. It may be too far away, or it may have lost its pairing with this phone, for example after a WHOOP firmware update.

                    1. Hold the strap next to the phone and tap Connect.
                    2. If it drops again, quit the official WHOOP app (or turn off Bluetooth on that phone).
                    3. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                    4. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                    5. Come back here and tap Connect.
                    """.trimIndent(),
                )
            }
        }
        scheduleReconnect(decideReconnect(status, LinkReconnectBond.STALE).delayMs) { connectFromSystem(link.selectedModel) }
        return
    }
    val dev = link.lastDevice
    if (dev != null && isPreferred(dev)) {
        val aclHeld = isStrapAclHeld(dev.address)
        link.lastDisconnectWasAclHeld = aclHeld
        val decision = decideReconnect(status, LinkReconnectBond.KNOWN, aclHeld)
        val directDelay = decision.delayMs
        val passiveReconnect = decision.passive
        log("Disconnected ${disconnectStatusLabel(status)}; reconnecting ${if (passiveReconnect) "passively" else "directly"} in ${directDelay / 1000}s (attempt ${link.failedReconnectAttempts}$heldSuffix${if (aclHeld) ", ACL-held" else ""})")
        scheduleReconnect(directDelay) { connectToDevice(dev, autoConnect = passiveReconnect) }
        if (passiveReconnect) link.passiveReconnectSinceMs = diagnostics.diagnosticElapsedClock()
    } else {
        link.lastDisconnectWasAclHeld = false
        val rescanDelay = decideReconnect(status, LinkReconnectBond.UNKNOWN).delayMs
        log("Disconnected ${disconnectStatusLabel(status)}; rescanning in ${rescanDelay / 1000}s (attempt ${link.failedReconnectAttempts}$heldSuffix)")
        scheduleReconnect(rescanDelay) { connectFromSystem(link.selectedModel) }
    }
}

internal fun WhoopClientAssembly.noteLiveHr() {
    livePersistence.hrCccdRecovered = false
    livePersistence.lastLiveHrAtMs = diagnostics.diagnosticElapsedClock()
    livePersistence.realtimeReArmedSinceHr = false
}

internal fun WhoopClientAssembly.liveLinkStallFuseMs(): Long =
    if (link.connectedFamily == DeviceFamily.WHOOP5) KEEPALIVE_STALL_5MG_EMPTY_MS else KEEPALIVE_STALL_MS

internal fun WhoopClientAssembly.startKeepAlive() {
    handler.removeCallbacks(livePersistence.keepAliveRunnable)
    livePersistence.keepAliveTick = 0
    livePersistence.lastDataAtMs = diagnostics.diagnosticElapsedClock()
    livePersistence.lastLiveHrAtMs = diagnostics.diagnosticElapsedClock()
    livePersistence.realtimeReArmedSinceHr = false
    handler.postDelayed(livePersistence.keepAliveRunnable, KEEPALIVE_INTERVAL_MS)
}

internal fun WhoopClientAssembly.stopKeepAlive() {
    handler.removeCallbacks(livePersistence.keepAliveRunnable)
}

internal fun WhoopClientAssembly.missingPuffinChannel(): Boolean {
    val service = link.gatt?.getService(WHOOP5_SERVICE) ?: return false
    return WHOOP5_NOTIFY_CHARS.any { it !in commands.confirmedNotifyChars && service.getCharacteristic(it) != null }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.keepAliveFire() {
    val s = projection._state.value
    if (!s.connected || !s.linkEstablished) return
    if (link.connectedFamily == DeviceFamily.WHOOP5 && link.didBond && !history.backfilling &&
        (!link.connectHandshakeDone || missingPuffinChannel())
    ) {
        when (linkController.cccdRecovery(commands.handshakeRecoveryAttempts)) {
            LinkCccdRecovery.REDRAIN -> {
                commands.handshakeRecoveryAttempts++
                log("WHOOP 5/MG: retrying missing notify channels (${commands.confirmedNotifyChars.size} confirmed)")
                link.gatt?.let { g ->
                    g.getService(WHOOP5_SERVICE)?.let { svc ->
                        for (u in WHOOP5_NOTIFY_CHARS) svc.getCharacteristic(u)?.let { ch ->
                            if (ch.uuid !in commands.confirmedNotifyChars && commands.cccdInFlightChar !== ch && ch !in commands.cccdQueue) {
                                commands.cccdRetriesByChar.remove(ch.uuid)
                                commands.cccdQueue.add(ch)
                            }
                        }
                    }
                    drainCccdQueue(g)
                }
            }
            LinkCccdRecovery.BOUNCE -> {
                commands.handshakeRecoveryAttempts++
                log("WHOOP 5/MG: notify subscriptions remain incomplete after retry; rebuilding the link")
                noteLocalTeardown("handshakeNeverCompleted")
                link.intentionalDisconnect = false
                handleDisconnect(BluetoothGatt.GATT_FAILURE)
                return
            }
            LinkCccdRecovery.GIVE_UP -> {
                if (commands.handshakeRecoveryAttempts == 2) {
                    commands.handshakeRecoveryAttempts++
                    log("WHOOP 5/MG: notify recovery exhausted; leaving the current link and live HR alone")
                }
            }
        }
    }
    val silentMs = diagnostics.diagnosticElapsedClock() - livePersistence.lastDataAtMs
    if (!history.backfilling) {
        val bounceFuse = liveLinkStallFuseMs()
        if (silentMs > bounceFuse) {
            if (linkController.snapshot.isStreaming) linkEvent(LinkInput.DataStalled)
            log("No data for ${silentMs / 1000}s — bouncing link to resume live stream")
            noteLocalTeardown("keepAliveStall")
            link.intentionalDisconnect = false
            try {
                link.gatt?.disconnect()
            } catch (t: Throwable) {
                log("keep-alive bounce: gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down")
                teardownAfterGattFailure()
            }
        } else {
            if (silentMs > KEEPALIVE_QUIET_MS && !livePersistence.resubscribedSinceData) {
                if (linkController.snapshot.isStreaming) linkEvent(LinkInput.DataStalled)
                livePersistence.resubscribedSinceData = true
                if (link.connectedFamily == DeviceFamily.WHOOP4) enableLiveNotifications()
            }
            val captureWantNow = livePersistence.screenWantsRealtime || continuousCaptureWantsNow()
            if (livePersistence.wantsRealtime != captureWantNow && livePersistence.keepStreamForData && !livePersistence.screenWantsRealtime) {
                log(
                    if (captureWantNow) "Continuous HRV: overnight window opened; arming the realtime stream (#927)"
                    else "Continuous HRV: overnight window closed; realtime stream disarmed until tonight (#927)",
                )
            }
            val wasRealtimeArmed = livePersistence.realtimeArmed
            reconcileRealtime()
            livePersistence.keepAliveTick += 1
            val rssiDiagnosticOrLive = livePersistence.screenWantsRealtime ||
                strapLog.captureLogWriter != null ||
                decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)
            if (rssiPollDue(livePersistence.keepAliveTick, rssiDiagnosticOrLive)) {
                readLinkRssi()
            }
            if (strapLog.captureLogWriter != null) {
                if (livePersistence.keepAliveTick % 2 == 0) phoneBatteryLine()?.let { log(it) }
                flushCaptureLog()
            }
            if (link.connectedFamily == DeviceFamily.WHOOP4) {
                if (livePersistence.wantsRealtime && wasRealtimeArmed) {
                    livePersistence.realtimeArmed = true
                    decoder.realtimeArmedThisLink = true
                    send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
                }
                if (batteryPollDue(livePersistence.keepAliveTick, s.charging == true)) send(CommandNumber.GET_BATTERY_LEVEL)
            } else if (link.connectedFamily == DeviceFamily.WHOOP5) {
                val hrSilentMs = diagnostics.diagnosticElapsedClock() - livePersistence.lastLiveHrAtMs
                if (hrSilentMs > REALTIME_HR_STALL_MS && !livePersistence.hrCccdRecovered) {
                    recoverStandardHrCccd()
                }
                if (s.encryptedBond && wasRealtimeArmed && shouldReArmLapsedRealtime(
                        wantsRealtime = livePersistence.wantsRealtime,
                        realtimeArmed = livePersistence.realtimeArmed,
                        reArmedSinceHr = livePersistence.realtimeReArmedSinceHr,
                        hrSilentMs = hrSilentMs,
                    )
                ) {
                    livePersistence.realtimeReArmedSinceHr = true
                    log("No live HR for ${hrSilentMs / 1000}s while armed — re-arming the 5/MG realtime stream (#1865)")
                    send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
                }
                // 5/MG battery comes only from a 0x2A19 read when pushed BATTERY_LEVEL(3) events aren't arriving.
                if (whoop5BatteryPollDue(
                        tick = livePersistence.keepAliveTick,
                        charging = s.charging == true,
                        nowElapsedMs = diagnostics.diagnosticElapsedClock(),
                        lastBatteryEventAtMs = link.lastBatteryEventAtMs,
                    )
                ) {
                    refreshBattery()
                }
            }
        }
    }
    strapAlarmByClock()
    handler.postDelayed(livePersistence.keepAliveRunnable, KEEPALIVE_INTERVAL_MS)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.recoverStandardHrCccd() {
    val g = link.gatt ?: return
    val hr = g.getService(HEART_RATE_SERVICE)?.getCharacteristic(HEART_RATE_CHAR) ?: return
    if (hr.getDescriptor(CCCD) == null) return
    if (livePersistence.hrCccdRecovered || commands.cccdInFlightChar?.uuid == hr.uuid || commands.cccdQueue.any { it.uuid == hr.uuid }) return
    livePersistence.hrCccdRecovered = true
    commands.cccdQueue.add(hr)
    drainCccdQueue(g)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.enableLiveNotifications() {
    val g = link.gatt ?: return
    g.getService(WHOOP4_SERVICE)?.let { svc ->
        svc.getCharacteristic(CMD_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
        svc.getCharacteristic(EVENT_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
        svc.getCharacteristic(DATA_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
    }
    g.getService(HEART_RATE_SERVICE)?.getCharacteristic(HEART_RATE_CHAR)?.let { commands.cccdQueue.add(it) }
    g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_CHAR)?.let { commands.cccdQueue.add(it) }
    drainCccdQueue(g)
}

internal fun WhoopClientAssembly.startRealtime() {
    livePersistence.screenWantsRealtime = true
    reconcileRealtime()
}

internal fun WhoopClientAssembly.stopRealtime() {
    livePersistence.screenWantsRealtime = false
    reconcileRealtime()
}

internal fun WhoopClientAssembly.setKeepStreamForData(keep: Boolean) {
    livePersistence.keepStreamForData = keep
    reconcileRealtime()
}

internal fun WhoopClientAssembly.continuousCaptureWantsNow(): Boolean {
    if (!livePersistence.keepStreamForData) return false
    if (deviceCommands.pauseCaptureBatteryPct > 0) {
        val (batteryPct, charging) = batteryPctAndCharging()
        if (idleThrottleActive(batteryPct, charging, deviceCommands.pauseCaptureBatteryPct)) return false
    }
    val cal = java.util.Calendar.getInstance()
    val minuteOfDay = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
    return continuousHrvStreamWanted(
        continuousHrv = true,
        overnightOnly = NoopPrefs.continuousHrvOvernight(context),
        minuteOfDay = minuteOfDay,
        startMin = NotifPrefs.getInt(context, NotifPrefs.QUIET_START, 22 * 60),
        endMin = NotifPrefs.getInt(context, NotifPrefs.QUIET_END, 7 * 60),
    )
}

internal fun WhoopClientAssembly.reconcileRealtime() {
    if (Looper.myLooper() != handler.looper) {
        handler.post { reconcileRealtime() }
        return
    }
    val want = livePersistence.screenWantsRealtime || continuousCaptureWantsNow()
    livePersistence.wantsRealtime = want
    if (want == livePersistence.realtimeArmed) return
    if (link.gatt == null || capture.cmdCharacteristic == null) return
    if (link.connectedFamily == DeviceFamily.WHOOP4) {
        if (!link.didBond) return
    } else if (!projection._state.value.encryptedBond) return
    livePersistence.realtimeArmed = want
    if (want) decoder.realtimeArmedThisLink = true
    send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(if (want) 1.toByte() else 0.toByte()))
    refreshConnectionPriority()
}
