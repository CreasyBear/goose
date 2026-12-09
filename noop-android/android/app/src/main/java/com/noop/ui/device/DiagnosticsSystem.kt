package com.noop.ui.device

import android.content.Context
import android.os.Build
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildConfig
import com.noop.analytics.Baselines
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
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Starts the frame-timing monitor of the display test mode, logging into the strap log. */
internal fun startDisplayMonitor(context: Context, viewModel: AppViewModel) {
    DisplayPerformanceMonitor.dataVolumeProvider = { viewModel.repo.dataVolumeSnapshot(viewModel.activeStrapId) }
    DisplayPerformanceMonitor.start(context) { line -> viewModel.ble.externalLog(line, TestDomain.DISPLAY) }
}

/**
 * System: the diagnostic test modes with their reviewed, redacted reports, the opt-in research readouts and the
 * baseline reset. The N-of-1 Lab is on More, the Silly Goose's own switches in Settings.
 */
@Composable
internal fun DiagnosticsSystem(
    viewModel: AppViewModel,
    testCentre: TestCentre,
    confirm: (GateConfirm) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val live by viewModel.live.collectAsStateWithLifecycle()
    val is5MG = remember { NoopPrefs.of(context).getString("noop.selectedWhoopModel", null) } == WhoopModel.WHOOP5_MG.name || live.whoop5Detected
    val modes = remember(is5MG) { TestCentreLayout.visibleModes(is5MG) }
    var activeDomains by remember { mutableStateOf(modes.filter { testCentre.active(it.domain) }.map { it.domain }.toSet()) }
    var pendingReport by remember { mutableStateOf<LabPendingReport?>(null) }
    var reportShareBusy by remember { mutableStateOf(false) }
    val puffin = remember(context) { PuffinExperiment.from(context) }
    fun review(mode: TestMode) {
        scope.launch { pendingReport = buildLabPendingReport(context = context, mode = mode, logText = viewModel.ble.exportLogText(), vm = viewModel) }
    }

    GooseSection(title = "Test modes", trailingDoor = "${activeDomains.size} on") {
        modes.forEach { mode ->
            val isOn = mode.domain in activeDomains
            GooseSwitchRow(
                title = mode.title,
                subtitle = mode.blurb,
                checked = isOn,
                subtitleMaxLines = 4,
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
                            startDisplayMonitor(context, viewModel)
                            scope.launch { DisplayPerformanceMonitor.emitDataVolume() }
                        } else {
                            DisplayPerformanceMonitor.stop()
                        }
                    }
                },
            )
            if (isOn) GooseGhostButton(text = "Review & share ${mode.title}", icon = Icons.Rounded.BugReport, onClick = { review(mode) })
            GooseHairlineDivider()
        }
        GoosePrimaryButton(text = "Build redacted diagnostic bundle", icon = Icons.Rounded.BugReport, onClick = { review(LAB_MASTER_REPORT_MODE) })
    }

    GooseSection(title = "Research readouts") {
        StoredFlagSwitch("Heart rate from PPG, sub-lag interpolation", "Parabolic refinement for reconstructed 5/MG optical heart rate.", puffin.ppgHrSubLagInterp) { puffin.ppgHrSubLagInterp = it }
        StoredFlagSwitch("HRV readiness (Plews/Altini)", "Read-only 7-night HRV baseline indicator.", puffin.hrvReadiness) { puffin.hrvReadiness = it }
        StoredFlagSwitch("Motion-aware wake refinement", "Experimental pass over staged wake segments.", puffin.motionAwareWake) { puffin.motionAwareWake = it }
        StoredFlagSwitch("Unverified SpO₂ strap estimate", "Shows the uncalibrated WHOOP 5/MG estimate.", NoopPrefs.spo2CandidateDisplay(context)) { viewModel.setSpo2CandidateDisplay(it) }
        StoredFlagSwitch("Today concierge composer", "Shows the voice, photo and text capture composer on Today.", NoopPrefs.conciergeComposerEnabled(context)) {
            NoopPrefs.setConciergeComposerEnabled(context, it)
        }
        StoredFlagSwitch("Raw data donation", "Off by default · opt-in local export bundle for community research", NoopPrefs.rawDataDonationEnabled(context)) {
            NoopPrefs.setRawDataDonationEnabled(context, it)
        }
    }

    GooseSection(title = "Calibration", showBottomRule = false) {
        GooseGhostButton(text = "Recalibrate ${GooseGlossary.RECOVERY} baseline", onClick = {
            confirm(GateConfirm(
                "Recalibrate ${GooseGlossary.RECOVERY} baseline",
                "Resets HRV, resting HR, respiration, and skin-temp recovery baselines from tonight onward. Stored history is preserved.",
                "Recalibrate",
            ) {
                val editor = NoopPrefs.of(context).edit()
                Baselines.recalibrateRecoveryBaselines(editor, System.currentTimeMillis() / 1000L)
                editor.apply()
                viewModel.syncNow()
            })
        })
    }

    pendingReport?.let { report ->
        GooseConfirmDialog(
            onDismissRequest = { pendingReport = null },
            title = { Text("Review before sharing") },
            text = {
                Text(
                    text = listOfNotNull(
                        "This test mode is off, so no mode-specific lines were collected.".takeIf { report.modeInactive },
                        report.gate.previewText.ifBlank { "(nothing to share yet)" },
                    ).joinToString("\n\n"),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    style = GooseType.Caption,
                )
            },
            confirmButton = {
                GooseTextDoor(text = "Share", onClick = {
                    if (!reportShareBusy) {
                        reportShareBusy = true
                        report.gate.confirm()
                        scope.launch {
                            try {
                                TestReportFlow.run(
                                    context = context, profile = report.profile, title = report.title, version = BuildConfig.VERSION_NAME,
                                    platform = "Android", osVersion = Build.VERSION.RELEASE ?: "?", gate = report.gate, entries = report.entries,
                                )
                            } finally {
                                reportShareBusy = false
                            }
                        }
                    }
                    pendingReport = null
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { pendingReport = null }) },
        )
    }
}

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
