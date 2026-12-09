package com.noop.ui.trends

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreReaderState
import com.noop.mgcore.EcgHonestyContract
import com.noop.ui.AppViewModel
import com.noop.ui.Vital
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.GooseEcgCaptureEntry
import com.noop.ui.recovery.VitalsInRangeHost
import com.noop.ui.recovery.VitalRangeMath
import com.noop.ui.biohack.HealthMonitorSubstancesHost
import com.noop.ui.HealthMonitorUiModel
import com.noop.ui.recovery.HealthVitalsMajor
import com.noop.ui.recovery.RadarJournalFlags
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate

/** The Health Monitor as a pushed page under its own back header (the Trends tab's second segment). */
@Composable
internal fun HealthMonitorPage(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit,
    onOpenBackupExport: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenBodyLoadPkOverlay: () -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val state = rememberHealthMonitorState(viewModel, selectedDate)
    var historyRange by rememberSaveable { mutableStateOf(GooseChartRange.D30) }
    GoosePageShell(title = "Health Monitor", onBack = onBack, reserveBottomDock = true, listState = listState) {
        healthMonitorItems(
            state.model, state.bullets, state.hasRawSpo2, historyRange, { historyRange = it }, onOpenMetric, onOpenLiveHrStress,
            onOpenEcg, onOpenBloodworkVault, onOpenBackupExport, onOpenStrapHub,
            radar = { open ->
                VitalsInRangeHost(
                    selectedDate = selectedDate, viewModel = viewModel, onOpenMetric = open,
                    preloadedHcSpo2ByDay = state.hcSpo2ByDay, preloadedJournalFlags = state.journalFlags,
                )
            },
            liveMonitor = { LiveCardiacMonitorHost(viewModel, onOpenLiveHrStress) },
            captureEntry = { GooseEcgCaptureEntry(viewModel.ble) },
            bodyLoadEntry = { HealthMonitorSubstancesHost(selectedDate, state.coreRevision, onOpenBodyLoadPkOverlay) },
        )
    }
}

/** The same body with no header of its own, for a host that draws one (the Recovery area's Health page). */
@Composable
internal fun GooseHealthMonitorBody(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit,
    onOpenBackupExport: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenBodyLoadPkOverlay: () -> Unit,
    onOpenStrapHub: () -> Unit,
    bottomPadding: Dp = GooseSpacing.DockClearance,
) {
    val state = rememberHealthMonitorState(viewModel, selectedDate)
    HealthMonitorContent(
        state.model, state.bullets, state.hasRawSpo2, listState, bottomPadding, onOpenMetric, onOpenLiveHrStress,
        onOpenEcg, onOpenBloodworkVault, onOpenBackupExport, onOpenStrapHub,
        radar = { open ->
                VitalsInRangeHost(
                    selectedDate = selectedDate, viewModel = viewModel, onOpenMetric = open,
                    preloadedHcSpo2ByDay = state.hcSpo2ByDay, preloadedJournalFlags = state.journalFlags,
                )
            },
        liveMonitor = { LiveCardiacMonitorHost(viewModel, onOpenLiveHrStress) },
        captureEntry = { GooseEcgCaptureEntry(viewModel.ble) },
        bodyLoadEntry = { HealthMonitorSubstancesHost(selectedDate, state.coreRevision, onOpenBodyLoadPkOverlay) },
    )
}

internal class HealthMonitorState(
    val model: HealthMonitorUiModel,
    val bullets: Map<String, VitalRangeMath.VitalBulletBounds?>,
    val hasRawSpo2: Boolean,
    val hcSpo2ByDay: Map<String, Double>,
    val journalFlags: RadarJournalFlags,
    val coreRevision: Long,
)

@Composable
private fun rememberHealthMonitorState(viewModel: AppViewModel, selectedDate: LocalDate): HealthMonitorState {
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val bundle = rememberHealthModelBundle(viewModel, selectedDate)
    val bullets = remember(days, selectedDate, bundle.vitals, bundle.model.spo2HonestyState, bundle.hcSpo2ByDay) {
        buildHealthMonitorBulletMap(days, selectedDate, bundle.vitals, bundle.model.spo2HonestyState.state, bundle.hcSpo2ByDay)
    }
    return HealthMonitorState(bundle.model, bullets, bundle.hasRawSpo2, bundle.hcSpo2ByDay, bundle.journalFlags, coreRevision)
}

/** The body as its own list: [bottomPadding] over 32 dp means the host has a dock to clear. */
@Composable
internal fun HealthMonitorContent(
    healthModel: HealthMonitorUiModel, vitalBullets: Map<String, VitalRangeMath.VitalBulletBounds?>,
    hasRawSpo2: Boolean, listState: LazyListState, bottomPadding: Dp,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit, onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit, onOpenBloodworkVault: () -> Unit, onOpenBackupExport: () -> Unit, onOpenStrapHub: () -> Unit,
    radar: @Composable ((GooseMetricKey) -> Unit) -> Unit, liveMonitor: @Composable () -> Unit,
    captureEntry: @Composable () -> Unit, bodyLoadEntry: @Composable () -> Unit,
) {
    var historyRange by rememberSaveable { mutableStateOf(GooseChartRange.D30) }
    GoosePageShell(showHeader = false, reserveBottomDock = bottomPadding > GooseSpacing.Section, listState = listState) {
        healthMonitorItems(
            healthModel, vitalBullets, hasRawSpo2, historyRange, { historyRange = it }, onOpenMetric, onOpenLiveHrStress,
            onOpenEcg, onOpenBloodworkVault, onOpenBackupExport, onOpenStrapHub, radar, liveMonitor, captureEntry, bodyLoadEntry,
        )
    }
}

/** Overnight vitals against their personal range, the deviation summary, the live monitor, then the cardiac tools. */
private fun LazyListScope.healthMonitorItems(
    healthModel: HealthMonitorUiModel, vitalBullets: Map<String, VitalRangeMath.VitalBulletBounds?>,
    hasRawSpo2: Boolean, historyRange: GooseChartRange, onRangeChanged: (GooseChartRange) -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit, onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit, onOpenBloodworkVault: () -> Unit, onOpenBackupExport: () -> Unit, onOpenStrapHub: () -> Unit,
    radar: @Composable ((GooseMetricKey) -> Unit) -> Unit, liveMonitor: @Composable () -> Unit,
    captureEntry: @Composable () -> Unit, bodyLoadEntry: @Composable () -> Unit,
) {
    item(key = "vitals_major", contentType = "major") {
        HealthVitalsMajor(
            model = healthModel, bullets = vitalBullets, hasRawSpo2 = hasRawSpo2,
            range = historyRange, onRangeChanged = onRangeChanged, onOpenMetric = onOpenMetric, onOpenStrapHub = onOpenStrapHub,
        )
    }
    item(key = "deviation_radar", contentType = "instrument_panel") { radar { metric -> onOpenMetric(metric, historyRange) } }
    item(key = "live_cardiac", contentType = "live_cardiac") { liveMonitor() }
    item(key = "cardiac_tools", contentType = "tools") {
        GooseSection(title = "Cardiac tools", showBottomRule = false) {
            captureEntry()
            GooseRecordRow(title = EcgHonestyContract.CHANNEL, subtitle = "Waveform & beat intervals", trailingText = "Strips", onClick = onOpenEcg)
            GooseHairlineDivider()
            GooseRecordRow(
                title = "Live HR & Stress Monitor", subtitle = "Real-time BPM, R-R intervals, stress curve & breathwork",
                subtitleMaxLines = 2, onClick = onOpenLiveHrStress,
            )
            GooseHairlineDivider()
            GooseRecordRow(
                title = "Bloodwork Biomarker Vault", subtitle = "Blood test results next to your last 14 days of strap data",
                subtitleMaxLines = 2, onClick = onOpenBloodworkVault,
            )
            GooseHairlineDivider()
        }
    }
    item(key = "tool_dose_overlay", contentType = "tools") { bodyLoadEntry() }
    item(key = "tool_export", contentType = "tools") {
        GooseSection(title = "Export", showBottomRule = false) {
            GooseRecordRow(title = "Export Local Biometric Data", subtitle = "Offline archive & CSV export", onClick = onOpenBackupExport)
        }
    }
}

/**
 * Collects the 1 Hz [AppViewModel.bpm] and [AppViewModel.live] in a leaf, so the overnight vitals and the cardiac
 * tools never recompose at 1 Hz.
 */
@Composable
private fun LiveCardiacMonitorHost(viewModel: AppViewModel, onOpenLiveHrStress: () -> Unit) {
    val bpm by viewModel.bpm.collectAsStateWithLifecycle()
    val live by viewModel.live.collectAsStateWithLifecycle()
    LiveCardiacMonitorContent(bpm ?: live.heartRate, live.streamingLiveHR, onOpenLiveHrStress)
}

@Composable
internal fun LiveCardiacMonitorContent(liveHr: Int?, isStreaming: Boolean, onOpenLiveHrStress: () -> Unit) {
    val tokens = GooseTheme.tokens
    GooseSection(title = "Live cardiac monitor", trailingDoor = "Stream ›", onTrailingClick = onOpenLiveHrStress) {
        GooseStatStrip(
            cells = listOf(
                GooseStatCell("Live heart rate", liveHr?.let { "$it bpm" } ?: "— bpm", onClick = onOpenLiveHrStress),
                GooseStatCell(
                    "Stream", if (isStreaming) "Streaming" else "Idle",
                    valueColor = if (isStreaming) tokens.signalRecoveryLow else tokens.contentSecondary, onClick = onOpenLiveHrStress,
                ),
            ),
            showTopRule = false, showBottomRule = false,
        )
    }
}

/**
 * One overnight vital: its reading and status, with the personal range (or the typical range while the baseline
 * warms up) as a band and the reading as the marker on one track.
 */
@Composable
internal fun HealthMonitorVital(
    vital: Vital,
    bullet: VitalRangeMath.VitalBulletBounds?,
    spo2State: Spo2HonestyGuard.Spo2NightState,
    captionOverride: String? = null,
    provenanceLabel: String? = null,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val display = remember(vital, captionOverride, spo2State) { resolveHealthMonitorVitalDisplay(vital, captionOverride, spo2State) }
    val statusColor = when (display.statusTone) {
        VitalDisplayStatusTone.POSITIVE -> tokens.signalRecoveryHigh
        VitalDisplayStatusTone.WARNING -> tokens.signalWarning
        VitalDisplayStatusTone.NEUTRAL -> tokens.contentTertiary
    }
    GooseRecordRow(
        title = listOfNotNull(display.title, provenanceLabel).joinToString(" · "),
        subtitle = listOfNotNull(display.statusLabel, vital.asOfLabel, display.captionLine).joinToString(" · "),
        subtitleMaxLines = 3,
        subtitleColor = if (display.isCaveatWarning) tokens.signalWarning else null,
        trailingText = listOfNotNull(display.formattedDelta, display.valueText).joinToString("  "),
        leadingDotColor = statusColor,
        belowContent = bullet?.let { b ->
            { GooseProportionTrack(band = b.bandStartFraction..b.bandEndFraction, marker = b.valueFraction, markerColor = statusColor) }
        },
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = display.accessibilityDescription },
    )
}
