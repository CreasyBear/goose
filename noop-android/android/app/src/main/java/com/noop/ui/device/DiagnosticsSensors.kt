package com.noop.ui.device

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.R
import com.noop.mgcore.ImuReading
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import androidx.compose.ui.unit.dp

/**
 * ECG & IMU: what the MG strap has proved it can do, the live traces while a capture or the heart rate stream runs,
 * and the research switches for deep data, the ECG raw-data gate, the clasp ECG probe and IMU capture.
 */
@Composable
internal fun DiagnosticsSensors(viewModel: AppViewModel) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val ble = viewModel.ble
    val live by viewModel.live.collectAsStateWithLifecycle()
    val puffin = remember(context) { PuffinExperiment.from(context) }
    var deepData by remember { mutableStateOf(puffin.isDeepDataEnabled) }
    var ecgRawData by remember { mutableStateOf(puffin.ecgRawData) }
    var ecgProbe by remember { mutableStateOf(puffin.ecgEnabled) }
    var ecgMayBeRunning by remember { mutableStateOf(ble.ecgMayBeRunning) }
    val r22DisableReport by ble.r22DisableReport.collectAsStateWithLifecycle()
    val ecgGateReport by ble.ecgRawDataGate.collectAsStateWithLifecycle()
    val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    val ecgTrace by ble.claspEcg.trace.collectAsStateWithLifecycle()
    val imu by ble.imuSession.state.collectAsStateWithLifecycle()

    GooseMgCapabilityLadder(viewModel, engineeringLabels = true)

    GooseSection(title = "Live traces") {
        Text("Clasp ECG · 100 Hz", style = GooseType.Caption)
        GooseLiveWaveform(samples = ecgTrace.map { it.toFloat() }, color = tokens.contentPrimary, capacity = 400)
        Text("IMU arrival rate · 0–${ImuReading.CEILING_HZ} Hz", style = GooseType.Caption)
        GooseLiveWaveform(samples = imu.reading.rates.map { it.toFloat() }, color = tokens.signalLabActive, capacity = 30, range = 0f..ImuReading.CEILING_HZ.toFloat())
        Text("R-R intervals · ms", style = GooseType.Caption)
        GooseLiveWaveform(samples = live.rrRecent.map { it.toFloat() }, color = tokens.signalStrain, capacity = 60)
        GooseEcgCaptureEntry(ble)
    }

    GooseSection(title = "Sensor research", showBottomRule = false) {
        GooseSwitchRow(
            title = stringResource(R.string.raw_diag_r22), subtitle = "R22 deep-data research, a persistent strap setting.", checked = deepData, subtitleMaxLines = 4,
            onCheckedChange = {
                deepData = it
                puffin.isDeepDataEnabled = it
            },
        )
        if (deepData) {
            GooseGhostButton(text = stringResource(R.string.raw_diag_r22_enable), enabled = live.encryptedBond && live.worn, onClick = { ble.enableWhoop5DeepData() })
            GooseGhostButton(
                text = stringResource(R.string.raw_diag_r22_clear),
                enabled = live.encryptedBond && r22DisableReport != WhoopBleClient.WAITING_DEVICE_CONFIG_PROBE,
                onClick = { ble.disableWhoop5DeepData() },
            )
            r22DisableReport?.let { Text(it, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
        }
        GooseHairlineDivider()
        GooseSwitchRow(
            title = stringResource(R.string.raw_diag_ecg), subtitle = "MG-only ECG raw-data gate (non-medical).", checked = ecgRawData, subtitleMaxLines = 4,
            onCheckedChange = {
                ecgRawData = it
                puffin.ecgRawData = it
            },
        )
        if (ecgRawData) {
            GooseGhostButton(text = stringResource(R.string.raw_diag_ecg_on), enabled = live.bonded && variant.isMG, onClick = { ble.setEcgRawDataGate(true) })
            GooseGhostButton(text = stringResource(R.string.raw_diag_ecg_off), enabled = live.bonded && variant.isMG, onClick = { ble.setEcgRawDataGate(false) })
            ecgGateReport?.let { Text(it.summary, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
        }
        GooseHairlineDivider()
        GooseSwitchRow(
            title = stringResource(R.string.raw_diag_ecg_probe), subtitle = "30 s MG clasp ECG session probe (non-medical).", checked = ecgProbe, subtitleMaxLines = 4,
            onCheckedChange = {
                ecgProbe = it
                puffin.ecgEnabled = it
            },
        )
        if (ecgProbe || ecgMayBeRunning) {
            GooseGhostButton(text = stringResource(R.string.raw_diag_ecg_probe_start), enabled = live.bonded && variant.isMG && !ecgMayBeRunning, onClick = {
                ble.ecgStartCapture()
                ecgMayBeRunning = ble.ecgMayBeRunning
            })
            GooseGhostButton(text = stringResource(R.string.raw_diag_ecg_probe_stop), enabled = live.bonded && variant.isMG, onClick = {
                ble.ecgStopCapture()
                ecgMayBeRunning = ble.ecgMayBeRunning
            })
        }
        GooseHairlineDivider()
        StoredFlagSwitch("100 Hz IMU capture", "Allows high-rate accelerometer and gyro sessions.", puffin.imuEnabled) { puffin.imuEnabled = it }
    }
}
