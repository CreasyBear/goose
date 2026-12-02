package com.noop.ui.goose

import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildConfig
import com.noop.R
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.data.StorageFootprint
import com.noop.data.WhoopDatabase
import com.noop.prefs.NoopPrefs
import com.noop.testcentre.CaptureKind
import com.noop.testcentre.DisplayPerformanceMonitor
import com.noop.testcentre.ReportReviewGate
import com.noop.testcentre.TestBundleAssembler
import com.noop.testcentre.TestBundleMeta
import com.noop.testcentre.TestCentre
import com.noop.testcentre.TestCentreLayout
import com.noop.testcentre.TestDomain
import com.noop.testcentre.TestMode
import com.noop.testcentre.TestPriority
import com.noop.testcentre.TestReportFlow
import com.noop.ui.AppViewModel
import com.noop.ui.LogExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Native Braun / Leica Hardware & Engineering Lab (retires legacy `UtilityRoute.TestCentre`).
 *
 * Cleanly isolates:
 * 1. The 4 fail-closed, default-OFF BLE safety gates (`KEY_HISTORY_ACK`, `KEY_STRAP_SETTING_WRITES`,
 *    `KEY_FAST_HISTORY_SYNC`, `KEY_FAST_LINK_PHY`), each gated by an explicit confirmation dialog.
 * 2. `TestCentre` domain modes & redacted report assembly/review (`TestBundleAssembler` / `TestReportFlow`).
 * 3. `PuffinExperiment` 5/MG protocol research switches, advertising-name probe & raw capture export.
 */
@Composable
fun GooseHardwareLabScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val live by viewModel.live.collectAsStateWithLifecycle()

    val selectedModelName = remember {
        NoopPrefs.of(context).getString("noop.selectedWhoopModel", null)
    }
    val is5MG = selectedModelName == WhoopModel.WHOOP5_MG.name || live.whoop5Detected

    // --- Section 1: 4 Default-OFF BLE Safety Gates ---
    var historyAck by remember { mutableStateOf(NoopPrefs.historyAckEnabled(context)) }
    var strapWrites by remember { mutableStateOf(NoopPrefs.strapSettingWritesEnabled(context)) }
    var fastHistorySync by remember { mutableStateOf(NoopPrefs.fastHistorySync(context)) }
    var fastLinkPhy by remember { mutableStateOf(NoopPrefs.fastLinkPhy(context)) }
    var pendingSafetyGate by remember { mutableStateOf<SafetyGateConfirm?>(null) }

    // --- Section 2: TestCentre modes & redacted report flow ---
    val testCentre = remember { TestCentre.from(context) }
    var activeDomains by remember {
        mutableStateOf(
            TestCentreLayout.visibleModes(is5MG)
                .filter { testCentre.active(it.domain) }
                .map { it.domain }
                .toSet(),
        )
    }
    var pendingReport by remember { mutableStateOf<LabPendingReport?>(null) }
    var reportShareBusy by remember { mutableStateOf(false) }

    // --- Section 3: PuffinExperiment protocol research switches ---
    val puffinExperiment = remember { PuffinExperiment.from(context) }
    var protocolProbes by remember { mutableStateOf(puffinExperiment.isEnabled) }
    var broadcastHr by remember { mutableStateOf(puffinExperiment.broadcastHr) }
    var standardHrService by remember { mutableStateOf(puffinExperiment.standardHrService) }
    var explicitBond by remember { mutableStateOf(puffinExperiment.explicitBond) }
    var unbondedOffload by remember { mutableStateOf(puffinExperiment.unbondedOffload) }
    var clearStaleBond by remember { mutableStateOf(puffinExperiment.clearStaleBond) }
    var deepData by remember { mutableStateOf(puffinExperiment.isDeepDataEnabled) }
    var ecgRawData by remember { mutableStateOf(puffinExperiment.ecgRawData) }
    var ecgProbe by remember { mutableStateOf(puffinExperiment.ecgEnabled) }
    var passiveRawCapture by remember { mutableStateOf(puffinExperiment.isCaptureEnabled) }
    var ppgHrSubLag by remember { mutableStateOf(puffinExperiment.ppgHrSubLagInterp) }
    var hrvReadiness by remember { mutableStateOf(puffinExperiment.hrvReadiness) }
    var conciergeComposer by remember { mutableStateOf(NoopPrefs.conciergeComposerEnabled(context)) }
    var ecgMayBeRunning by remember { mutableStateOf(viewModel.ble.ecgMayBeRunning) }
    val r22DisableReport by viewModel.ble.r22DisableReport.collectAsStateWithLifecycle()
    val ecgGateReport by viewModel.ble.ecgRawDataGate.collectAsStateWithLifecycle()
    val ecgVariant by viewModel.ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    var rawCaptureBusy by remember { mutableStateOf(false) }
    var rawAndLogBusy by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        if (testCentre.active(TestDomain.DISPLAY)) {
            DisplayPerformanceMonitor.dataVolumeProvider = { viewModel.repo.dataVolumeSnapshot(viewModel.activeStrapId) }
            DisplayPerformanceMonitor.start(context) { line ->
                viewModel.ble.externalLog(line, TestDomain.DISPLAY)
            }
        }
        onDispose { DisplayPerformanceMonitor.stop() }
    }
    LaunchedEffect(Unit) {
        if (testCentre.active(TestDomain.DISPLAY)) DisplayPerformanceMonitor.emitDataVolume()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Hardware & Engineering Lab",
            subtitle = "SAFETY GATES · PROTOCOL DIAGNOSTICS",
            onBack = onBack,
            instrumentMode = true,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            // --- 1. BLE Safety Gates (4 Default-OFF) ---
            GooseInstrumentPanel(
                title = "BLE SAFETY GATES (DEFAULT OFF)",
                trailing = "FAIL-CLOSED",
                trailingColor = tokens.signalWarning,
            ) {
                Text(
                    text = "All four strap-mutating or link-accelerating gates ship OFF by default. Enabling any gate requires explicit confirmation.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
                Spacer(Modifier.height(8.dp))

                LabToggleRow(
                    title = "History ACK (0x17)",
                    detail = "Acknowledges synced history bursts on the strap, advancing strap watermarks.",
                    checked = historyAck,
                    onCheckedChange = { wantOn ->
                        if (wantOn) {
                            pendingSafetyGate = SafetyGateConfirm(
                                title = "Enable History ACK (0x17)",
                                body = "Acknowledging history tells the strap those bursts were consumed. Keep OFF when sharing the strap with another client.",
                                onConfirm = {
                                    NoopPrefs.setHistoryAckEnabled(context, true)
                                    historyAck = true
                                },
                            )
                        } else {
                            NoopPrefs.setHistoryAckEnabled(context, false)
                            historyAck = false
                        }
                    },
                )
                GooseHairlineDivider()

                LabToggleRow(
                    title = "Strap Setting Writes",
                    detail = "Allows sending persistent configuration write opcodes to the strap.",
                    checked = strapWrites,
                    onCheckedChange = { wantOn ->
                        if (wantOn) {
                            pendingSafetyGate = SafetyGateConfirm(
                                title = "Enable Strap Setting Writes",
                                body = "Permits GATT writes that alter strap settings. Disable to enforce read-only strap operation.",
                                onConfirm = {
                                    NoopPrefs.setStrapSettingWritesEnabled(context, true)
                                    strapWrites = true
                                },
                            )
                        } else {
                            NoopPrefs.setStrapSettingWritesEnabled(context, false)
                            strapWrites = false
                        }
                    },
                )
                GooseHairlineDivider()

                LabToggleRow(
                    title = "Fast History Sync",
                    detail = "Requests high-priority BLE connection intervals during history offload.",
                    checked = fastHistorySync,
                    onCheckedChange = { wantOn ->
                        if (wantOn) {
                            pendingSafetyGate = SafetyGateConfirm(
                                title = "Enable Fast History Sync",
                                body = "Switches BLE connection priority to HIGH during history offload. Uses more strap battery while offloading.",
                                onConfirm = {
                                    NoopPrefs.setFastHistorySync(context, true)
                                    fastHistorySync = true
                                },
                            )
                        } else {
                            NoopPrefs.setFastHistorySync(context, false)
                            fastHistorySync = false
                            if (fastLinkPhy) {
                                NoopPrefs.setFastLinkPhy(context, false)
                                fastLinkPhy = false
                            }
                        }
                    },
                )
                GooseHairlineDivider()

                LabToggleRow(
                    title = "2M PHY Fast Link",
                    detail = "Requests LE 2M PHY during offload (requires Fast History Sync).",
                    checked = fastLinkPhy,
                    enabled = fastHistorySync || fastLinkPhy,
                    onCheckedChange = { wantOn ->
                        if (wantOn) {
                            pendingSafetyGate = SafetyGateConfirm(
                                title = "Enable 2M PHY Fast Link",
                                body = "Requests LE 2M PHY on supported controllers during history offload. Disable if links drop mid-sync.",
                                onConfirm = {
                                    NoopPrefs.setFastLinkPhy(context, true)
                                    fastLinkPhy = true
                                },
                            )
                        } else {
                            NoopPrefs.setFastLinkPhy(context, false)
                            fastLinkPhy = false
                        }
                    },
                )
            }

            Spacer(Modifier.height(12.dp))

            // --- 2. Test Modes & Redacted Bug Reports ---
            GooseInstrumentPanel(
                title = "DIAGNOSTIC TEST MODES",
                trailing = "${activeDomains.size} ACTIVE",
            ) {
                val modes = remember(is5MG) { TestCentreLayout.visibleModes(is5MG) }
                modes.forEachIndexed { idx, mode ->
                    val isOn = mode.domain in activeDomains
                    LabToggleRow(
                        title = mode.title,
                        detail = mode.blurb,
                        checked = isOn,
                        onCheckedChange = { on ->
                            if (on) {
                                testCentre.activate(mode.domain)
                                activeDomains = activeDomains + mode.domain
                            } else {
                                testCentre.deactivate(mode.domain)
                                activeDomains = activeDomains - mode.domain
                            }
                            if (mode.domain == TestDomain.DISPLAY) {
                                if (on) {
                                    DisplayPerformanceMonitor.dataVolumeProvider =
                                        { viewModel.repo.dataVolumeSnapshot(viewModel.activeStrapId) }
                                    DisplayPerformanceMonitor.start(context) { line ->
                                        viewModel.ble.externalLog(line, TestDomain.DISPLAY)
                                    }
                                    scope.launch { DisplayPerformanceMonitor.emitDataVolume() }
                                } else {
                                    DisplayPerformanceMonitor.stop()
                                }
                            }
                        },
                    )
                    if (isOn) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            GooseGhostButton(
                                text = "Review & Share ${mode.title}",
                                icon = Icons.Rounded.BugReport,
                                onClick = {
                                    scope.launch {
                                        pendingReport = buildLabPendingReport(
                                            context = context,
                                            mode = mode,
                                            logText = viewModel.ble.exportLogText(),
                                            vm = viewModel,
                                        )
                                    }
                                },
                            )
                        }
                    }
                    if (idx < modes.lastIndex) {
                        GooseHairlineDivider()
                    }
                }

                Spacer(Modifier.height(10.dp))
                GoosePrimaryButton(
                    text = "Build Redacted Diagnostic Bundle",
                    icon = Icons.Rounded.BugReport,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            pendingReport = buildLabPendingReport(
                                context = context,
                                mode = LAB_MASTER_REPORT_MODE,
                                logText = viewModel.ble.exportLogText(),
                                vm = viewModel,
                            )
                        }
                    },
                )
            }

            Spacer(Modifier.height(12.dp))

            // --- 3. WHOOP 5 / MG Protocol Research & Raw Capture ---
            GooseInstrumentPanel(
                title = "WHOOP 5 / MG PROTOCOL RESEARCH",
                trailing = if (is5MG) "5/MG DETECTED" else "4.0 / STANDBY",
            ) {
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_protocol_probes),
                    detail = stringResource(R.string.raw_diag_protocol_probes_detail),
                    checked = protocolProbes,
                    onCheckedChange = {
                        protocolProbes = it
                        puffinExperiment.isEnabled = it
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_broadcast_hr),
                    detail = "Writes the reversible WHOOP 5/MG advertising flag for external monitors.",
                    checked = broadcastHr,
                    onCheckedChange = {
                        broadcastHr = it
                        puffinExperiment.broadcastHr = it
                        viewModel.ble.setBroadcastHr(it)
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_hr_service),
                    detail = "Controls strap 0x180D standard HR service channel.",
                    checked = standardHrService,
                    onCheckedChange = {
                        standardHrService = it
                        puffinExperiment.standardHrService = it
                        viewModel.ble.setStandardHrService(it)
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_pair),
                    detail = "Experimental explicit Android bonding for 5/MG link tests.",
                    checked = explicitBond,
                    onCheckedChange = {
                        explicitBond = it
                        puffinExperiment.explicitBond = it
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_unbonded_offload),
                    detail = "Subscribes notify characteristics on an unbonded link and issues GET_CLOCK once per link.",
                    checked = unbondedOffload,
                    onCheckedChange = {
                        unbondedOffload = it
                        puffinExperiment.unbondedOffload = it
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_clear_stale_bond),
                    detail = "Clears stale Android bond automatically after repeated fast-path connect drops.",
                    checked = clearStaleBond,
                    onCheckedChange = {
                        clearStaleBond = it
                        puffinExperiment.clearStaleBond = it
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_r22),
                    detail = "R22 deep-data research toggle (off by default).",
                    checked = deepData,
                    onCheckedChange = {
                        deepData = it
                        puffinExperiment.isDeepDataEnabled = it
                    },
                )
                if (deepData) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GooseGhostButton(
                            text = stringResource(R.string.raw_diag_r22_enable),
                            enabled = live.encryptedBond && live.worn,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.ble.enableWhoop5DeepData() },
                        )
                        GooseGhostButton(
                            text = stringResource(R.string.raw_diag_r22_clear),
                            enabled = live.encryptedBond && r22DisableReport != WhoopBleClient.WAITING_DEVICE_CONFIG_PROBE,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.ble.disableWhoop5DeepData() },
                        )
                    }
                    r22DisableReport?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it, style = GooseType.MonoCaption)
                    }
                }
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_ecg),
                    detail = "MG-only ECG raw-data gate instrumentation (non-medical).",
                    checked = ecgRawData,
                    onCheckedChange = {
                        ecgRawData = it
                        puffinExperiment.ecgRawData = it
                    },
                )
                if (ecgRawData) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GooseGhostButton(
                            text = stringResource(R.string.raw_diag_ecg_on),
                            enabled = live.bonded && ecgVariant.isMG,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.ble.setEcgRawDataGate(true) },
                        )
                        GooseGhostButton(
                            text = stringResource(R.string.raw_diag_ecg_off),
                            enabled = live.bonded && ecgVariant.isMG,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.ble.setEcgRawDataGate(false) },
                        )
                    }
                    ecgGateReport?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it.summary, style = GooseType.MonoCaption)
                    }
                }
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_ecg_probe),
                    detail = "30 s MG clasp ECG session probe instrumentation (non-medical).",
                    checked = ecgProbe,
                    onCheckedChange = {
                        ecgProbe = it
                        puffinExperiment.ecgEnabled = it
                    },
                )
                if (ecgProbe || ecgMayBeRunning) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GooseGhostButton(
                            text = stringResource(R.string.raw_diag_ecg_probe_start),
                            enabled = live.bonded && ecgVariant.isMG && !ecgMayBeRunning,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                viewModel.ble.ecgStartCapture()
                                ecgMayBeRunning = viewModel.ble.ecgMayBeRunning
                            },
                        )
                        GooseGhostButton(
                            text = stringResource(R.string.raw_diag_ecg_probe_stop),
                            enabled = live.bonded && ecgVariant.isMG,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                viewModel.ble.ecgStopCapture()
                                ecgMayBeRunning = viewModel.ble.ecgMayBeRunning
                            },
                        )
                    }
                }
                GooseHairlineDivider()
                LabToggleRow(
                    title = stringResource(R.string.raw_diag_passive),
                    detail = "Captures raw BLE frames already arriving during history sync.",
                    checked = passiveRawCapture,
                    onCheckedChange = {
                        passiveRawCapture = it
                        puffinExperiment.isCaptureEnabled = it
                    },
                )

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GooseGhostButton(
                        text = "Probe Adv Name",
                        enabled = live.connected,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.ble.probeAdvertisingName() },
                    )
                    GooseGhostButton(
                        text = "Share Raw",
                        icon = Icons.Rounded.Upload,
                        enabled = !rawCaptureBusy,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            rawCaptureBusy = true
                            scope.launch {
                                try {
                                    LogExport.shareWhoop5Capture(context, live.whoop5Detected, live.encryptedBond)
                                } finally {
                                    rawCaptureBusy = false
                                }
                            }
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                GooseGhostButton(
                    text = stringResource(R.string.raw_diag_export_log),
                    icon = Icons.Rounded.Upload,
                    enabled = !rawAndLogBusy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        rawAndLogBusy = true
                        scope.launch {
                            try {
                                LogExport.shareRawAndLog(
                                    context,
                                    viewModel.ble.exportLogText(),
                                    live.whoop5Detected,
                                    live.encryptedBond,
                                )
                            } finally {
                                rawAndLogBusy = false
                            }
                        }
                    },
                )
            }

            Spacer(Modifier.height(12.dp))

            // --- 4. Experimental Research Algorithms ---
            GooseInstrumentPanel(
                title = "EXPERIMENTAL RESEARCH",
                trailing = "OPT-IN",
            ) {
                LabToggleRow(
                    title = "HR-from-PPG sub-lag interpolation",
                    detail = "Parabolic sub-lag refinement for reconstructed 5/MG optical HR.",
                    checked = ppgHrSubLag,
                    onCheckedChange = {
                        ppgHrSubLag = it
                        puffinExperiment.ppgHrSubLagInterp = it
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = "HRV readiness (Plews/Altini)",
                    detail = "Read-only smallest-worthwhile-change 7-night HRV baseline indicator.",
                    checked = hrvReadiness,
                    onCheckedChange = {
                        hrvReadiness = it
                        puffinExperiment.hrvReadiness = it
                    },
                )
                GooseHairlineDivider()
                LabToggleRow(
                    title = "Today Concierge Composer",
                    detail = "Shows the voice, photo, and text capture composer on Today (default off).",
                    checked = conciergeComposer,
                    onCheckedChange = {
                        conciergeComposer = it
                        NoopPrefs.setConciergeComposerEnabled(context, it)
                    },
                )
                GooseTwinHardwareLabSection(context = context)
            }

            Spacer(Modifier.height(28.dp))
        }
    }

    pendingSafetyGate?.let { gate ->
        AlertDialog(
            onDismissRequest = { pendingSafetyGate = null },
            containerColor = tokens.surfaceSlab,
            title = { Text(gate.title, style = GooseType.CardTitle) },
            text = { Text(gate.body, style = GooseType.Body) },
            confirmButton = {
                TextButton(
                    onClick = {
                        gate.onConfirm()
                        pendingSafetyGate = null
                    },
                ) {
                    Text("Enable", style = GooseType.TabularSmall.copy(color = tokens.signalWarning))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingSafetyGate = null }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }

    pendingReport?.let { report ->
        AlertDialog(
            onDismissRequest = { pendingReport = null },
            containerColor = tokens.surfaceSlab,
            title = { Text("Review redacted bundle", style = GooseType.CardTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (report.modeInactive) {
                        Text(
                            text = "This test mode is currently off, so no mode-specific capture lines were collected.",
                            style = GooseType.Caption.copy(color = tokens.signalWarning),
                        )
                    }
                    Text(
                        text = report.gate.previewText.ifBlank { "(nothing to share yet)" },
                        style = GooseType.MonoCaption,
                        modifier = Modifier
                            .heightIn(max = 300.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (!reportShareBusy) {
                            reportShareBusy = true
                            report.gate.confirm()
                            scope.launch {
                                try {
                                    TestReportFlow.run(
                                        context = context,
                                        profile = report.profile,
                                        title = report.title,
                                        version = BuildConfig.VERSION_NAME,
                                        platform = "Android",
                                        osVersion = Build.VERSION.RELEASE ?: "?",
                                        gate = report.gate,
                                        entries = report.entries,
                                    )
                                } finally {
                                    reportShareBusy = false
                                }
                            }
                            pendingReport = null
                        }
                    },
                ) {
                    Text("Share", style = GooseType.TabularSmall)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingReport = null }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }
}

private data class SafetyGateConfirm(
    val title: String,
    val body: String,
    val onConfirm: () -> Unit,
)

private class LabPendingReport(
    val profile: TestDomain,
    val title: String,
    val entries: List<Pair<String, ByteArray>>,
    val gate: ReportReviewGate,
    val modeInactive: Boolean,
)

private val LAB_MASTER_REPORT_MODE = TestMode(
    domain = TestDomain.MASTER,
    title = "Diagnostic Report",
    blurb = "",
    icon = "ic_bug",
    priority = TestPriority.HIGH,
    captures = emptyList(),
    questionnaire = emptyList(),
    liveReadout = emptyList(),
    capture = CaptureKind.Toggle,
    includesScreenshot = false,
    requires5MG = false,
)

private suspend fun buildLabPendingReport(
    context: Context,
    mode: TestMode,
    logText: String,
    vm: AppViewModel,
): LabPendingReport = withContext(Dispatchers.IO) {
    val dbPath = context.getDatabasePath(WhoopDatabase.DB_NAME)
    var dbBytes = 0L
    for (suffix in listOf("", "-wal", "-shm")) {
        val f = File(dbPath.path + suffix)
        if (f.exists()) dbBytes += f.length()
    }
    val rows = vm.repo.storageRowCounts()
    val rowBytes = StorageFootprint(WhoopDatabase.get(context)).byteEstimates(rows)
    var rawBytes = 0L
    for (name in listOf(
        WhoopBleClient.WHOOP5_CAPTURE_FILE,
        WhoopBleClient.WHOOP5_CAPTURE_FILE + ".1",
    )) {
        val f = File(context.filesDir, name)
        if (f.exists()) rawBytes += f.length()
    }
    val storage = if (dbBytes > 0L || rows.isNotEmpty() || rawBytes > 0L) {
        TestBundleMeta.Storage(
            dbBytes = dbBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            rows = rows,
            rawCaptureBytes = rawBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            rowBytes = rowBytes,
        )
    } else {
        null
    }
    val strapModel = NoopPrefs.of(context).getString("noop.selectedWhoopModel", null)?.let { name ->
        try {
            WhoopModel.valueOf(name).displayName
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }
    val entries = TestBundleAssembler.assemble(context, mode.domain, logText, storage, strapModel)
    val modeInactive = mode.domain != TestDomain.MASTER && !TestCentre.from(context).active(mode.domain)
    LabPendingReport(mode.domain, mode.title, entries, ReportReviewGate(entries), modeInactive)
}

@Composable
private fun LabToggleRow(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.CardTitle.copy(
                    color = if (enabled) tokens.contentPrimary else tokens.contentTertiary,
                ),
            )
            Text(
                text = detail,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = tokens.contentOnActionPrimary,
                checkedTrackColor = tokens.surfaceActionPrimary,
                uncheckedThumbColor = tokens.contentSecondary,
                uncheckedTrackColor = tokens.surfaceElevated,
                uncheckedBorderColor = tokens.borderGridRule,
            ),
        )
    }
}

@Composable
private fun GooseTwinHardwareLabSection(context: android.content.Context) {
    var twinEnabled by remember { mutableStateOf(NoopPrefs.gooseTwinEnabled(context)) }
    var twinSound by remember { mutableStateOf(NoopPrefs.gooseTwinSoundEnabled(context)) }
    var twinMono by remember { mutableStateOf(NoopPrefs.gooseTwinMono1Bit(context)) }

    GooseHairlineDivider()
    LabToggleRow(
        title = "Silly Goose Digital Twin",
        detail = "2-bit Bayer physiological mirror inside the Today Charge dial (default off).",
        checked = twinEnabled,
        onCheckedChange = {
            twinEnabled = it
            NoopPrefs.setGooseTwinEnabled(context, it)
        },
    )
    if (twinEnabled) {
        GooseHairlineDivider()
        LabToggleRow(
            title = "Digital Twin Piezo Honk",
            detail = "Procedural 22 kHz piezo sound cues; auto-muted when ringer is silent or vibrate.",
            checked = twinSound,
            onCheckedChange = {
                twinSound = it
                NoopPrefs.setGooseTwinSoundEnabled(context, it)
            },
        )
        GooseHairlineDivider()
        LabToggleRow(
            title = "Digital Twin 1-Bit Leica Mono",
            detail = "Renders the porthole strictly in two-register Obsidian and Bone.",
            checked = twinMono,
            onCheckedChange = {
                twinMono = it
                NoopPrefs.setGooseTwinMono1Bit(context, it)
            },
        )
    }
}
