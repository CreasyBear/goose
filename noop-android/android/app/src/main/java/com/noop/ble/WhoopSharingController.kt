package com.noop.ble

import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.DeviceConfigWriteGate
import com.noop.protocol.GenericHrProfileGate
import com.noop.protocol.StrapSharing
import com.noop.protocol.BroadcastHrGateReport
import com.noop.protocol.Whoop5Config
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class WhoopSharingControllerState(private val a: WhoopClientAssembly) {
    /**
     * Prefs key: the device id an unsent OFF is waiting for, or absent when none waits.
     *
     * Stored rather than held in memory, because the case that creates these wishes is exactly the one that
     * loses memory: a wearer switches sharing off in the evening with the strap out of range and closes the
     * app. An in-memory wish would be gone before the strap is ever seen again, which is the same silent
     * loss this whole change exists to remove, moved one step later.
     */
    internal val pendingSharingOffKey = "ble.sharingPendingOffDeviceId"

    /** Prefs key: the last sharing state READ BACK from the strap, absent when it was never read. */
    internal val lastSharingStateKey = "ble.sharingLastKnownOn"

    /** Prefs key: when that reading was taken (epoch millis). */
    internal val lastSharingReadAtKey = "ble.sharingLastKnownAt"

    /**
     * A wish that arrived while another device-config write was being verified, replayed when that one
     * finishes. In memory only: it is seconds old by construction, and the stored wish above covers the
     * case that outlives the process.
     */
    @Volatile
    internal var deferredSharingWish: Boolean? = null

    internal val _strapSharingOn = MutableStateFlow<Boolean?>(null)

    /**
     * Whether the strap is broadcasting its heart rate to anything in range — the strap's OWN answer, not
     * what the app's switch says.
     *
     * Three states, and the third is the point: null means nobody has asked this strap, which is NOT "off".
     * Twin of Swift `LiveState.strapSharingOn`.
     */
    val strapSharingOn: StateFlow<Boolean?> = _strapSharingOn.asStateFlow()

    /** True while a standalone sharing READ is waiting for its reply; the send allowlist consults it. */
    @Volatile
    internal var sharingReadInFlight = false

    /** @Volatile like the flag beside it, and for the same reason: [readStrapSharingState] runs on the
     *  main thread (the screen, the button) while the timeout closure runs on the BLE handler thread. A
     *  stale read of this counter there would make a live timeout mistake itself for a cancelled one, skip
     *  clearing the flag, and strand every later read behind its own in-flight guard until the process
     *  restarts. The Swift twin needs no equivalent: both of its sides run on the main queue. */
    @Volatile
    internal var sharingReadStep = 0

    /** Non-null only while a Broadcast-HR write is being verified (#1061) — same single-flight discipline
     *  as the ECG gate. The send allowlist consults it so the 121 read-back can go out; the frame router
     *  routes the ack + read-back replies here. Log-surfaced only (no LiveState). */
    internal var broadcastHrGateReport: BroadcastHrGateReport? = null

    internal var broadcastHrGateStep = 0

    /** Settle before the read-back (the spacing the R22 sequence uses) and the read-back reply window. */
    internal val ecgGateSettleMs = 200L

    internal val ecgGateReadBackTimeoutMs = 8_000L
}

/** Make the strap advertise as a standard BLE HR sensor. WHOOP 4 uses its reversible
 * TOGGLE_GENERIC_HR_PROFILE command; WHOOP 5/MG keeps the existing device-config path. */
internal fun WhoopClientAssembly.setBroadcastHr(on: Boolean) {
    applyStrapSharing(on, WhoopBleClient.StrapSharingWriteSource.USER_SWITCH)
}

/**
 * "Stop sharing on the strap" — the Data sources card's button, which sends the OFF write whatever the
 * stored switch says.
 *
 * The switch alone cannot reach a strap that is already stranded: the flag lives ON THE STRAP and
 * survives a reinstall, a new phone, cleared app data, or an OFF that was dropped because the strap was
 * out of range. In every one of those the app's switch already reads off, so there is nothing left to
 * flip while the strap keeps broadcasting a heart rate once a second, for days. This is that missing
 * verb: user-initiated, idempotent, and OFF-only, so it can never start anything.
 */
internal fun WhoopClientAssembly.stopStrapSharingOnStrap() {
    applyStrapSharing(false, WhoopBleClient.StrapSharingWriteSource.STOP_BUTTON)
}

/** The one funnel every sharing write goes through, so the two directions cannot drift apart again. */
internal fun WhoopClientAssembly.applyStrapSharing(on: Boolean, source: WhoopBleClient.StrapSharingWriteSource) {
    if (dispatchGattCallback { applyStrapSharing(on, source) }) return
    // The wearer's latest intent wins over anything remembered, and it wins BEFORE the write is even
    // attempted: a stale OFF left over from last week must not be replayed at the next connect against
    // somebody who has since switched sharing back on.
    if (on) clearPendingSharingOff()
    val s = projection._state.value
    if (!s.connected || !s.bonded) {
        noteUnsentSharingWish(on, source, "connect and bond the strap first"); return
    }
    if (link.connectedFamily == DeviceFamily.WHOOP4) {
        // NOT split on a 4.0: there is no advertising key on that family, so opcode 14 IS the broadcast
        // switch there (#181, the Garmin path). Splitting it would leave a 4.0 with no off switch at
        // all, which is the very fault this change exists to remove.
        send(CommandNumber.TOGGLE_GENERIC_HR_PROFILE, byteArrayOf(if (on) 1.toByte() else 0.toByte()))
        log(
            "Broadcast HR: WHOOP 4 ${if (on) "enable" else "disable"} command sent (14) " +
                "[${source.label}]; effect not confirmed.",
        )
        if (!on) clearPendingSharingOff()
        return
    }
    if (link.connectedFamily != DeviceFamily.WHOOP5) {
        noteUnsentSharingWish(on, source, "strap family is not known yet"); return
    }
    // Mutually exclusive with the ECG gate: both verify over the SAME 121 read-back opcode, so if both
    // were in flight one strap reply would be consumed by both handlers and cross-contaminate the other's
    // verdict (its key isn't echoed → a spurious notClaimed). Only one device-config write verifies at once.
    //
    // MOVED AHEAD of the opcode-14 send (2026-11-15). It used to sit after it, on the reasoning that
    // opcode 14 needs no read-back and so cannot collide — true of the collision, but it made the two
    // writes separable: a toggle landing inside another verification switched the SERVICE and returned
    // before the advertising flag, leaving the strap half-applied with nothing to repair it and a
    // switch claiming one state for two settings. Both writes now live or die together, and a wish that
    // arrives mid-verification is held rather than half-applied.
    if (sharing.broadcastHrGateReport != null || probes.ecgGateReport != null) {
        sharing.deferredSharingWish = on
        log(
            "Broadcast HR: a device-config write is already being verified — holding this " +
                "${if (on) "ON" else "OFF"} [${source.label}] until it finishes.",
        )
        return
    }
    // The asymmetry, resolved once in the pure twin rather than by an `if (on)` here: ON may write both
    // settings, OFF writes the advertising flag and never the service.
    val plan = StrapSharing.plan(on)
    if (plan.writesService) {
        // Consult the same gate send() consults, so a refusal is logged rather than silent (#1061's
        // lesson, applied to the new clause).
        val hrProfileBody = GenericHrProfileGate.body(on)
        if (GenericHrProfileGate.admitsSend(
                opcode = GenericHrProfileGate.TOGGLE_GENERIC_HR_PROFILE_CMD,
                payload = hrProfileBody,
                broadcastHrOptIn = puffinExperiment.broadcastHr,
                serviceOptIn = puffinExperiment.standardHrService,
            )
        ) {
            send(CommandNumber.TOGGLE_GENERIC_HR_PROFILE, hrProfileBody)
            log(
                "Broadcast HR: TOGGLE_GENERIC_HR_PROFILE(14) ${if (on) "01" else "00"} sent to the 5/MG " +
                    "(experimental, untried on this family); the ack proves nothing — waiting for the " +
                    "strap's own ${GenericHrProfileGate.ENABLED_EVENT}/" +
                    "${GenericHrProfileGate.DISABLED_EVENT} event.",
            )
        } else {
            // "strap unchanged" would be FALSE here: the device-config write below runs either way, so
            // only this command's own effect can be denied. Only the ON direction can reach this branch.
            log(
                "Broadcast HR: TOGGLE_GENERIC_HR_PROFILE(14) REFUSED by the 5/MG send gate — the standard " +
                    "heart-rate service was not touched by this command; the device-config write still runs.",
            )
        }
    } else {
        log(
            "Broadcast HR: the standard heart-rate service is deliberately left alone on an OFF — it is " +
                "what NOOP's own live heart rate, R-R stream and link watchdog read, and stopping a " +
                "broadcast is not a request to lose those.",
        )
    }
    val payload = byteArrayOf(0x01) +
        Whoop5Config.deviceConfigBody(DeviceConfigWriteGate.BROADCAST_HR_KEY, DeviceConfigWriteGate.value(on))
    // #1061: send() SILENTLY drops a command the 5/MG gate refuses, so consult the SAME gate and log
    // honestly instead of a fire-and-forget "wrote". (The gate's OFF-write fix means the disable is now
    // admitted; this keeps the log truthful if a write is ever refused.)
    if (!DeviceConfigWriteGate.admitsSend(
            opcode = CommandNumber.SET_DEVICE_CONFIG.rawValue,
            payload = payload,
            ecgGateOptIn = puffinExperiment.ecgRawData,
            isMG = whoop5Variant().isMG,
            broadcastHrOptIn = puffinExperiment.broadcastHr,
        )
    ) {
        log("Broadcast HR: write whoop_live_hr_in_adv_ind_pkt=" + (if (on) "1" else "0") +
            " REFUSED by the 5/MG send gate — strap unchanged.")
        noteUnsentSharingWish(on, source, "the send gate refused the write")
        return
    }
    // The wish is spent the moment its write is on the wire. Not when the read-back confirms: a
    // remembered wish that survived its own successful send would be replayed on the next connect, and
    // a wearer who had since switched sharing back ON would have it cleared under them.
    if (!on) clearPendingSharingOff()
    // #1061: write, then READ IT BACK — the ack is not the proof. A reporter on FW 50.36.2.0 saw the
    // flag written yet the strap never advertised 0x180D, with no way to tell "accepted but not
    // advertised" from "write ignored". The 121 read-back settles that, same discipline as the ECG gate.
    val report = BroadcastHrGateReport(on)
    sharing.broadcastHrGateReport = report
    log(
        "Broadcast HR: writing ${DeviceConfigWriteGate.BROADCAST_HR_KEY}=" +
            "'${DeviceConfigWriteGate.valueString(on)}' via SET_DEVICE_CONFIG_VALUE(119); the ack is NOT " +
            "the result — a GET_DEVICE_CONFIG_VALUE(121) read-back follows.",
    )
    val sentShare = send(CommandNumber.SET_DEVICE_CONFIG, payload, withResponse = true)
    if (!sentShare) {
        sharing.broadcastHrGateReport = null
        noteUnsentSharingWish(on, source, "the send/snapshot gate refused the write")
        return
    }

    sharing.broadcastHrGateStep += 1
    val armed = sharing.broadcastHrGateStep
    handler.postDelayed({
        if (sharing.broadcastHrGateReport == null || sharing.broadcastHrGateStep != armed) return@postDelayed
        send(CommandNumber.GET_DEVICE_CONFIG_VALUE, DeviceConfigReadProbe.requestBody(DeviceConfigWriteGate.BROADCAST_HR_KEY))
        handler.postDelayed(readBack@{
            if (sharing.broadcastHrGateReport == null || sharing.broadcastHrGateStep != armed) return@readBack
            sharing.broadcastHrGateReport?.noteReadBackTimeout((sharing.ecgGateReadBackTimeoutMs / 1000).toInt())
            finishBroadcastHrWrite()
        }, sharing.ecgGateReadBackTimeoutMs)
    }, sharing.ecgGateSettleMs)
}

/**
 * A sharing write that did not reach the strap. An OFF is REMEMBERED, an ON is only logged.
 *
 * The asymmetry matches the one in [StrapSharing]: an unsent ON is harmless and the connect path
 * re-asserts it anyway, while an unsent OFF is the defect — the stored switch has already flipped, so
 * without this the wearer is left with a control that reads off and a strap that broadcasts for ever.
 *
 * Keyed on [deviceId], the client's own resolved active strap, which is the synchronous twin of what
 * the Swift side reads out of the registry.
 */
internal fun WhoopClientAssembly.noteUnsentSharingWish(on: Boolean, source: WhoopBleClient.StrapSharingWriteSource, why: String) {
    if (on) {
        // Say only what is true. "It is re-applied on the next connect" holds while the opt-in is on,
        // and the one branch that refuses an ON is the opt-in being OFF — so the old wording promised
        // a retry exactly where there would be none.
        val retry = if (puffinExperiment.broadcastHr) {
            "it is re-applied on the next connect."
        } else {
            "it is NOT retried — the sharing switch is off."
        }
        log("Broadcast HR: $why — the ON was not sent [${source.label}]; $retry")
        return
    }
    runCatching { NoopPrefs.of(context).edit().putString(sharing.pendingSharingOffKey, deviceId).apply() }
    log(
        "Broadcast HR: $why — the OFF was not sent [${source.label}]; remembered for $deviceId and " +
            "sent the next time that strap connects.",
    )
}

/** Forget a remembered OFF. Called when its write goes out, and when sharing is switched back on. */
internal fun WhoopClientAssembly.clearPendingSharingOff() {
    runCatching { NoopPrefs.of(context).edit().remove(sharing.pendingSharingOffKey).apply() }
}

/**
 * Replay a remembered OFF on the strap it was made for. Called once per connect, after the bond.
 *
 * This is NOT the automatic reconciliation that was deliberately rejected: nothing is written to a
 * strap whose wearer did not ask for it. The wish exists only because somebody pressed the switch and
 * the write could not go out at that moment.
 */
internal fun WhoopClientAssembly.applyPendingSharingWishIfAny() {
    if (dispatchGattCallback { applyPendingSharingWishIfAny() }) return
    val pending = runCatching { NoopPrefs.of(context).getString(sharing.pendingSharingOffKey, null) }.getOrNull()
    if (!StrapSharing.pendingApplies(pending, deviceId)) return
    log("Broadcast HR: replaying the OFF this strap was waiting for.")
    applyStrapSharing(false, WhoopBleClient.StrapSharingWriteSource.PENDING_WISH)
}

/** Replay a wish that was held while another device-config write was being verified. */
internal fun WhoopClientAssembly.applyDeferredSharingWishIfAny() {
    val wish = sharing.deferredSharingWish ?: return
    sharing.deferredSharingWish = null
    log("Broadcast HR: the held ${if (wish) "ON" else "OFF"} can go out now.")
    applyStrapSharing(wish, WhoopBleClient.StrapSharingWriteSource.DEFERRED_WISH)
}

/**
 * Record what the strap said about sharing: the only statement this app treats as the state.
 *
 * Never inferred from the stored switch, and never from a write's acknowledgement. Both have been wrong
 * in the field, which is how a strap ends up broadcasting for days behind a control that reads off.
 */
internal fun WhoopClientAssembly.noteStrapSharingState(on: Boolean) {
    runCatching {
        NoopPrefs.of(context).edit()
            .putBoolean(sharing.lastSharingStateKey, on)
            .putLong(sharing.lastSharingReadAtKey, System.currentTimeMillis())
            .apply()
    }
    sharing._strapSharingOn.value = on
}

/**
 * Ask the strap whether it is sharing — a READ, which changes nothing on it.
 *
 * Deliberately NOT on every connect. The decision was that NOOP sends the strap nothing unasked, and
 * while a read cannot alter a setting it is still traffic every wearer would pay for. This runs when
 * somebody opens the sharing card or presses its button, which is exactly when the answer is wanted.
 */
internal fun WhoopClientAssembly.readStrapSharingState() {
    if (dispatchGattCallback { readStrapSharingState() }) return
    val s = projection._state.value
    if (!s.connected || !s.bonded) {
        log("Sharing: connect the strap first — nothing was read."); return
    }
    if (link.connectedFamily != DeviceFamily.WHOOP5) {
        log("Sharing: only a 5/MG keeps this as a readable setting — nothing was read."); return
    }
    // Never alongside a device-config WRITE being verified. Both would be waiting on a reply to the
    // same 121 opcode, and each handler would take the first one as the answer to its own request —
    // the cross-contamination the single-flight guard in applyStrapSharing exists to prevent, which
    // this read walked straight around when it was added. A write carries its own read-back anyway,
    // and finishBroadcastHrWrite records the state from it, so nothing is lost by standing aside.
    if (sharing.broadcastHrGateReport != null || probes.ecgGateReport != null) {
        log("Sharing: a device-config write is being verified — its own read-back answers this."); return
    }
    if (sharing.sharingReadInFlight) return
    sharing.sharingReadInFlight = true
    sharing.sharingReadStep += 1
    val armed = sharing.sharingReadStep
    send(
        CommandNumber.GET_DEVICE_CONFIG_VALUE,
        DeviceConfigReadProbe.requestBody(DeviceConfigWriteGate.BROADCAST_HR_KEY),
    )
    handler.postDelayed({
        if (!sharing.sharingReadInFlight || sharing.sharingReadStep != armed) return@postDelayed
        sharing.sharingReadInFlight = false
        // Silence leaves the stored state untouched: "we did not hear" is not "it is off", and writing
        // an answer we never got is the readout this change exists to stop.
        log(
            "Sharing: the strap did not answer the read inside " +
                "${sharing.ecgGateReadBackTimeoutMs / 1000}s — what is known about it is unchanged.",
        )
    }, sharing.ecgGateReadBackTimeoutMs)
}

/**
 * A 121 reply that belongs to the standalone sharing read. In-flight-guarded, so it no-ops on every
 * other frame and never competes with the write gates' own read-backs.
 */
internal fun WhoopClientAssembly.handleStrapSharingRead(parsed: DeviceConfigReadProbe.Parsed) {
    if (!sharing.sharingReadInFlight) return
    val response = parsed.value
    sharing.sharingReadInFlight = false
    if (response == null) {
        log("Sharing: the read could not be decoded (${parsed.failure}) — what is known about it is unchanged.")
        return
    }
    // The strap must have echoed OUR key with a value. A refusal, a failure result or a reply that
    // claims neither is not an answer about sharing, and recording it as one would be the
    // "not claimed read as off" trap this whole change exists to close.
    val stored = response.valueFor(DeviceConfigWriteGate.BROADCAST_HR_KEY)
    if (response.isUnsupported || response.isFailure || (response.resultCode != null && !response.isSuccess) || stored == null) {
        log(
            "Sharing: the strap answered the read without claiming " +
                "${DeviceConfigWriteGate.BROADCAST_HR_KEY} — nothing can be said about it.",
        )
        return
    }
    val on = stored == DeviceConfigWriteGate.ENABLED_VALUE
    noteStrapSharingState(on)
    log(
        "Sharing: the strap says ${DeviceConfigWriteGate.BROADCAST_HR_KEY}='${stored.toChar()}' — " +
            "it is ${if (on) "BROADCASTING its heart rate continuously" else "not sharing"}.",
    )
}

/**
 * The Test Centre's own control for the standard heart-rate service (0x180D/0x2A37), separate from
 * sharing.
 *
 * It exists because [StrapSharing] stopped the OFF direction of the sharing switch from touching the
 * service: the ON direction can still switch it on, so without a control of its own this app would be
 * able to set something on a wearer's strap that nothing could set back. That is the reversibility test
 * the BLE safety contract applies, and it is not met by "the vendor app can" — that app pulls a
 * firmware update and locks the strap out of NOOP.
 *
 * Switching the service OFF takes away this app's own live heart rate and its link watchdog, so this
 * belongs in the Test Centre behind its own switch rather than beside a wearer-facing one.
 */
internal fun WhoopClientAssembly.setStandardHrService(on: Boolean) {
    val s = projection._state.value
    if (!s.connected || !s.bonded) {
        log("HR service: connect and bond the strap first — ignored."); return
    }
    val body = GenericHrProfileGate.body(on)
    if (!GenericHrProfileGate.admitsSend(
            opcode = GenericHrProfileGate.TOGGLE_GENERIC_HR_PROFILE_CMD,
            payload = body,
            broadcastHrOptIn = puffinExperiment.broadcastHr,
            serviceOptIn = puffinExperiment.standardHrService,
        )
    ) {
        log("HR service: TOGGLE_GENERIC_HR_PROFILE(14) REFUSED by the send gate — the strap was not touched.")
        return
    }
    send(CommandNumber.TOGGLE_GENERIC_HR_PROFILE, body)
    log(
        "HR service: TOGGLE_GENERIC_HR_PROFILE(14) ${if (on) "01" else "00"} sent; the ack proves " +
            "nothing — waiting for the strap's own ${GenericHrProfileGate.ENABLED_EVENT}/" +
            "${GenericHrProfileGate.DISABLED_EVENT} event.",
    )
}

internal fun WhoopClientAssembly.finishBroadcastHrWrite() {
    val report = sharing.broadcastHrGateReport ?: return
    sharing.broadcastHrGateReport = null
    log("Broadcast HR (#1061):\n${report.render()}")
    // A CONFIRMED read-back is the strap stating its own value, which is the one thing this app may
    // record as the state. Every other verdict — unchanged, notClaimed, refused, silent — leaves what
    // is known untouched rather than writing an assumption over it.
    val stored = report.storedValue
    if (report.verdict == BroadcastHrGateReport.Verdict.CONFIRMED && stored != null) {
        noteStrapSharingState(stored == DeviceConfigWriteGate.valueString(true))
    }
    applyDeferredSharingWishIfAny()
}

/** The write's own COMMAND_RESPONSE — recorded, never the proof. Routed here when a 119 reply lands
 *  while a Broadcast-HR write is being verified. */
internal fun WhoopClientAssembly.handleBroadcastHrGateWriteAck(frame: ByteArray, cmdOff: Int) {
    if (sharing.broadcastHrGateReport == null) return
    val resultIndex = cmdOff + 2
    val code = if (frame.size > resultIndex) frame[resultIndex].toInt() and 0xFF else null
    sharing.broadcastHrGateReport?.noteWriteAck(code)
}

/** The 121 read-back — the ONLY thing that decides the verdict. */
internal fun WhoopClientAssembly.handleBroadcastHrGateReadBack(parsed: DeviceConfigReadProbe.Parsed) {
    val report = sharing.broadcastHrGateReport ?: return
    val value = parsed.value
    if (value != null) {
        if (value.isFailure || value.isUnsupported) {
            report.noteReadRefused(value)
        } else if (value.isSuccess || value.resultCode == null) {
            report.noteReadBack(value)
            if (value.isSuccess && value.valueFor(DeviceConfigWriteGate.BROADCAST_HR_KEY) != null &&
                report.requested == DeviceConfigWriteGate.valueString(false)) {
                verifyMgConfigRestoration(setOf(DeviceConfigWriteGate.BROADCAST_HR_KEY))
            }
        } else return
    } else {
        report.noteReadBackFailure(parsed.failure!!)
    }
    finishBroadcastHrWrite()
}
