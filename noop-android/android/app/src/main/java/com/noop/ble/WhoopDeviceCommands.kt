package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import com.noop.protocol.AlarmPayload
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HapticClock
import com.noop.prefs.NoopPrefs
import java.util.UUID
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.gatt.GattQueue

internal class WhoopDeviceCommandsState(private val a: WhoopClientAssembly) {
    /** #533: also escalate to HIGH for the LIVE-HR stream, not just the offload burst. DEFAULT OFF, and
     *  deliberately so: [realtimeArmed] is true for the whole OVERNIGHT continuous-HRV window (22:00–07:00
     *  by default via [continuousCaptureWantsNow]), NOT just while a Live screen is open. Escalating it
     *  would hold an ~11.25 ms interval for hours to carry a 1 Hz HR/RR stream that BALANCED already
     *  serves — a sustained drain on both strap and phone for no throughput gain. The offload burst is the
     *  opposite: bounded (HISTORY_COMPLETE / idle timeout) and bandwidth-hungry, so escalating it moves the
     *  same bytes in LESS radio-on wall-clock. Kept as a knob rather than deleted because the opt-in R22
     *  deep-buffer capture IS high-rate and is the one live case that could legitimately want HIGH. */
    @Volatile internal var escalateForLiveHr: Boolean = false

    /** #533 (EXPERIMENTAL, default off): ask for the LE 2M PHY around the historical offload. See
     *  [preferredPhyMask]. Requested at offload START rather than on connect ON PURPOSE: the connect
     *  handshake is fragile — an extra GATT op before `requestMtu` can make it return false, which skips
     *  the MTU bump and caps the very offload this is trying to speed up (#85/#50). The offload burst is
     *  where the throughput matters anyway, and PHY is a link-level setting that persists once negotiated. */
    @Volatile internal var fastLinkPhyEnabled: Boolean = false

    /** Battery-% at/below which the periodic offload cadence stretches to
     *  [LOW_BATTERY_BACKFILL_INTERVAL_MS] while discharging; 0 = never (normal 15-min cadence). DEFAULT
     *  OFF, so this ships dormant. The Settings picker offers 10/15/20/25/30. */
    @Volatile internal var lowBatteryOffloadPct: Int = 0

    /** User-elected hourly background-sync cadence (Settings -> Power saving -> "Low refresh"). Default
     *  off. Like [lowBatteryOffloadPct] it takes effect on the NEXT re-arm. */
    @Volatile internal var lowRefreshMode: Boolean = false

    /** #477: pause BACKGROUND continuous-HRV capture while the STRAP's battery is low (own toggle,
     *  DEFAULT OFF). A visible Live screen is unaffected — only the held-open background stream is
     *  released. Gated through [continuousCaptureWantsNow]. */
    @Volatile internal var pauseCaptureBatteryPct: Int = 0

    /** (Re)apply the GATT connection priority for the current link state (#477). Idempotent + cheap: OFF
     *  or disconnected -> no BLE op. Called on connect-established and whenever offload / live-HR toggles. */
    internal var repairNeedsHigh = false

    internal val linkScopedRunnables = mutableSetOf<Runnable>()

    internal var revokedGatt: BluetoothGatt? = null

    /** Whether a command written right now would actually reach the strap — the same conditions [send]
     *  guards on. Lets a caller that REPORTS an outcome to the user check first, instead of logging
     *  success for a write that was dropped (#730). Twin of macOS `commandChannelReady`. */
    internal val commandChannelReady: Boolean get() = a.link.gatt != null && a.capture.cmdCharacteristic != null
}

/** Opt into connection-priority management (#477). No-op by default; see the fields above.
 *  [idleThrottleBatteryPct] 0 disables the risky idle throttle (safe half only).
 *  [escalateForLiveHr] false keeps the escalation to the bounded offload burst (#533). */
internal fun WhoopClientAssembly.setConnectionPriorityManagement(
    enabled: Boolean,
    idleThrottleBatteryPct: Int,
    escalateForLiveHr: Boolean = false,
) {
    val wasEnabled = link.connectionPriorityEnabled
    link.connectionPriorityEnabled = enabled
    link.idleThrottleBatteryPct = if (enabled) idleThrottleBatteryPct else 0
    deviceCommands.escalateForLiveHr = enabled && escalateForLiveHr
    handler.post {
        // #533: switching the experiment OFF must UNDO a live escalation, not merely stop future ones.
        // [refreshConnectionPriority] early-returns on !connectionPriorityEnabled, so without this a
        // link currently pinned at HIGH would STAY there until the next reconnect — a user turning the
        // toggle off *because* of battery would keep paying for it, potentially for hours on a
        // background connection. Only fires on a real on→off edge; enabling (or a no-op re-apply while
        // already off) never issues a stray request. See [releasesOnDisable].
        if (releasesOnDisable(wasEnabled, enabled)) releaseConnectionPriority()
        else refreshConnectionPriority()
    }
}

/** #533: hand the link back to the stack default (BALANCED) when connection-priority management is
 *  switched off, undoing any escalation still in force. Same swallow-don't-teardown policy as
 *  [refreshConnectionPriority]: a priority hint must never drop the link. */
internal fun WhoopClientAssembly.releaseConnectionPriority() {
    if (operations.defer("releaseConnectionPriority", ::releaseConnectionPriority)) return
    val ops = link.gattOps ?: return
    try {
        ops.requestConnectionPriorityCompat(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
    } catch (t: Throwable) {
        log("connection-priority release failed (${t.javaClass.simpleName}); skipped")
    }
}

/** Opt into the experimental LE 2M PHY preference (#533). No-op by default; applied at the next offload.
 *
 *  Turning it OFF hands the link back to 1M rather than merely stopping future offloads from asking for
 *  2M. A PHY PERSISTS once negotiated, so without this an already-2M link would stay 2M until the next
 *  reconnect — and this toggle's own copy tells the user to switch it off if syncing goes flaky at
 *  range, which is exactly the case where 2M is the suspect. Reuses [releasesOnDisable]'s
 *  edge rule, so the default path (re-applying `false` while already off, every launch) issues ZERO
 *  BLE ops. */
internal fun WhoopClientAssembly.setFastLinkPhy(enabled: Boolean) {
    val wasEnabled = deviceCommands.fastLinkPhyEnabled
    deviceCommands.fastLinkPhyEnabled = enabled
    if (releasesOnDisable(wasEnabled, enabled)) handler.post { releasePreferredPhy() }
}

/** #533: ask the controller to prefer 2M for this link (mask always includes 1M so it can fall back).
 *  Fire-and-forget — `setPreferredPhy` is void and the peer may decline; `onPhyUpdate` logs the PHY
 *  actually negotiated, which is also how we learn whether WHOOP supports 2M at all. Swallows throws
 *  like the connection-priority hint: a PHY preference must never tear the link down. No-op when off,
 *  so the default path issues ZERO extra BLE ops. */
internal fun WhoopClientAssembly.applyPreferredPhy() {
    if (!shouldRequest2mPhy(
            fastLinkPhyEnabled = deviceCommands.fastLinkPhyEnabled,
            phy2mDeclinedThisLink = link.phy2mDeclinedThisLink,
            negotiatedTxPhy = link.negotiatedTxPhy,
            negotiatedRxPhy = link.negotiatedRxPhy,
        )
    ) return
    if (operations.defer("applyPreferredPhy", ::applyPreferredPhy)) return
    val ops = link.gattOps ?: return
    val mask = preferredPhyMask(true)
    try {
        link.phy2mRequestedThisLink = true
        ops.setPreferredPhyCompat(mask, mask, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
        log("Offload: requested LE 2M PHY preference (#533)")
    } catch (t: Throwable) {
        link.phy2mRequestedThisLink = false
        log("preferred-PHY request failed (${t.javaClass.simpleName}); skipped")
    }
}

/** #533: ask the controller back down to 1M when the experiment is switched off, undoing a 2M link
 *  still in force. Swallows throws like [applyPreferredPhy]. */
internal fun WhoopClientAssembly.releasePreferredPhy() {
    if (operations.defer("releasePreferredPhy", ::releasePreferredPhy)) return
    val ops = link.gattOps ?: return
    val mask = preferredPhyMask(false)
    try {
        link.phy2mRequestedThisLink = false
        ops.setPreferredPhyCompat(mask, mask, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
        log("Offload: released the LE 2M PHY preference — back to 1M (#533)")
    } catch (t: Throwable) {
        log("preferred-PHY release failed (${t.javaClass.simpleName}); skipped")
    }
}

/** Opt into the low-battery offload-cadence stretch (#477). Applies on the NEXT re-arm; a live sync
 *  in flight is never interrupted. */
internal fun WhoopClientAssembly.setLowBatteryOffloadThrottle(thresholdPct: Int) {
    deviceCommands.lowBatteryOffloadPct = thresholdPct
}

/** Settings sub-option of Power saving: the user-elected hourly background cadence. Applies on the
 *  next re-arm like the battery lever above; a sync already in flight is never interrupted. Twin of
 *  Swift `BLEManager.setLowRefreshMode`. */
internal fun WhoopClientAssembly.setLowRefreshMode(enabled: Boolean) {
    if (deviceCommands.lowRefreshMode == enabled) return
    deviceCommands.lowRefreshMode = enabled
}

/** Opt into pausing continuous capture when the strap is low (#477). Battery-%-aware like the other
 *  levers: pass the same threshold, so it engages at/below the STRAP's % (0 = off). Reconciles
 *  immediately so the change takes effect without waiting for the next keep-alive tick. */
internal fun WhoopClientAssembly.setPauseCaptureOnPowerSave(enabled: Boolean, thresholdPct: Int) {
    deviceCommands.pauseCaptureBatteryPct = if (enabled) thresholdPct else 0
    handler.post { reconcileRealtime() }
}

/** The delay before the next periodic offload — normally [BACKFILL_INTERVAL_MS], stretched when low on
 *  battery (#477). Reads the battery snapshot at re-arm time.
 *  #battery: a 5/MG whose history offload is known-empty ([historyController.whoop5HistoryEmpty], crossed
 *  after 2 consecutive empty offloads) is stretched to [LOW_BATTERY_BACKFILL_INTERVAL_MS] (45 min)
 *  regardless of battery % — history sync is experimental on 5.0 and such a strap banks nothing per
 *  pass, so a 15-min periodic kick just holds the link ~60 s for zero data. The BackfillPolicy
 *  empty-backoff also stretches (after 3 empties), but this engages one cycle earlier (tracker
 *  quietThreshold = 2) at a fixed 45-min floor that stacks with it. Twin of iOS
 *  `BLEManager.nextBackfillInterval`. Resets with [whoop5EmptyOffload] on disconnect. */
internal fun WhoopClientAssembly.nextBackfillDelayMs(): Long {
    // Low refresh moves the BASE the other levers stretch from; each composes with `max`, so the
    // cadence can only get quieter, never faster than the user asked for.
    val base = baseBackfillIntervalMs(deviceCommands.lowRefreshMode)
    // #battery: known-empty-history 5/MG → stretch to the 45-min floor before any battery lever.
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        val stretched = whoop5EmptyHistoryBackfillIntervalMs(
            baseMs = base,
            lowBatteryMs = maxOf(base, LOW_BATTERY_BACKFILL_INTERVAL_MS),
            historyEmpty = historyController.whoop5HistoryEmpty,
        )
        if (stretched != base) return stretched
    }
    if (deviceCommands.lowBatteryOffloadPct <= 0) return base   // dormant: no battery read, unchanged cadence
    val (batteryPct, charging) = batteryPctAndCharging()
    return offloadIntervalMsFor(
        baseMs = base,
        lowBatteryMs = maxOf(base, LOW_BATTERY_BACKFILL_INTERVAL_MS),
        batteryPct = batteryPct,
        charging = charging,
        thresholdPct = deviceCommands.lowBatteryOffloadPct,
    )
}

/** The connected STRAP's (battery-%, isCharging) — WHOOP, and the same for Oura/Fitbit. Power saving
 *  keys off the strap, not the phone: the levers reduce how much the STRAP transmits (fewer offloads,
 *  no continuous stream), so they extend the strap's life when it wasn't charged in time. Unknown
 *  (disconnected / not yet read) → (100, false), fails SAFE (a disconnected strap has nothing to
 *  throttle anyway). */
internal fun WhoopClientAssembly.batteryPctAndCharging(): Pair<Int, Boolean> {
    val s = projection._state.value
    return (s.batteryPct?.toInt() ?: 100) to (s.charging == true)
}

internal fun WhoopClientAssembly.refreshConnectionPriority() {
    if (!history.backfilling) deviceCommands.repairNeedsHigh = false
    val rawCaptureHigh = link.connectedFamily == DeviceFamily.WHOOP5 && rawCaptureHighPriority(
        captureActive = capture.imuSession.state.value.active,
        backfilling = history.backfilling,
        needsRepair = deviceCommands.repairNeedsHigh,
    )
    // Preserve the zero-op default path, but release a completed capture's HIGH lease once.
    if (!link.connectionPriorityEnabled && !rawCaptureHigh && !link.rawCapturePriorityApplied) return
    if (operations.defer("refreshConnectionPriority", ::refreshConnectionPriority)) return
    val ops = link.gattOps ?: return
    // Only read the battery when the RISKY idle throttle is actually armed (threshold > 0); the SAFE
    // HIGH-escalation half doesn't need it, so safe-half-only mode issues no battery read.
    val idleThrottle = link.idleThrottleBatteryPct > 0 && run {
        val (batteryPct, charging) = batteryPctAndCharging()
        idleThrottleActive(batteryPct, charging, link.idleThrottleBatteryPct)
    }
    // Read the authoritative INTERNAL flags (both set synchronously on this looper), not the
    // published LiveState mirror, which `exitBackfilling` may update a beat later.
    val priority = connectionPriorityFor(
        offloadActive = rawCaptureHigh || (link.connectionPriorityEnabled && history.backfilling),
        // #533: gated — the live stream does NOT escalate by default. See [escalateForLiveHr]: the
        // overnight continuous-HRV window keeps this armed for hours, and a 1 Hz stream gains nothing
        // from HIGH. The offload burst below is the case that actually wants the shorter interval.
        liveHrActive = livePersistence.realtimeArmed && deviceCommands.escalateForLiveHr,
        idleThrottleEnabled = idleThrottle,
    )
    // Deliberately NOT via safeGatt: a battery HINT must never tear the link down. safeGatt's policy
    // is "any throw ⇒ teardown", right for load-bearing writes/subscriptions but wrong here — a dead
    // binder is handled by the next real op, and skipping a priority request costs nothing. Swallow.
    try {
        ops.requestConnectionPriorityCompat(priority)
        link.rawCapturePriorityApplied = rawCaptureHigh
    } catch (t: Throwable) {
        log("connection-priority request failed (${t.javaClass.simpleName}); skipped")
    }
}

/**
 * Fire a preset haptic buzz on the strap.
 * Port of the Swift contract's `buzz(loops:)`:
 * RUN_HAPTICS_PATTERN(79) with payload `[patternId=2, loops, 0, 0, 0]`.
 * patternId=2 is the graduated alarm buzz the official WHOOP app uses.
 * Used by scheduled cues (intervals, Breathe, notification mirrors); for a user-facing
 * "buzz the strap now" action use [buzzStrapOnce] instead (#921).
 */
internal fun WhoopClientAssembly.buzz(loops: Int = 2) {
    val n = loops.coerceIn(0, 255)
    send(CommandNumber.RUN_HAPTICS_PATTERN, byteArrayOf(2, n.toByte(), 0, 0, 0))
    log("Buzz: patternId=2 loops=$n")
}

/**
 * One-shot user buzz (#921): the on-device-confirmed "vibrate the strap now" sequence, the twin
 * of Swift `BLEManager.buzzStrapOnce()`. RUN_HAPTICS_PATTERN(79) with `[patternId=2, loops=3,
 * 0, 0, 0]` followed by RUN_ALARM(68) `[0x01]` as a belt-and-suspenders; a bare pattern write is
 * exactly what a WHOOP 4.0 was reported ignoring on the iOS shortcut path, and the Live-screen
 * Buzz button used the same bare write here.
 *
 * Both writes are ACKNOWLEDGED (withResponse = true): a busy link can silently drop a
 * without-response write, which logs the command with no vibration.
 *
 * 5/MG: [send] remaps cmd 79 to the maverick 0x13 notify buzz (hardware-confirmed), but the
 * Android 5/MG allow-list does NOT include RUN_ALARM, so the follow-up is WHOOP 4.0 only here.
 * That gate is intentional and unchanged; the maverick buzz alone is the confirmed 5/MG one-shot.
 */
internal fun WhoopClientAssembly.buzzStrapOnce() {
    send(CommandNumber.RUN_HAPTICS_PATTERN, byteArrayOf(2, 3, 0, 0, 0), withResponse = true)
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        log("Buzz: one-shot fired (5/MG maverick buzz, acked)")
        return
    }
    send(CommandNumber.RUN_ALARM, byteArrayOf(0x01), withResponse = true)
    log("Buzz: one-shot fired (patternId=2 loops=3 + RUN_ALARM, acked)")
}

/**
 * Tell the strap to STOP an in-progress haptic pattern (#769). The Breathe biofeedback loop schedules
 * a stream of buzzes; ending the session stops scheduling NEW pulses but cannot recall a pattern the
 * strap is already mid-way through. If the link then drops mid-pattern, the strap's haptic/UI manager
 * can be left wedged with no app able to clear it. STOP_HAPTICS (cmd 122, payload [0x00]) is the
 * documented, reversible clear for WHOOP 4.0.
 *
 * WHOOP 5/MG CAVEAT: the 5/MG buzz rides the maverick 0x13 path (a one-shot, not a sustained pattern),
 * and we have NOT confirmed the 5/MG honours cmd 122 there. [send] does not allow-list 122 for the
 * 5/MG family, so on a 5/MG this is a no-op (logged "skipped"), not a guessed write. So it is
 * BEST-EFFORT: it reliably clears a wedged WHOOP 4.0; on a 5/MG the one-shot buzz already limits the
 * wedge and we deliberately do not invent an unverified stop opcode. Twin of Swift AppModel.stopHaptics.
 * Safe to call always (no-op when not connected or when the family doesn't accept it).
 */
internal fun WhoopClientAssembly.stopHaptics() {
    send(CommandNumber.STOP_HAPTICS, byteArrayOf(0))
    log("Stop haptics (cmd 122)")
}

/**
 * Haptic Clock (#460): buzz the current wall-clock time out on the strap so the user can read it
 * off their wrist without a screen. The pure, unit-tested [HapticClock] encoder turns now into an
 * ordered pulse list (long = a "ten", short = a "unit", in HH-tens / HH-units / MM-tens / MM-units
 * order); we then schedule each pulse with [handler].postDelayed, firing the EXISTING maverick
 * notification buzz ([buzz] → RUN_HAPTICS_PATTERN, remapped to cmd-0x13 on a 5/MG) at each pulse's
 * start. Only the SCHEDULE is new — the buzz itself is the hardware-confirmed one.
 *
 * [is24h] controls 12- vs 24-hour reading; a Settings toggle should supply it (default 12h). Public
 * so a Settings button can trigger it. Long-press / double-tap strap input is hardware-dependent and
 * not wired (no tap event is parsed yet — see the macOS hardwareUnverifiable note).
 *
 * Each WHOOP notification buzz is a fixed-length motor pulse, so we can't vary the on-time per pulse
 * from the app; instead a LONG pulse fires two stacked loops and a SHORT pulse one, which the wrist
 * feels as "longer vs shorter". Pulse-feel timing can only be confirmed on a real strap motor.
 */
internal fun WhoopClientAssembly.buzzTimeNow(is24h: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
    val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
    val minute = cal.get(java.util.Calendar.MINUTE)
    val pulses = HapticClock.pulses(hour, minute, is24h)
    if (pulses.isEmpty()) {
        log("Haptic Clock: nothing to buzz (00:00 in 24h form).")
        return
    }
    log("Haptic Clock: buzzing ${pulses.size} pulses for the current time (${if (is24h) "24h" else "12h"}).")
    // Walk the encoder's pulse list, converting each (durationMs,gapMs) into a scheduled buzz.
    // A long pulse is felt as a heavier buzz (2 stacked loops); a short pulse as a light one (1).
    var offsetMs = 0L
    for (pulse in pulses) {
        val loops = if (pulse.isLong) 2 else 1
        handler.postDelayed({ buzz(loops) }, offsetMs)
        offsetMs += (pulse.durationMs + pulse.gapMs).toLong()
    }
}

/**
 * Refresh the battery reading on demand ("Refresh battery", screen entry).
 *
 * Source is FAMILY-SPECIFIC (#77): on a WHOOP 4.0 the standard 0x2A19 characteristic is a STUB that
 * reports a constant 100, while the real charge only comes from the proprietary GET_BATTERY_LEVEL
 * command (COMMAND_RESPONSE, u16/10) — reading both flashed 100% before the true value corrected it.
 * So WHOOP 4 uses ONLY the command; WHOOP 5/MG uses ONLY 0x2A19 (its proprietary command isn't framed
 * — see send()). Mirrors macOS BLEManager.refreshBattery().
 */
/**
 * #520: read the strap's DIS identity so a WHOOP MG can be told apart from a plain 5.0.
 *
 * Post-handshake ONLY (a 5/MG refuses standard reads on an unencrypted link — the same reason the
 * battery read is deferred), 5/MG ONLY (a 4.0 issues no new reads at all), and ONCE per connection:
 * serial and hardware revision are immutable, so unlike the battery they are never re-polled.
 *
 * Android serializes GATT operations, so the two reads are CHAINED, not fired together — the
 * hardware-revision read is issued from [onInbound] once the serial lands. Firing both here would
 * silently drop the second. Read-only and non-fatal: any failure just leaves the variant UNKNOWN.
 */
internal fun WhoopClientAssembly.readDisIdentity(): Boolean {
    // Returns whether a read was actually ISSUED, so a caller can tell "the chain is running" from
    // "the chain never started". Every branch above the read is an exit that leaves nothing in
    // flight, and the unbonded offload probe waits on this answer — told `true` unconditionally it
    // would stand aside for a chain that does not exist and burn its whole budget for nothing.
    if (history.disRead) return false
    val g = link.gatt ?: return false
    if (link.connectedFamily == DeviceFamily.WHOOP4) return false
    if (link.gattOps == null) return false
    if (g.getService(DIS_SERVICE) == null) {
        log("DIS: service not offered — hardware variant stays unknown")
        diagnostics.activeLinkSession?.setDisState(com.noop.ble.ledger.LinkIdentity.DIS_NO_SERVICE)
        persistDiagnosticLinkIdentity()
        return false
    }
    return readNextDis(after = null)
}

/**
 * Issue the next DIS read after [after] (null starts the walk), one read per callback because Android
 * runs one GATT operation at a time. A characteristic the strap does not offer is skipped, at the head
 * of the walk as much as anywhere in it: a missing serial or hardware revision must not cost the model
 * and firmware behind it. Returns whether a read is now in flight.
 *
 * A read the stack does not ACCEPT ends the walk there with nothing in flight. [disRead] is set only
 * once a read has been accepted, so a link whose first read was turned away has not "read DIS".
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.readNextDis(after: UUID?): Boolean {
    val g = link.gatt ?: return false
    val ops = link.gattOps
    val service = g.getService(DIS_SERVICE)
    val next = if (ops == null || service == null) null else disNextReadable(DIS_READ_ORDER, after) { uuid ->
        val ch = service.getCharacteristic(uuid)
        ch != null && operations.allowsRead(uuid) && (ch.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0
    }
    val ch = next?.let { service?.getCharacteristic(it) }
    if (ops == null || ch == null) {
        endDisChain(refused = false)
        return false
    }
    if (operations.defer(ch) { readNextDis(after) }) return true
    if (!operations.submit(g, history.connectGeneration, GattOpKind.READ, ch, GattQueue.TIMEOUT_MS) {
            safeGatt("readCharacteristic(dis)") { ops.readCharacteristicCompat(ch) }
        }) {
        if (link.gatt == null) return false   // safeGatt tore the link down; there is no chain to end
        log("DIS: read of ${ch.uuid} was not accepted by the stack — identity read stops here")
        endDisChain(refused = false)
        return false
    }
    if (!history.disRead) {
        history.disRead = true
        diagnostics.activeLinkSession?.setDisAttempt(bonded = projection._state.value.encryptedBond)
    }
    link.disChainInFlight = true
    return true
}

/** The DIS walk is over, however it ended: release the queue (#1635) and write what the link learned. */
internal fun WhoopClientAssembly.endDisChain(refused: Boolean) {
    link.disChainInFlight = false
    if (!history.disRead && !refused) return   // nothing was ever read on this link
    diagnostics.activeLinkSession?.setDisState(disChainState(refused, history.disLanded.containsAll(DIS_IDENTITY_CHARS)))
    persistDiagnosticLinkIdentity()
}

/**
 * A characteristic read that came back with a failure status.
 *
 * Both `onCharacteristicRead` overloads used to drop a non-success status on the floor, so a refused
 * read produced no line at all — indistinguishable from one that was never issued. That is exactly the
 * ambiguity that made the CLIENT_HELLO failure unreadable for eleven weeks (#1635).
 *
 * Scoped to the DIS characteristics: they are the reads whose refusal is a FINDING (it would confirm
 * #490 on Android and mean the firmware cannot be had without a bond). A refusal is also latched per
 * device, so a strap that declines says so once instead of on every reconnect forever.
 */
internal fun WhoopClientAssembly.noteReadFailure(uuid: java.util.UUID, status: Int) {
    if (uuid !in DIS_CHARS) return
    log(disReadFailureLine(uuid.toString(), gattStatusLabel(status)))
    // Only an authentication or encryption status is the strap's answer. A timeout, a busy stack or a
    // read caught by a dropping link is transport: carry on down the chain, and latch nothing.
    if (!disFailureIsAuthRefusal(status)) {
        readNextDis(uuid)
        return
    }
    // The strap refused, so the chain is over with nothing further in flight — and #490's whole
    // subject is a strap that refuses. Left set, the unbonded offload probe would stand aside for its
    // full budget waiting on a chain that had already died.
    endDisChain(refused = true)
    // Report it, but do NOT latch it when WE put a pairing in flight on this link. The latch is
    // persisted per device and permanent, and a read issued into a link that is mid-encryption
    // negotiation can fail for reasons that have nothing to do with the strap's policy.
    if (!disFailureLatchesRefusal(status, link.explicitBondRequestedThisLink)) {
        log("DIS: not latching that refusal — a pairing was requested on this link, so the failure is" +
            " not attributable to the strap")
        return
    }
    runCatching {
        disRefusedPrefKey(link.lastDeviceAddress)?.let {
            context.getSharedPreferences(com.noop.prefs.NoopPrefs.NAME, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(it, true).apply()
        }
    }
}

/**
 * Schedule the unbonded DIS attempt on a link that will carry NO CLIENT_HELLO.
 *
 * Called from BOTH no-hello paths, and that is the point. There are two of them — the hello suppressed
 * after the give-up, and the hello deferred because an explicit pairing was just requested — and the
 * second one returns early, so scheduling this in only the first meant the DIS read never happened for
 * anyone running the pairing experiment. The two features shipped in the same build and were mutually
 * exclusive in exactly the configuration a tester would use.
 *
 * Both paths leave the same stable state: no handshake outstanding, watchdog cancelled, link holding.
 * That is the only state this read is safe to attempt in.
 */
internal fun WhoopClientAssembly.scheduleUnbondedDisRead() {
    runOnThisLink(BATTERY_ON_CONNECT_DELAY_MS * 2) { g -> readDisIdentityUnbonded(g) }
}

internal fun WhoopClientAssembly.readLinkRssi() {
    val g = link.gatt ?: return
    val ops = link.gattOps ?: return
    if (!operations.allowsRead() || operations.defer(GattOpKind.RSSI, ::readLinkRssi)) return
    operations.submit(g, history.connectGeneration, GattOpKind.RSSI, null, GattQueue.TIMEOUT_MS) {
        safeGatt("readRemoteRssi") { ops.readRemoteRssiCompat() }
    }
}

internal fun WhoopClientAssembly.refreshBattery() {
    if (dispatchGattCallback { refreshBattery() }) return
    val g = link.gatt
    if (g == null) {
        log("refreshBattery ignored — not connected")
        return
    }
    when (batterySource(link.familyEstablished, link.connectedFamily)) {
        BatterySource.DEFER -> {
            log("refreshBattery deferred — strap family not established yet")
            return
        }
        BatterySource.CUSTOM_COMMAND -> {
            send(CommandNumber.GET_BATTERY_LEVEL)
            return
        }
        BatterySource.STANDARD_CHAR -> Unit
    }
    val ops = link.gattOps ?: return
    val batt = g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_CHAR)
    if (batt != null && (batt.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
        // safeGatt: a dead binder here (radio off mid-link, #314) tears down instead of crashing.
        if (!operations.allowsRead(batt.uuid) || operations.defer(batt, ::refreshBattery)) return
        operations.submit(g, history.connectGeneration, GattOpKind.BATTERY, batt, GattQueue.TIMEOUT_MS) {
            safeGatt("readCharacteristic(battery)") { ops.readCharacteristicCompat(batt) }
        }
        log("Reading standard Battery Level (0x2A19)")
    } else {
        log("Battery Level read unavailable; relying on notifications")
    }
}

/**
 * Ask the strap what alarm it currently has stored (#1706). The reply lands on the command-notify
 * characteristic and is handled by the same GET_ALARM_TIME branch an arm's own follow-up read uses,
 * so it persists `alarm.lastReportedEpoch` + the RAW response bytes for the debug export.
 *
 * Port of Swift `BLEManager.getStrapAlarm`, which until now had no caller on either platform. It
 * exists here because the readback was otherwise only reachable by ARMING: a user whose alarm is off
 * could not produce the evidence needed to explain what their strap reports, and on Android arming
 * was the sole trigger.
 *
 * Not family-gated, unlike [armStrapAlarm] — but that is defensive, not a feature. [send] already
 * no-ops when nothing is connected, and only the 4.0 branch decodes the reply, so an errant call
 * costs one ignored write. The single caller today is the 4.0 side of the strap-alarm card, so the
 * 5/MG frame is NOT currently captured by anything; a caller could be added there if that layout
 * ever needs recording, and this method would not have to change.
 */
internal fun WhoopClientAssembly.getStrapAlarm() {
    send(CommandNumber.GET_ALARM_TIME, byteArrayOf(0x01))
    log("Alarm: requested current alarm time")
}

/**
 * Arm the strap's **firmware** alarm for [epochSec] (absolute UTC seconds). WHOOP 4.0 fires
 * at that instant even if the phone is asleep or NOOP is closed. SET_CLOCK is sent first so the
 * strap's RTC is UTC-correct (a wrong RTC fires the alarm at the wrong wall-clock time). The 4.0
 * payload is `[0x01] + u32 LE epoch + [0x00, 0x00] + [0x00, 0x00]` (9 bytes — see
 * [whoop4AlarmPayload]; the trailing two bytes are the haptic-mode field the official app sends,
 * added per @ujix's wire capture #535). Port of macOS `BLEManager.armStrapAlarm`. WHOOP 4.0; on
 * 5/MG `send()` uses the separate REVISION_4 path.
 */
internal fun WhoopClientAssembly.armStrapAlarm(epochSec: Long) {
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        // 5/MG SET_ALARM_TIME is REVISION_4 (the strap arms its own RTC alarm + fires the wake
        // haptic itself). One full wake chain was captured on an MG (#864, 2026-08-25) and a second
        // wake reported on a 5.0 without a log (#2464); neither has been shown to repeat, so this
        // stays off until the owner confirms it once in the sleep planner (#205), and no one relies on it by default.
        // The strap maintains its RTC from the connect handshake / history sync, so no SET_CLOCK
        // here. (PR #85, AlarmPayload)
        if (!MgCommandGate.strapAlarmConsent(context)) {
            log("Alarm: 5/MG firmware alarm needs the owner's confirmation in the sleep planner — not armed")
            return
        }
        send(CommandNumber.SET_ALARM_TIME, AlarmPayload.build(epochSec * 1000L))
        recordAlarmArm(epochSec)
        log(if (projection._state.value.connected) "Alarm: armed 5/MG rev4 EXPERIMENTAL (epoch $epochSec)"
            else "Alarm: queued 5/MG rev4 EXPERIMENTAL (epoch $epochSec) — strap not connected")
        return
    }
    sendSetClockBothForms()
    send(CommandNumber.SET_ALARM_TIME, whoop4AlarmPayload(epochSec))
    recordAlarmArm(epochSec)
    // #34: only claim "armed" when the strap is connected (the send actually went out); otherwise it's
    // queued and re-sent on the next connect.
    if (projection._state.value.connected) log("Alarm: armed (epoch $epochSec)")
    else log("Alarm: queued (epoch $epochSec) — strap not connected; will send on next connect")
    // Arm READBACK (#401 close-out): ask the strap what it now has armed (GET_ALARM_TIME, cmd 67) so
    // the strap log carries armed + strap-reports + fired as one decidable sequence in any future
    // "didn't buzz" report. WHOOP 4.0 ONLY (this branch): the 5/MG puffin readback semantics are
    // unverified. Log-only: handleFrame parses the cmd-67 COMMAND_RESPONSE defensively
    // ([whoop4ArmedAlarmEpoch]) and NEVER gates behaviour on it (the 4.0 response layout is
    // undocumented; unparseable replies log raw hex). Twin of macOS armStrapAlarm.
    send(CommandNumber.GET_ALARM_TIME, byteArrayOf(0x01))
}

/** #34: persist the last alarm arm for the debug export's Alarm block (sent epoch + when + whether the
 *  strap was connected when we sent it), so a "didn't buzz" report shows sent-vs-strap-reports. */
internal fun WhoopClientAssembly.recordAlarmArm(sentEpoch: Long) {
    runCatching {
        val editor = NoopPrefs.of(context).edit()
            .putLong("alarm.lastArmSentEpoch", sentEpoch)
            // #1706: WHICH strap this arm went to. Without it the export compares this epoch against
            // a readback that, on a multi-strap install, may have come from a different device.
            .putString("alarm.lastArmDeviceId", deviceId)
            .putLong("alarm.lastArmAt", System.currentTimeMillis())
            .putBoolean("alarm.lastArmConnected", projection._state.value.connected)
        // #34: live HR at the moment of the arm, purely to test a hypothesis raised on a reporter's
        // log — morning wake-up and morning short-horizon arms have fired reliably since v9.0.0, but
        // an identical evening short-horizon arm (same code path, same commands, no day/night branch
        // anywhere in armStrapAlarm) did not. One firmware-side explanation that would fit every
        // reported case: the physical alarm haptic might only fire while the strap's OWN sleep/rest
        // detection considers the wearer sleep-adjacent, independent of anything NOOP sends. This
        // doesn't prove or fix that — it's a free read of state already tracked live, logged so the
        // next reported failure (ideally an evening one) can be compared against the resting HR of
        // the successful arms already on file. Absent key means no HR had streamed yet at arm time.
        val hr = projection._state.value.heartRate
        if (hr != null) editor.putInt("alarm.lastArmHeartRate", hr) else editor.remove("alarm.lastArmHeartRate")
        editor.apply()
    }
}

/** Clear the strap's firmware alarm. Port of macOS `BLEManager.disableStrapAlarm`. */
internal fun WhoopClientAssembly.disableStrapAlarm() {
    // #730: report the OUTCOME, not the intent. [send] drops the write when the link isn't up and logs
    // "ignored — not connected", but this then logged "Alarm: disarmed" anyway — telling the user the
    // firmware alarm was cleared when the command never reached the strap, so a strap that IS armed
    // would still buzz. (reconcileStrapAlarm already re-runs on the bond edge, so a deferred disarm is
    // re-issued once the link is up — Android never had the iOS gap where that re-apply was skipped.)
    val willReach = deviceCommands.commandChannelReady
    val notSent = "Alarm: disarm NOT sent — not connected; will retry on connect (strap may still be armed)"
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        // 5/MG DISABLE_ALARM is REVISION_2 [0x02, 0xFF]. Sent unconditionally (clearing is safe
        // even if arming was gated off — a no-op on a strap with no alarm set). (PR #85)
        send(CommandNumber.DISABLE_ALARM, AlarmPayload.disableRev2())
        log(if (willReach) "Alarm: disarmed (5/MG rev2)" else notSent)
        return
    }
    send(CommandNumber.DISABLE_ALARM, byteArrayOf(0x01))
    log(if (willReach) "Alarm: disarmed" else notSent)
}

/**
 * Builds the 9-byte WHOOP 4.0 SET_ALARM_TIME (cmd 66) payload.
 * Layout: `[0x01] + u32 LE epoch + [0x00, 0x00]` subseconds + `[0x00, 0x00]` haptic-mode field.
 *
 * The earlier 7-byte form omitted the trailing two bytes; the strap ACKed it but never buzzed (#428).
 * @ujix's btsnoop capture of the official WHOOP app (#535) shows the official app always sends 9 bytes,
 * so we now match it. The buzz is confirmed on-device by the capture author (PR #535, 2026-06-20): a
 * real WHOOP 4.0 buzzes at the specified time with this 9-byte frame. That's one device/firmware, so
 * the Automations UI keeps a "keep a backup alarm" caveat for anything critical.
 * Pinned byte-for-byte by `Whoop4AlarmPayloadTest`.
 */
internal fun whoop4AlarmPayload(epochSec: Long): ByteArray {
    val e = epochSec.toInt()
    return byteArrayOf(
        0x01,
        (e and 0xFF).toByte(),
        ((e shr 8) and 0xFF).toByte(),
        ((e shr 16) and 0xFF).toByte(),
        ((e shr 24) and 0xFF).toByte(),
        0x00, 0x00, // subseconds (always 0 — minute-precision alarm)
        0x00, 0x00, // haptic-mode field required to actually buzz (official-app wire capture, #535)
    )
}

/**
 * The payload of a WHOOP 4.0 COMMAND_RESPONSE: the bytes after `[type,seq,cmd,origin_seq,result]`
 * (payload starts at absolute offset 9) up to the crc32 trailer at `length` (u16 LE at frame[1..2],
 * marking where the trailer starts - same envelope walk as the Swift `FrameRouter.advertisingName`).
 * null when the frame is too short to carry any payload. File-scope so it unit-tests without
 * constructing the Android-only BLE client (the [whoop4AlarmPayload] idiom).
 */
internal fun whoop4CommandResponsePayload(frame: ByteArray): ByteArray? {
    if (frame.size < 3) return null
    val length = (frame[1].toInt() and 0xFF) or ((frame[2].toInt() and 0xFF) shl 8)
    val start = 9   // SOF(1) + len(2) + crc8(1) + type,seq,cmd,origin_seq,result(5)
    if (length > frame.size || start >= length) return null
    return frame.copyOfRange(start, length)
}

/**
 * The 5/MG COMMAND_RESPONSE payload. Twin of Swift `commandResponsePayload(in:family: .whoop5)`.
 *
 * The 5/MG inner block starts at 8 rather than the 4.0's 4 (the "+4 shift"), so the payload begins at
 * 13: SOF(1) + len(2) + crc8(1) + the shift, then [type,seq,cmd,origin_seq,result](5). Kept as its own
 * function rather than a flag on the 4.0 one because reading a 5/MG frame with the 4.0 helper does not
 * fail — it returns four bytes of envelope dressed as payload, which is the failure mode that made
 * bhelm/noop#4 print REJECTED on a successful reboot.
 */
internal fun whoop5CommandResponsePayload(frame: ByteArray): ByteArray? {
    val length = Framing.payloadLimit(frame, DeviceFamily.WHOOP5)
    val start = 13
    if (start >= length) return null
    return frame.copyOfRange(start, length)
}

/**
 * #2338: the advertising name carried by a GET_ADVERTISING_NAME COMMAND_RESPONSE from a 5/MG.
 *
 * Printable ASCII out of the 5/MG payload, trimmed. Mirrors the shape of Swift
 * `FrameRouter.advertisingName`, but off [whoop5CommandResponsePayload] rather than the 4.0 envelope:
 * reading a 5/MG frame with the 4.0 helper does not fail, it returns four bytes of envelope dressed as
 * payload, which is the exact mistake bhelm/noop#4 was.
 *
 * null when the frame carries no payload; null ALSO when the payload holds no printable bytes at all,
 * which is the answer to "did the strap reply with something that is not a name". An empty string
 * would read as "the strap says its name is blank", a claim this cannot support.
 *
 * Pure and file-scope so the decode is unit-testable without a BLE stack, the [whoop4AlarmPayload]
 * idiom. What the bytes MEAN on a 5/MG is unverified: no strap has answered 141 yet, and this exists
 * to find out.
 */
internal fun advertisingNameFromWhoop5Response(frame: ByteArray): String? {
    val payload = whoop5CommandResponsePayload(frame) ?: return null
    val printable = payload.filter { it >= 32 && it < 127 }.toByteArray()
    if (printable.isEmpty()) return null
    return String(printable, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
}

/** Space-separated lowercase hex of a COMMAND_RESPONSE payload, for the raw-hex diagnostic fallback
 *  when a readback payload doesn't decode. null when the frame carries no payload. */
internal fun whoop4AlarmReadbackPayloadHex(frame: ByteArray): String? =
    whoop4CommandResponsePayload(frame)?.takeIf { it.isNotEmpty() }
        ?.joinToString(" ") { "%02x".format(it) }

/** Plausibility gate for a readback epoch: a real armed alarm is near-now, so anything outside
 *  2017..2100 (1_500_000_000 to 4_102_444_800, inclusive) is garbage or a strap with no alarm armed -
 *  the caller falls back to the raw-hex line rather than logging a misleading date. */
internal fun isPlausibleAlarmEpoch(epoch: Long): Boolean = epoch in 1_500_000_000L..4_102_444_800L

/**
 * Extract the armed-alarm epoch from a GET_ALARM_TIME (cmd 67) COMMAND_RESPONSE, defensively (#401
 * close-out). The WHOOP 4.0 response layout is UNDOCUMENTED, so this tries the shapes the firmware has
 * been seen to answer with - the 11-byte GET readback captured on fw 41.17.6.0
 * (`[form 0x01][stored flag][u32 LE epoch][00 00][04 00 20]`, epoch at offset 2) first, then the
 * SET_ALARM_TIME mirror (`[form 0x01][u32 LE epoch]…`, matching the 9-byte payload we arm with), then
 * a bare leading u32 LE - and accepts a candidate only when it passes [isPlausibleAlarmEpoch].
 * Anything else returns null and the caller logs raw hex instead.
 * Pinned by `AlarmReadbackDecodeTest`; twin of the Swift `FrameRouter.armedAlarmEpoch`.
 */
internal fun whoop4ArmedAlarmEpoch(frame: ByteArray): Long? {
    val payload = whoop4CommandResponsePayload(frame) ?: return null
    fun u32le(at: Int): Long? {
        if (payload.size < at + 4) return null
        return (payload[at].toLong() and 0xFFL) or
            ((payload[at + 1].toLong() and 0xFFL) shl 8) or
            ((payload[at + 2].toLong() and 0xFFL) shl 16) or
            ((payload[at + 3].toLong() and 0xFFL) shl 24)
    }
    // The GET readback (fw 41.17.6.0, three arm/readback captures 2026-08-26..28, #34/#1706): the
    // epoch sits ONE byte further than in the SET mirror, because the readback carries a stored flag
    // (0x00 = nothing stored, 0x01 = stored) the arm payload does not. The mirror-offset read of this
    // shape returns the epoch's LOW THREE bytes shifted up a byte, plus the flag — wrong by roughly
    // 256x and free to land anywhere in u32 range. In all three captures it landed on a 2045 date
    // INSIDE the 2017..2100 plausibility window (an arm for 2026-08-26 read back as 2045-09-24), so
    // the gate did not catch it and a MISMATCH was counted against a strap whose register is fine. So
    // on this shape the mirror offsets are known-wrong and must NOT be tried: offset 2 decodes, or
    // the payload falls to the raw-hex line.
    if (payload.size == 11 && payload[0] == 0x01.toByte()) {
        return u32le(2)?.takeIf { isPlausibleAlarmEpoch(it) }
    }
    if (payload.isNotEmpty() && payload[0] == 0x01.toByte()) {
        u32le(1)?.takeIf { isPlausibleAlarmEpoch(it) }?.let { return it }
    }
    return u32le(0)?.takeIf { isPlausibleAlarmEpoch(it) }
}

/**
 * True when a GET_ALARM_TIME readback explicitly reports NO alarm stored — the epoch field decodes to
 * 0 in the same shapes [whoop4ArmedAlarmEpoch] reads (the 11-byte GET readback `[0x01][flag][u32=0]…`
 * first — the #34 field-report payload `01 00 00 00 00 00 00 00 04 00 20` is exactly this shape with
 * the stored flag 0x00 — then the SET-mirror `[0x01][u32=0]`, then a bare leading `u32=0`). This is
 * the strap's "nothing armed" sentinel, distinct from a genuinely unparseable
 * payload: an arm the strap silently dropped reads back as epoch 0, so labelling it "unrecognised" hid
 * the real signal (#34). Only consulted AFTER [whoop4ArmedAlarmEpoch] returns null. Twin of the Swift
 * `FrameRouter.readbackReportsNoAlarm`; pinned by `AlarmReadbackDecodeTest`.
 */
internal fun whoop4ReadbackReportsNoAlarm(frame: ByteArray): Boolean {
    val payload = whoop4CommandResponsePayload(frame) ?: return false
    fun u32le(at: Int): Long? {
        if (payload.size < at + 4) return null
        return (payload[at].toLong() and 0xFFL) or
            ((payload[at + 1].toLong() and 0xFFL) shl 8) or
            ((payload[at + 2].toLong() and 0xFFL) shl 16) or
            ((payload[at + 3].toLong() and 0xFFL) shl 24)
    }
    if (payload.size == 11 && payload[0] == 0x01.toByte()) {
        return u32le(2)?.let { it == 0L } ?: false
    }
    if (payload.isNotEmpty() && payload[0] == 0x01.toByte()) {
        return u32le(1)?.let { it == 0L } ?: false
    }
    return u32le(0)?.let { it == 0L } ?: false
}

/** Local wall-clock render for the readback log line ("EEE HH:mm zzz", the armStrapAlarm idiom on the
 *  Swift side) so the armed + strap-reports lines read as one sequence. */
internal fun alarmReadbackLocalTime(epochSec: Long): String =
    java.text.SimpleDateFormat("EEE HH:mm zzz", java.util.Locale.US)
        .format(java.util.Date(epochSec * 1000L))
