package com.noop.ble

import android.os.Looper
import com.noop.protocol.Whoop5EcgProbe
import com.noop.protocol.CommandNumber
import com.noop.protocol.FeatureFlagWriteGate
import com.noop.protocol.R22DisableReport
import com.noop.protocol.DeviceFamily
import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.DeviceConfigReadProbeReport
import com.noop.protocol.DeviceConfigWriteGate
import com.noop.protocol.EcgRawDataGateReport
import com.noop.protocol.FeatureFlagProbe
import com.noop.protocol.FeatureFlagProbeReport
import com.noop.protocol.Whoop5Variant
import com.noop.protocol.Whoop5Config
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class WhoopConfigProbesState(private val a: WhoopClientAssembly) {
    // #592 extended-battery probe result text (raw hex + payload triage), null until a probe reply lands.
    // Drives the Devices result dialog so a capture is readable/copyable without a full log export.
    internal val _extendedBatteryProbe = MutableStateFlow<String?>(null)

    val extendedBatteryProbe: StateFlow<String?> = _extendedBatteryProbe.asStateFlow()

    // #690: the body-location probe result (or the waiting sentinel), shown + copied in the Devices dialog.
    internal val _bodyLocationProbe = MutableStateFlow<String?>(null)

    val bodyLocationProbe: StateFlow<String?> = _bodyLocationProbe.asStateFlow()

    // The cmd-151 battery-pack probe result (or the waiting sentinel), shown + copied in the Devices
    // dialog. Read-only diagnostic: it decodes nothing into live state and gates nothing.
    internal val _batteryPackProbe = MutableStateFlow<String?>(null)

    val batteryPackProbe: StateFlow<String?> = _batteryPackProbe.asStateFlow()

    /** #2338: the read-only GET_ADVERTISING_NAME(141) probe result, or the in-flight sentinel. Drives the
     *  Devices dialog copy; null when no probe has run. */
    @Volatile internal var advertisingNameProbeSeq: Int? = null

    internal val _advertisingNameProbe = MutableStateFlow<String?>(null)

    val advertisingNameProbe: StateFlow<String?> = _advertisingNameProbe.asStateFlow()

    // ── SM-02: Mutually-exclusive BLE probes & single-use write-arming gate (actor-confined; @Volatile immutable snapshots for cross-thread readers) ──
    @Volatile internal var probeState: BleProbeState = BleProbeState()

    @Volatile internal var writeArmingGate: WriteArmingGate = WriteArmingGate.Disarmed

    internal var writeArmSeq: Long = 0L

    /** Token of a 5/MG rename currently queued in writeQueue so one-shot arm cannot be reused before GATT submit. */
    @Volatile internal var queuedRenameArmToken: Long? = null

    /** Redacted name staged by renameStrap(5/MG) for the GATT-accepted log line (never raw user text). */
    @Volatile internal var stagedRenameSafeLogName: String? = null

    /** #2338: computed gate backed solely by [WriteArmingGate] (never a raw lingering boolean).
     *  Admits opcode 140 only while a user-confirmed 5/MG rename write is armed within its window,
     *  is consumed on accepted GATT submission, and is unconditionally disarmed on disconnect / radio-off. */
    internal var advertisingNameWriteArmed: Boolean
        get() {
            val gate = writeArmingGate
            return gate is WriteArmingGate.Armed &&
                gate.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, a.clock.elapsedMillis()) &&
                queuedRenameArmToken != gate.token
        }
        set(value) {
            if (value) {
                writeArmSeq += 1L
                queuedRenameArmToken = null
                writeArmingGate = WriteArmingGate.arm(
                    target = WriteArmTarget.ADVERTISING_NAME_5MG,
                    armedAtMs = a.clock.elapsedMillis(),
                    token = writeArmSeq,
                    windowMs = ADVERTISING_NAME_WRITE_WINDOW_MS,
                )
            } else {
                queuedRenameArmToken = null
                writeArmingGate = WriteArmingGate.disarm()
            }
        }

    // #761: the READ-ONLY feature-flag ENUMERATION report — the flag NAMES the strap's own firmware lists
    // — or the waiting sentinel while the walk runs. Nothing is written to the strap to produce it.
    internal val _featureFlagProbe = MutableStateFlow<String?>(null)

    val featureFlagProbe: StateFlow<String?> = _featureFlagProbe.asStateFlow()

    // #103: the READ-ONLY device-config READ report — what 121/128 answer when asked for a key's VALUE —
    // or the waiting sentinel while the plan runs. Nothing is written to the strap to produce it.
    internal val _deviceConfigProbe = MutableStateFlow<String?>(null)

    val deviceConfigProbe: StateFlow<String?> = _deviceConfigProbe.asStateFlow()

    // #174: the R22 DISABLE report — the per-key result of writing '0' to the sixteen feature flags and
    // reading every one back with GET_FF_VALUE(128), or the waiting sentinel while the run walks. Unlike
    // the two probes above this one DOES write, which is exactly why it reports the value the strap stores
    // rather than the write's own ack.
    internal val _r22DisableReport = MutableStateFlow<String?>(null)

    val r22DisableReport: StateFlow<String?> = _r22DisableReport.asStateFlow()

    internal val _connectedPeripheralAddress = MutableStateFlow<String?>(null)

    /** The BLE address of the strap currently connected, or null when disconnected. Twin of macOS
     *  BLEManager.connectedPeripheralUUID — drives SourceCoordinator's first-connect identity adoption. */
    val connectedPeripheralAddress: StateFlow<String?> = _connectedPeripheralAddress.asStateFlow()

    /** Add-a-WHOOP wizard present-scan flag: while true, [onScanResult] ACCUMULATES every discovered strap
     *  into [discoveredWhoops] instead of auto-connecting. Turned on by [scanForWhoops], off by
     *  [stopWhoopScan]. Default false leaves the auto-connect path untouched. Written on the main looper
     *  (scan lifecycle) and read in the GATT/scan callback — @Volatile for cross-thread visibility. */
    @Volatile
    internal var scanningForList = false

    /** Listen window for a run waiting on a COMMAND_RESPONSE, matching macOS `ecgProbeWindow`.
     *  Derived from [Whoop5EcgProbe.Window] so the two platforms cannot hold different numbers: that
     *  they both held 30 independently is how the window outlived the evidence against it (#891). */
    internal val ECG_PROBE_WINDOW_SECONDS = Whoop5EcgProbe.Window.SELECT_OR_STOP

    /** The CAPTURE run's window. Longer, because a reading's terminal frame lands at 38 to 39 s. */
    internal val ECG_PROBE_CAPTURE_WINDOW_SECONDS = Whoop5EcgProbe.Window.CAPTURE

    /** Actor-confined ECG probe accumulators (`RC-H4 Wave 3`): all readers/writers run on the BLE actor looper. */
    internal val ecgProbeSteps = mutableListOf<Whoop5EcgProbe.Step>()

    /** Actor-confined `(opcode, allocatedSeq)` metadata aligned 1:1 with [ecgProbeSteps] so 5/MG
     *  `COMMAND_RESPONSE` frames update the matching step (`RC-H4.1a`). */
    internal data class EcgProbeStepMeta(val opcode: Int, var seq: Int? = null)
    internal val ecgProbeStepMeta = mutableListOf<EcgProbeStepMeta>()

    /** Structural-triage hits: the empirical search for the packet TYPE these records arrive under. */
    internal val ecgProbeCandidates = mutableListOf<String>()

    internal var ecgProbePacketsSeen = 0

    /** Supersedes a previous run's pending verdict post when a run is re-armed (actor-confined). */
    internal var ecgProbeRunToken = 0

    /** When the run in flight began, so the report states the time actually listened rather than the
     *  window asked for: a terminal frame ends a run early, so those stopped being the same number. */
    internal var ecgProbeStartedAtMs = 0L

    /** Whether this run already pushed its deadline out on a terminal frame. Once only, or a terminal
     *  stream would postpone the verdict forever. */
    internal var ecgProbeTerminalExtended = false

    /** How many TERMINAL candidate lines this run has kept, against the reserve the cap holds back. */
    internal var ecgProbeTerminalLinesKept = 0

    /**
     * True only while a probe run is sending. The send() allowlist reads this, so the three toggles are
     * unformable on a default install even with the opt-in on: permission and in-flight are separate
     * questions, the same split Apple uses.
     */
    @Volatile internal var ecgProbeArmed = false

    /**
     * True for the listen window, which is a LONGER span than [ecgProbeArmed]. The triage in
     * [noteEcgProbeCandidate] runs only while this is set, so a frame on the ordinary path pays nothing
     * for a probe nobody started.
     */
    @Volatile internal var ecgProbeListening = false

    /**
     * Per-device persisted ECG capture lifecycle state machine (`MG-F02`).
     *
     * `ecgMayBeRunning` remains `true` (`RUNNING` or `STOP_PENDING`) across void stop sends and
     * across disconnects until cessation is verified by all three OFF command responses (`124`,
     * `125`, `139`) with success status AND a quiet window with zero incoming `R17` frames.
     */
    internal var ecgCaptureStopLatch: EcgCaptureStopLatch = EcgCaptureStopLatch(
        EcgCaptureStopLatch.SharedPrefsBacking(
            prefsProvider = { a.ecgPrefs() },
            legacyMigrator = { deviceId -> migrateLegacyEcgRunningFlag(a.context, deviceId, a.ecgPrefs()) },
        ),
    )

    internal val _whoop5Variant = MutableStateFlow(Whoop5Variant.UNKNOWN)

    /** #520/#891: the attested variant as observable state, for UI that gates an MG-only action. Set from
     *  DIS in [noteWhoop5VariantFromDis], reset to UNKNOWN on disconnect. */
    val whoop5VariantFlow: StateFlow<Whoop5Variant> = _whoop5Variant.asStateFlow()

    internal val _ecgRawDataGate = MutableStateFlow<EcgRawDataGateReport?>(null)

    /** #891: the last `enable_raw_data_w_ecg` write result, AFTER its mandatory GET_DEVICE_CONFIG_VALUE(121)
     *  read-back — the write ack is never reported as the outcome. Twin of Swift LiveState.ecgRawDataGate. */
    val ecgRawDataGate: StateFlow<EcgRawDataGateReport?> = _ecgRawDataGate.asStateFlow()

    /** Non-null only while a write is being verified: the send allowlist consults it so the 121 read-back
     *  can go out, and the frame router routes the ack + read-back replies here. */
    internal var ecgGateReport: EcgRawDataGateReport? = null

    internal var ecgGateStep = 0
}

/** Read-only snapshot of the currently active probe (`SM-02`), for tests and diagnostics. */
internal fun WhoopClientAssembly.currentActiveProbe(): ActiveBleProbe = probes.probeState.active

/** Read-only snapshot of the write-arming gate (`SM-02`), for tests and diagnostics. */
internal fun WhoopClientAssembly.currentWriteArmingGate(): WriteArmingGate = probes.writeArmingGate

internal fun WhoopClientAssembly.isFeatureFlagProbeActive(): Boolean =
    BleProbeStateMachine.isFeatureFlagsActive(probes.probeState)

internal fun WhoopClientAssembly.isDeviceConfigProbeActive(): Boolean =
    BleProbeStateMachine.isDeviceConfigActive(probes.probeState)

internal fun WhoopClientAssembly.isR22DisableActive(): Boolean =
    BleProbeStateMachine.isR22DisableActive(probes.probeState)

internal fun WhoopClientAssembly.currentWriteArmToken(): Long = probes.writeArmSeq

internal fun WhoopClientAssembly.claimRenameArmForQueue(): Long? {
    if (Looper.myLooper() != handler.looper) return null
    val gate = probes.writeArmingGate
    val now = clock.elapsedMillis()
    return if (gate is WriteArmingGate.Armed &&
        gate.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, now) &&
        probes.queuedRenameArmToken != gate.token
    ) {
        probes.queuedRenameArmToken = gate.token
        gate.token
    } else {
        null
    }
}

internal fun WhoopClientAssembly.isRenameArmValidAtDispatch(token: Long?): Boolean {
    if (token == null) return false
    val gate = probes.writeArmingGate
    return gate is WriteArmingGate.Armed &&
        gate.token == token &&
        gate.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, clock.elapsedMillis())
}

internal fun WhoopClientAssembly.consumeWriteArm(target: WriteArmTarget, expectedToken: Long? = null): Boolean {
    val gate = probes.writeArmingGate
    if (expectedToken != null && (gate !is WriteArmingGate.Armed || gate.token != expectedToken)) {
        if (probes.queuedRenameArmToken == expectedToken) probes.queuedRenameArmToken = null
        return false
    }
    val (next, consumed) = WriteArmingGate.consume(gate, target, clock.elapsedMillis())
    probes.writeArmingGate = next
    if (target == WriteArmTarget.ADVERTISING_NAME_5MG &&
        (expectedToken == null || probes.queuedRenameArmToken == expectedToken)
    ) {
        probes.queuedRenameArmToken = null
    }
    return consumed
}

internal fun WhoopClientAssembly.disarmWriteGateIfToken(token: Long) {
    probes.writeArmingGate = WriteArmingGate.disarmIfToken(probes.writeArmingGate, token)
    if (probes.queuedRenameArmToken == token) probes.queuedRenameArmToken = null
}

internal fun WhoopClientAssembly.disarmWriteGate() {
    probes.writeArmingGate = WriteArmingGate.disarm()
    probes.queuedRenameArmToken = null
}

/**
 * Rename the WHOOP 4.0's BLE advertising name (the name the OS shows in Bluetooth) via
 * SET_ADVERTISING_NAME (cmd 77). Payload `[0x00,0x00] + UTF-8 name + [0x00]`, clamped to 24 UTF-8
 * bytes so it can't overflow the advertising packet; the strap reboots to apply, so the new name
 * appears on the next connect (the OS re-reads it). WHOOP 4.0 only — a 5/MG uses puffin framing and
 * a different device-config path. Requires a bonded link. Result via [LiveState.renameStatus].
 * Port of macOS BLEManager.renameStrap. Reversible: rename again any time.
 */
internal fun WhoopClientAssembly.renameStrap(rawName: String) {
    if (dispatchGattCallback { renameStrap(rawName) }) return
    val name = rawName.trim()
    if (!settingWritesAllowed()) {
        projection._state.update { it.copy(renameStatus = "Turn on Allow writes to strap settings in Test Centre first.") }
        log("Strap rename: refused, persistent strap setting writes are off")
        return
    }
    // #2338: a 5/MG takes the non-Harvard opcode 140 over puffin framing. Reversible, so the BLE
    // contract admits it, but NOT hardware-confirmed: no strap has been sent this, and the payload
    // below mirrors the 4.0 Harvard shape rather than anything observed on this family. Test Centre
    // Connection gated in the CLIENT as well as at the call site, because a gate that lives only in
    // the UI is one refactor away from being gone. The COMMAND_RESPONSE is logged, so a strap log is
    // what settles whether the frame was accepted.
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        if (!decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            projection._state.update { it.copy(renameStatus = "5/MG renaming is experimental. Turn on Test Centre, Connection first.") }
            log("Strap rename: 5/MG write refused, Test Centre Connection is off (#2338)")
            return
        }
        if (!projection._state.value.connected || !projection._state.value.bonded) {
            projection._state.update { it.copy(renameStatus = "Connect and pair your strap first.") }
            return
        }
        if (name.isEmpty()) {
            projection._state.update { it.copy(renameStatus = "Enter a name first.") }
            return
        }
        // Same 24-byte clamp on a whole-character boundary as the 4.0 path: never split a multibyte
        // char, and leave room for the rest of the advertising structure.
        var clamped5 = name
        while (clamped5.toByteArray(Charsets.UTF_8).size > 24) clamped5 = clamped5.dropLast(1)
        val payload5 = byteArrayOf(0, 0) + clamped5.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        // Arm immediately BEFORE send(): the allow-list admits 140 only while this is true, so arming
        // afterwards would have our own gate drop our own write.
        probes.advertisingNameWriteArmed = true
        val armToken = currentWriteArmToken()
        probes.stagedRenameSafeLogName = logSafeDeviceName(clamped5)
        val enqueued5 = send(CommandNumber.SET_ADVERTISING_NAME_5MG, payload5, withResponse = true)
        if (!enqueued5) {
            probes.stagedRenameSafeLogName = null
            disarmWriteGateIfToken(armToken)
            log("Strap rename: 5/MG write refused before queue (opcode 140, #2338)")
            projection._state.update { it.copy(
                renameStatus = "Refused — 5/MG rename command was not sent.",
            ) }
            return
        }
        handler.postDelayed({ disarmWriteGateIfToken(armToken) }, ADVERTISING_NAME_WRITE_WINDOW_MS)
        // Only report "Sent" once GATT actually accepts the write (drainWriteQueue updates renameStatus
        // synchronously when the queue was idle, or later when deferred). Never claim "Sent" if still queued.
        val stillQueued = probes.queuedRenameArmToken == armToken
        if (stillQueued) {
            projection._state.update { it.copy(
                renameStatus = "Queued — waiting to send 5/MG rename command.",
            ) }
        }
        return
    }
    if (link.connectedFamily != DeviceFamily.WHOOP4) {
        projection._state.update { it.copy(renameStatus = "Renaming is WHOOP 4.0 only.") }
        log("Strap rename: WHOOP 4.0 only — ignored.")
        return
    }
    if (!projection._state.value.connected || !projection._state.value.bonded) {
        projection._state.update { it.copy(renameStatus = "Connect and pair your strap first.") }
        return
    }
    if (name.isEmpty()) {
        projection._state.update { it.copy(renameStatus = "Enter a name first.") }
        return
    }
    // Clamp to 24 UTF-8 bytes on a whole-character boundary (never split a multibyte char), leaving
    // room for the rest of the BLE advertising structure. Mirrors WhoopCommand.advertisingNamePayload.
    var clamped = name
    while (clamped.toByteArray(Charsets.UTF_8).size > 24) clamped = clamped.dropLast(1)
    val payload = byteArrayOf(0, 0) + clamped.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
    val sent4 = send(CommandNumber.SET_ADVERTISING_NAME, payload, withResponse = true)
    if (!sent4) {
        log("Strap rename: WHOOP 4.0 write refused — not sent")
        projection._state.update { it.copy(renameStatus = "Refused — rename command was not sent.") }
        return
    }
    // #2337: through [logSafeDeviceName], never raw. This name is USER-CHOSEN, so it is the one
    // string in the rename path that can carry a person's name, and strap logs get attached to public
    // issues. [redactStrapLogPii] masks MACs, WHOOP serials and hex dumps, none of which this is, so
    // it would go out verbatim. The scan path already routes the very same value through the helper
    // ("Discovered $safeName"), which made this the one place the same data was handled two ways.
    log("Strap rename: wrote advertising name=${logSafeDeviceName(clamped)}")
    projection._state.update { it.copy(
        renameStatus = "Sent - your strap will reboot to apply, then reconnect with the new name.",
    ) }
}

/** #592 opcode probe: send the read-only GET_EXTENDED_BATTERY_INFO(98) and let the COMMAND_RESPONSE
 *  hook dump the full raw reply to the strap log. The number is disputed (an APK decompile reads 87);
 *  a battery-shaped payload in the reply confirms 98 on this firmware, a short generic stub keeps it
 *  ambiguous. Works on both families (the 4.0 is the discriminating device — its firmware banks real
 *  EXTENDED_BATTERY_INFORMATION event payloads; the 5.0 answered 98 with a stub on fw 50.38.1.0).
 *  User-initiated only (Devices → strap menu, Test Centre → Connection gated); never automatic. */
internal fun WhoopClientAssembly.probeExtendedBatteryInfo() {
    if (dispatchGattCallback { probeExtendedBatteryInfo() }) return
    if (!projection._state.value.connected) {
        log("Extended-battery probe (#592) ignored — not connected")
        return
    }
    // Sentinel so the Devices dialog can show "waiting for the strap's reply…" until the response lands
    // (or the user closes it). The COMMAND_RESPONSE hook overwrites this with the decoded result text.
    probes._extendedBatteryProbe.value = WAITING_EXTENDED_BATTERY_PROBE
    log("Extended-battery probe (#592): sending GET_EXTENDED_BATTERY_INFO(98, read-only) on family=${link.connectedFamily}; the raw COMMAND_RESPONSE is dumped below when it lands")
    send(CommandNumber.GET_EXTENDED_BATTERY_INFO)
    // #592: if NO COMMAND_RESPONSE for 98 arrives within the window, the silence is itself the verdict —
    // the firmware served no reply, which is evidence AGAINST 98 (toward the decompile's 87). Surface +
    // log that instead of a dialog stuck on "waiting" forever. Guarded on the value still being the
    // sentinel, so a real reply (which overwrites it) is never clobbered by this late timeout.
    handler.postDelayed({
        val msg = "Extended-battery probe (#592): no COMMAND_RESPONSE for opcode 98 within " +
            "${EXTENDED_BATTERY_PROBE_TIMEOUT_MS / 1000}s — the strap served no reply. That silence " +
            "is evidence AGAINST 98 on this firmware (toward the decompile's 87); a gated 87 probe is " +
            "the follow-up. (If a sync/offload was mid-flight the response can be delayed — retry idle.)"
        // ATOMIC compare-and-set: only replace the still-waiting sentinel. If a real reply landed on the
        // binder thread in the meantime (even microseconds before this fires at the timeout boundary),
        // it already overwrote the value and the CAS fails — so a genuine capture is never clobbered by
        // a late "no reply". Log only when the CAS actually wins.
        if (probes._extendedBatteryProbe.compareAndSet(WAITING_EXTENDED_BATTERY_PROBE, msg)) log(msg)
    }, EXTENDED_BATTERY_PROBE_TIMEOUT_MS)
}

/** Clear the #592 probe result (Devices dialog dismissed). */
internal fun WhoopClientAssembly.clearExtendedBatteryProbe() { probes._extendedBatteryProbe.value = null }

/** #690 opcode probe: send the read-only GET_BODY_LOCATION_AND_STATUS(84) and let the COMMAND_RESPONSE
 *  hook decode + surface it. User-initiated (Test Centre gated). Never changes wear/scoring. */
internal fun WhoopClientAssembly.probeBodyLocationAndStatus() {
    if (dispatchGattCallback { probeBodyLocationAndStatus() }) return
    if (!projection._state.value.connected) {
        log("Body-location probe (#690) ignored — not connected")
        return
    }
    probes._bodyLocationProbe.value = WAITING_BODY_LOCATION_PROBE
    log("Body-location probe (#690): sending GET_BODY_LOCATION_AND_STATUS(84, read-only) on family=${link.connectedFamily}; the raw COMMAND_RESPONSE is dumped below when it lands")
    send(CommandNumber.GET_BODY_LOCATION_AND_STATUS)
    // If NO COMMAND_RESPONSE for 84 arrives in the window, the silence is itself the verdict (the strap
    // served no reply / doesn't implement it on this firmware). ATOMIC compare-and-set so a real reply
    // landing microseconds before the timeout is never clobbered.
    handler.postDelayed({
        val msg = "Body-location probe (#690): no COMMAND_RESPONSE for opcode 84 within " +
            "${BODY_LOCATION_PROBE_TIMEOUT_MS / 1000}s — the strap served no reply (it may not implement " +
            "0x54 on this firmware). Retry idle if a sync/offload was mid-flight."
        if (probes._bodyLocationProbe.compareAndSet(WAITING_BODY_LOCATION_PROBE, msg)) log(msg)
    }, BODY_LOCATION_PROBE_TIMEOUT_MS)
}

/** Clear the #690 probe result (Devices dialog dismissed). */
internal fun WhoopClientAssembly.clearBodyLocationProbe() { probes._bodyLocationProbe.value = null }

/** Read-only cmd-151 probe: ask the strap for its battery pack's charge/serial/address and let the
 *  COMMAND_RESPONSE hook decode + surface it. User-initiated (Test Centre gated). Decodes into the
 *  dialog and the strap log ONLY — it feeds no live state and gates nothing.
 *
 *  KNOWN RESULT, so nobody re-runs this expecting data: on WHOOP MG fw 50.39.1.0 opcode 151 answers
 *  FAILURE(0) whether or not a pack is attached and charging, across five argument forms. The pack
 *  READOUT does not use this command at all — the strap volunteers the same record, unprompted, in
 *  an uncatalogued pushed event, 0x6D (109). This probe is kept only as RE
 *  instrumentation: the golden vectors behind `BatteryPackInfo` came from a WHOOP 5 rather than an
 *  MG, so a non-MG owner running this is exactly the capture that would show whether the FAILURE is
 *  MG-specific. Same read-only, Test-Centre-gated shape as the #592 and #690 probes. */
internal fun WhoopClientAssembly.probeBatteryPackInfo() {
    if (dispatchGattCallback { probeBatteryPackInfo() }) return
    if (!projection._state.value.connected) {
        log("Battery-pack probe (151) ignored — not connected")
        return
    }
    // MUST be set before send(): the 5/MG allow-list admits opcode 151 only while this sentinel is
    // in place, so setting it afterwards would have the strap's own gate drop our own probe.
    probes._batteryPackProbe.value = WAITING_BATTERY_PACK_PROBE
    log("Battery-pack probe: sending GET_BATTERY_PACK_INFO(151, read-only) on family=${link.connectedFamily}; the decoded reply is dumped below when it lands")
    send(CommandNumber.GET_BATTERY_PACK_INFO)
    // Silence is itself a verdict. ATOMIC compare-and-set so a real reply landing microseconds
    // before the timeout is never clobbered by this late "no reply".
    handler.postDelayed({
        val msg = "Battery-pack probe: no COMMAND_RESPONSE for opcode 151 within " +
            "${BATTERY_PACK_PROBE_TIMEOUT_MS / 1000}s — the strap served no reply. On a WHOOP 4.0 that " +
            "is EXPECTED (a 4.0 has no pack command; its pack reads as a VOLTAGE via opcode 98)."
        if (probes._batteryPackProbe.compareAndSet(WAITING_BATTERY_PACK_PROBE, msg)) log(msg)
    }, BATTERY_PACK_PROBE_TIMEOUT_MS)
}

/**
 * #2338 READ-ONLY probe: ask the strap for its BLE advertising name over `GET_ADVERTISING_NAME(141)`.
 *
 * Renaming a strap is WHOOP 4.0 only today, over the Harvard pair 76/77. A second-hand 5/MG keeps the
 * previous owner's name with no way to change it. The schema names a non-Harvard pair, 140 set and 141
 * get, but nothing in this app has ever sent either, so the opcode numbers rest on the schema alone.
 *
 * This asks, and writes nothing. Whether a 5/MG answers 141 at all is the hardware question, and
 * SILENCE IS A RESULT: it says the number is wrong, or the command is unsupported, either of which
 * settles whether a rename is reachable before anyone writes 140 at firmware. The set side is not in
 * [CommandNumber], so no code path can express the write until this returns something.
 *
 * User-initiated, Test Centre gated at the call site, and admitted by the 5/MG allow-list only while
 * the sentinel below is in place. Same shape as `probeBatteryPackInfo` (151) and the #690 / #592
 * probes. The reply is redacted before it is shown: an advertising name routinely carries a person's
 * name, which is the whole reason #2338 exists.
 */
internal fun WhoopClientAssembly.probeAdvertisingName() {
    if (dispatchGattCallback { probeAdvertisingName() }) return
    if (!projection._state.value.connected) {
        log("Advertising-name probe (141) ignored — not connected")
        return
    }
    // 5/MG only, checked HERE and not just at the call site, for the reason [renameStrap] states: a
    // gate living only in the UI is one refactor from gone. This matters more than it looks. A 4.0
    // has NO send allow-list, so on that family the frame would actually reach the wire, and 141 is
    // the wrong opcode for it anyway — a 4.0 reads its name on 76. Deliberately unlike
    // [probeBatteryPackInfo], which is offered on both families because a 4.0's silence there is
    // itself the evidence; here the 4.0 answer is already known.
    if (link.connectedFamily != DeviceFamily.WHOOP5) {
        probes._advertisingNameProbe.value = "The name probe is WHOOP 5.0/MG only. A 4.0 reads its name on opcode 76."
        log("Advertising-name probe: 5/MG only — ignored (family=${link.connectedFamily}, #2338)")
        return
    }
    // #2338: drop any standing rename status first. The two share one line in the UI, which prefers
    // renameStatus, and a rename leaves behind "use Check current name to see whether it took" — so
    // without this the status would sit there hiding the answer to the very question it asked. The
    // probe is the newer action, so it owns the line.
    projection._state.update { it.copy(renameStatus = null) }
    // MUST be set before send(): the allow-list admits 141 only while this sentinel is in place, so
    // setting it afterwards would have our own gate drop our own probe.
    probes._advertisingNameProbe.value = WAITING_ADVERTISING_NAME_PROBE
    log("Advertising-name probe: sending GET_ADVERTISING_NAME(141, read-only) on family=${link.connectedFamily}")
    val generation = history.connectGeneration
    probes.advertisingNameProbeSeq = null
    var probeSeq: Int? = null
    sendCommand(CommandNumber.GET_ADVERTISING_NAME, byteArrayOf(0), withResponse = false, sequenceAllocated = {
        probeSeq = it
        probes.advertisingNameProbeSeq = it
    })
    // Silence is itself a verdict. ATOMIC compare-and-set so a real reply landing microseconds before
    // the timeout is never clobbered by this late "no reply".
    handler.postDelayed({
        val msg = "Advertising-name probe: no COMMAND_RESPONSE for opcode 141 within " +
            "${ADVERTISING_NAME_PROBE_TIMEOUT_MS / 1000}s — the strap served no reply. That is the " +
            "answer for now: renaming stays WHOOP 4.0 only (#2338)."
        if (history.connectGeneration == generation && probes.advertisingNameProbeSeq == probeSeq &&
            probes._advertisingNameProbe.compareAndSet(WAITING_ADVERTISING_NAME_PROBE, msg)) log(msg)
    }, ADVERTISING_NAME_PROBE_TIMEOUT_MS)
}

internal fun WhoopClientAssembly.handleAdvertisingNameResponse(frame: ByteArray) {
    val seq = frame[11].toInt() and 0xff
    val status = frame[12].toInt() and 0xff
    if (status != 0 && status != 1 && status != 3) return
    val name = synchronized(commands.mgReadBackLock) {
        val read = consumeMgRead(CommandNumber.GET_ADVERTISING_NAME.rawValue, seq) ?: return
        if (probes._advertisingNameProbe.value != WAITING_ADVERTISING_NAME_PROBE || seq != probes.advertisingNameProbeSeq) return
        if (status != 1) null else {
            val decoded = advertisingNameFromWhoop5Response(frame)
            if (decoded != null) {
                commands.mgConfigSnapshotStore.recordReadBaselineIfAbsent(mgGateDeviceId(), MgConfigSnapshotStore.Entry(
                    read.key.name, read.opcode, decoded.toByteArray().joinToString("") { "%02x".format(it) },
                ))
            }
            decoded
        }
    }
    val text = when {
        status != 1 -> "the strap refused 141 (result=$status)"
        name != null -> "the strap answered 141 with a name: ${logSafeDeviceName(name)}"
        else -> "the strap answered 141, but the payload held no printable name"
    }
    log("Advertising-name probe (141): $text")
    probes._advertisingNameProbe.value = redactStrapLogPii(text)
}

/** Clear the cmd-151 probe result (Devices dialog dismissed). */
internal fun WhoopClientAssembly.clearBatteryPackProbe() { probes._batteryPackProbe.value = null }

internal fun WhoopClientAssembly.probeFeatureFlags() {
    if (dispatchGattCallback { probeFeatureFlags() }) return
    if (!projection._state.value.connected) {
        log("Feature-flag probe (#761) ignored — not connected")
        return
    }
    // Defence in depth: the menu entry is already Test-Centre gated, but the sender re-checks so no
    // other path can start a probe on a default install (twin of the macOS guard).
    //
    // On WHOOP 4.0 this check is the ONLY thing standing between a default install and 117/118 on the
    // wire: the send() allowlist that also gates them is the 5/MG path, and 4.0 has no allowlist. So
    // this guard is not merely belt-and-braces on every family — for the family most likely to run
    // this first, it is the belt.
    if (!decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
        log("Feature-flag probe (#761) ignored — Test Centre → Connection is off")
        return
    }
    val startResult = BleProbeStateMachine.startFeatureFlags(probes.probeState, FeatureFlagProbeReport(link.connectedFamily)).also { res ->
        if (res is ProbeStartResult.Started) probes.probeState = res.nextState
    }
    if (startResult is ProbeStartResult.Refused) {
        log("Feature-flag probe (#761) ignored — another probe (${startResult.activeProbeName}) is already in flight")
        return
    }
    probes._featureFlagProbe.value = WAITING_FEATURE_FLAG_PROBE
    log(
        "Feature-flag probe (#761): sending START_FF_KEY_EXCHANGE(117, read-only) on " +
            "family=${link.connectedFamily}; no value is written (SET_FF_VALUE/120 is never sent from this path)",
    )
    sendFeatureFlagStep(CommandNumber.START_FF_KEY_EXCHANGE)
}

/** Send one read-only enumeration command and arm the per-step reply window. */
internal fun WhoopClientAssembly.sendFeatureFlagStep(cmd: CommandNumber) {
    val armed = BleProbeStateMachine.armFeatureFlagStep(probes.probeState, cmd.rawValue) ?: return
    probes.probeState = armed.first
    val step = armed.second
    send(cmd, FeatureFlagProbe.REQUEST_BODY)
    // A reply that already landed advanced the probe step counter, so this stale closure no-ops (the same
    // guard the #592/#690 timeouts use, expressed as a step check because the walk has many hops).
    handler.postDelayed({
        val res = BleProbeStateMachine.timeoutFeatureFlag(probes.probeState, step) ?: return@postDelayed
        probes.probeState = res.first
        val timedOut = res.second
        timedOut.first.noteTimeout(timedOut.second, (FEATURE_FLAG_PROBE_TIMEOUT_MS / 1000).toInt())
        finishFeatureFlagProbe()
    }, FEATURE_FLAG_PROBE_TIMEOUT_MS)
}

/** Render + publish + log the report and end the probe (which also re-closes the send() allowlist). */
internal fun WhoopClientAssembly.finishFeatureFlagProbe() {
    val (next, report) = BleProbeStateMachine.finishFeatureFlags(probes.probeState)
    probes.probeState = next
    if (report == null) return
    val text = report.render()
    log("Feature-flag probe (#761):\n$text")
    probes._featureFlagProbe.value = text
}

/** Clear the #761 probe result (Devices dialog dismissed). */
internal fun WhoopClientAssembly.clearFeatureFlagProbe() { probes._featureFlagProbe.value = null }

/**
 * #103 read-only probe: ask the strap for config VALUES — `GET_DEVICE_CONFIG_VALUE(121)` and
 * `GET_FF_VALUE(128)`, one key per round-trip. The #761 probe asked the strap for key NAMES in the
 * feature-flag namespace; this asks for a named key's VALUE, and reaches the DEVICE-CONFIG namespace
 * (the one `SET_DEVICE_CONFIG_VALUE`/119 writes) that 117/118 never covered.
 *
 * NOTHING is written: no `SET_FF_VALUE(120)`, no `SET_DEVICE_CONFIG_VALUE(119)`, no value of any kind
 * — this writes command frames purely to read, exactly like the Oura feature-status probes NOOP
 * already ships.
 *
 * **Both target opcodes may simply be unimplemented.** The probe spends one round-trip per verb
 * establishing that before it does anything else, and a clean "neither verb is served" is a useful
 * result. Only a verb that answers goes on to read the sixteen known flag values and the short list
 * of guessed oxygen key names. The report goes to the Devices dialog and the strap log — no new
 * storage. User-initiated only, Test Centre → Connection gated at the call site. Twin of macOS
 * BLEManager.probeDeviceConfigValues().
 */
internal fun WhoopClientAssembly.probeDeviceConfigValues() {
    if (dispatchGattCallback { probeDeviceConfigValues() }) return
    if (!projection._state.value.connected) {
        log("Device-config read probe (#103) ignored — not connected")
        return
    }
    // Defence in depth: the menu entry is already Test-Centre gated, but the sender re-checks so no
    // other path can start a probe on a default install (twin of the macOS guard).
    if (!decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
        log("Device-config read probe (#103) ignored — Test Centre → Connection is off")
        return
    }
    val report = DeviceConfigReadProbeReport(
        link.connectedFamily,
        // The flag names come from NOOP's own R22 sequence — never restated here.
        Whoop5Config.enableR22Sequence.map { it.name },
        DeviceConfigReadProbe.OXYGEN_CANDIDATE_KEYS,
    )
    val startResult = BleProbeStateMachine.startDeviceConfig(probes.probeState, report).also { res ->
        if (res is ProbeStartResult.Started) probes.probeState = res.nextState
    }
    if (startResult is ProbeStartResult.Refused) {
        log("Device-config read probe (#103) ignored — another probe (${startResult.activeProbeName}) is already in flight")
        return
    }
    probes._deviceConfigProbe.value = WAITING_DEVICE_CONFIG_PROBE
    log(
        "Device-config read probe (#103): asking for config VALUES via GET_DEVICE_CONFIG_VALUE(121) + " +
            "GET_FF_VALUE(128) on family=${link.connectedFamily}; read-only (SET_FF_VALUE/120 and " +
            "SET_DEVICE_CONFIG_VALUE/119 are never sent from this path)",
    )
    advanceDeviceConfigProbe()
}

/** Send the next planned read, or finish when the plan is done. */
internal fun WhoopClientAssembly.advanceDeviceConfigProbe() {
    val activeReport = (probes.probeState.active as? ActiveBleProbe.DeviceConfig)?.report
    val step = activeReport?.nextStep()
    if (step == null) {
        finishDeviceConfigProbe()
        return
    }
    val cmd = CommandNumber.fromRaw(step.opcode)
    if (cmd == null || !DeviceConfigReadProbe.isReadOnlyOpcode(step.opcode)) {
        // Unreachable with the plan as written; failing closed here means a future edit that widened
        // the plan cannot put a non-read opcode on the wire.
        log("Device-config read probe (#103): refusing to send opcode ${step.opcode} — not a read verb")
        finishDeviceConfigProbe()
        return
    }
    val armRes = BleProbeStateMachine.armDeviceConfigStep(probes.probeState, step) ?: return
    probes.probeState = armRes.first
    val armed = armRes.second
    send(cmd, DeviceConfigReadProbe.requestBody(step.key))
    // A reply that already landed advanced the probe step counter, so this stale closure no-ops.
    handler.postDelayed({
        val res = BleProbeStateMachine.timeoutDeviceConfig(probes.probeState, armed) ?: return@postDelayed
        probes.probeState = res.first
        val timedOut = res.second
        timedOut.first.noteTimeout(timedOut.second, (DEVICE_CONFIG_PROBE_TIMEOUT_MS / 1000).toInt())
        // A silent verb is retired by the report, so the plan skips its remaining steps rather
        // than spending another eight seconds on each of them.
        advanceDeviceConfigProbe()
    }, DEVICE_CONFIG_PROBE_TIMEOUT_MS)
}

/** Render + publish + log the report and end the probe (which also re-closes the send() allowlist). */
internal fun WhoopClientAssembly.finishDeviceConfigProbe() {
    val (next, report) = BleProbeStateMachine.finishDeviceConfig(probes.probeState)
    probes.probeState = next
    if (report == null) return
    log("Device-config read probe (#103): ${report.logSummary()}")
    probes._deviceConfigProbe.value = report.render()
}

/** Clear the #103 probe result (Devices dialog dismissed). */
internal fun WhoopClientAssembly.clearDeviceConfigProbe() { probes._deviceConfigProbe.value = null }

/** Decode once. Only the reply to a dispatched WHOOP5 GET may finish a read-back or advance a run. */
internal fun WhoopClientAssembly.routeConfigReadResponse(frame: ByteArray, opcode: Int) {
    val parsed = DeviceConfigReadProbe.parse(frame, link.connectedFamily, opcode)
    val response = parsed.value
    val whoop5 = link.connectedFamily == DeviceFamily.WHOOP5
    val key = if (whoop5) {
        if (response == null) {
            handleDeviceConfigProbeResponse(parsed, opcode, key = null)
            return
        }
        if (!response.isTerminal) return
        captureMgConfigRead(opcode, response) ?: return
    } else null
    handleDeviceConfigProbeResponse(parsed, opcode, key)
    if (opcode == CommandNumber.GET_FF_VALUE.rawValue) {
        handleR22DisableResponse(opcode, read = parsed, key = key)
    } else {
        if (!whoop5 || key == DeviceConfigWriteGate.ECG_RAW_DATA_KEY) handleEcgGateReadBack(parsed)
        if (!whoop5 || key == DeviceConfigWriteGate.BROADCAST_HR_KEY) {
            handleBroadcastHrGateReadBack(parsed)
            handleStrapSharingRead(parsed)
        }
    }
}

internal fun WhoopClientAssembly.handleDeviceConfigProbeResponse(parsed: DeviceConfigReadProbe.Parsed, opcode: Int, key: String?) {
    val res = BleProbeStateMachine.consumeDeviceConfigReply(probes.probeState) ?: return
    val awaiting = res.second.second
    if (opcode != awaiting.opcode || (key != null && key != awaiting.key)) return
    probes.probeState = res.first
    val (report, step) = res.second
    val value = parsed.value
    if (value != null) {
        report.noteReply(value, step)
        if (link.connectedFamily == DeviceFamily.WHOOP4) value.valueFor(step.key)?.let {
            commands.mgConfigSnapshotStore.recordReadBaselineIfAbsent(mgGateDeviceId(),
                MgConfigSnapshotStore.Entry(step.key, opcode, "%02x".format(it)))
        }
    } else report.noteFailure(parsed.failure!!, step)
    advanceDeviceConfigProbe()
}

/**
 * #761: one COMMAND_RESPONSE for 117/118. Guarded on a probe being IN-FLIGHT (like #690) so a stray
 * byte match can never surface a result. Parsing — including the CRC gate — lives in the pure
 * [FeatureFlagProbe]; a frame that fails any check ends the walk with a named reason instead of being
 * decoded. Twin of macOS BLEManager.handleFeatureFlagProbeResponse.
 */
internal fun WhoopClientAssembly.handleFeatureFlagProbeResponse(frame: ByteArray) {
    val res = BleProbeStateMachine.consumeFeatureFlagReply(probes.probeState) ?: return
    probes.probeState = res.first
    val (report, awaiting) = res.second
    if (awaiting == CommandNumber.START_FF_KEY_EXCHANGE.rawValue) {
        val parsed = FeatureFlagProbe.parseStart(frame, link.connectedFamily)
        val start = parsed.value
        if (start != null) {
            report.noteStart(start)
            // A firmware that REFUSED 117 has nothing to enumerate; sending 118 anyway would spend a
            // round-trip to learn what the refusal already said. hasStopped is the report's own named
            // reason, so the driver never has to re-derive one.
            if (report.hasStopped) {
                finishFeatureFlagProbe()
            } else {
                sendFeatureFlagStep(CommandNumber.SEND_NEXT_FF)
            }
        } else {
            // Pass the frame: a reply that failed to decode is the one whose RAW bytes matter most,
            // and a report that kept only the parsed fields cannot be re-examined later.
            report.noteFailure(parsed.failure!!, awaiting, frame)
            finishFeatureFlagProbe()
        }
        return
    }
    val parsed = FeatureFlagProbe.parseNext(frame, link.connectedFamily)
    val next = parsed.value
    if (next == null) {
        // Log the whole frame on a 118 decode failure too — the START (117) arm above already does,
        // and a reply that failed to decode is the only evidence of what the strap put on the wire.
        report.noteFailure(parsed.failure!!, awaiting, frame)
        finishFeatureFlagProbe()
        return
    }
    if (report.noteNext(next)) {
        sendFeatureFlagStep(CommandNumber.SEND_NEXT_FF)
    } else {
        finishFeatureFlagProbe()
    }
}

/** The connected strap's attested 5-generation hardware variant, re-derived from the DIS strings this
 *  connection read rather than cached — UNKNOWN before DIS lands and after a disconnect clears them, and
 *  UNKNOWN is never MG. This is the gate an MG-only capability asks (#891); deliberately independent of
 *  [DeviceFamily], which describes the WIRE PROTOCOL and treats MG and 5.0 as one family. Mirrors the
 *  Swift `BLEManager.whoop5Variant`. */
internal fun WhoopClientAssembly.whoop5Variant(): Whoop5Variant = Whoop5Variant.from(diagnostics.disSerial, diagnostics.disHwRev, diagnostics.disModelNumber)

/** EXPERIMENTAL (#891): write `enable_raw_data_w_ecg`='1'/'0' on an attested MG, then read it back and
 *  report what the strap actually stores — the ack is NOT the result. Gates: opt-in on, MG-attested,
 *  connected + bonded. Not wear-gated (it stores a value, it does not start a stream). Reversible in one
 *  call with on=false. Mirrors `BLEManager.setEcgRawDataGate`. */
internal fun WhoopClientAssembly.setEcgRawDataGate(on: Boolean) {
    if (dispatchGattCallback { setEcgRawDataGate(on) }) return
    if (link.connectedFamily != DeviceFamily.WHOOP5) {
        log("ECG gate (#891): needs a WHOOP 5/MG strap — ignored."); return
    }
    // Safe OFF (on == false) remains reachable even after toggling the experiment OFF so the user
    // can always turn the gate back off (`MG-F01` / `MG-F06`).
    if (on && !puffinExperiment.ecgRawData) {
        log("ECG gate (#891): the experiment is off — enable it in Settings → Experimental first.")
        return
    }
    val variant = whoop5Variant()
    if (!variant.isMG) {
        log(
            "ECG gate (#891): the strap has not attested itself an MG over DIS " +
                "(variant=${variant.label}) — ignored. A plain WHOOP 5.0 has no ECG electrodes.",
        )
        return
    }
    val s = projection._state.value
    if (!s.connected || !s.bonded) {
        log("ECG gate (#891): connect and bond a 5/MG strap first — ignored."); return
    }
    // Mutually exclusive with the Broadcast-HR gate (#1061): both verify over the same 121 read-back.
    if (probes.ecgGateReport != null || sharing.broadcastHrGateReport != null) {
        log("ECG gate (#891): a device-config write is already being verified — ignored."); return
    }

    val report = EcgRawDataGateReport(on)
    probes.ecgGateReport = report
    probes._ecgRawDataGate.value = report
    log(
        "ECG gate (#891): writing ${DeviceConfigWriteGate.ECG_RAW_DATA_KEY}=" +
            "'${DeviceConfigWriteGate.valueString(on)}' via SET_DEVICE_CONFIG_VALUE(119) on an attested " +
            "MG; the write ack will NOT be reported as the result — a GET_DEVICE_CONFIG_VALUE(121) " +
            "read-back follows.",
    )
    val sentEcgGate = send(CommandNumber.SET_DEVICE_CONFIG, DeviceConfigWriteGate.writePayload(on), withResponse = true)
    if (!sentEcgGate) {
        probes.ecgGateReport = null
        probes._ecgRawDataGate.value = null
        return
    }

    // Settle before the read-back, then bound the whole verification with a single read-back window.
    // `ecgGateStep` fences a stale timer from a prior run.
    probes.ecgGateStep += 1
    val armed = probes.ecgGateStep
    handler.postDelayed({
        if (probes.ecgGateReport == null || probes.ecgGateStep != armed) return@postDelayed
        send(CommandNumber.GET_DEVICE_CONFIG_VALUE, DeviceConfigWriteGate.readBackPayload())
        handler.postDelayed(readBack@{
            if (probes.ecgGateReport == null || probes.ecgGateStep != armed) return@readBack
            probes.ecgGateReport?.noteReadBackTimeout((sharing.ecgGateReadBackTimeoutMs / 1000).toInt())
            finishEcgGateWrite()
        }, sharing.ecgGateReadBackTimeoutMs)
    }, sharing.ecgGateSettleMs)
}

internal fun WhoopClientAssembly.finishEcgGateWrite() {
    val report = probes.ecgGateReport ?: return
    probes.ecgGateReport = null
    probes._ecgRawDataGate.value = report
    log("ECG gate (#891):\n${report.render()}")
    // This gate shares the single-flight slot with the sharing write, so a sharing wish may have been
    // held behind it. Replayed here rather than dropped, which is what the old code did.
    applyDeferredSharingWishIfAny()
}

/** Clear the #891 result (Settings row dismissed / disconnect). Twin of Swift clearEcgRawDataGate(). */
internal fun WhoopClientAssembly.clearEcgRawDataGate() { probes._ecgRawDataGate.value = null }

/** The write's own COMMAND_RESPONSE — recorded, never the proof (#891). The puffin envelope puts the
 *  type at cmdOff-2 and the cmd at cmdOff, so the result byte is at cmdOff+2. */
internal fun WhoopClientAssembly.handleEcgGateWriteAck(frame: ByteArray, cmdOff: Int) {
    if (probes.ecgGateReport == null) return
    val resultIndex = cmdOff + 2
    val code = if (frame.size > resultIndex) frame[resultIndex].toInt() and 0xFF else null
    probes.ecgGateReport?.noteWriteAck(code)
    probes._ecgRawDataGate.value = probes.ecgGateReport
}

/** The 121 read-back — the ONLY thing that decides the verdict. */
internal fun WhoopClientAssembly.handleEcgGateReadBack(parsed: DeviceConfigReadProbe.Parsed) {
    val report = probes.ecgGateReport ?: return
    val value = parsed.value
    if (value != null) {
        if (value.isFailure || value.isUnsupported) {
            report.noteReadRefused(value)
        } else if (value.isSuccess || value.resultCode == null) {
            report.noteReadBack(value)
            if (value.isSuccess && value.valueFor(DeviceConfigWriteGate.ECG_RAW_DATA_KEY) != null &&
                report.requested == DeviceConfigWriteGate.valueString(false)) {
                verifyMgConfigRestoration(setOf(DeviceConfigWriteGate.ECG_RAW_DATA_KEY))
            }
        } else return
    } else {
        report.noteReadBackFailure(parsed.failure!!)
    }
    finishEcgGateWrite()
}

/**
 * EXPERIMENTAL (#174): write the official app's `enable_r22_*` SET_CONFIG sequence to a bonded
 * WHOOP 5/MG to switch on the deep biometric (type-0x2F "R22") streams the strap withholds from a
 * fresh third-party connection. Exact 15-flag sequence + values built byte-for-byte by
 * [Whoop5Config] (documented by judes.club + Asherlc/dofek). Port of `BLEManager.enableWhoop5DeepData`.
 *
 * Safety: only runs when the deep-data experiment is opted in AND the strap is a bonded, worn 5/MG.
 * The R22 stream is on-wrist gated. Each flag is one SET_CONFIG write WITH RESPONSE, spaced ~80 ms.
 * Reversible — it only changes which data the strap emits. After it runs, wear + sync and share the
 * strap log so we can confirm the deeper records start flowing.
 */
internal fun WhoopClientAssembly.enableWhoop5DeepData() {
    if (dispatchGattCallback { enableWhoop5DeepData() }) return
    if (link.connectedFamily != DeviceFamily.WHOOP5) {
        log("Deep-data: needs a WHOOP 5.0/MG strap — ignored."); return
    }
    if (!puffinExperiment.isDeepDataEnabled) {
        log("Deep-data: the deep-data experiment is off — enable it in Settings first."); return
    }
    val s = projection._state.value
    if (!s.connected || !s.encryptedBond) {
        // The R22 SET_CONFIG writes go over the encrypted command channel, so the live-HR-only
        // shortcut (bonded true, encryptedBond false on a 5/MG still owned by the official app,
        // #69/#266) can't carry them. Require the genuine bond, or the writes silently fail (#269).
        log("Deep-data: needs the full encrypted bond, not the live-HR-only link. Close the official WHOOP app, put the strap in pairing mode, and bond it to NOOP first — ignored."); return
    }
    if (!s.worn) {
        log("Deep-data: the R22 stream is on-wrist only — put the strap ON, then try again."); return
    }
    val originalGatt = link.gatt ?: run {
        log("Deep-data: no active GATT handle — ignored."); return
    }
    val originalLinkGeneration = history.connectGeneration
    val originalDeviceKey = mgGateDeviceId()
    projection._state.update { it.copy(r22FlagsAccepted = 0) }   // fresh attempt
    val flags = Whoop5Config.enableR22Sequence
    cancelR22EnableBurst()
    val runToken: Long
    val startDeepDataOptOutGen = PuffinExperiment.deepDataOptOutGeneration()
    val startSettingWritesOptOutGen = com.noop.prefs.NoopPrefs.settingWritesOptOutGeneration()
    synchronized(commands.r22EnableLock) {
        runToken = ++commands.r22EnableRunToken
        commands.r22EnableActiveLinkGeneration = originalLinkGeneration
        commands.r22EnableActiveDeviceKey = originalDeviceKey
        commands.r22EnableDeepDataOptOutGen = startDeepDataOptOutGen
        commands.r22EnableSettingWritesOptOutGen = startSettingWritesOptOutGen
        commands.r22RemainingUnsent = flags.size
        commands.r22EnablePendingCount = flags.size
        commands.r22EnableInFlight = true
    }
    log("Deep-data: sending the ${flags.size}-flag enable_r22 sequence (experimental, reversible)…")
    val scheduled = ArrayList<Runnable>(flags.size + 1)
    flags.forEachIndexed { i, flag ->
        val stepRunnable = Runnable {
            val activeRun = synchronized(commands.r22EnableLock) {
                commands.r22EnableInFlight &&
                    commands.r22EnableRunToken == runToken &&
                    commands.r22EnableActiveLinkGeneration == originalLinkGeneration &&
                    commands.r22EnableActiveDeviceKey == originalDeviceKey &&
                    commands.r22EnableDeepDataOptOutGen == PuffinExperiment.deepDataOptOutGeneration() &&
                    commands.r22EnableSettingWritesOptOutGen == com.noop.prefs.NoopPrefs.settingWritesOptOutGeneration()
            }
            if (!activeRun ||
                !isCurrentLink(originalGatt, originalLinkGeneration) ||
                mgGateDeviceId() != originalDeviceKey ||
                !puffinExperiment.isDeepDataEnabled ||
                !settingWritesAllowed() ||
                isR22DisableActive()
            ) {
                cancelR22EnableBurst(runToken)
                return@Runnable
            }
            val enqueued = sendCommand(
                cmd = CommandNumber.SET_CONFIG,
                payload = byteArrayOf(0x01) + Whoop5Config.payloadBody(flag.name, flag.value),
                withResponse = true,
                r22EnableRunToken = runToken,
                r22EnableConfigKey = flag.name,
            )
            if (!enqueued) {
                noteDroppedR22Enable(runToken, commandSeq = null)
            }
        }
        scheduled.add(stepRunnable)
        handler.postDelayed(stepRunnable, 80L * i)
    }
    val doneLogRunnable = Runnable {
        val activeRun = synchronized(commands.r22EnableLock) {
            commands.r22EnableRunToken == runToken &&
                commands.r22EnableActiveLinkGeneration == originalLinkGeneration &&
                commands.r22EnableActiveDeviceKey == originalDeviceKey
        }
        if (!activeRun || !isCurrentLink(originalGatt, originalLinkGeneration) || mgGateDeviceId() != originalDeviceKey) {
            return@Runnable
        }
        log("Deep-data: sequence sent. Keep the strap on, let it sync, then share your strap log — we're looking for new deep records (type-0x2F) to start arriving. To undo it later, use \"Turn deep data back off\" — disableWhoop5DeepData() writes '0' to the same sixteen keys and reads each one back. (#174)")
    }
    scheduled.add(doneLogRunnable)
    synchronized(commands.r22EnableLock) {
        if (commands.r22EnableRunToken == runToken) {
            commands.r22EnableScheduledRunnables.addAll(scheduled)
            val timeout = Runnable { cancelR22EnableBurst(runToken) }
            commands.r22EnableTimeoutRunnable = timeout
            handler.postDelayed(timeout, 80L * flags.size + 10_000L)
        }
    }
    handler.postDelayed(doneLogRunnable, 80L * flags.size + 200L)
}

/**
 * EXPERIMENTAL (#174): the undo of [enableWhoop5DeepData] — write '0' to the sixteen `enable_r22_*`
 * feature flags and report, per key, the value the strap actually stores afterwards. Port of
 * `BLEManager.disableWhoop5DeepData`.
 *
 * Why this exists: the Settings copy has promised since #174 that the R22 unlock is "reversible", and
 * that was true about the hardware and false about the app — NOOP shipped an enable button and no way
 * back, so the only routes out were the official WHOOP app or a factory reset.
 *
 * Why it is staged rather than sixteen writes: '0' is the confirmed off value in the device-config
 * namespace (#181, hardware-validated) and that namespace shares this one's entire wire idiom — but no
 * FEATURE flag has ever been observed holding '0', and the two namespaces are proven separate at the
 * verb level. So the run writes ONE flag, reads it back, and only touches the other fifteen if the
 * strap actually stopped reporting the old value.
 *
 * The ack is never the proof: SELECT_WRIST returns SUCCESS for a no-op and FAILURE for a real mutation
 * on this firmware, so only the value a GET_FF_VALUE(128) read returns is reported as state (#907/#891).
 *
 * Same guards as the enable minus wear: the on-wrist gate exists because the R22 STREAM is on-wrist
 * only, and turning a feature off should not require strapping the device back on.
 */
internal fun WhoopClientAssembly.disableWhoop5DeepData() {
    if (dispatchGattCallback { disableWhoop5DeepData() }) return
    if (link.connectedFamily != DeviceFamily.WHOOP5) {
        log("Deep-data disable: needs a WHOOP 5.0/MG strap — ignored."); return
    }
    // NOTE there is deliberately NO isDeepDataEnabled guard here. There was one, and it made this whole
    // function unreachable from the control users actually use: the Settings switch writes the pref
    // false the moment it is flipped OFF, THEN raises the "Clear the R22 flags on your strap?" dialog.
    // By the time the user taps "Clear flags on strap" the pref is already false, so the guard returned
    // at the top and nothing happened — the same shape of defect this change exists to fix (UI
    // promising an undo that never runs). The send allowlist now gates the off-value writes on
    // r22DisableRun != null instead, which is the state that is actually about this operation. (#174)
    val s = projection._state.value
    if (!s.connected || !s.encryptedBond) {
        log("Deep-data disable: needs the full encrypted bond, not the live-HR-only link. Close the official WHOOP app, put the strap in pairing mode, and bond it to NOOP first — ignored."); return
    }
    val startResult = BleProbeStateMachine.startR22Disable(probes.probeState, R22DisableReport()).also { res ->
        if (res is ProbeStartResult.Started) probes.probeState = res.nextState
    }
    if (startResult is ProbeStartResult.Refused) {
        log("Deep-data disable: another probe (${startResult.activeProbeName}) is already in flight — ignored."); return
    }
    cancelR22EnableBurst()
    probes._r22DisableReport.value = WAITING_DEVICE_CONFIG_PROBE
    log(
        "Deep-data disable (#174): clearing the ${Whoop5Config.disableR22Sequence.size}-flag R22 " +
            "sequence — writing '0' via SET_FF_VALUE(120), each verified with GET_FF_VALUE(128). " +
            "Probing ${R22DisableReport.PROBE_KEY} first; the other flags are only written if that one moves."
    )
    advanceR22Disable()
}

/** Send the next planned step, or finish when the plan is done. */
internal fun WhoopClientAssembly.advanceR22Disable() {
    val activeReport = (probes.probeState.active as? ActiveBleProbe.R22Disable)?.report
    val step = activeReport?.nextStep()
    if (step == null) { finishR22Disable(); return }
    val cmd = CommandNumber.entries.firstOrNull { it.rawValue == step.opcode }
    if (cmd == null) {
        log("Deep-data disable: refusing to send unknown opcode ${step.opcode}")
        finishR22Disable(); return
    }
    val payload: ByteArray
    if (step.isWrite) {
        payload = byteArrayOf(0x01) +
            Whoop5Config.payloadBody(step.key, Whoop5Config.FEATURE_FLAG_OFF_VALUE)
        // Fail closed: the same predicate the send path consults, asked here too, so a future edit that
        // widened the plan cannot put an unrecognised key or value on the wire.
        if (!FeatureFlagWriteGate.admitsDisableWrite(step.opcode, payload, isR22DisableActive())) {
            log("Deep-data disable: refusing to write ${step.key} — not admitted by the feature-flag gate")
            finishR22Disable(); return
        }
    } else {
        if (!FeatureFlagWriteGate.isReadBackOpcode(step.opcode)) {
            log("Deep-data disable: refusing to read with opcode ${step.opcode}")
            finishR22Disable(); return
        }
        payload = DeviceConfigReadProbe.requestBody(step.key)
    }
    val armRes = BleProbeStateMachine.armR22DisableStep(probes.probeState, step) ?: return
    probes.probeState = armRes.first
    val armed = probes.probeState.active as ActiveBleProbe.R22Disable
    val sent = sendCommand(cmd, payload, withResponse = true, r22DisableWrite = armed.takeIf { step.isWrite })
    if (!sent && step.isWrite) {
        activeReport.noteAbandoned("could not queue the write to ${step.key}")
        finishR22Disable()
        return
    }
    handler.postDelayed({
        val res = BleProbeStateMachine.timeoutR22Disable(probes.probeState, armed.step) ?: return@postDelayed
        probes.probeState = res.first
        val timedOut = res.second
        timedOut.first.noteTimeout(timedOut.second, (DEVICE_CONFIG_PROBE_TIMEOUT_MS / 1000).toInt())
        if (timedOut.second.isWrite) finishR22Disable() else advanceR22Disable()
    }, DEVICE_CONFIG_PROBE_TIMEOUT_MS)
}

/** Render + publish + log the report and end the run (which also re-closes the 128 send allowlist). */
internal fun WhoopClientAssembly.finishR22Disable() {
    val (next, report) = BleProbeStateMachine.finishR22Disable(probes.probeState)
    probes.probeState = next
    if (report == null) return
    val lastRead = report.readings.associateBy { it.key }
    verifyMgConfigRestoration(
        requiredBaselineKeys = report.attemptedWriteKeys,
        evidenceKeys = lastRead.filterValues { it.resultCode == 1 && it.value != null }.keys,
    )
    publishR22DisableReport(report)
}

internal fun WhoopClientAssembly.publishR22DisableReport(report: R22DisableReport) {
    // The "Strap accepted N/16 R22 flags" line reports the last ENABLE send. If this run cleared even
    // one key that claim is stale, so retire it rather than leaving the card asserting the strap is
    // unlocked while the report below says it was just cleared.
    if (report.outcomes.values.any { it.isSuccess }) {
        projection._state.update { it.copy(r22FlagsAccepted = 0) }
    }
    val text = report.render()
    log("Deep-data disable (#174):\n$text")
    probes._r22DisableReport.value = text
}

/** Clear the #174 disable result (Settings card dismissed). */
internal fun WhoopClientAssembly.clearR22DisableReport() { probes._r22DisableReport.value = null }

/**
 * #174: one COMMAND_RESPONSE belonging to a disable run — either a SET_FF_VALUE(120) write ack or a
 * GET_FF_VALUE(128) read-back. Guarded on a run being IN-FLIGHT so a stray byte match can never
 * surface a result. Parsing — including the CRC gate — lives in the pure [DeviceConfigReadProbe].
 */
internal fun WhoopClientAssembly.handleR22DisableResponse(
    opcode: Int, writeStatus: Int? = null, echoedSeq: Int? = null,
    read: DeviceConfigReadProbe.Parsed? = null, key: String? = null,
) {
    val active = probes.probeState.active as? ActiveBleProbe.R22Disable ?: return
    if (writeStatus != null) {
        val attempt = active.writeAttempt ?: return
        if (attempt.linkGeneration != history.connectGeneration || attempt.seq != echoedSeq) return
        if (!attempt.accepted && writeStatus != 0 && writeStatus != 3) return
    }
    val res = BleProbeStateMachine.consumeR22DisableReply(probes.probeState) ?: return
    val awaiting = res.second.second
    if (opcode != awaiting.opcode || (key != null && key != awaiting.key)) return
    probes.probeState = res.first
    val (report, step) = res.second
    if (step.isWrite) {
        val retry = commands.pendingRetry
        if (retry?.r22DisableWrite?.report === report && retry.commandSeq == echoedSeq) {
            clearPendingRetry(retry)
            handler.post { drainWriteQueue() }
        }
        report.noteWriteAck(writeStatus!!, step)
        if (writeStatus != 1) {
            finishR22Disable()
            return
        }
    } else {
        val response = read!!.value
        when {
            response == null -> report.noteReadFailure(read.failure!!, step)
            response.isSuccess -> report.noteReadBack(response, step)
            response.isFailure || response.isUnsupported -> report.noteReadRefused(response, step)
            else -> return
        }
    }
    advanceR22Disable()
}

/** Abandon a disable run the link interrupted, re-closing the 128 send allowlist. */
internal fun WhoopClientAssembly.abandonR22DisableRun(why: String) {
    val (next, report) = BleProbeStateMachine.finishR22Disable(probes.probeState)
    probes.probeState = next
    if (report == null) return
    report.noteAbandoned(why)
    publishR22DisableReport(report)
}
