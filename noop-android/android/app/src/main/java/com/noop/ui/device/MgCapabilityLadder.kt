package com.noop.ui.device

import com.noop.domain.GooseSessionClocks

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.PuffinExperiment
import com.noop.core.runCatchingCancellable
import com.noop.data.mg.ReconSummary
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.ConfigRead
import com.noop.mgcore.MgCapabilityLadder
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseModalDrawer
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.strain.matches
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment

internal data class ReconConfigGroups(
    val deviceConfig: List<ConfigRead>,
    val featureFlags: List<ConfigRead>,
    val other: List<ConfigRead>,
)

internal fun groupReconRows(rows: List<ConfigRead>): ReconConfigGroups {
    val deviceConfig = ArrayList<ConfigRead>()
    val featureFlags = ArrayList<ConfigRead>()
    val other = ArrayList<ConfigRead>()
    for (row in rows) {
        when (row.opcode) {
            121 -> deviceConfig.add(row)
            116, 118, 128 -> featureFlags.add(row)
            else -> other.add(row)
        }
    }
    return ReconConfigGroups(
        deviceConfig = deviceConfig,
        featureFlags = featureFlags,
        other = other,
    )
}

private val SHA_PREFIX_REGEX = Regex("^[0-9a-fA-F]{12}$")
private val ECG_STOP_PHASES: Set<CapturePhase> = setOf(CapturePhase.Stopping, CapturePhase.StopPending)
private val ECG_ACTIVE_PHASES: Set<CapturePhase> = setOf(CapturePhase.Arming, CapturePhase.Recording)

internal fun extractSnapshotShaPrefix(snapshot: String?): String? {
    if (snapshot.isNullOrBlank()) return null
    return snapshot.split("·")
        .map { it.trim() }
        .lastOrNull { SHA_PREFIX_REGEX.matches(it) }
}

internal fun formatReconCapturedAt(
    capturedAtMs: Long?,
    zone: ZoneId = GooseSessionClocks.current().zone,
    dates: GooseDateFormats = GooseDateFormats(),
): String {
    if (capturedAtMs == null || capturedAtMs <= 0L) return "—"
    return dates.dayTime(Instant.ofEpochMilli(capturedAtMs), zone)
}

internal enum class ReconSnapshotState { VERIFIED, PARTIAL, NONE }

internal fun classifyReconSummary(summary: ReconSummary): ReconSnapshotState {
    val raw = summary.snapshot?.trim().orEmpty()
    val hasPartialVerdict = raw.startsWith("PARTIAL", ignoreCase = true)
    val hasSavedRows = summary.rows.isNotEmpty()
    val hasSavedDigest = extractSnapshotShaPrefix(summary.snapshot) != null
    val hasVerifiedSnapshot = hasSavedRows && hasSavedDigest
    return when {
        hasPartialVerdict -> ReconSnapshotState.PARTIAL
        hasVerifiedSnapshot -> ReconSnapshotState.VERIFIED
        else -> ReconSnapshotState.NONE
    }
}

internal fun isReconActivelyRunning(status: String?): Boolean =
    status?.equals("Reading strap", ignoreCase = true) == true

internal enum class LadderStageState { ACTIVE, STOP_PENDING, VERIFIED, PARTIAL, IDLE, UNSUPPORTED }

/**
 * The strap's own UNSUPPORTED (result 3) on the ECG write or its 121 read-back. It marks the row's subtitle and dot only:
 * a 119/121 refusal is about the config key, not proof the strap cannot run a capture, so the row stays enabled.
 */
internal fun ecgAckUnsupported(report: com.noop.protocol.EcgRawDataGateReport?): Boolean =
    report != null && (report.writeResultCode == ACK_UNSUPPORTED || report.readBackResultCode == ACK_UNSUPPORTED)

private const val ACK_UNSUPPORTED = 3

internal data class MgCapabilityPresentation(
    val title: String,
    val verdict: String,
    val trailingText: String?,
)

/** Maps raw [MgCapabilityLadder] rows to user-facing labels for Strap Hub while preserving engineering wording in Diagnostics. */
internal fun presentMgCapabilityRow(
    index: Int,
    row: com.noop.mgcore.CapabilityRow,
    status: String?,
    reconState: ReconSnapshotState,
    needsStopReturn: Boolean,
    engineeringLabels: Boolean,
): MgCapabilityPresentation {
    if (engineeringLabels) {
        return MgCapabilityPresentation(
            title = "${index + 1}. ${row.name.substringAfter("  ", row.name)}",
            verdict = if (index == 0) status ?: row.verdict else row.verdict,
            trailingText = when {
                needsStopReturn -> "Stop / return"
                index == 0 -> "Read-back"
                else -> null
            },
        )
    }
    val rawName = row.name.substringAfter("  ", row.name)
    return when (index) {
        0 -> MgCapabilityPresentation(
            title = "1. Live heart rate & wear",
            verdict = when {
                status != null -> status
                reconState == ReconSnapshotState.VERIFIED -> "Verified"
                reconState == ReconSnapshotState.PARTIAL -> "Partial reading"
                row.verdict.equals("No read-back", ignoreCase = true) -> "No reading yet"
                else -> row.verdict
            },
            trailingText = when {
                needsStopReturn -> "Stop / return"
                reconState == ReconSnapshotState.NONE -> null
                else -> "Details"
            },
        )
        1 -> MgCapabilityPresentation(
            title = "2. Clasp ECG",
            verdict = if (row.verdict == "R17 · 100 Hz") "Filtered ECG · 100 Hz" else row.verdict,
            trailingText = "Stop / return".takeIf { needsStopReturn },
        )
        else -> MgCapabilityPresentation(
            title = "${index + 1}. $rawName",
            verdict = row.verdict,
            trailingText = "Stop / return".takeIf { needsStopReturn },
        )
    }
}

internal fun resolveLadderStageState(
    stageIndex: Int,
    reconState: ReconSnapshotState,
    ecgRunning: Boolean,
    ecgStopPending: Boolean,
    imuActive: Boolean,
    imuPending: Boolean,
    ecgUnsupported: Boolean = false,
): LadderStageState = when (stageIndex) {
    0 -> when (reconState) {
        ReconSnapshotState.VERIFIED -> LadderStageState.VERIFIED
        ReconSnapshotState.PARTIAL -> LadderStageState.PARTIAL
        ReconSnapshotState.NONE -> LadderStageState.IDLE
    }
    1 -> when {
        ecgStopPending -> LadderStageState.STOP_PENDING
        ecgUnsupported && !ecgRunning -> LadderStageState.UNSUPPORTED
        ecgRunning -> LadderStageState.ACTIVE
        else -> LadderStageState.IDLE
    }
    2 -> when {
        imuPending -> LadderStageState.STOP_PENDING
        imuActive -> LadderStageState.ACTIVE
        else -> LadderStageState.IDLE
    }
    else -> LadderStageState.IDLE
}

/**
 * The MG capability ladder: passive read-back, clasp ECG, then IMU. Each stage shows what the strap last proved and
 * opens its own sheet; a stage that may still be running on the strap says so and opens to Stop.
 */
@Composable
internal fun GooseMgCapabilityLadder(
    vm: AppViewModel,
    engineeringLabels: Boolean = false,
) {
    if (ecgInSample()) {
        GooseCoreStatusRow(title = "Strap controls unavailable in Sample", detail = "Connect your own strap outside Sample.")
        return
    }
    var ecgOpen by remember { mutableStateOf(false) }
    if (ecgOpen) {
        GooseEcgCaptureSheet(vm.ble) { ecgOpen = false }
        return
    }
    val truth by vm.strapOperationalTruth.collectAsStateWithLifecycle()
    val tokens = GooseTheme.tokens
    val ble = vm.ble
    val id by vm.activeStrapIdFlow.collectAsStateWithLifecycle()
    val device = id ?: vm.activeStrapId
    val initialEncryptedBond = remember(vm) { vm.live.value.encryptedBond }
    val encryptedBond by remember(vm) {
        vm.live.map { it.encryptedBond }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialEncryptedBond)
    val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    val lifecycle by ble.ecgCaptureLifecycleState.collectAsStateWithLifecycle()
    val ecgSession by ble.claspEcg.state.collectAsStateWithLifecycle()
    val changes by ble.mgRecon.changes.collectAsStateWithLifecycle()
    val status by ble.mgRecon.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val puffinPrefs = remember(context) { PuffinExperiment.from(context) }
    var puffinRev by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val sp = context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> puffinRev++ }
        sp.registerOnSharedPreferenceChangeListener(listener)
        onDispose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val ecgConsent = remember(puffinPrefs, puffinRev) { puffinPrefs.ecgEnabled }
    var reconOpen by remember(device) { mutableStateOf(false) }
    val imu by ble.imuSession.state.collectAsStateWithLifecycle()
    var imuOpen by remember(device) { mutableStateOf(false) }
    var summary by remember(device) { mutableStateOf(ReconSummary(null, null)) }
    LaunchedEffect(device, changes) {
        while (true) {
            val read = runCatchingCancellable { ble.claspEcg.index.summary(device) }
            read.getOrNull()?.let { summary = it }
            if (read.isSuccess) break
            delay(LEDGER_RETRY_MS)
        }
    }
    val session = rememberDiagnosticsSession(ble)
    val mgBonded = encryptedBond && variant.isMG && session.read().secure
    val rows = remember(summary.snapshot, ecgConsent, mgBonded, lifecycle.mayBeRunning, imu.active, imu.pending) {
        MgCapabilityLadder.rows(
            snapshot = summary.snapshot,
            consent = ecgConsent,
            connectedMg = mgBonded,
            mayRun = lifecycle.mayBeRunning,
            imuActive = imu.active || imu.pending,
        )
    }
    val ecgStopPending = (lifecycle.mayBeRunning && ecgSession.pill == null) || ecgSession.phase in ECG_STOP_PHASES
    val ecgActive = ecgSession.phase in ECG_ACTIVE_PHASES
    val reconState = remember(summary) { classifyReconSummary(summary) }
    val ecgGate by ble.ecgRawDataGate.collectAsStateWithLifecycle()
    val ecgUnsupported = ecgAckUnsupported(ecgGate)

    GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            CoreText("Strap features", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f))
            (if (mgBonded) truth.badge else "Securely pair a compatible strap")?.takeIf { it.isNotBlank() }?.let { t ->
                CoreText(t, role = GooseType.Caption, color = GooseTheme.colors.coreMeta)
            }
        }
        rows.forEachIndexed { i, row ->
            val stageState = resolveLadderStageState(
                stageIndex = i, reconState = reconState, ecgRunning = ecgActive, ecgStopPending = ecgStopPending,
                imuActive = imu.active, imuPending = imu.pending, ecgUnsupported = ecgUnsupported,
            )
            val unsupported = stageState == LadderStageState.UNSUPPORTED
            val needsStopReturn = (i == 2 && (imu.active || imu.pending)) || (i == 1 && lifecycle.mayBeRunning)
            // Unsupported is read-only: a 119/121 refusal does not prove the strap cannot run a capture.
            val enabled = i == 0 || i == 2 || row.canStart || (i == 1 && row.canReturn)
            val presentation = presentMgCapabilityRow(
                index = i,
                row = row,
                status = status,
                reconState = reconState,
                needsStopReturn = needsStopReturn,
                engineeringLabels = engineeringLabels,
            )
            GooseCoreNavRow(
                title = presentation.title,
                subtitle = listOfNotNull(
                    if (unsupported) "Unsupported by this strap" else presentation.verdict,
                    summary.pagesPerHour?.takeIf { i == 0 }?.let { "${it.ecgNumber()} pages/hr" },
                ).joinToString(" · "),
                leadingDotColor = when (stageState) {
                    LadderStageState.ACTIVE, LadderStageState.VERIFIED -> tokens.signalLabActive
                    LadderStageState.STOP_PENDING, LadderStageState.PARTIAL -> tokens.signalWarning
                    LadderStageState.IDLE, LadderStageState.UNSUPPORTED -> tokens.contentTertiary
                },
                valueText = presentation.trailingText,
                chevron = presentation.trailingText == null && enabled,
                enabled = enabled,
                onClick = if (!enabled) null else ({
                    when (i) {
                        0 -> reconOpen = true
                        1 -> ecgOpen = true
                        else -> imuOpen = true
                    }
                }),
            )
        }
    }}

    if (reconOpen) {
        PassiveReconDetails(summary = summary, status = status, canRunRecon = mgBonded, onRunRecon = {
            if (session.device == device && session.read().secure && ble.whoop5VariantFlow.value.isMG) ble.mgRecon.start()
        }, onDismiss = { reconOpen = false })
    }
    if (imuOpen) MotionRoute(ble) { imuOpen = false }
}

/** The passive read-back: the last snapshot's fingerprint, when it was read, and every config value and flag in it. */
@Composable
private fun PassiveReconDetails(
    summary: ReconSummary,
    status: String?,
    canRunRecon: Boolean,
    onRunRecon: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = GooseTheme.colors
    val grouped = remember(summary.rows) { groupReconRows(summary.rows) }
    val shaPrefix = remember(summary.snapshot) { extractSnapshotShaPrefix(summary.snapshot) }
    val dates = rememberGooseDateFormats()
    val reconState = remember(summary) { classifyReconSummary(summary) }
    val running = isReconActivelyRunning(status)
    GooseModalDrawer(
        title = "Passive read-back",
        subtitle = when {
            running -> "Reading"
            status != null -> status
            reconState == ReconSnapshotState.PARTIAL -> "Partial snapshot"
            reconState == ReconSnapshotState.VERIFIED -> "Verified snapshot"
            else -> "No snapshot yet"
        },
        onDismiss = onDismiss,
        footer = {
            GooseCoreActionPill(
                label = if (running) "Reading…" else "Run passive read-back",
                solid = true,
                enabled = canRunRecon,
                onClick = onRunRecon,
            )
        },
    ) {
        GooseCoreStatRow(
            cells = listOf(
                "SHA-256" to (shaPrefix ?: "—"),
                "Captured" to formatReconCapturedAt(summary.capturedAtMs, dates = dates),
                "Fill rate" to (summary.pagesPerHour?.let { "${it.ecgNumber()} pg/hr" } ?: "—"),
            ),
        )
        summary.snapshot?.let { CoreText(it, size = 12, color = colors.contentTertiary) }
        if (summary.rows.isEmpty()) {
            GooseCoreStatusRow(
                title = "No read-back snapshot yet",
                detail = if (canRunRecon) "Run a read-back to read device config and feature flags" else "Needs a compatible, securely paired strap",
            )
        } else {
            if (grouped.deviceConfig.isNotEmpty()) {
                CoreText("Device config · op 121 (${grouped.deviceConfig.size})", size = 13, color = colors.contentSecondary)
                grouped.deviceConfig.forEach { GooseCoreNavRow(title = it.key, valueText = it.value) }
            }
            if (grouped.featureFlags.isNotEmpty()) {
                CoreText("Feature flags · op 116 / 118 / 128 (${grouped.featureFlags.size})", size = 13, color = colors.contentSecondary)
                grouped.featureFlags.forEach { GooseCoreNavRow(title = "Op ${it.opcode} · ${it.key}", valueText = it.value) }
            }
            if (grouped.deviceConfig.isEmpty() && grouped.featureFlags.isEmpty() && grouped.other.isNotEmpty()) {
                CoreText("Enumeration headers (${grouped.other.size})", size = 13, color = colors.contentSecondary)
                grouped.other.forEach { GooseCoreNavRow(title = "Op ${it.opcode} · ${it.key}", valueText = it.value) }
            }
        }
        if (!canRunRecon) {
            CoreText(
                "To run a read-back, connect a compatible strap that’s securely paired with this phone.",
                size = 12,
                color = colors.contentTertiary,
                modifier = Modifier.padding(vertical = GooseSpacing.S4),
            )
        }
    }
}
