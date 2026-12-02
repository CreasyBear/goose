package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.analytics.Baselines
import com.noop.ble.PuffinExperiment
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel

/**
 * Isolated Bucket 3 Hardware & Engineering Lab drawer (`GooseEngineeringLabScreen`).
 *
 * Houses ALL fail-closed BLE safety gates (`KEY_HISTORY_ACK`, `KEY_STRAP_SETTING_WRITES`,
 * `KEY_FAST_HISTORY_SYNC`, `KEY_FAST_LINK_PHY`), hardware/protocol probes ([PuffinExperiment]),
 * raw BLE logging/capture, unverified SpO2 `@82` strap estimate display, and opt-in Structured
 * Experiments (N-of-1). Every single control in this drawer is strictly default-OFF (`false`) and
 * never auto-enabled.
 */
@Composable
fun GooseEngineeringLabScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenBiohackLab: () -> Unit,
    onOpenTestCentre: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val puffin = remember(context) { PuffinExperiment.from(context) }

    // 4 BLE Safety Gates (all strictly default-OFF)
    var historyAck by remember { mutableStateOf(NoopPrefs.historyAckEnabled(context)) }
    var strapSettingWrites by remember { mutableStateOf(NoopPrefs.strapSettingWritesEnabled(context)) }
    var fastHistorySync by remember { mutableStateOf(NoopPrefs.fastHistorySync(context)) }
    var fastLinkPhy by remember { mutableStateOf(NoopPrefs.fastLinkPhy(context)) }

    // Confirmation modals for hardware-mutating BLE safety gates
    var confirmAckDialog by remember { mutableStateOf(false) }
    var confirmWritesDialog by remember { mutableStateOf(false) }
    var confirmRecalibrateDialog by remember { mutableStateOf(false) }

    // Diagnostics, unverified signals, and opt-in research (all strictly default-OFF)
    var debugLogging by remember { mutableStateOf(NoopPrefs.debugLogging(context)) }
    var detailedCapture by remember { mutableStateOf(NoopPrefs.detailedCapture(context)) }
    var polarDebugLogging by remember { mutableStateOf(NoopPrefs.polarDebugLogging(context)) }
    var ouraOnsetKeying by remember { mutableStateOf(NoopPrefs.ouraOnsetKeying(context)) }
    var ouraNotifyMaskFull by remember { mutableStateOf(NoopPrefs.ouraNotifyMaskFull(context)) }
    var spo2Candidate by remember { mutableStateOf(NoopPrefs.spo2CandidateDisplay(context)) }
    var structuredExperiments by remember { mutableStateOf(NoopPrefs.structuredExperimentsEnabled(context)) }

    // PuffinExperiment hardware & protocol probe flags (all strictly default-OFF)
    var puffinProbes by remember { mutableStateOf(puffin.isEnabled) }
    var puffinCapture by remember { mutableStateOf(puffin.isCaptureEnabled) }
    var puffinDeepData by remember { mutableStateOf(puffin.isDeepDataEnabled) }
    var puffinBroadcastHr by remember { mutableStateOf(puffin.broadcastHr) }
    var puffinStandardHr by remember { mutableStateOf(puffin.standardHrService) }
    var puffinEcg by remember { mutableStateOf(puffin.ecgEnabled) }
    var puffinEcgRaw by remember { mutableStateOf(puffin.ecgRawData) }
    var puffinImu by remember { mutableStateOf(puffin.imuEnabled) }
    var puffinExplicitBond by remember { mutableStateOf(puffin.explicitBond) }
    var puffinClearStaleBond by remember { mutableStateOf(puffin.clearStaleBond) }
    var puffinUnbondedOffload by remember { mutableStateOf(puffin.unbondedOffload) }
    var puffinHelloRefusal by remember { mutableStateOf(puffin.helloDespiteBondRefusal) }
    var puffinPpgSubLag by remember { mutableStateOf(puffin.ppgHrSubLagInterp) }
    var puffinHrvReadiness by remember { mutableStateOf(puffin.hrvReadiness) }
    var puffinMotionWake by remember { mutableStateOf(puffin.motionAwareWake) }

    val armedBleGates = listOf(historyAck, strapSettingWrites, fastHistorySync, fastLinkPhy).count { it }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Hardware & Engineering Lab",
            subtitle = "FAIL-CLOSED · ALL GATES DEFAULT OFF",
            onBack = onBack,
            instrumentMode = true,
        )

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                // Section 1: 4 Fail-Closed BLE Safety Gates
                GooseInstrumentPanel(
                    title = "BLE SAFETY GATES",
                    trailing = if (armedBleGates == 0) "ALL LOCKED" else "$armedBleGates ARMED",
                    trailingColor = if (armedBleGates == 0) tokens.contentSecondary else tokens.signalWarning,
                ) {
                    EngineeringLabSwitchRow(
                        title = "Acknowledge History (ACK 23)",
                        subtitle = "Advances strap trim pointer after offload · Default OFF (peek-only)",
                        checked = historyAck,
                        onCheckedChange = { want ->
                            if (want) {
                                confirmAckDialog = true
                            } else {
                                historyAck = false
                                viewModel.setHistoryAckEnabled(false)
                            }
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Persistent Strap Setting Writes",
                        subtitle = "Permits rename (77/140), SET_DEVICE_CONFIG (119), SET_CONFIG (120) · Default OFF",
                        checked = strapSettingWrites,
                        onCheckedChange = { want ->
                            if (want) {
                                confirmWritesDialog = true
                            } else {
                                strapSettingWrites = false
                                viewModel.setStrapSettingWritesEnabled(false)
                            }
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Fast History Sync (HIGH Priority)",
                        subtitle = "Experimental GATT HIGH connection-priority burst during offload · Default OFF",
                        checked = fastHistorySync,
                        onCheckedChange = { on ->
                            fastHistorySync = on
                            viewModel.setFastHistorySync(on)
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Fast Link PHY (LE 2M)",
                        subtitle = "Experimental LE 2M PHY request around historical offload · Default OFF",
                        checked = fastLinkPhy,
                        onCheckedChange = { on ->
                            fastLinkPhy = on
                            viewModel.setFastLinkPhy(on)
                        },
                    )
                }

                Spacer(Modifier.height(10.dp))

                // Section 2: Research & Unverified Biosignals
                GooseInstrumentPanel(
                    title = "UNVERIFIED SIGNALS & RESEARCH",
                    trailing = "OPT-IN",
                    trailingColor = tokens.contentTertiary,
                ) {
                    EngineeringLabSwitchRow(
                        title = "Unverified SpO₂ @82 Strap Estimate",
                        subtitle = "Display uncalibrated WHOOP 5/MG @82 fallback estimate · Default OFF",
                        checked = spo2Candidate,
                        onCheckedChange = { on ->
                            spo2Candidate = on
                            viewModel.setSpo2CandidateDisplay(on)
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Structured Experiments (N-of-1)",
                        subtitle = "Opt-in protocol stepper & archived verdict ledger · Default OFF",
                        checked = structuredExperiments,
                        onCheckedChange = { on ->
                            structuredExperiments = on
                            NoopPrefs.setStructuredExperimentsEnabled(context, on)
                        },
                    )
                    if (structuredExperiments) {
                        GooseHairlineDivider()
                        GooseHairlineRow(
                            icon = Icons.Rounded.Science,
                            iconTint = tokens.contentSecondary,
                            title = "Open Structured Experiments",
                            subtitle = "Active trials, washout & preserved evidence ledger",
                            onClick = onOpenBiohackLab,
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Section 2B: Silly Goose Digital Twin (RC-H12, default OFF)
                GooseTwinEngineeringLabPanel(context = context)

                Spacer(Modifier.height(10.dp))

                // Section 3: WHOOP 5/MG Hardware & Protocol Probes (PuffinExperiment)
                GooseInstrumentPanel(
                    title = "WHOOP 5/MG & SENSOR PROBES",
                    trailing = "EXPERIMENTAL",
                    trailingColor = tokens.contentTertiary,
                ) {
                    EngineeringLabSwitchRow(
                        title = "WHOOP 5/MG Protocol Probes",
                        subtitle = "Send experimental puffin commands on fd4b0002 · Default OFF",
                        checked = puffinProbes,
                        onCheckedChange = { on ->
                            puffinProbes = on
                            puffin.isEnabled = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Raw 5/MG Backfill Capture",
                        subtitle = "Record incoming raw puffin frames to local JSONL · Default OFF",
                        checked = puffinCapture,
                        onCheckedChange = { on ->
                            puffinCapture = on
                            puffin.isCaptureEnabled = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "R22 Deep-Data Unlock",
                        subtitle = "Persistent strap SET_CONFIG write for R22 streams · Default OFF",
                        checked = puffinDeepData,
                        onCheckedChange = { on ->
                            puffinDeepData = on
                            puffin.isDeepDataEnabled = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Strap Direct HR Broadcast",
                        subtitle = "Firmware Heart Rate Service (0x180D) advertising toggle · Default OFF",
                        checked = puffinBroadcastHr,
                        onCheckedChange = { on ->
                            puffinBroadcastHr = on
                            puffin.broadcastHr = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Standard HR Service Control",
                        subtitle = "TOGGLE_GENERIC_HR_PROFILE firmware switch · Default OFF",
                        checked = puffinStandardHr,
                        onCheckedChange = { on ->
                            puffinStandardHr = on
                            puffin.standardHrService = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Clasp MG ECG Probe",
                        subtitle = "Allow TOGGLE_LABRADOR ECG capture sessions · Default OFF",
                        checked = puffinEcg,
                        onCheckedChange = { on ->
                            puffinEcg = on
                            puffin.ecgEnabled = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "ECG Raw-Data Gate",
                        subtitle = "Persistent enable_raw_data_w_ecg strap write · Default OFF",
                        checked = puffinEcgRaw,
                        onCheckedChange = { on ->
                            puffinEcgRaw = on
                            puffin.ecgRawData = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "100 Hz IMU Capture",
                        subtitle = "High-rate accelerometer/gyro session capture · Default OFF",
                        checked = puffinImu,
                        onCheckedChange = { on ->
                            puffinImu = on
                            puffin.imuEnabled = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Explicit OS Bond (createBond)",
                        subtitle = "Request Android OS pairing dialog explicitly · Default OFF",
                        checked = puffinExplicitBond,
                        onCheckedChange = { on ->
                            puffinExplicitBond = on
                            puffin.explicitBond = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Clear Stale Phone Bond",
                        subtitle = "Permit removeBond() after repeated strap rejections · Default OFF",
                        checked = puffinClearStaleBond,
                        onCheckedChange = { on ->
                            puffinClearStaleBond = on
                            puffin.clearStaleBond = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Unbonded Offload Probe",
                        subtitle = "Attempt read-only GET_CLOCK & offload without SMP bond · Default OFF",
                        checked = puffinUnbondedOffload,
                        onCheckedChange = { on ->
                            puffinUnbondedOffload = on
                            puffin.unbondedOffload = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Client Hello Despite Refusal",
                        subtitle = "Bypass per-device hello suppression latch · Default OFF",
                        checked = puffinHelloRefusal,
                        onCheckedChange = { on ->
                            puffinHelloRefusal = on
                            puffin.helloDespiteBondRefusal = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "PPG Sub-Lag Interpolation",
                        subtitle = "Parabolic ACF peak interpolation on optical PPG gap-fill · Default OFF",
                        checked = puffinPpgSubLag,
                        onCheckedChange = { on ->
                            puffinPpgSubLag = on
                            puffin.ppgHrSubLagInterp = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "HRV Readiness Tier (Plews/Altini)",
                        subtitle = "Read-only SWC log-HRV experimental readout · Default OFF",
                        checked = puffinHrvReadiness,
                        onCheckedChange = { on ->
                            puffinHrvReadiness = on
                            puffin.hrvReadiness = on
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Motion-Aware Wake Refinement",
                        subtitle = "Experimental post-pass over staged wake segments · Default OFF",
                        checked = puffinMotionWake,
                        onCheckedChange = { on ->
                            puffinMotionWake = on
                            puffin.motionAwareWake = on
                        },
                    )
                }

                Spacer(Modifier.height(10.dp))

                // Section 4: BLE Diagnostics, Polar/Oura A/B & Calibration
                GooseInstrumentPanel(
                    title = "DIAGNOSTICS & CALIBRATION",
                    trailing = "LOCAL",
                    trailingColor = tokens.contentTertiary,
                ) {
                    EngineeringLabSwitchRow(
                        title = "BLE Debug Logcat Mirror",
                        subtitle = "Mirror strap connection log to Android logcat · Default OFF",
                        checked = debugLogging,
                        onCheckedChange = { on ->
                            debugLogging = on
                            viewModel.setDebugLogging(on)
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Rolling Detailed BLE Capture",
                        subtitle = "Persist rolling strap-log file across process restarts · Default OFF",
                        checked = detailedCapture,
                        onCheckedChange = { on ->
                            detailedCapture = on
                            viewModel.setDetailedCapture(on)
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Polar PMD/HRV Debug Logging",
                        subtitle = "Diagnostic capability log when Polar band connects · Default OFF",
                        checked = polarDebugLogging,
                        onCheckedChange = { on ->
                            polarDebugLogging = on
                            viewModel.setPolarDebugLogging(on)
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Oura 0x49 Onset Keying",
                        subtitle = "Experimental Oura hypnogram onset-keying A/B flag · Default OFF",
                        checked = ouraOnsetKeying,
                        onCheckedChange = { on ->
                            ouraOnsetKeying = on
                            viewModel.setOuraOnsetKeying(on)
                        },
                    )
                    GooseHairlineDivider()
                    EngineeringLabSwitchRow(
                        title = "Oura Full Notification Mask",
                        subtitle = "Send 1c 01 ff instead of 3f on next Oura connect · Default OFF",
                        checked = ouraNotifyMaskFull,
                        onCheckedChange = { on ->
                            ouraNotifyMaskFull = on
                            viewModel.setOuraNotifyMaskFull(on)
                        },
                    )
                    GooseHairlineDivider()
                    GooseHairlineRow(
                        icon = Icons.Rounded.BugReport,
                        iconTint = tokens.contentSecondary,
                        title = "Test Centre & Raw Diagnostics",
                        subtitle = "Live BLE readouts, packet capture & synthetic checks",
                        onClick = onOpenTestCentre,
                    )
                    GooseHairlineDivider()
                    Spacer(Modifier.height(10.dp))
                    GooseGhostButton(
                        text = "Recalibrate Charge Baseline",
                        accent = tokens.signalWarning,
                        onClick = { confirmRecalibrateDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    if (confirmAckDialog) {
        AlertDialog(
            onDismissRequest = { confirmAckDialog = false },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Enable History ACK (23)?", style = GooseType.CardTitle) },
            text = {
                Text(
                    "Acknowledging history chunks advances the strap's trim pointer after offload. Leave OFF for read-only peek mode unless you intend to consume strap backlog.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmAckDialog = false
                        historyAck = true
                        viewModel.setHistoryAckEnabled(true)
                    },
                ) {
                    Text("Enable ACK 23", color = tokens.signalWarning, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmAckDialog = false }) {
                    Text("Cancel", color = tokens.contentTertiary)
                }
            },
        )
    }

    if (confirmWritesDialog) {
        AlertDialog(
            onDismissRequest = { confirmWritesDialog = false },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Enable Strap Setting Writes?", style = GooseType.CardTitle) },
            text = {
                Text(
                    "Permits persistent BLE writes to the connected strap (rename 77/140, SET_DEVICE_CONFIG 119, SET_CONFIG 120). Keep OFF during normal read-only use.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmWritesDialog = false
                        strapSettingWrites = true
                        viewModel.setStrapSettingWritesEnabled(true)
                    },
                ) {
                    Text("Enable Writes", color = tokens.signalWarning, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmWritesDialog = false }) {
                    Text("Cancel", color = tokens.contentTertiary)
                }
            },
        )
    }

    if (confirmRecalibrateDialog) {
        AlertDialog(
            onDismissRequest = { confirmRecalibrateDialog = false },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Recalibrate Charge Baseline", style = GooseType.CardTitle) },
            text = {
                Text(
                    "Resets HRV, resting HR, respiration, and skin-temp recovery baselines from tonight onward. Stored history is preserved.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val nowSeconds = System.currentTimeMillis() / 1000L
                        val editor = NoopPrefs.of(context).edit()
                        Baselines.recalibrateRecoveryBaselines(editor, nowSeconds)
                        editor.apply()
                        confirmRecalibrateDialog = false
                        viewModel.syncNow()
                    },
                ) {
                    Text("Recalibrate", color = tokens.signalWarning, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRecalibrateDialog = false }) {
                    Text("Cancel", color = tokens.contentTertiary)
                }
            },
        )
    }
}

@Composable
private fun EngineeringLabSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = gooseSwitchColors(),
        )
    }
}

@Composable
private fun GooseTwinEngineeringLabPanel(context: android.content.Context) {
    val tokens = GooseTheme.tokens
    var twinEnabled by remember { mutableStateOf(NoopPrefs.gooseTwinEnabled(context)) }
    var twinSound by remember { mutableStateOf(NoopPrefs.gooseTwinSoundEnabled(context)) }
    var twinMono by remember { mutableStateOf(NoopPrefs.gooseTwinMono1Bit(context)) }

    GooseInstrumentPanel(
        title = "SILLY GOOSE DIGITAL TWIN",
        trailing = if (twinEnabled) "ACTIVE" else "OFF",
        trailingColor = if (twinEnabled) tokens.signalLabActive else tokens.contentTertiary,
    ) {
        EngineeringLabSwitchRow(
            title = "Today Dial Aperture",
            subtitle = "2-bit Bayer porthole inside the 196dp Charge ring · Default OFF",
            checked = twinEnabled,
            onCheckedChange = { on ->
                twinEnabled = on
                NoopPrefs.setGooseTwinEnabled(context, on)
            },
        )
        if (twinEnabled) {
            GooseHairlineDivider()
            EngineeringLabSwitchRow(
                title = "Piezo Honk Audio",
                subtitle = "Zero-asset 22 kHz synth · Auto-muted in silent & vibrate modes",
                checked = twinSound,
                onCheckedChange = { on ->
                    twinSound = on
                    NoopPrefs.setGooseTwinSoundEnabled(context, on)
                },
            )
            GooseHairlineDivider()
            EngineeringLabSwitchRow(
                title = "1-Bit Leica Monochrom",
                subtitle = "Pure Obsidian × Bone Bayer register without chromatic accents",
                checked = twinMono,
                onCheckedChange = { on ->
                    twinMono = on
                    NoopPrefs.setGooseTwinMono1Bit(context, on)
                },
            )
        }
    }
}
