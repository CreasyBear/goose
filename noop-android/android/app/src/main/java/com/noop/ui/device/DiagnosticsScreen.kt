package com.noop.ui.device

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.R
import com.noop.ble.PuffinExperiment
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.LogExport
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import kotlinx.coroutines.launch
import com.noop.testcentre.DisplayPerformanceMonitor
import com.noop.testcentre.TestCentre
import com.noop.testcentre.TestDomain

/** The three pages of Diagnostics. */
internal enum class DiagnosticsTab(val label: String) {
    Link("Link & Packets"),
    Sensors("ECG & IMU"),
    System("System"),
}

/** A strap-changing switch asks first: what it does, and the word on the button that turns it on. */
internal class GateConfirm(val title: String, val body: String, val confirmLabel: String, val onConfirm: () -> Unit)

/**
 * A switch backed by a stored flag that nothing else on the page reads: it remembers [initial] and writes each change.
 */
@Composable
internal fun StoredFlagSwitch(
    title: String,
    subtitle: String,
    initial: Boolean,
    enabled: Boolean = true,
    subtitleMaxLines: Int = 4,
    onChange: (Boolean) -> Unit,
) {
    var on by remember { mutableStateOf(initial) }
    GooseSwitchRow(
        title = title,
        subtitle = subtitle,
        checked = on,
        enabled = enabled,
        subtitleMaxLines = subtitleMaxLines,
        onCheckedChange = {
            on = it
            onChange(it)
        },
    )
    GooseHairlineDivider()
}

/**
 * Diagnostics: every strap, link and research tool in one place, on three pages. Every gate that writes to the strap
 * or speeds up the link is off by default, and the ones that change the strap ask before they turn on.
 */
@Composable
fun DiagnosticsScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(DiagnosticsTab.Link) }
    var pendingGate by remember { mutableStateOf<GateConfirm?>(null) }
    val testCentre = remember { TestCentre.from(context) }

    // The display test mode samples frame timing for as long as this page is open.
    DisposableEffect(Unit) {
        if (testCentre.active(TestDomain.DISPLAY)) startDisplayMonitor(context, viewModel)
        onDispose { DisplayPerformanceMonitor.stop() }
    }
    LaunchedEffect(Unit) {
        if (testCentre.active(TestDomain.DISPLAY)) DisplayPerformanceMonitor.emitDataVolume()
    }

    GoosePageShell(title = "Diagnostics", subtitle = "Every gate is off by default", onBack = onBack) {
        item(key = "tabs") {
            GooseUnderlineTabs(items = DiagnosticsTab.entries.map { it to it.label }, selected = tab, onSelect = { tab = it })
        }
        when (tab) {
            DiagnosticsTab.Link -> item(key = "link") { DiagnosticsLink(viewModel) { pendingGate = it } }
            DiagnosticsTab.Sensors -> item(key = "sensors") { DiagnosticsSensors(viewModel) }
            DiagnosticsTab.System -> item(key = "system") { DiagnosticsSystem(viewModel, testCentre) { pendingGate = it } }
        }
    }

    pendingGate?.let { gate ->
        GooseConfirmDialog(
            onDismissRequest = { pendingGate = null },
            title = { Text(gate.title) },
            text = { Text(gate.body, style = GooseType.Body) },
            confirmButton = {
                GooseTextDoor(text = gate.confirmLabel, onClick = {
                    gate.onConfirm()
                    pendingGate = null
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { pendingGate = null }) },
        )
    }
}

/** Link & Packets: the four safety gates, the pairing and bond-repair switches, raw packet capture and the logs. */
@Composable
private fun DiagnosticsLink(viewModel: AppViewModel, confirm: (GateConfirm) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val live by viewModel.live.collectAsStateWithLifecycle()
    val puffin = remember(context) { PuffinExperiment.from(context) }
    var historyAck by remember { mutableStateOf(NoopPrefs.historyAckEnabled(context)) }
    var strapWrites by remember { mutableStateOf(NoopPrefs.strapSettingWritesEnabled(context)) }
    var fastHistorySync by remember { mutableStateOf(NoopPrefs.fastHistorySync(context)) }
    var fastLinkPhy by remember { mutableStateOf(NoopPrefs.fastLinkPhy(context)) }
    var rawCaptureBusy by remember { mutableStateOf(false) }
    var rawAndLogBusy by remember { mutableStateOf(false) }
    val armed = listOf(historyAck, strapWrites, fastHistorySync, fastLinkPhy).count { it }

    GooseSection(title = "Strap safety gates", trailingDoor = if (armed == 0) "All off" else "$armed on") {
        GooseSwitchRow(
            title = "History ACK (0x17)",
            subtitle = "Tells the strap synced history was received, so it can free that memory.",
            checked = historyAck,
            subtitleMaxLines = 4,
            onCheckedChange = { wantOn ->
                if (wantOn) confirm(GateConfirm(
                    "Enable History ACK (0x17)",
                    "Acknowledging history tells the strap those bursts were consumed and advances its trim pointer. Keep off when sharing the strap with another client.",
                    "Enable",
                ) {
                    NoopPrefs.setHistoryAckEnabled(context, true)
                    historyAck = true
                }) else {
                    NoopPrefs.setHistoryAckEnabled(context, false)
                    historyAck = false
                }
            },
        )
        GooseHairlineDivider()
        GooseSwitchRow(
            title = "Strap setting writes",
            subtitle = "Allows persistent configuration writes to the strap (rename, device config).",
            checked = strapWrites,
            subtitleMaxLines = 4,
            onCheckedChange = { wantOn ->
                if (wantOn) confirm(GateConfirm(
                    "Enable strap setting writes",
                    "Permits writes that alter strap settings (rename 77/140, SET_DEVICE_CONFIG 119, SET_CONFIG 120). Turn off to keep the strap read-only.",
                    "Enable",
                ) {
                    NoopPrefs.setStrapSettingWritesEnabled(context, true)
                    strapWrites = true
                }) else {
                    NoopPrefs.setStrapSettingWritesEnabled(context, false)
                    strapWrites = false
                }
            },
        )
        GooseHairlineDivider()
        GooseSwitchRow(
            title = "Fast history sync",
            subtitle = "Requests a high-priority connection while history downloads.",
            checked = fastHistorySync,
            subtitleMaxLines = 4,
            onCheckedChange = { wantOn ->
                if (wantOn) confirm(GateConfirm(
                    "Enable fast history sync",
                    "Switches the connection priority to high during history download. Uses more strap battery while it runs.",
                    "Enable",
                ) {
                    NoopPrefs.setFastHistorySync(context, true)
                    fastHistorySync = true
                }) else {
                    NoopPrefs.setFastHistorySync(context, false)
                    fastHistorySync = false
                    // The 2M link only runs with fast sync, so it goes off with it.
                    if (fastLinkPhy) {
                        NoopPrefs.setFastLinkPhy(context, false)
                        fastLinkPhy = false
                    }
                }
            },
        )
        GooseHairlineDivider()
        GooseSwitchRow(
            title = "2M PHY fast link",
            subtitle = "Requests LE 2M PHY during history download (needs fast history sync).",
            checked = fastLinkPhy,
            enabled = fastHistorySync || fastLinkPhy,
            subtitleMaxLines = 4,
            onCheckedChange = { wantOn ->
                if (wantOn) confirm(GateConfirm(
                    "Enable 2M PHY fast link",
                    "Requests LE 2M PHY on supported phones during history download. Turn off if the link drops mid-sync.",
                    "Enable",
                ) {
                    NoopPrefs.setFastLinkPhy(context, true)
                    fastLinkPhy = true
                }) else {
                    NoopPrefs.setFastLinkPhy(context, false)
                    fastLinkPhy = false
                }
            },
        )
    }

    GooseSection(title = "Pairing and bond repair", trailingDoor = if (live.whoop5Detected) "5 / MG detected" else null) {
        StoredFlagSwitch(stringResource(R.string.raw_diag_protocol_probes), stringResource(R.string.raw_diag_protocol_probes_detail), puffin.isEnabled) { puffin.isEnabled = it }
        StoredFlagSwitch(stringResource(R.string.raw_diag_pair), "Asks Android to bond explicitly, for 5/MG link tests.", puffin.explicitBond) { puffin.explicitBond = it }
        StoredFlagSwitch(stringResource(R.string.raw_diag_clear_stale_bond), "Removes a stale phone bond automatically after repeated fast connect drops.", puffin.clearStaleBond) { puffin.clearStaleBond = it }
        StoredFlagSwitch(stringResource(R.string.raw_diag_unbonded_offload), "Subscribes on an unbonded link and reads the clock once per link.", puffin.unbondedOffload) { puffin.unbondedOffload = it }
        StoredFlagSwitch("Client hello despite refusal", "Sends the hello even after this strap refused a bond.", puffin.helloDespiteBondRefusal) { puffin.helloDespiteBondRefusal = it }
        StoredFlagSwitch(stringResource(R.string.raw_diag_broadcast_hr), "Writes the reversible 5/MG advertising flag for external monitors.", puffin.broadcastHr) {
            puffin.broadcastHr = it
            viewModel.ble.setBroadcastHr(it)
        }
        StoredFlagSwitch(stringResource(R.string.raw_diag_hr_service), "Controls the strap's standard heart rate service (0x180D).", puffin.standardHrService) {
            puffin.standardHrService = it
            viewModel.ble.setStandardHrService(it)
        }
        GooseGhostButton(text = "Probe advertising name", enabled = live.connected, onClick = { viewModel.ble.probeAdvertisingName() })
    }

    GooseSection(title = "Packets and logs", showBottomRule = false) {
        StoredFlagSwitch(stringResource(R.string.raw_diag_passive), "Captures raw frames already arriving during history sync.", puffin.isCaptureEnabled) { puffin.isCaptureEnabled = it }
        StoredFlagSwitch("Debug log mirror", "Mirrors the strap connection log to Android logcat.", NoopPrefs.debugLogging(context)) { viewModel.setDebugLogging(it) }
        StoredFlagSwitch("Rolling detailed capture", "Keeps a rolling strap log file across app restarts.", NoopPrefs.detailedCapture(context)) { viewModel.setDetailedCapture(it) }
        StoredFlagSwitch("Polar debug logging", "Logs capability details when a Polar band connects.", NoopPrefs.polarDebugLogging(context)) { viewModel.setPolarDebugLogging(it) }
        StoredFlagSwitch("Oura 0x49 onset keying", "Experimental onset keying for the Oura sleep stages.", NoopPrefs.ouraOnsetKeying(context)) { viewModel.setOuraOnsetKeying(it) }
        StoredFlagSwitch("Oura full notification mask", "Sends 1c 01 ff instead of 3f on the next Oura connect.", NoopPrefs.ouraNotifyMaskFull(context)) { viewModel.setOuraNotifyMaskFull(it) }
        GooseGhostButton(text = "Share raw capture", enabled = !rawCaptureBusy, onClick = {
            rawCaptureBusy = true
            scope.launch {
                try {
                    LogExport.shareWhoop5Capture(context, live.whoop5Detected, live.encryptedBond)
                } finally {
                    rawCaptureBusy = false
                }
            }
        })
        GooseGhostButton(text = stringResource(R.string.raw_diag_export_log), enabled = !rawAndLogBusy, onClick = {
            rawAndLogBusy = true
            scope.launch {
                try {
                    LogExport.shareRawAndLog(context, viewModel.ble.exportLogText(), live.whoop5Detected, live.encryptedBond)
                } finally {
                    rawAndLogBusy = false
                }
            }
        })
    }
}
