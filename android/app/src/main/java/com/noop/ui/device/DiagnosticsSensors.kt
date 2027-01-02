package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.R
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.mgcore.ImuReading
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.BluetoothControl
import com.noop.ui.BluetoothGate
import com.noop.ui.BluetoothSafetyPage
import com.noop.ui.DiagnosticsRead
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

@Composable
internal fun SensorTools(viewModel: AppViewModel, session: DiagnosticsSession) {
    val ble = viewModel.ble
    val live by viewModel.live.collectAsStateWithLifecycle()
    val tokens = GooseTheme.tokens
    val trace by ble.claspEcg.trace.collectAsStateWithLifecycle()
    val imu by ble.imuSession.state.collectAsStateWithLifecycle()
    val heart by viewModel.liveHeart.collectAsStateWithLifecycle()
    val current = live.connected && session.read().link
    GooseMgCapabilityLadder(viewModel, engineeringLabels = true)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        CoreText("Clasp ECG · 100 Hz", role = GooseType.RowTitle)
        if (current && trace.isNotEmpty()) {
            GooseLiveWaveform(samples = { trace.map { it.toFloat() } }, color = tokens.contentPrimary,
                spoken = "Clasp ECG trace", capacity = 400)
        } else MissingTrace()
        // The same sheet, consent and refusal states as the archive. No second probe start/stop.
        GooseEcgCaptureEntry(ble)
        CoreText("Motion arrival rate · 0–${ImuReading.CEILING_HZ} Hz", role = GooseType.RowTitle)
        if (session.read().rateHz != null) {
            GooseLiveWaveform(samples = { imu.reading.rates.map { it.toFloat() } }, color = tokens.signalLabActive,
                spoken = "Motion arrival rate", capacity = 30, range = 0f..ImuReading.CEILING_HZ.toFloat())
        } else MissingTrace()
        CoreText("R-R intervals · ms", role = GooseType.RowTitle)
        if (current && heart.beats.isNotEmpty()) {
            GooseLiveWaveform(samples = { heart.beats.takeLast(60).map { it.toFloat() } },
                color = tokens.signalStrain, spoken = "R-R intervals", capacity = 60)
        } else MissingTrace()
    }
}

@Composable
private fun MissingTrace() = CoreText("Not measured", role = GooseType.Detail, color = GooseTheme.tokens.contentSecondary)

/**
 * Single wearer-facing explanation per Advanced Bluetooth control, reused in the switch row, spoken semantics,
 * and confirmation dialog: states what it does, whether it stays on the strap or only this phone, battery/storage/sharing
 * cost, and how to turn it off — zero command numbers or protocol identifiers.
 */
internal fun advancedBluetoothControlDetail(control: BluetoothControl, note: String? = null): String {
    val body = when (control) {
        BluetoothControl.Writes ->
            "Lets Goose change the strap’s name, alarm and sensor options. Changes written to the strap stay on the strap and can use more strap battery; switch this off to stop further writes, and turn off any strap option individually."
        BluetoothControl.DeepData ->
            "Unlocks the controls below to record extra sensor detail on the strap. Once turned on, the setting stays on the strap and uses more strap battery and phone storage until you turn it off on the strap below."
        BluetoothControl.RawEcg ->
            "Unlocks the controls below to include raw ECG samples from a supported clasp strap without starting a recording. Once turned on, the setting stays on the strap and uses extra battery and storage during recordings until you turn it off on the strap below."
        BluetoothControl.History ->
            "Uses a faster Bluetooth link while saved history transfers. Saved on this phone only, uses more phone and strap battery during sync, and stops when switched off."
        BluetoothControl.FastLink ->
            "Uses higher-speed Bluetooth radio transfer during faster history sync on supported phones. Saved on this phone only, uses a little more battery during sync, and stops when switched off."
        BluetoothControl.Repair ->
            "Clears a stuck Bluetooth pairing on this phone after repeated connection drops so you can pair again. Changes this phone only with no battery cost; switch this off to keep pairings untouched."
        BluetoothControl.Broadcast ->
            "Broadcasts live heart rate from the strap and turns on its heart-rate service. Stays on the strap, lets nearby equipment read your heart rate without pairing and uses more strap battery until switched off here."
        BluetoothControl.Service ->
            "Exposes live heart rate on the strap for fitness apps and gym equipment. Stays on the strap, lets connected devices read your heart rate and uses more strap battery until switched off here."
        BluetoothControl.Probe ->
            "Allows status checks and wrist-alarm commands while connected. Saved on this phone only, uses a small amount of battery during checks, and stops when switched off."
        BluetoothControl.Pair ->
            "Asks Android to confirm Bluetooth pairing on each test connection. Saved on this phone only with no extra battery or sharing cost, and stops when switched off."
        BluetoothControl.Unbonded ->
            "Checks the strap clock and saved history once before pairing completes. Saved on this phone only, uses brief Bluetooth activity on connect, and stops when switched off."
        BluetoothControl.Retry ->
            "Retries the initial connection handshake once if pairing is declined. Saved on this phone only, uses one extra connection attempt, and stops when switched off."
    }
    return listOfNotNull(note?.takeIf { it.isNotBlank() }, body).joinToString(" ")
}

internal const val DEEP_DATA_STRAP_ENABLE_TITLE = "Turn on deep data on strap"
internal const val DEEP_DATA_STRAP_ENABLE_DETAIL =
    "Turns on extra sensor recording on this strap. It stays on the strap and uses more strap battery and phone storage until you turn it off on the strap."
internal const val DEEP_DATA_STRAP_DISABLE_TITLE = "Turn off deep data on strap"
internal const val DEEP_DATA_STRAP_DISABLE_DETAIL =
    "Turns off extra sensor recording stored on this strap and returns it to normal battery and storage use."
internal const val RAW_ECG_STRAP_ENABLE_TITLE = "Turn on raw ECG on strap"
internal const val RAW_ECG_STRAP_ENABLE_DETAIL =
    "Allows raw ECG samples on this strap. It stays on the strap and uses more battery and storage during recordings until you turn it off on the strap."
internal const val RAW_ECG_STRAP_DISABLE_TITLE = "Turn off raw ECG on strap"
internal const val CHECK_STRAP_NAME_TITLE = "Check strap Bluetooth name"

@Composable
internal fun BluetoothControls(viewModel: AppViewModel, session: DiagnosticsSession, confirm: (GateConfirm) -> Unit) {
    val context = LocalContext.current
    val ble = viewModel.ble
    val live by ble.state.collectAsStateWithLifecycle()
    val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    val broadcast by ble.broadcastSwitch.collectAsStateWithLifecycle()
    val service by ble.hrServiceSwitch.collectAsStateWithLifecycle()
    val report by ble.r22DisableReport.collectAsStateWithLifecycle()
    val rawReport by ble.ecgRawDataGate.collectAsStateWithLifecycle()
    val prefs = remember(context) { PuffinExperiment.from(context) }
    val history = rememberStoredFlag { NoopPrefs.fastHistorySync(context) }
    val fast = rememberStoredFlag { NoopPrefs.fastLinkPhy(context) }
    val deep = rememberStoredFlag { prefs.isDeepDataEnabled }
    val raw = rememberStoredFlag { prefs.ecgRawData }
    val capability = session.read()
    val scope = rememberCoroutineScope()
    val link = ble.assembly.history.connectGeneration
    fun command(action: () -> Unit) {
        scope.launch(ble.assembly.bleDispatcher) {
            if (session.current() && link == ble.assembly.history.connectGeneration) action()
        }
    }
    // The native setting owner stores an offline wish and sends it only on a verified link.
    fun canChooseSharing() = session.current() && ble.activeDeviceIsWhoop &&
        (!ble.state.value.connected || session.read().secure)
    val gates = listOf(
        BluetoothGate(
            BluetoothControl.Writes, "On the strap", "Change strap settings",
            advancedBluetoothControlDetail(BluetoothControl.Writes),
            rememberStoredFlag { NoopPrefs.strapSettingWritesEnabled(context) },
        ),
        BluetoothGate(
            BluetoothControl.DeepData, "On the strap", "Deep data",
            advancedBluetoothControlDetail(BluetoothControl.DeepData),
            deep,
        ),
        BluetoothGate(
            BluetoothControl.RawEcg, "On the strap", "Raw ECG data",
            advancedBluetoothControlDetail(BluetoothControl.RawEcg),
            raw,
        ),
        BluetoothGate(
            BluetoothControl.History, "Speed", "Faster history sync",
            advancedBluetoothControlDetail(BluetoothControl.History),
            history,
        ),
        BluetoothGate(
            BluetoothControl.FastLink, "Speed", "Faster connection",
            advancedBluetoothControlDetail(BluetoothControl.FastLink),
            fast, history || fast,
        ),
        BluetoothGate(
            BluetoothControl.Repair, "Pairing", "Remove a broken pairing",
            advancedBluetoothControlDetail(BluetoothControl.Repair),
            rememberStoredFlag { prefs.clearStaleBond },
        ),
        BluetoothGate(
            BluetoothControl.Broadcast, "Sharing", "Share heart rate with other devices",
            advancedBluetoothControlDetail(BluetoothControl.Broadcast, broadcast.note),
            broadcast.on, canChooseSharing() || broadcast.wish != null, broadcast.tapped,
        ),
        BluetoothGate(
            BluetoothControl.Service, "Sharing", stringResource(R.string.raw_diag_hr_service),
            advancedBluetoothControlDetail(BluetoothControl.Service, service.note),
            service.on, canChooseSharing() || service.wish != null, service.tapped,
        ),
        BluetoothGate(
            BluetoothControl.Probe, "Connection tests", "Test messages",
            advancedBluetoothControlDetail(BluetoothControl.Probe),
            rememberStoredFlag { prefs.isEnabled },
        ),
        BluetoothGate(
            BluetoothControl.Pair, "Connection tests", "Ask to pair every time",
            advancedBluetoothControlDetail(BluetoothControl.Pair),
            rememberStoredFlag { prefs.explicitBond },
        ),
        BluetoothGate(
            BluetoothControl.Unbonded, "Connection tests", "Read history before pairing",
            advancedBluetoothControlDetail(BluetoothControl.Unbonded),
            rememberStoredFlag { prefs.unbondedOffload },
        ),
        BluetoothGate(
            BluetoothControl.Retry, "Connection tests", "Try again after a refusal",
            advancedBluetoothControlDetail(BluetoothControl.Retry),
            rememberStoredFlag { prefs.helloDespiteBondRefusal },
        ),
    )

    LaunchedEffect(session, live.connected, live.bonded, capability.link) {
        command { if (session.read().link && ble.state.value.bonded) ble.readStrapSharingState() }
    }
    BluetoothSafetyPage(DiagnosticsRead(sample = false, gates = gates)) { change ->
        val gate = gates.single { it.control == change.control }
        fun applyChange() {
            if (!session.current() || !gate.enabled) return
            val on = change.enabled
            when (change.control) {
                BluetoothControl.Writes -> NoopPrefs.setStrapSettingWritesEnabled(context, on)
                BluetoothControl.History -> {
                    viewModel.setFastHistorySync(on)
                    if (!on && NoopPrefs.fastLinkPhy(context)) viewModel.setFastLinkPhy(false)
                }
                BluetoothControl.FastLink -> if (!on || NoopPrefs.fastHistorySync(context)) viewModel.setFastLinkPhy(on)
                BluetoothControl.Repair -> prefs.clearStaleBond = on
                BluetoothControl.Probe -> prefs.isEnabled = on
                BluetoothControl.Pair -> prefs.explicitBond = on
                BluetoothControl.Unbonded -> prefs.unbondedOffload = on
                BluetoothControl.Retry -> prefs.helloDespiteBondRefusal = on
                BluetoothControl.DeepData -> prefs.isDeepDataEnabled = on
                BluetoothControl.RawEcg -> prefs.ecgRawData = on
                BluetoothControl.Broadcast -> command {
                    if (ble.broadcastSwitch.value == broadcast && (canChooseSharing() || broadcast.wish != null)) {
                        ble.setBroadcastHr(on)
                    }
                }
                BluetoothControl.Service -> command {
                    if (ble.hrServiceSwitch.value == service && (canChooseSharing() || service.wish != null)) {
                        ble.setStandardHrService(on)
                    }
                }
            }
        }
        if (change.enabled) confirm(GateConfirm(gate.title, gate.detail, "Turn on", ::applyChange))
        else applyChange()
    }

    if (!capability.secure) CoreText("Strap commands require a connected, encrypted link.", role = GooseType.Detail)
    fun canDeep(enable: Boolean): Boolean = session.read().secure && ble.state.value.whoop5Detected &&
        if (enable) prefs.isDeepDataEnabled && ble.state.value.worn
        else ble.r22DisableReport.value != WhoopBleClient.WAITING_DEVICE_CONFIG_PROBE
    fun canRaw(enable: Boolean): Boolean = session.read().secure && ble.whoop5VariantFlow.value.isMG &&
        !ble.ecgMayBeRunning && (!enable || prefs.ecgRawData)
    // Off remains available after a local opt-out. Neither opt-in sends a command.
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        if (deep) {
            GooseCoreActionPill(DEEP_DATA_STRAP_ENABLE_TITLE, enabled = canDeep(true)) {
                confirm(GateConfirm(DEEP_DATA_STRAP_ENABLE_TITLE, DEEP_DATA_STRAP_ENABLE_DETAIL, "Turn on") {
                    command { if (canDeep(true)) ble.enableWhoop5DeepData() }
                })
            }
        }
        if (deep || live.whoop5Detected) {
            GooseCoreActionPill(DEEP_DATA_STRAP_DISABLE_TITLE, enabled = canDeep(false)) {
                confirm(GateConfirm(DEEP_DATA_STRAP_DISABLE_TITLE, DEEP_DATA_STRAP_DISABLE_DETAIL, "Turn off") {
                    command { if (canDeep(false)) ble.disableWhoop5DeepData() }
                })
            }
        }
        report?.let { CoreText(it, role = GooseType.Detail) }
        if (raw) {
            GooseCoreActionPill(RAW_ECG_STRAP_ENABLE_TITLE, enabled = canRaw(true)) {
                confirm(GateConfirm(RAW_ECG_STRAP_ENABLE_TITLE, RAW_ECG_STRAP_ENABLE_DETAIL, "Turn on") {
                    command { if (canRaw(true)) ble.setEcgRawDataGate(true) }
                })
            }
        }
        if (raw || variant.isMG) {
            GooseCoreActionPill(RAW_ECG_STRAP_DISABLE_TITLE, enabled = canRaw(false)) {
                command { if (canRaw(false)) ble.setEcgRawDataGate(false) }
            }
        }
        rawReport?.let { CoreText(it.summary, role = GooseType.Detail) }
        GooseCoreActionPill(CHECK_STRAP_NAME_TITLE, enabled = capability.link) {
            command { if (session.read().link) ble.probeAdvertisingName() }
        }
    }
}
