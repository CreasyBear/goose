package com.noop.ui.goose

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.PuffinExperiment
import com.noop.data.mg.ReconSummary
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.ConfigRead
import com.noop.mgcore.MgCapabilityLadder
import com.noop.ui.AppViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class ReconGroupedRows(
    val deviceConfig: List<ConfigRead>,
    val featureFlags: List<ConfigRead>,
    val other: List<ConfigRead>,
)

internal fun groupReconRows(rows: List<ConfigRead>): ReconGroupedRows {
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
    return ReconGroupedRows(
        deviceConfig = deviceConfig,
        featureFlags = featureFlags,
        other = other,
    )
}

private val SHA_PREFIX_REGEX = Regex("^[0-9a-fA-F]{12}$")
private val RECON_CAPTURED_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd MMM · HH:mm", Locale.US)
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
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (capturedAtMs == null || capturedAtMs <= 0L) return "—"
    return RECON_CAPTURED_FMT
        .withZone(zone)
        .format(Instant.ofEpochMilli(capturedAtMs))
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

internal enum class LadderStageState { ACTIVE, STOP_PENDING, VERIFIED, PARTIAL, IDLE }

internal fun resolveLadderStageState(
    stageIndex: Int,
    reconState: ReconSnapshotState,
    ecgRunning: Boolean,
    ecgStopPending: Boolean,
    imuActive: Boolean,
    imuPending: Boolean,
): LadderStageState = when (stageIndex) {
    0 -> when (reconState) {
        ReconSnapshotState.VERIFIED -> LadderStageState.VERIFIED
        ReconSnapshotState.PARTIAL -> LadderStageState.PARTIAL
        ReconSnapshotState.NONE -> LadderStageState.IDLE
    }
    1 -> when {
        ecgStopPending -> LadderStageState.STOP_PENDING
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

@Composable
internal fun GooseMgCapabilityLadder(vm: AppViewModel) {
    val truth by vm.strapOperationalTruth.collectAsStateWithLifecycle()
    val tokens = GooseTheme.tokens
    val ble = vm.ble
    val id by vm.activeStrapIdFlow.collectAsStateWithLifecycle()
    val device = id ?: vm.activeStrapId
    val encryptedBond by remember(vm) {
        vm.live.map { it.encryptedBond }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = vm.live.value.encryptedBond)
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
    var reconOpen by remember { mutableStateOf(false) }
    var ecgOpen by remember { mutableStateOf(false) }
    val imu by ble.imuSession.state.collectAsStateWithLifecycle()
    var imuOpen by remember { mutableStateOf(false) }
    var summary by remember(device) { mutableStateOf(ReconSummary(null, null)) }
    LaunchedEffect(device, changes) { summary = ble.claspEcg.index.summary(device) }

    val mgBonded = encryptedBond && variant.isMG
    val rows = remember(summary.snapshot, ecgConsent, mgBonded, lifecycle.mayBeRunning, imu.active, imu.pending) {
        MgCapabilityLadder.rows(
            snapshot = summary.snapshot,
            consent = ecgConsent,
            connectedMg = mgBonded,
            mayRun = lifecycle.mayBeRunning,
            imuActive = imu.active || imu.pending,
        )
    }
    val ecgStopPending = (lifecycle.mayBeRunning && ecgSession.pill == null) ||
        ecgSession.phase in ECG_STOP_PHASES
    val ecgActive = ecgSession.phase in ECG_ACTIVE_PHASES
    val reconState = remember(summary) { classifyReconSummary(summary) }

    GooseInstrumentPanel(
        title = "MG CAPABILITIES",
        trailing = if (mgBonded) truth.badge else "GATED",
        trailingColor = if (mgBonded && truth == com.noop.ble.control.StrapOperationalTruth.Status.READY) tokens.signalRecoveryHigh else tokens.contentTertiary,
    ) {
        rows.forEachIndexed { i, row ->
            val stageState = resolveLadderStageState(
                stageIndex = i,
                reconState = reconState,
                ecgRunning = ecgActive,
                ecgStopPending = ecgStopPending,
                imuActive = imu.active,
                imuPending = imu.pending,
            )
            val dotColor = when (stageState) {
                LadderStageState.ACTIVE, LadderStageState.VERIFIED -> tokens.signalLabActive
                LadderStageState.STOP_PENDING, LadderStageState.PARTIAL -> tokens.signalWarning
                LadderStageState.IDLE -> tokens.contentTertiary
            }
            val stageIndexLabel = String.format(Locale.ROOT, "%02d", i)
            val stageTitle = row.name.substringAfter("  ", row.name)
            val verdict = if (i == 0) status ?: row.verdict else row.verdict
            val needsStopReturn = (i == 2 && (imu.active || imu.pending)) || (i == 1 && lifecycle.mayBeRunning)
            val rowEnabled = i == 0 || i == 2 || row.canStart || (i == 1 && row.canReturn)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .goosePressable(enabled = rowEnabled, pressedScale = 0.985f) {
                        when (i) {
                            0 -> reconOpen = true
                            1 -> ecgOpen = true
                            else -> imuOpen = true
                        }
                    }
                    .padding(vertical = 10.dp)
                    .semantics(mergeDescendants = true) {},
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Stage index & status dot
                Row(
                    modifier = Modifier.width(42.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = stageIndexLabel,
                        style = GooseType.MonoLabel.copy(
                            color = if (stageState == LadderStageState.IDLE) tokens.contentTertiary else tokens.contentPrimary,
                        ),
                        maxLines = 1,
                    )
                }

                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = stageTitle,
                        style = GooseType.CardTitle.copy(fontSize = 14.sp, color = tokens.contentPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = verdict,
                        style = GooseType.MonoCaption.copy(
                            color = if (stageState == LadderStageState.STOP_PENDING || stageState == LadderStageState.PARTIAL) {
                                tokens.signalWarning
                            } else {
                                tokens.contentSecondary
                            },
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (i == 0 && summary.pagesPerHour != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${summary.pagesPerHour!!.ecgNumber()} pages/hr",
                            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                            maxLines = 1,
                        )
                    }
                }

                Text(
                    text = when {
                        needsStopReturn -> "STOP / RETURN ›"
                        i == 0 -> "READ-BACK ›"
                        else -> "›"
                    },
                    style = GooseType.MonoLabel.copy(
                        color = when {
                            stageState == LadderStageState.STOP_PENDING -> tokens.signalWarning
                            needsStopReturn -> tokens.signalLabActive
                            else -> tokens.contentSecondary
                        },
                    ),
                    maxLines = 1,
                )
            }
            if (i < rows.lastIndex) GooseHairlineDivider()
        }
    }

    if (reconOpen) {
        GoosePassiveReconSheet(
            summary = summary,
            status = status,
            canRunRecon = mgBonded,
            onRunRecon = { ble.mgRecon.start() },
            onDismiss = { reconOpen = false },
        )
    }
    if (imuOpen) GooseImuSessionScreen(ble) { imuOpen = false }
    if (ecgOpen) GooseEcgCaptureSheet(ble) { ecgOpen = false }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun GoosePassiveReconSheet(
    summary: ReconSummary,
    status: String?,
    canRunRecon: Boolean,
    onRunRecon: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val grouped = remember(summary.rows) { groupReconRows(summary.rows) }
    val shaPrefix = remember(summary.snapshot) { extractSnapshotShaPrefix(summary.snapshot) }
    val capturedAt = remember(summary.capturedAtMs) { formatReconCapturedAt(summary.capturedAtMs) }
    val reconState = remember(summary) { classifyReconSummary(summary) }
    val running = isReconActivelyRunning(status)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceInstrument,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "STAGE 00 · READ-BACK",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Passive Recon",
                        style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                    )
                }
                Text(
                    text = when {
                        running -> "READING"
                        status != null -> status.uppercase(Locale.US)
                        reconState == ReconSnapshotState.PARTIAL -> "PARTIAL"
                        reconState == ReconSnapshotState.VERIFIED -> "VERIFIED"
                        else -> "NO SNAPSHOT"
                    },
                    style = GooseType.MonoLabel.copy(
                        color = when {
                            running -> tokens.signalStrain
                            status != null || reconState == ReconSnapshotState.PARTIAL -> tokens.signalWarning
                            reconState == ReconSnapshotState.VERIFIED -> tokens.signalLabActive
                            else -> tokens.contentTertiary
                        },
                    ),
                    maxLines = 1,
                )
            }

            Spacer(Modifier.height(12.dp))

            // Snapshot metadata 3-cell instrument strip (drawBehind hairlines avoid IntrinsicSize.Min double measure)
            val hairlineColor = tokens.borderHairline
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp))
                    .drawBehind {
                        val stroke = 0.5.dp.toPx()
                        val x1 = size.width / 3f
                        val x2 = size.width * 2f / 3f
                        drawLine(hairlineColor, Offset(x1, 0f), Offset(x1, size.height), strokeWidth = stroke)
                        drawLine(hairlineColor, Offset(x2, 0f), Offset(x2, size.height), strokeWidth = stroke)
                    },
            ) {
                ReconMetaCell(
                    label = "SHA-256",
                    value = shaPrefix ?: "—",
                    modifier = Modifier.weight(1f),
                )
                ReconMetaCell(
                    label = "CAPTURED",
                    value = capturedAt,
                    modifier = Modifier.weight(1f),
                )
                ReconMetaCell(
                    label = "FILL RATE",
                    value = summary.pagesPerHour?.let { "${it.ecgNumber()} pg/hr" } ?: "—",
                    modifier = Modifier.weight(1f),
                )
            }

            summary.snapshot?.let { snap ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = snap,
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(12.dp))
            GooseHairlineDivider()

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                if (summary.rows.isEmpty()) {
                    item(key = "recon_empty", contentType = "empty") {
                        GooseStatusStrip(
                            title = "No read-back snapshot yet",
                            detail = if (canRunRecon) {
                                "Run Passive Recon to read device config and feature flags"
                            } else {
                                "Requires a bonded WHOOP MG strap"
                            },
                            dotColor = tokens.contentTertiary,
                            detailMaxLines = 2,
                        )
                    }
                } else {
                    if (grouped.deviceConfig.isNotEmpty()) {
                        item(key = "hdr_device_config", contentType = "section_header") {
                            ReconSectionHeader("DEVICE CONFIG · OP 121", "${grouped.deviceConfig.size}")
                        }
                        itemsIndexed(
                            items = grouped.deviceConfig,
                            key = { idx, row -> "dc_${row.opcode}_${row.key}_$idx" },
                            contentType = { _, _ -> "recon_kv" },
                        ) { idx, row ->
                            ReconKvRow(key = row.key, value = row.value)
                            if (idx < grouped.deviceConfig.lastIndex) GooseHairlineDivider()
                        }
                        item(key = "sp_device_config", contentType = "spacer") {
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                    if (grouped.featureFlags.isNotEmpty()) {
                        item(key = "hdr_feature_flags", contentType = "section_header") {
                            ReconSectionHeader("FEATURE FLAGS · OP 116 / 118 / 128", "${grouped.featureFlags.size}")
                        }
                        itemsIndexed(
                            items = grouped.featureFlags,
                            key = { idx, row -> "ff_${row.opcode}_${row.key}_$idx" },
                            contentType = { _, _ -> "recon_kv" },
                        ) { idx, row ->
                            ReconKvRow(key = "OP ${row.opcode} · ${row.key}", value = row.value)
                            if (idx < grouped.featureFlags.lastIndex) GooseHairlineDivider()
                        }
                    }
                    if (grouped.deviceConfig.isEmpty() && grouped.featureFlags.isEmpty() && grouped.other.isNotEmpty()) {
                        item(key = "hdr_other", contentType = "section_header") {
                            ReconSectionHeader("ENUMERATION HEADERS", "${grouped.other.size}")
                        }
                        itemsIndexed(
                            items = grouped.other,
                            key = { idx, row -> "oth_${row.opcode}_${row.key}_$idx" },
                            contentType = { _, _ -> "recon_kv" },
                        ) { idx, row ->
                            ReconKvRow(key = "OP ${row.opcode} · ${row.key}", value = row.value)
                            if (idx < grouped.other.lastIndex) GooseHairlineDivider()
                        }
                    }
                }
            }

            GooseHairlineDivider()
            Spacer(Modifier.height(12.dp))

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GoosePrimaryButton(
                    text = if (running) "Reading…" else "Run Passive Recon",
                    onClick = onRunRecon,
                    enabled = canRunRecon,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                GooseGhostButton(
                    text = "Close",
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
            if (!canRunRecon) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Bonded WHOOP MG link required to run passive recon.",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ReconMetaCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(fontSize = 12.sp, color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ReconSectionHeader(title: String, count: String) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = count,
            style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentTertiary),
            maxLines = 1,
        )
    }
}

@Composable
private fun ReconKvRow(key: String, value: String) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = key,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = GooseType.MonoValue.copy(fontSize = 12.sp, color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
