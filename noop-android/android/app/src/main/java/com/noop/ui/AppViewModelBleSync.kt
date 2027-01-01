package com.noop.ui

import com.noop.biohack.format.GooseStrapFacts
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.GooseStrapTap
import com.noop.biohack.pk.GooseSeriesStats
import android.app.Application
import androidx.lifecycle.viewModelScope
import com.noop.NoopApplication
import com.noop.ble.control.StrapOperationalTruth
import com.noop.core.CoreLive
import com.noop.core.LiveReading
import kotlinx.coroutines.CoroutineScope
import com.noop.ble.LiveState
import com.noop.ble.WhoopConnectionService
import com.noop.ble.WhoopModel
import com.noop.ble.WhoopBleClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.withContext

/**
 * Low-frequency projection of [LiveState] for top-bar and Today chrome (`T1.2`).
 * Omits the fields that change with each beat (`rr`, `rrSeq`) so top-level composables
 * (`GooseRoot`, `GooseTodayScreen`) do not recompose every second while the strap is streaming.
 */
data class StrapStatusChrome(
    val connected: Boolean = false,
    val scanning: Boolean = false,
    val backfilling: Boolean = false,
    val analyzingHistory: Boolean = false,
    val batteryPct: Double? = null,
    val peekingHistory: Boolean = false,
    val syncChunksThisSession: Int = 0,
    val backlogAtConnect: com.noop.protocol.DataRangeReply.BacklogReadout? = null,
    val syncAtForStatus: Long? = null,
    /** False while nobody has looked up when the last sync was. Then [syncAtForStatus] says nothing. */
    val isSyncRead: Boolean = true,
    val advertisingName: String? = null,
    val statusNote: String? = null,
    /** False from the moment the link opens until the strap has bonded or sent a heart rate: still connecting. */
    val linkReady: Boolean = true,
    /** False when this phone remembers no strap at all. */
    val paired: Boolean = true,
    /** What stands between the phone and any strap: Bluetooth off, or its permission refused. */
    val blockedBy: StrapOperationalTruth.Status? = null,
    /** What the strap said about the wrist on this link. Null when it has not said. */
    val worn: Boolean? = null,
) {
    /** The strap as [GooseStrapState] asks for it: the only builder of [GooseStrapFacts] on this phone. */
    fun facts(sample: Boolean): GooseStrapFacts = GooseStrapFacts(
        sample = sample,
        paired = paired,
        // While a link is up, nothing stands in its way.
        allowed = connected || blockedBy != StrapOperationalTruth.Status.REVOKED,
        bluetoothOn = connected || blockedBy != StrapOperationalTruth.Status.RADIO_OFF,
        linked = connected,
        ready = linkReady,
        worn = worn,
        syncing = backfilling || analyzingHistory,
        battery = batteryPct,
    )

    /** The one strap state. No screen decides again. */
    fun state(sample: Boolean): GooseStrapState = GooseStrapState.resolve(facts(sample))

    companion object {
        fun from(live: LiveState, paired: Boolean = true, truth: StrapOperationalTruth.Status? = null): StrapStatusChrome = StrapStatusChrome(
            linkReady = !live.connected || live.linkEstablished || live.streamingLiveHR,
            paired = paired || live.connected,
            blockedBy = truth?.takeIf { it == StrapOperationalTruth.Status.RADIO_OFF || it == StrapOperationalTruth.Status.REVOKED },
            connected = live.connected,
            scanning = live.scanning,
            backfilling = live.backfilling,
            analyzingHistory = live.analyzingHistory,
            batteryPct = live.batteryPct,
            peekingHistory = live.peekingHistory,
            syncChunksThisSession = live.syncChunksThisSession,
            backlogAtConnect = live.backlogAtConnect,
            syncAtForStatus = live.syncAtForStatus,
            isSyncRead = live.syncStampsRead,
            advertisingName = live.advertisingName,
            statusNote = live.statusNote,
            worn = live.wristThisLink,
        )
    }
}

/** The (re)link edge that saves the last device: the link became established (bonded, or 5/MG HR flowing). */
internal fun strapLinkRisingEdge(state: LiveState, wasEstablished: Boolean): Boolean =
    state.linkEstablished && !wasEstablished

/** What [onStrapLinkState] saw on the previous emission. */
internal data class StrapLinkSeen(val established: Boolean = false)

/**
 * One emission of the strap link-state collector. On the link-established rising edge, remember the strap. Nothing is
 * sent to the strap here: what a tap asked for while it was away, the BLE client sends itself. Returns what this emission
 * saw. The side effect is a parameter so a test can drive it with a fake.
 */
internal fun onStrapLinkState(
    state: LiveState,
    seen: StrapLinkSeen,
    establishedModel: WhoopModel?,
    address: String?,
    saveLastDevice: (String, WhoopModel) -> Unit,
): StrapLinkSeen {
    if (strapLinkRisingEdge(state, seen.established)) {
        // Remember this strap so we can reconnect to it directly on the next launch (#67),
        // e.g. after an APK update restarts the process. The address and model must both
        // describe the link that actually established: scan fallback / easy-connect can establish
        // a different family from the picker, and saving the pick made the pair lie about its
        // own address, then fed that lie back into every direct reconnect (#2068).
        if (establishedModel != null && address != null) saveLastDevice(address, establishedModel)
    }
    return StrapLinkSeen(state.linkEstablished)
}

internal fun registerWhoopSerialAdoption(noopApp: NoopApplication, scope: CoroutineScope) =
    noopApp.registerWhoopSerialAdoption(scope)

internal fun AppViewModel.observeStrapLink() {
    // One heart rate for each packet that brought one, with its time. The state below repeats the last one with every change.
    viewModelScope.launch {
        val feed = ble.assembly.projection._heartArrivals
        var link: Any? = null
        var owner: String? = null
        var recording: Any? = null
        // The display can be cleared immediately on disconnect. Keep the last
        // reading for the ordered gap check until this link's tickets drain.
        var previous: LiveReading? = null
        feed.collectOrdered({ arrival, source -> workoutHearts.offer(this@observeStrapLink, arrival, source) }) {
            while (true) {
                val packet = workoutHearts.next() ?: break
                try {
                    if (!ownsHeart(packet)) continue
                    val newStream = link !== packet.link || owner != packet.owner
                    if (newStream || recording !== packet.session) {
                        resetSmoothing(clearChart = newStream)
                        previous = null
                    }
                    link = packet.link
                    owner = packet.owner
                    recording = packet.session
                    previous = ingestHeart(packet, previous)
                } finally {
                    workoutHearts.processed(packet)
                }
            }
            if (link !== feed.link || owner != deviceId) {
                resetSmoothing()
                previous = null
            }
            val lost = workoutHearts.takeLossCount()
            if (lost > 0) ble.externalLog("Workout: $lost heart rate packets exceeded the recording backlog")
        }
    }
    viewModelScope.launch {
        var lastSeen = StrapLinkSeen()
        var wasConnected = false
        ble.state.collect { state ->
            // A first connect puts the strap's address into the device list, and with it the strap is paired.
            if (state.connected != wasConnected) refreshActiveDeviceName()
            wasConnected = state.connected
            // The link has ended, or the strap is off the wrist: nothing from before may go into the next median. A silence is
            // neither. The collector above sees it, and the chart keeps what came before the gap.
            if (!state.connected || state.wristThisLink == false) clearLiveHeart()
            dispatchDoubleTap(state)
            lastSeen = onStrapLinkState(
                state, lastSeen, ble.establishedModel, ble.lastDeviceAddress,
                saveLastDevice = { address, model -> NoopPrefs.setLastDevice(appContext, address, model) },
            )
        }
    }
}

internal fun AppViewModel.performOperationalActionImpl(action: StrapOperationalTruth.Action) {
    if (strapOperationalTruth.value.action != action) return
    when (action) {
        StrapOperationalTruth.Action.BLUETOOTH -> appContext.startActivity(
            android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        StrapOperationalTruth.Action.PERMISSIONS -> appContext.startActivity(
            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + appContext.packageName)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        StrapOperationalTruth.Action.RESUME -> connect()
        StrapOperationalTruth.Action.RECONNECT -> if (ble.state.value.connected) ble.reconnectSelectedStrap() else connect()
        StrapOperationalTruth.Action.SYNC -> ble.syncNow()
        StrapOperationalTruth.Action.STOP_ECG -> ble.claspEcg.stop()
        StrapOperationalTruth.Action.STOP_IMU -> ble.imuSession.stop()
        StrapOperationalTruth.Action.SCORE -> noopApp.maintenance.scoreNow()
    }
}

/**
 * The one answer to a tap on the strap's state. Bluetooth and its permission are the phone's own pages. Sample data is
 * turned off in More.
 */
internal fun AppViewModel.openStrap(state: GooseStrapState, strapPage: () -> Unit, pairing: () -> Unit, more: () -> Unit) {
    val fix = when {
        state == GooseStrapState.Sample -> return more()
        state.tapOpens == GooseStrapTap.Pairing -> return pairing()
        state.tapOpens == GooseStrapTap.Bluetooth -> StrapOperationalTruth.Action.BLUETOOTH
        state.tapOpens == GooseStrapTap.Permission -> StrapOperationalTruth.Action.PERMISSIONS
        else -> null
    }
    // The action does nothing once the state has moved on, and a chip never does nothing.
    if (fix != null && strapOperationalTruth.value.action == fix) performOperationalAction(fix) else strapPage()
}

/**
 * #78 hole-4: the app-foreground hook for the bond-loop salvage probe. Every activity resume runs
 * [WhoopBleClient.salvageProbeIfBondLoopPaused], which no-ops unless the #747 give-up pause is
 * latched AND its 10-minute floor has passed - so this is one cheap StateFlow read per resume in the
 * healthy case, and the self-heal path for a paused strap the user has since freed. Registered on the
 * Application (no lifecycle-process dependency needed); unregistered in [onCleared]. The iOS twin
 * observes didBecomeActive inside BLEManager itself. Also wakes application maintenance.
 */
internal fun AppViewModel.createSalvageProbeCallbacks(): Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
    override fun onActivityResumed(activity: android.app.Activity) {
        ble.salvageProbeIfBondLoopPaused()
        // #386 self-heal: nudge the analyze loop so a night the killed overnight tick never scored is
        // caught up now. Gated + coalesced downstream, so a healthy resume costs one fingerprint read.
        ble.refreshOperationalEnvironment()
    }
    override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
    override fun onActivityStarted(activity: android.app.Activity) {}
    override fun onActivityPaused(activity: android.app.Activity) {}
    override fun onActivityStopped(activity: android.app.Activity) {}
    override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
    override fun onActivityDestroyed(activity: android.app.Activity) {}
}

/** Push the persisted BLE-behaviour prefs to the client. The #477 Power-saving levers: the
 *  offload-cadence stretch uses the battery-% threshold (0 = off when the master is off); the HRV pause
 *  is its own Battery-Saver toggle. The riskier connection-priority idle throttle is deliberately NOT
 *  exposed here — it stays dormant pending on-strap validation (#478). Also pushes the independent
 *  #533 "Faster history sync" experiment (its own toggle, NOT gated on the Power-saving master: it is a
 *  sync-speed lever, not a power-saving one). */
internal fun AppViewModel.applyPowerSaving() {
    val on = NoopPrefs.powerSaving(appContext)
    // #533: the SAFE half of #477's connection-priority management shipped fully implemented but
    // DORMANT — nothing ever called this, so refreshConnectionPriority early-returned and EVERY
    // historical offload ran at the stack default. Behind the experimental toggle it escalates to HIGH
    // for the bounded offload burst (faster backlog drain). The RISKY idle→LOW_POWER half stays at 0
    // (still dormant, #478), and live-HR does not escalate (see WhoopBleClient.escalateForLiveHr) —
    // realtimeArmed covers the overnight capture window, which would otherwise hold HIGH for hours.
    // #477/#1005: the RISKY idle->LOW_POWER half was hard-coded to 0 here, so it was dormant for
    // everyone and its own validation plan could never run. Reads the pref now; still 0 by default,
    // so this changes nothing for anyone who has not deliberately set it.
    ble.setConnectionPriorityManagement(
        enabled = NoopPrefs.fastHistorySync(appContext),
        idleThrottleBatteryPct = NoopPrefs.idleThrottleBatteryPct(appContext),
    )
    // #533: the second, orthogonal sync-speed lever — prefer LE 2M around the offload burst. Also
    // independent of the Power-saving master, and its own toggle so a field report can tell the two
    // apart (they have opposite battery profiles). No-op unless on.
    ble.setFastLinkPhy(NoopPrefs.fastLinkPhy(appContext))
    // Low refresh is a sub-option too: only in effect while the master is on. Unlike the levers
    // around it, it is NOT battery-gated once chosen — it moves the BASE cadence to hourly.
    ble.setLowRefreshMode(on && NoopPrefs.lowRefresh(appContext))
    ble.setLowBatteryOffloadThrottle(if (on) NoopPrefs.powerSavingBatteryPct(appContext) else 0)
    // HRV pause is a sub-option: only effective while the master is on (defaults on when it is), and
    // now battery-%-aware like the offload lever — pass the same threshold.
    ble.setPauseCaptureOnPowerSave(
        on && NoopPrefs.pauseHrvOnPowerSave(appContext),
        NoopPrefs.powerSavingBatteryPct(appContext),
    )
}

/** Flip "Power saving" (Settings). Persists + applies immediately. */
internal fun AppViewModel.setPowerSavingImpl(enabled: Boolean) {
    NoopPrefs.setPowerSaving(appContext, enabled)
    applyPowerSaving()
}

/** Set the power-saving battery-% threshold (Settings). Persists + applies immediately. */
internal fun AppViewModel.setPowerSavingBatteryPctImpl(pct: Int) {
    NoopPrefs.setPowerSavingBatteryPct(appContext, pct)
    applyPowerSaving()
}

/** Flip "Low refresh" (Settings). Persists + applies immediately. */
internal fun AppViewModel.setLowRefreshImpl(enabled: Boolean) {
    NoopPrefs.setLowRefresh(appContext, enabled)
    applyPowerSaving()
}

/** Flip "Pause HRV capture in Battery Saver" (Settings). Persists + applies immediately. */
internal fun AppViewModel.setPauseHrvOnPowerSaveImpl(enabled: Boolean) {
    NoopPrefs.setPauseHrvOnPowerSave(appContext, enabled)
    applyPowerSaving()
}

/** Flip the experimental "Faster history sync" (#533). Persists + applies immediately, so the next
 *  offload burst uses the new priority without waiting for a reconnect. */
internal fun AppViewModel.setFastHistorySyncImpl(enabled: Boolean) {
    NoopPrefs.setFastHistorySync(appContext, enabled)
    applyPowerSaving()
}

/** Flip the experimental LE 2M PHY preference (#533). Persists + pushes it to the client; it applies
 *  at the next offload burst, and switching it off releases an already-2M link back to 1M. */
internal fun AppViewModel.setFastLinkPhyImpl(enabled: Boolean) {
    NoopPrefs.setFastLinkPhy(appContext, enabled)
    applyPowerSaving()
}

/** The effective continuous-HRV want: the user's "Continuous HRV capture" preference AND
 *  "Keep connected in the background" — the latter is what holds the link up for the stream to ride,
 *  so continuous capture is meaningless without it. */
internal fun AppViewModel.continuousHrvEffective(): Boolean =
    NoopPrefs.continuousHrv(appContext) && NoopPrefs.backgroundConnection(appContext)

/**
 * On launch, reconnect DIRECTLY to the strap we last bonded to (no scan), so the connection
 * survives an app update / restart without the user tapping Connect (#67). Gated on "Keep
 * connected in the background" (the user's keep-it-on intent) and a previously-bonded strap; the
 * BLE client itself no-ops if already connected or the runtime permission isn't granted yet.
 */
internal fun AppViewModel.autoReconnectOnLaunch() {
    if (!com.noop.allowsExternalLiveAccess(appContext)) return
    val saved = NoopPrefs.lastDevice(appContext) ?: return
    // No picker restore here any more. This used to assign `_selectedModel` from `saved.second`,
    // which is what let a wrong family survive every restart and re-store itself. `_selectedModel`
    // is now seeded from the recorded family at construction, and this runs from the tail of the
    // same init block, off the same two prefs, so re-deriving it here could only ever recompute the
    // identical value. The property the old line was protecting (#78 fork) is preserved and widened:
    // a field initializer is unconditional, so the picker and scan family now survive a restart even
    // for a user with background connection off AND for one with no saved strap at all, which is
    // exactly the 5/MG case, since a strap that cannot bond (#1635) never becomes the saved device
    // and so never reached this line in the first place.
    if (!NoopPrefs.backgroundConnection(appContext)) return
    if (!WhoopConnectionService.isBluetoothEnabled(appContext)) return
    // APK updates tear down the old foreground service along with the old process. Re-promote it
    // on the first launch after update/restart before reconnecting, so the persistent notification
    // and long-lived connection both come back without the user toggling the setting again.
    WhoopConnectionService.start(appContext)
    // The PAIR, deliberately, not the seeded picker value. `setLastDevice` writes address and family
    // in one call, so `saved.second` describes THIS address; the recorded family describes whatever
    // advertised last, which need not be the same strap. `reconnectToAddress` assigns the client's
    // `selectedModel` for the whole link and service discovery never writes that back (it sets
    // `connectedFamily` instead), so a family borrowed from the other source would stick. A household
    // with a 4.0 and a 5/MG makes them disagree routinely: the 5/MG cannot bond (#1635) so it never
    // becomes the saved device, while every attempt at it re-records WHOOP5_MG.
    if (com.noop.allowsExternalLiveAccess(appContext)) ble.reconnectToAddress(saved.first, saved.second)
}

// MARK: - HR smoothing (median filter)

/** A display-only packet expires with the link. A ticket belongs to its original workout. */
private fun AppViewModel.ownsHeart(packet: WorkoutHeartInbox.Packet): Boolean {
    val workout = activeWorkout.value
    if (packet.owner != deviceId || packet.session !== workout?.recordingId) return false
    if (packet.recording == null) return packet.link === ble.assembly.projection._heartArrivals.link
    return workout != null && (workout.deviceId == null || workout.deviceId == packet.owner)
}

private suspend fun AppViewModel.ingestHeart(packet: WorkoutHeartInbox.Packet, previous: LiveReading?): LiveReading? {
    val arrival = packet.arrival
    // Judge the gap at receipt. A delayed drain must not introduce a silence between adjacent packets.
    val continuous = previous != null && withContext(Dispatchers.IO) {
        CoreLive.read(listOf(previous), emptyList(), nowMs = arrival.atMs).bpm != null
    }
    if (!ownsHeart(packet)) return previous
    if (!continuous) hrWindow.clear()
    val raw = arrival.bpm
    if (raw == null) {
        heartReadings.add(arrival, null)
        return previous
    }
    hrWindow.addLast(raw)
    while (hrWindow.size > hrWindowSize) hrWindow.removeFirst()
    // The window's median, the engine's definition of one.
    val smoothed = GooseSeriesStats.lowerMedianOfInts(hrWindow.toList()) ?: raw
    // Off the wrist or without skin it is no heart rate of the workout, and no zone to buzz for. The core says so.
    val reading = LiveReading(smoothed, arrival.atMs, arrival.worn, arrival.contact)
    val eligible = withContext(Dispatchers.IO) { CoreLive.wasLive(reading) }
    if (!ownsHeart(packet)) {
        resetSmoothing(clearChart = packet.link !== ble.assembly.projection._heartArrivals.link || packet.owner != deviceId)
        return null
    }
    if (eligible && packet.recording != null) captureWorkoutSample(smoothed, arrival.atMs, packet.owner)
    if (packet.link === ble.assembly.projection._heartArrivals.link) {
        heartReadings.add(arrival, smoothed)
        if (eligible) coachZone(ble.state.value, smoothed, packet.link, packet.owner)
    }
    return reading
}

private fun AppViewModel.clearLiveHeart() {
    heartReadings.clear()
    lastZone = -1
    if (!workoutHearts.hasPendingRecording()) hrWindow.clear()
}

/** A new workout starts a fresh median. The same strap's live chart survives a workout change. */
private fun AppViewModel.resetSmoothing(clearChart: Boolean = true) {
    hrWindow.clear()
    if (clearChart) heartReadings.clear()
    lastZone = -1
}

// MARK: - Strap controls (thin pass-throughs to the BLE client)

internal fun AppViewModel.connectImpl(promoteService: Boolean) {
    // An explicit user-driven Connect must start the reconnect schedule fresh — never inherit a
    // backoff delay accumulated by a prior involuntary-reconnect loop (#48, iOS connect() parity).
    ble.resetReconnectBackoff()
    // A fresh user Connect also clears any lingering pairing-mode guidance + its refusal streak (#78),
    // so a hint from a previous attempt doesn't carry into the retry the user just kicked off. (Auto
    // reconnects deliberately don't, so the streak can accumulate to the threshold across drops.)
    ble.clearPairingHintForUserConnect()
    ble.connect(_selectedModel.value)
    // Keep the link alive when the app is closed, unless the user has opted out. Started from the
    // foreground (this is a user tap), so Android 12+'s background-start rule is satisfied.
    // Onboarding auto-connects before the user has finished setup and passes promoteService=false
    // so the persistent notification doesn't appear mid-flow; it promotes once on completion.
    if (promoteService && NoopPrefs.backgroundConnection(appContext) && WhoopConnectionService.isBluetoothEnabled(appContext)) {
        WhoopConnectionService.start(appContext)
    }
}

/** Promote the background service now if a strap is live and the user hasn't opted out — used by
 *  onboarding to defer the foreground notification until the flow completes. */
internal fun AppViewModel.promoteBackgroundConnectionIfActiveImpl() {
    if (!NoopPrefs.backgroundConnection(appContext)) return
    if (!WhoopConnectionService.isBluetoothEnabled(appContext)) return
    if (ble.state.value.connected || ble.state.value.bonded) {
        WhoopConnectionService.start(appContext)
    }
}

internal fun AppViewModel.disconnectImpl() {
    // User asked to disconnect: drop the foreground promotion first, then the link itself.
    WhoopConnectionService.stop(appContext)
    ble.disconnect()
    clearLiveHeart()
}

/**
 * Flip the "keep connected in the background" preference (driven by Settings). Turning it on
 * while a strap is live promotes to the foreground immediately; turning it off drops the
 * foreground service (the connection stays up until the app is actually closed).
 */
internal fun AppViewModel.setBackgroundConnectionImpl(enabled: Boolean) {
    NoopPrefs.setBackgroundConnection(appContext, enabled)
    if (enabled) {
        if ((ble.state.value.connected || ble.state.value.bonded) && WhoopConnectionService.isBluetoothEnabled(appContext)) {
            WhoopConnectionService.start(appContext)
        }
    } else {
        WhoopConnectionService.stop(appContext)
    }
    // Continuous HRV capture is gated on background connection (it has nothing to stream over without
    // it), so a change here re-reconciles the keep-stream want: turning background off disarms the
    // continuous stream when no Live screen wants it; turning it back on re-arms it if the pref is on.
    ble.setKeepStreamForData(continuousHrvEffective())
}

/**
 * Flip "Continuous HRV capture" (driven by Settings → Strap). Persists the preference and pushes the
 * effective want to the BLE client so it takes effect immediately: turning it on while bonded +
 * backgrounded arms the dense realtime stream now; turning it off disarms it unless a Live screen
 * still wants it (the reconciler only sends the toggle on the false↔true edge). Gated on background
 * connection — it does nothing while that's off (there'd be no background link to stream over).
 */
internal fun AppViewModel.setContinuousHrvImpl(enabled: Boolean) {
    NoopPrefs.setContinuousHrv(appContext, enabled)
    ble.setKeepStreamForData(continuousHrvEffective())
}

/**
 * Flip "Overnight only" for Continuous HRV capture (#927, driven by Settings → Strap). Persists the
 * preference and re-pushes the UNCHANGED keep-stream want, purely so the BLE reconciler re-derives
 * the window gate immediately: flipping it on outside the window disarms the stream now, flipping it
 * off re-arms it. The BLE client re-reads this preference at every arm site, so no stale value can
 * keep the stream armed outside the window between reconciles.
 */
internal fun AppViewModel.setContinuousHrvOvernightImpl(enabled: Boolean) {
    NoopPrefs.setContinuousHrvOvernight(appContext, enabled)
    ble.setKeepStreamForData(continuousHrvEffective())
}

/**
 * Flip "Debug logging" (driven by Settings → Strap). Persists the preference and pushes it to the
 * live BLE client so it takes effect immediately. Default OFF: the strap log stays in the in-app
 * ring buffer (and the "Share strap log" export) but is not mirrored to logcat unless the user opts
 * in — so a normal user never writes the connection log to the system log. With it on, developers
 * can watch the connection live over `adb logcat -s WhoopBleClient`.
 */
/** Owner action only (confirmed in Test Centre): allow writes that change what the strap stores (rename, device config, feature flags). */
internal fun AppViewModel.setStrapSettingWritesEnabledImpl(enabled: Boolean) {
    NoopPrefs.setStrapSettingWritesEnabled(appContext, enabled)
    if (!enabled) {
        ble.cancelR22EnableBurst()
    }
}

/** A screen that shows live HR appeared. Arms the realtime stream on the 0→1 transition. */
internal fun AppViewModel.requestRealtimeHrImpl() {
    if (realtimeWanters++ == 0) ble.startRealtime()
}

/** A live-HR screen went away. Stops the realtime stream only when the last one leaves. */
internal fun AppViewModel.releaseRealtimeHrImpl() {
    realtimeWanters = (realtimeWanters - 1).coerceAtLeast(0)
    if (realtimeWanters == 0) ble.stopRealtime()
}

/** Toggle strap low/full battery notifications (#368). The notifier reads NoopPrefs on each
 *  live-state update, so persisting is all that's needed — no stream to re-arm. */
internal fun AppViewModel.setBatteryAlertsEnabledImpl(enabled: Boolean) {
    _batteryAlertsEnabled.value = enabled
    NoopPrefs.setBatteryAlerts(appContext, enabled)
}

/** Toggle the predictive ~24h-runtime warning on its own; same persist-only mechanics as above. */
internal fun AppViewModel.setPredictiveBatteryAlertsEnabledImpl(enabled: Boolean) {
    NoopPrefs.setPredictiveBatteryAlerts(appContext, enabled)
}
