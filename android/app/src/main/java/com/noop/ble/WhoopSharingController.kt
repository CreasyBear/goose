package com.noop.ble

import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.DeviceConfigWriteGate
import com.noop.protocol.GenericHrProfileGate
import com.noop.protocol.StrapSharing
import com.noop.protocol.BroadcastHrGateReport
import com.noop.protocol.Whoop5Config
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow

private const val WAITS_LOCKED = "writes to strap settings are off"
private const val WAITS_REFUSED = "this strap does not take the setting now"
private const val WAITS_ITS_TURN = "another strap setting is being checked"
private const val WAITS_FOR_BROADCAST = "turn on the broadcast above first"

/** The connect's own commands go first. */
private const val WAITING_WISHES_DELAY_MS = 4_000L

internal class WhoopSharingControllerState(private val a: WhoopClientAssembly) {
    /** Why a wish did not go out when it was last tried, by its setting. Only for the words under the switch. */
    internal var reportStrap: String? = null
    internal var reportGeneration = -1
    internal var serviceRevision = -1L
    internal val why = ConcurrentHashMap<StrapSetting, String>()

    /** The settings whose last wish the phone could not write to its disk. */
    internal val lost: MutableSet<StrapSetting> = ConcurrentHashMap.newKeySet()

    /** What the two switches show ([strapSwitchOf]). */
    internal val broadcastSwitch by lazy { MutableStateFlow(shown(StrapSetting.BROADCAST)) }
    internal val serviceSwitch by lazy { MutableStateFlow(shown(StrapSetting.HR_SERVICE)) }

    /** The settings that the strap was asked for on this link and did not say. */
    internal val unread: MutableSet<StrapSetting> = ConcurrentHashMap.newKeySet()

    internal fun shown(setting: StrapSetting) =
        strapSwitchOf(a.strapSetting(setting), why[setting], setting in lost, setting in unread)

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

/** The tap on "Broadcast heart rate". On a 5/MG it switches the heart-rate service on as well ([lendServiceToBroadcast]). */
internal fun WhoopClientAssembly.setBroadcastHr(on: Boolean) = askStrapSetting(StrapSetting.BROADCAST, on)

/**
 * The tap on the standard heart-rate service (0x180D/0x2A37), which is separate from sharing. The broadcast can switch it on
 * and puts back only what it changed, so it has a switch of its own: what this app can set on a strap it must be able to set
 * back. What is tapped here is the user's own choice, and the broadcast does not change that.
 * Off takes away this app's own live heart rate and its link watchdog, so the switch is in Diagnostics.
 */
internal fun WhoopClientAssembly.setStandardHrService(on: Boolean) = askStrapSetting(StrapSetting.HR_SERVICE, on)

/** The wish is on the disk before anything is sent, so neither a lost link nor a closed app forgets it. */
private fun WhoopClientAssembly.askStrapSetting(setting: StrapSetting, on: Boolean) {
    if (dispatchGattCallback { askStrapSetting(setting, on) }) return
    val connected = projection._state.value.connected
    // On a 4.0 both switches are one setting, so a tap on either is a tap on both.
    for (same in if (connected && link.connectedFamily == DeviceFamily.WHOOP4) StrapSetting.entries else listOf(setting)) {
        sharing.why.remove(same)
        noteStrapSetting(same) { if (same == StrapSetting.HR_SERVICE) it.chosenByUser(on) else it.asked(on) }
        if (same in sharing.lost) return
        strapSetting(same).let { it.wish ?: it.said }?.let { consentTo(same, it) }
    }
    sendStrapSettingWish(setting)
}

/** The send gates let an "on" out only while the user wants it. */
private fun WhoopClientAssembly.consentTo(setting: StrapSetting, on: Boolean) = when (setting) {
    StrapSetting.BROADCAST -> puffinExperiment.broadcastHr = on
    StrapSetting.HR_SERVICE -> puffinExperiment.standardHrService = on
}

/** Every change of what is known of a setting goes through here: kept, then shown. */
private fun WhoopClientAssembly.noteStrapSetting(setting: StrapSetting, change: (StrapSettingState) -> StrapSettingState) {
    val state = change(strapSetting(setting))
    if (keepStrapSetting(setting, state)) {
        sharing.lost.remove(setting)
    } else {
        sharing.lost.add(setting)
        log("Strap setting ${setting.key}: the phone could not write what is known of it (${state.stored()})")
    }
    showStrapSetting(setting)
}

/** Another strap is chosen or connects: the switches are that strap's then. */
internal fun WhoopClientAssembly.showStrapSettings() {
    sharing.unread.clear()
    for (setting in StrapSetting.entries) showStrapSetting(setting)
}

private fun WhoopClientAssembly.showStrapSetting(setting: StrapSetting) {
    val switch = when (setting) {
        StrapSetting.BROADCAST -> sharing.broadcastSwitch
        StrapSetting.HR_SERVICE -> sharing.serviceSwitch
    }
    switch.value = sharing.shown(setting)
}

private fun WhoopClientAssembly.wishWaits(setting: StrapSetting, why: String?, log: String) {
    if (why == null) sharing.why.remove(setting) else sharing.why[setting] = why
    log("Strap setting ${setting.key}: $log; the wish is kept and goes out when it can.")
    showStrapSetting(setting)
}

/** Sends the wish for [setting], if there is one and it can go out now. Otherwise it stays, and the switch says why. */
private fun WhoopClientAssembly.sendStrapSettingWish(setting: StrapSetting) {
    if (setting in sharing.lost) return showStrapSetting(setting)
    val state = strapSetting(setting)
    val on = state.wish ?: return showStrapSetting(setting)
    if (setting == StrapSetting.HR_SERVICE && !state.canRequestService(settingStrap(), on)) return
    val s = projection._state.value
    if (!s.connected || !s.bonded) return wishWaits(setting, null, "connect and bond the strap first")
    consentTo(setting, on)
    when (setting) {
        StrapSetting.HR_SERVICE -> sendHrProfile(setting, on)
        // NOT split on a 4.0: there is no advertising key on that family, so opcode 14 IS the broadcast switch there
        // (#181, the Garmin path).
        StrapSetting.BROADCAST ->
            if (link.connectedFamily == DeviceFamily.WHOOP4) sendHrProfile(setting, on) else sendBroadcastFlag(on)
    }
}

/** Opcode 14. Its reply says only that it came; what the strap has then, its own event says ([onHrProfileSaid]). */
private fun WhoopClientAssembly.sendHrProfile(setting: StrapSetting, on: Boolean) {
    if (!send(CommandNumber.TOGGLE_GENERIC_HR_PROFILE, GenericHrProfileGate.body(on))) {
        val needsBroadcast = on && link.connectedFamily == DeviceFamily.WHOOP5 && !puffinExperiment.broadcastHr
        return wishWaits(setting, if (needsBroadcast) WAITS_FOR_BROADCAST else WAITS_REFUSED,
            "TOGGLE_GENERIC_HR_PROFILE(14) REFUSED — no command queued")
    }
    log("Strap setting ${setting.key}: TOGGLE_GENERIC_HR_PROFILE(14) ${if (on) "01" else "00"} queued; waiting for the strap's own " +
        "${GenericHrProfileGate.ENABLED_EVENT}/${GenericHrProfileGate.DISABLED_EVENT} event.")
    for (same in hrProfileSettings()) if (strapSetting(same).wish == on) noteStrapSetting(same) { it.copy(got = WishState.SENT) }
}

/** The settings that opcode 14 changes on the strap of this link. */
private fun WhoopClientAssembly.hrProfileSettings(): List<StrapSetting> =
    if (link.connectedFamily == DeviceFamily.WHOOP4) StrapSetting.entries else listOf(StrapSetting.HR_SERVICE)

/** The strap answered opcode 14. That is no word about what it has now, but the command has arrived. */
internal fun WhoopClientAssembly.onHrProfileAnswered() = hrProfileSettings().forEach { setting ->
    if (strapSetting(setting).let { it.wish != null && it.got == WishState.SENT }) {
        noteStrapSetting(setting) { it.copy(got = WishState.ANSWERED) }
    }
}

/** The strap itself says what its heart-rate service is now, live and not out of its history. */
internal fun WhoopClientAssembly.onHrProfileSaid(on: Boolean) {
    // That service says whether there is skin. While it is off its last word says nothing about the strap's own live frames.
    if (!on) livePersistence.contactThisLink = null
    hrProfileSettings().forEach { onStrapSettingHeard(it, on) }
}

/** The strap stated its own value. Nothing else counts as the state: no stored switch, and no acknowledgement. */
private fun WhoopClientAssembly.onStrapSettingHeard(setting: StrapSetting, on: Boolean) {
    sharing.unread.remove(setting)
    // Kept before the "off" itself: a phone that dies in between still has the wish for the "off", and comes here again.
    val service = strapSetting(StrapSetting.HR_SERVICE)
    val isOver = setting == StrapSetting.BROADCAST && !on && service.lent
    if (isOver) noteStrapSetting(StrapSetting.HR_SERVICE) { it.givenBack(settingStrap()) }
    noteStrapSetting(setting) { it.heard(on, com.noop.domain.GooseSessionClocks.current().nowMs(), settingStrap()) }
    if (isOver) sendServiceWish()
}

/**
 * A connected device reads the broadcast by the heart-rate service, so an "on" that the strap has confirmed asks for the
 * service as well. It is kept as the broadcast's wish and not as the user's, so that it can go back ([onStrapSettingHeard]).
 */
private fun WhoopClientAssembly.lendServiceToBroadcast(): Boolean {
    val setting = StrapSetting.HR_SERVICE
    val strap = settingStrap()
    val state = strapSetting(setting)
    if (strap.isBlank() || state.revision != sharing.serviceRevision || setting in sharing.lost) return false
    val next = state.lentToBroadcast(strap)
    if (next == state) return false
    noteStrapSetting(setting) { next }
    return setting !in sharing.lost && settingStrap() == strap && strapSetting(setting) == next
}

private fun StrapSettingState.canRequestService(strap: String, on: Boolean): Boolean =
    if (lent) ownsLease(strap) && (if (restoring) lease?.prior else lease?.requestedValue) == on
    else chosen == on

private fun WhoopClientAssembly.sendServiceWish() {
    val service = strapSetting(StrapSetting.HR_SERVICE)
    val on = service.wish ?: return
    if (service.canRequestService(settingStrap(), on) && service.got == WishState.WAITING)
        sendStrapSettingWish(StrapSetting.HR_SERVICE)
}

/** The strap was asked for a setting and did not say it. The switch says so, and what is known stays. */
private fun WhoopClientAssembly.strapSettingUnread(setting: StrapSetting) {
    sharing.unread.add(setting)
    showStrapSetting(setting)
}

/** The advertising flag of a 5/MG (`whoop_live_hr_in_adv_ind_pkt`): written, and then read back. */
private fun WhoopClientAssembly.sendBroadcastFlag(on: Boolean) {
    val setting = StrapSetting.BROADCAST
    if (link.connectedFamily != DeviceFamily.WHOOP5) return wishWaits(setting, WAITS_REFUSED, "strap family is not known yet")
    if (on && !settingWritesAllowed()) return wishWaits(setting, WAITS_LOCKED, "persistent strap setting writes are off")
    // Mutually exclusive with the ECG gate: both verify over the SAME 121 read-back opcode, so if both
    // were in flight one strap reply would be consumed by both handlers and cross-contaminate the other's
    // verdict (its key isn't echoed → a spurious notClaimed). Only one device-config write verifies at once.
    if (sharing.broadcastHrGateReport != null || probes.ecgGateReport != null) {
        return wishWaits(setting, WAITS_ITS_TURN, "a device-config write is already being verified")
    }
    val payload = byteArrayOf(0x01) +
        Whoop5Config.deviceConfigBody(DeviceConfigWriteGate.BROADCAST_HR_KEY, DeviceConfigWriteGate.value(on))
    // Stage read-back only for a request permitted by the device-config gate.
    if (!DeviceConfigWriteGate.admitsSend(
            opcode = CommandNumber.SET_DEVICE_CONFIG.rawValue,
            payload = payload,
            ecgGateOptIn = puffinExperiment.ecgRawData,
            isMG = whoop5Variant().isMG,
            broadcastHrOptIn = puffinExperiment.broadcastHr,
        )
    ) {
        return wishWaits(setting, WAITS_REFUSED, "write ${DeviceConfigWriteGate.BROADCAST_HR_KEY} REFUSED by the 5/MG send gate")
    }
    // #1061: write, then READ IT BACK — the ack is not the proof. A reporter on FW 50.36.2.0 saw the
    // flag written yet the strap never advertised 0x180D, with no way to tell "accepted but not
    // advertised" from "write ignored". The 121 read-back settles that, same discipline as the ECG gate.
    val report = BroadcastHrGateReport(on)
    sharing.reportStrap = settingStrap()
    sharing.reportGeneration = history.connectGeneration
    sharing.serviceRevision = strapSetting(StrapSetting.HR_SERVICE).revision
    sharing.broadcastHrGateReport = report
    log(
        "Broadcast HR: writing ${DeviceConfigWriteGate.BROADCAST_HR_KEY}=" +
            "'${DeviceConfigWriteGate.valueString(on)}' via SET_DEVICE_CONFIG_VALUE(119); the ack is NOT " +
            "the result — a GET_DEVICE_CONFIG_VALUE(121) read-back follows.",
    )
    if (!send(CommandNumber.SET_DEVICE_CONFIG, payload, withResponse = true)) {
        sharing.broadcastHrGateReport = null
        return wishWaits(setting, WAITS_REFUSED, "the send/snapshot gate refused the write")
    }
    noteStrapSetting(setting) { it.copy(got = WishState.SENT) }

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
 * After the connect's own commands: what the user asked of this strap and it has not answered, and the strap's alarm. Nothing
 * goes to a strap whose wearer did not ask for it. A wish exists only because somebody pressed a switch.
 */
internal fun WhoopClientAssembly.sendWaitingWishes() {
    showStrapSettings()
    runOnThisLink(WAITING_WISHES_DELAY_MS) {
        val owed = StrapSetting.entries.filter { strapSetting(it).isOwed }
        when {
            link.connectedFamily != DeviceFamily.WHOOP4 -> for (setting in owed) sendStrapSettingWish(setting)
            // Tapped apart while nobody knew that it is a 4.0, where they are one setting: then the "off" counts.
            owed.map { strapSetting(it).wish }.toSet().size > 1 -> setStandardHrService(false)
            else -> owed.firstOrNull()?.let { sendStrapSettingWish(it) }
        }
        strapAlarmLinked()
    }
}

/** The device-config check that held a wish back is over. */
internal fun WhoopClientAssembly.sendHeldBroadcastWish() {
    if (strapSetting(StrapSetting.BROADCAST).let { it.wish != null && it.got == WishState.WAITING }) {
        sendStrapSettingWish(StrapSetting.BROADCAST)
    }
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
    if (!send(
            CommandNumber.GET_DEVICE_CONFIG_VALUE,
            DeviceConfigReadProbe.requestBody(DeviceConfigWriteGate.BROADCAST_HR_KEY),
        )
    ) {
        sharing.sharingReadInFlight = false
        log("Sharing: the read could not be sent; what is known about it is unchanged.")
        strapSettingUnread(StrapSetting.BROADCAST)
        return
    }
    handler.postDelayed({
        if (!sharing.sharingReadInFlight || sharing.sharingReadStep != armed) return@postDelayed
        sharing.sharingReadInFlight = false
        // Silence leaves the stored state untouched: "we did not hear" is not "it is off", and writing
        // an answer we never got is the readout this change exists to stop.
        log(
            "Sharing: the strap did not answer the read inside " +
                "${sharing.ecgGateReadBackTimeoutMs / 1000}s — what is known about it is unchanged.",
        )
        strapSettingUnread(StrapSetting.BROADCAST)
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
        strapSettingUnread(StrapSetting.BROADCAST)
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
        strapSettingUnread(StrapSetting.BROADCAST)
        return
    }
    val on = stored == DeviceConfigWriteGate.ENABLED_VALUE
    onStrapSettingHeard(StrapSetting.BROADCAST, on)
    log(
        "Sharing: the strap says ${DeviceConfigWriteGate.BROADCAST_HR_KEY}='${stored.toChar()}' — " +
            "it is ${if (on) "BROADCASTING its heart rate continuously" else "not sharing"}.",
    )
}

internal fun WhoopClientAssembly.finishBroadcastHrWrite() {
    val report = sharing.broadcastHrGateReport ?: return
    sharing.broadcastHrGateReport = null
    if (sharing.reportGeneration != history.connectGeneration || sharing.reportStrap != settingStrap()) return
    log("Broadcast HR (#1061):\n${report.render()}")
    // A CONFIRMED read-back is the strap stating its own value, which is the one thing this app may
    // record as the state. Every other verdict leaves what is known untouched. A silent strap is asked again at the next
    // connect; one that answered and claimed nothing is not.
    val stored = report.storedValue
    val confirmed = report.verdict == BroadcastHrGateReport.Verdict.CONFIRMED && stored != null
    // Only now, because a flag that the strap refused must not leave the service switched on, and not when the user has
    // tapped "off" since. Kept before the broadcast's own "on", which is asked again when the phone dies in between.
    val isLent = confirmed && report.requested == DeviceConfigWriteGate.valueString(true) && StrapSharing.plan(true).writesService &&
        strapSetting(StrapSetting.BROADCAST).wish != false
    val acquired = isLent && stored == report.requested && lendServiceToBroadcast()
    when {
        confirmed -> onStrapSettingHeard(StrapSetting.BROADCAST, stored == DeviceConfigWriteGate.valueString(true))
        report.verdict != BroadcastHrGateReport.Verdict.SILENT && strapSetting(StrapSetting.BROADCAST).got == WishState.SENT ->
            noteStrapSetting(StrapSetting.BROADCAST) { it.copy(got = WishState.ANSWERED) }
        else -> showStrapSetting(StrapSetting.BROADCAST)
    }
    if (acquired) sendServiceWish()
    sendHeldBroadcastWish()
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
