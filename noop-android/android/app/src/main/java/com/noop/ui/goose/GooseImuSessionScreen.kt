package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ble.CaptureScreen
import com.noop.ble.LiveState.CaptureReconnect
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.data.mg.ImuEntry
import com.noop.mgcore.ImuReading
import com.noop.mgcore.ImuSafety
import com.noop.mgcore.ImuStage
import com.noop.mgcore.Manoeuvre
import com.noop.mgcore.Provenance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun formatImuElapsed(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    return "%d:%02d:%02d".format(Locale.ROOT, safe / 3600L, (safe / 60L) % 60L, safe % 60L)
}

internal fun clampImuRateFraction(rateHz: Int, ceilingHz: Int = ImuReading.CEILING_HZ): Float {
    if (ceilingHz <= 0) return 0f
    return (rateHz.coerceIn(0, ceilingHz).toFloat() / ceilingHz.toFloat()).coerceIn(0f, 1f)
}

internal fun formatImuAutoStopLabel(minutes: Int): String =
    if (minutes < 60) "${minutes}m" else "${minutes / 60}h"

@Composable
internal fun GooseActiveCaptureBanner(ble: WhoopBleClient) {
    val tokens = GooseTheme.tokens
    val model by ble.imuSession.state.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    if (model.active || model.pending) {
        val accent = if (model.pending) tokens.signalWarning else tokens.signalLabActive
        val border = if (model.pending) tokens.signalWarning else tokens.borderGridRule
        val label = if (model.pending) "IMU STOP PENDING" else "IMU · ${formatImuElapsed(model.elapsed)}"
        GooseLiveStatusPill(
            label = label,
            accentColor = accent,
            borderColor = border,
            onClick = { open = true },
        )
    } else {
        GooseEcgLiveBanner(ble)
    }
    if (open) GooseImuSessionScreen(ble) { open = false }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun GooseImuSessionScreen(ble: WhoopBleClient, dismiss: () -> Unit) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.IMU_CAPTURE)
    val controller = ble.imuSession
    val state by controller.state.collectAsStateWithLifecycle()
    val changes by controller.changes.collectAsStateWithLifecycle()
    val live by ble.state.collectAsStateWithLifecycle()
    val reserved by ble.capturePriority.reserved.collectAsStateWithLifecycle()
    val backgroundRetry by ble.backgroundHistoryReconnect.collectAsStateWithLifecycle(initialValue = false)
    val reconnectAction = live.captureReconnectAction(reserved, backgroundRetry)
    DisposableEffect(ble) { onDispose { ble.cancelCaptureReplacement(CaptureScreen.IMU) } }
    val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val prefs = remember(context) { PuffinExperiment.from(context) }
    var consent by remember { mutableStateOf(prefs.imuEnabled) }
    var minutes by rememberSaveable { mutableIntStateOf(30) }
    var entries by remember { mutableStateOf(emptyList<ImuEntry>()) }
    var revision by remember { mutableIntStateOf(0) }
    var delete by remember { mutableStateOf<ImuEntry?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val tokens = LocalGooseTokens.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    LaunchedEffect(changes, revision, live.connected, controller.deviceKey) {
        try {
            entries = controller.entries()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            message = "Archive unavailable"
        }
    }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceInstrument,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "IMU Sessions",
                        style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                    )
                    GooseProvenanceChip(Provenance.HW)
                }
                val badgeColor = when {
                    state.pending -> tokens.signalWarning
                    state.active -> tokens.signalLabActive
                    else -> tokens.contentTertiary
                }
                val badgeText = when {
                    state.pending -> "STOP PENDING"
                    state.active -> "RECORDING"
                    else -> "STANDBY"
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(badgeColor))
                    Text(
                        text = badgeText,
                        style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = badgeColor),
                        maxLines = 1,
                    )
                }
            }

            // Hero elapsed timer
            Text(
                text = formatImuElapsed(state.elapsed),
                style = GooseType.MonoHero.copy(
                    color = if (state.pending) tokens.signalWarning else tokens.contentPrimary,
                ),
            )

            // STOP PENDING warning strip
            if (state.pending) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.signalWarning.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(tokens.signalWarning))
                    Text(
                        text = "STOP PENDING · Awaiting verified strap OFF replies & quiet window",
                        style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                    )
                }
            }

            // 3-cell live telemetry strip (RATE Hz | RECEIVED | DROPPED)
            val hz = state.reading.rates.lastOrNull()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(6.dp))
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp)),
            ) {
                ImuTelemetryCell(
                    label = "RATE HZ",
                    value = hz?.let { "$it Hz" } ?: "—",
                    valueColor = when {
                        hz == null -> tokens.contentTertiary
                        state.active && hz >= 80 -> tokens.signalLabActive
                        state.active -> tokens.signalWarning
                        else -> tokens.contentPrimary
                    },
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
                ImuTelemetryCell(
                    label = "RECEIVED",
                    value = "${state.received}",
                    valueColor = if (state.received > 0) tokens.contentPrimary else tokens.contentTertiary,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
                ImuTelemetryCell(
                    label = "DROPPED",
                    value = "${state.dropped}",
                    valueColor = if (state.dropped > 0) tokens.signalWarning else tokens.contentTertiary,
                    modifier = Modifier.weight(1f),
                )
            }

            // Framed 30s 0-120 Hz arrival-rate oscilloscope with 100 Hz target & Y-axis ticks
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(80.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(tokens.surfaceInstrument)
                        .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    GooseImuRateOscilloscope(
                        rates = state.reading.rates,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "0–120 HZ ARRIVAL RATE · 100 HZ TARGET",
                        style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                    )
                    Text(
                        text = "30 S",
                        style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                    )
                }
            }

            // 2-cell live kinematics strip (ENMO mg | CADENCE /min)
            val enmo = state.reading.enmoMg?.let { "%.0f mg".format(Locale.ROOT, it) } ?: "—"
            val cadence = state.reading.cadencePerMin?.let { "%.0f /min".format(Locale.ROOT, it) } ?: "—"
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(6.dp))
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp)),
            ) {
                ImuTelemetryCell(
                    label = "ENMO MG",
                    value = enmo,
                    valueColor = if (state.reading.enmoMg != null) tokens.contentPrimary else tokens.contentTertiary,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
                ImuTelemetryCell(
                    label = "CADENCE /MIN",
                    value = cadence,
                    valueColor = if (state.reading.cadencePerMin != null) tokens.contentPrimary else tokens.contentTertiary,
                    modifier = Modifier.weight(1f),
                )
            }

            // Styled consent toggle (default OFF)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderHairline, RoundedCornerShape(6.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = "Allow IMU capture",
                        style = GooseType.CardTitle.copy(fontSize = 14.sp, color = tokens.contentPrimary),
                    )
                    Text(
                        text = if (consent) "ARMED · 6-axis 100 Hz" else "OFF · opt-in required",
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                }
                Switch(
                    checked = consent,
                    onCheckedChange = {
                        consent = it
                        prefs.imuEnabled = it
                        if (!it && state.active) controller.stop("Opted out")
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = tokens.signalLabActive,
                        checkedTrackColor = tokens.signalLabActive.copy(alpha = 0.28f),
                        checkedBorderColor = tokens.signalLabActive.copy(alpha = 0.65f),
                        uncheckedThumbColor = tokens.contentSecondary,
                        uncheckedTrackColor = tokens.surfaceElevated,
                        uncheckedBorderColor = tokens.borderGridRule,
                    ),
                )
            }

            // Clean hairline auto-stop selector (FlowRow, >= 48dp touch targets)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "AUTO-STOP LIMIT",
                    style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                )
                val selectorEnabled = !state.active && !state.pending
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ImuSafety.minutes.forEach { n ->
                        val isSelected = minutes == n
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) tokens.surfaceActionPrimary else tokens.surfaceSlab)
                                .border(
                                    0.5.dp,
                                    if (isSelected) tokens.surfaceActionPrimary else tokens.borderGridRule,
                                    RoundedCornerShape(8.dp),
                                )
                                .selectable(
                                    selected = isSelected,
                                    enabled = selectorEnabled,
                                    role = Role.RadioButton,
                                    onClick = { minutes = n },
                                )
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = formatImuAutoStopLabel(n),
                                style = GooseType.MonoLabel.copy(
                                    color = when {
                                        isSelected -> tokens.contentOnActionPrimary
                                        selectorEnabled -> tokens.contentPrimary
                                        else -> tokens.contentTertiary
                                    },
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // Item #92 capture-priority reconnect action banner
            if (reconnectAction != CaptureReconnect.HIDDEN) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.signalWarning.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "History transfer holds this BLE link. Reconnect cleanly to prioritize IMU capture.",
                        style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    )
                    GooseGhostButton(
                        text = "Reconnect for capture",
                        onClick = { ble.reconnectForCapture(CaptureScreen.IMU) },
                        enabled = reconnectAction == CaptureReconnect.AVAILABLE,
                        accent = tokens.signalWarning,
                        borderColor = tokens.signalWarning.copy(alpha = 0.6f),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    )
                    if (reconnectAction == CaptureReconnect.PENDING) {
                        Text(
                            text = "Reconnect pending — awaiting clean link…",
                            style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                        )
                    }
                }
            }

            // Primary action strip (FlowRow so fontScale = 1.3f never clips)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GoosePrimaryButton(
                    text = "Record",
                    onClick = { controller.start(minutes) },
                    enabled = consent && !live.historyCaptureBlocked && live.encryptedBond && variant.isMG &&
                        !state.active && !state.pending,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                GooseGhostButton(
                    text = "Stop",
                    onClick = { controller.stop() },
                    enabled = state.active || state.pending,
                    accent = tokens.signalWarning,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                GooseGhostButton(
                    text = "Return",
                    onClick = dismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }

            // Tactile manoeuvre marker strip while recording (FlowRow, >= 48dp touch targets)
            if (state.active) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "MANOEUVRE MARKERS",
                        style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Manoeuvre.entries.forEach { kind ->
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(tokens.surfaceElevated)
                                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
                                    .goosePressable(pressedScale = 0.95f) { controller.marker(kind) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = kind.name,
                                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            state.note?.let {
                Text(text = it, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary))
            }

            GooseHairlineDivider()

            // Structured RECORDED SESSIONS archive list
            val archived = remember(entries) { entries.filter { it.stage != ImuStage.OPEN } }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "RECORDED SESSIONS",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                )
                Text(
                    text = "${archived.size}",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }

            if (archived.isEmpty()) {
                GooseStatusStrip(
                    title = "No sealed sessions",
                    detail = "Completed IMU recordings appear here for verified export",
                    dotColor = tokens.contentTertiary,
                )
            } else {
                archived.forEach { e ->
                    key(e.id) {
                        val date = DateTimeFormatter.ofPattern("dd MMM · HH:mm", Locale.US)
                            .withZone(ZoneId.systemDefault())
                            .format(Instant.ofEpochMilli(e.started))
                        val stageColor = when (e.stage) {
                            ImuStage.EXPORTED -> tokens.signalLabActive
                            ImuStage.CORRUPT -> tokens.signalWarning
                            ImuStage.SEALED -> tokens.contentPrimary
                            ImuStage.PRUNED, ImuStage.OPEN -> tokens.contentTertiary
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(tokens.surfaceSlab)
                                .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = date,
                                    style = GooseType.MonoValue.copy(fontSize = 13.sp, color = tokens.contentPrimary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    ImuStageChip(label = e.stage.name, color = stageColor)
                                    if (e.partial) {
                                        ImuStageChip(label = "PARTIAL", color = tokens.signalWarning)
                                    }
                                }
                            }
                            Text(
                                text = if (e.digest == null) {
                                    "No sealed payload"
                                } else {
                                    "SHA-256 ${e.digest.take(12)} · ${e.frames} s · ${e.dropped} drop"
                                },
                                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                            )
                            e.fault?.let { fault ->
                                Text(
                                    text = "Recovery: $fault",
                                    style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                                )
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (e.stage == ImuStage.SEALED || e.stage == ImuStage.EXPORTED) {
                                    GooseImuExportActions(e, controller.archive) { revision++ }
                                }
                                if (e.stage == ImuStage.EXPORTED) {
                                    GooseGhostButton(
                                        text = "Prune",
                                        onClick = {
                                            scope.launch {
                                                try {
                                                    controller.archive.prune(e.id)
                                                    revision++
                                                } catch (ex: Exception) {
                                                    if (ex is CancellationException) throw ex
                                                    message = "Prune failed"
                                                }
                                            }
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    )
                                }
                                GooseGhostButton(
                                    text = "Delete",
                                    onClick = { delete = e },
                                    accent = tokens.signalWarning,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                )
                            }
                        }
                    }
                }
            }
            message?.let {
                Text(text = it, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary))
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    delete?.let { e ->
        AlertDialog(
            onDismissRequest = { delete = null },
            containerColor = tokens.surfaceInstrument,
            title = { Text("Delete this session?") },
            text = { Text("The local recording and its archive entry will be removed.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        delete = null
                        scope.launch {
                            try {
                                controller.archive.delete(e.id)
                                revision++
                            } catch (ex: Exception) {
                                if (ex is CancellationException) throw ex
                                message = "Delete failed"
                            }
                        }
                    },
                ) { Text("Delete", color = tokens.signalWarning) }
            },
            dismissButton = {
                TextButton(onClick = { delete = null }) { Text("Keep", color = tokens.contentSecondary) }
            },
        )
    }
}

@Composable
private fun GooseImuRateOscilloscope(
    rates: List<Int>,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val gridRule = tokens.borderHairline
    val targetRule = tokens.contentSecondary.copy(alpha = 0.55f)
    val traceColor = tokens.signalLabActive
    val labelStyle = GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)

    // Layer 1: Static grid, 100 Hz dashed target line, and Y-axis ticks (0 / 60 / 120) cached via drawWithCache.
    val gridModifier = remember(gridRule, targetRule, labelStyle, textMeasurer) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val gutterW = 28.dp.toPx()
                val plotW = (size.width - gutterW - 6.dp.toPx()).coerceAtLeast(16f)
                val topPad = 4.dp.toPx()
                val botPad = 4.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val yTicks = listOf(120, 60, 0).map { hzVal ->
                    val y = topPad + plotH * (1f - clampImuRateFraction(hzVal))
                    val layout = textMeasurer.measure("$hzVal", style = labelStyle)
                    Triple(hzVal, y, layout)
                }
                val targetY = topPad + plotH * (1f - clampImuRateFraction(100))
                val dash = PathEffect.dashPathEffect(floatArrayOf(5f, 5f))
                val ruleStroke = 0.5.dp.toPx()
                val targetStroke = 0.85.dp.toPx()
                val labelX = plotW + 6.dp.toPx()

                onDrawBehind {
                    for ((_, y, layout) in yTicks) {
                        drawLine(gridRule, Offset(0f, y), Offset(plotW, y), ruleStroke)
                        drawText(
                            textLayoutResult = layout,
                            topLeft = Offset(
                                x = labelX,
                                y = (y - layout.size.height / 2f).coerceIn(0f, (size.height - layout.size.height).coerceAtLeast(0f)),
                            ),
                        )
                    }
                    drawLine(
                        color = targetRule,
                        start = Offset(0f, targetY),
                        end = Offset(plotW, targetY),
                        strokeWidth = targetStroke,
                        pathEffect = dash,
                    )
                }
            }
    }

    val currentRatesState = rememberUpdatedState(rates)
    val traceModifier = remember(traceColor) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val gutterW = 28.dp.toPx()
                val plotW = (size.width - gutterW - 6.dp.toPx()).coerceAtLeast(16f)
                val topPad = 4.dp.toPx()
                val botPad = 4.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val reusablePath = Path()
                onDrawBehind {
                    val latestRates = currentRatesState.value
                    if (latestRates.size < 2) return@onDrawBehind
                    reusablePath.rewind()
                    val offsetSlots = (30 - latestRates.size).coerceAtLeast(0)
                    latestRates.forEachIndexed { i, hz ->
                        val x = plotW * ((offsetSlots + i).toFloat() / 29f).coerceIn(0f, 1f)
                        val y = topPad + plotH * (1f - clampImuRateFraction(hz))
                        if (i == 0) reusablePath.moveTo(x, y) else reusablePath.lineTo(x, y)
                    }
                    drawPath(
                        path = reusablePath,
                        color = traceColor,
                        style = stroke,
                    )
                }
            }
    }

    Box(modifier = modifier) {
        Spacer(modifier = gridModifier)
        // Layer 2: Live arrival-rate polyline (reusable Path & Stroke cached in drawWithCache; rates read in draw phase)
        Spacer(modifier = traceModifier)
    }
}

@Composable
private fun ImuTelemetryCell(
    label: String,
    value: String,
    valueColor: Color,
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
            style = GooseType.MonoValue.copy(fontSize = 14.sp, color = valueColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ImuStageChip(label: String, color: Color) {
    val tokens = GooseTheme.tokens
    Text(
        text = label,
        style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = color),
        modifier = Modifier
            .clip(RoundedCornerShape(3.dp))
            .background(tokens.surfaceElevated)
            .border(0.5.dp, color.copy(alpha = 0.55f), RoundedCornerShape(3.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        maxLines = 1,
    )
}
