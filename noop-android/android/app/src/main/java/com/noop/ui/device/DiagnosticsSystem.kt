package com.noop.ui.device

import com.noop.domain.GooseSessionClocks

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildConfig
import com.noop.analytics.Baselines
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.R
import com.noop.ui.LogExport
import androidx.compose.ui.res.stringResource
import com.noop.domain.formatShortDayLabel
import com.noop.prefs.NoopPrefs
import com.noop.testcentre.CaptureKind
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
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreSwitchRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.presenter.ToolsAndMorePresenter
import java.io.File
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import androidx.compose.ui.Alignment

/**
 * System: the diagnostic test modes with their reviewed, redacted reports, the opt-in research readouts and the
 * baseline reset. The N-of-1 Lab is on More, the Silly Goose's own switches in Settings.
 */
@Composable
internal fun DiagnosticReports(
    viewModel: AppViewModel,
    testCentre: TestCentre,
    session: DiagnosticsSession,
    confirm: (GateConfirm) -> Unit,
    monitor: (Boolean) -> Unit,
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
    val spo2CandidateByDay by viewModel.spo2CandidateByDay.collectAsStateWithLifecycle()
    var spo2CandidateOn by remember { mutableStateOf(NoopPrefs.spo2CandidateDisplay(context)) }
    fun review(mode: TestMode) {
        if (!session.current()) return
        scope.launch {
            val report = buildLabPendingReport(context = context, mode = mode, logText = viewModel.ble.exportLogText(), vm = viewModel)
            if (session.current()) pendingReport = report
        }
    }

    GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText("Test modes", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); ("${activeDomains.size} on")?.takeIf { it.isNotBlank() }?.let { t -> CoreText(t, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) } }
        modes.forEach { mode ->
            val isOn = mode.domain in activeDomains
            GooseCoreSwitchRow(
                title = mode.title,
                subtitle = mode.blurb,
                checked = isOn,
                onCheckedChange = { on ->
                    if (!session.current()) return@GooseCoreSwitchRow
                    if (on) {
                        testCentre.activate(mode.domain)
                        activeDomains = activeDomains + mode.domain
                    } else {
                        testCentre.deactivate(mode.domain)
                        activeDomains = activeDomains - mode.domain
                    }
                    if (mode.domain == TestDomain.DISPLAY) monitor(on)
                },
            )
            if (isOn) {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                    GooseCoreActionPill("Review & share ${mode.title}", modifier = Modifier.fillMaxWidth()) { review(mode) }
                }
            }
        }
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseCoreActionPill("Build redacted diagnostic bundle", solid = true, modifier = Modifier.fillMaxWidth()) {
                review(LAB_MASTER_REPORT_MODE)
            }
        }
    }}

    GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText("Research readouts", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
        StoredFlagSwitch("HRV readiness (Plews/Altini)", "Read-only 7-night HRV baseline indicator.", stored = { puffin.hrvReadiness }) { if (session.current()) puffin.hrvReadiness = it }
        StoredFlagSwitch("Motion-aware wake refinement", "Experimental pass over staged wake segments.", stored = { puffin.motionAwareWake }) { if (session.current()) puffin.motionAwareWake = it }
        GooseCoreSwitchRow(
            title = SPO2_CANDIDATE_SWITCH_TITLE,
            subtitle = spo2CandidateSwitchSubtitle(spo2CandidateOn, latestSpo2Candidate(spo2CandidateByDay)),
            checked = spo2CandidateOn,
            onCheckedChange = { on ->
                    if (!session.current()) return@GooseCoreSwitchRow
                spo2CandidateOn = on
                viewModel.setSpo2CandidateDisplay(on)
            },
        )
        StoredFlagSwitch("Today concierge composer", "Shows the voice, photo and text capture composer on Today.", stored = { NoopPrefs.conciergeComposerEnabled(context) }) {
            if (session.current()) NoopPrefs.setConciergeComposerEnabled(context, it)
        }
        StoredFlagSwitch("Raw data donation", "Off by default · opt-in local export bundle for community research", stored = { NoopPrefs.rawDataDonationEnabled(context) }) {
            if (session.current()) NoopPrefs.setRawDataDonationEnabled(context, it)
        }
    }}

    GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText("Calibration", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseCoreActionPill("Recalibrate ${GooseGlossary.RECOVERY} baseline", modifier = Modifier.fillMaxWidth()) {
                confirm(GateConfirm(
                    "Recalibrate ${GooseGlossary.RECOVERY} baseline",
                    "Resets HRV, resting HR, respiration, and skin-temp recovery baselines from tonight onward. Stored history is preserved.",
                    "Recalibrate",
                ) {
                    val editor = NoopPrefs.of(context).edit()
                    Baselines.recalibrateRecoveryBaselines(editor, GooseSessionClocks.current().nowSec())
                    editor.apply()
                    viewModel.syncNow()
                })
            }
        }
    }}

    pendingReport?.let { report ->
        GooseCustomModal(onDismissRequest = { pendingReport = null }) {
            CoreText("Review before sharing", size = 18, color = GooseTheme.colors.contentPrimary)
            CoreText(
                text = listOfNotNull(
                    "This test mode is off, so no mode-specific lines were collected.".takeIf { report.modeInactive },
                    report.gate.previewText.ifBlank { "(nothing to share yet)" },
                ).joinToString("\n\n"),
                size = 12,
                color = GooseTheme.colors.contentSecondary,
                maxLines = 24,
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseCoreActionPill("Cancel", modifier = Modifier.weight(1f)) { pendingReport = null }
                GooseCoreActionPill("Share", solid = true, modifier = Modifier.weight(1f)) {
                    if (!reportShareBusy && session.current()) {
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
                }
            }
        }
    }
}

internal const val SPO2_CANDIDATE_SWITCH_TITLE = "Unverified SpO₂ candidate"

/** The newest night that carries a strap SpO₂ candidate, as (day, percent); null when none is stored. */
internal fun latestSpo2Candidate(candidateByDay: Map<String, Double>): Pair<String, Double>? =
    candidateByDay.filterValues { it.isFinite() }.maxByOrNull { it.key }?.toPair()

/**
 * What the SpO₂ candidate switch does, stated as it is: it keeps the strap's uncalibrated overnight estimate and
 * prints the latest one here. It never promises a Blood O₂ readout on Health Monitor, which shows that number only
 * from a calibrated or imported reading.
 */
internal fun spo2CandidateSwitchSubtitle(enabled: Boolean, latest: Pair<String, Double>?): String {
    val healthMonitor = "Health Monitor shows Blood O₂ only from a calibrated or imported reading."
    if (!enabled) return "Off. The strap's uncalibrated overnight estimate is not kept. $healthMonitor"
    if (latest == null) return "On. No candidate is stored yet. $healthMonitor"
    val day = runCatching { LocalDate.parse(latest.first) }.getOrNull()?.let(::formatShortDayLabel) ?: latest.first
    val percent = latest.second.roundToInt()
    return "On. Latest candidate $percent% on $day, uncalibrated and not displayed elsewhere. $healthMonitor"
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
    val dbMetrics = ToolsAndMorePresenter.loadDbStorageMetrics(context, vm)
    val dbBytes = dbMetrics.dbBytes
    val rows = dbMetrics.rows
    val rowBytes = dbMetrics.rowBytes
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
internal fun PacketLogs(viewModel: AppViewModel, session: DiagnosticsSession) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val live by viewModel.live.collectAsStateWithLifecycle()
    val puffin = remember(context) { PuffinExperiment.from(context) }
    var rawCaptureBusy by remember { mutableStateOf(false) }
    var rawAndLogBusy by remember { mutableStateOf(false) }

    GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText("Packets and logs", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
        StoredFlagSwitch(stringResource(R.string.raw_diag_passive), "Captures raw frames already arriving during history sync.", stored = { puffin.isCaptureEnabled }) { if (session.current()) puffin.isCaptureEnabled = it }
        StoredFlagSwitch("Debug log mirror", "Mirrors the strap connection log to Android logcat.", stored = { NoopPrefs.debugLogging(context) }) { if (session.current()) viewModel.setDebugLogging(it) }
        StoredFlagSwitch("Rolling detailed capture", "Keeps a rolling strap log file across app restarts.", stored = { NoopPrefs.detailedCapture(context) }) { if (session.current()) viewModel.setDetailedCapture(it) }
        Column(
            Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseCoreActionPill("Share raw capture", enabled = !rawCaptureBusy, modifier = Modifier.fillMaxWidth()) {
                rawCaptureBusy = true
                scope.launch {
                    try {
                        if (session.current()) LogExport.shareWhoop5Capture(context, live.whoop5Detected, live.encryptedBond)
                    } finally {
                        rawCaptureBusy = false
                    }
                }
            }
            GooseCoreActionPill(stringResource(R.string.raw_diag_export_log), enabled = !rawAndLogBusy, modifier = Modifier.fillMaxWidth()) {
                rawAndLogBusy = true
                scope.launch {
                    try {
                        if (session.current()) LogExport.shareRawAndLog(context, viewModel.ble.exportLogText(), live.whoop5Detected, live.encryptedBond)
                    } finally {
                        rawAndLogBusy = false
                    }
                }
            }
        }
    }}
}
