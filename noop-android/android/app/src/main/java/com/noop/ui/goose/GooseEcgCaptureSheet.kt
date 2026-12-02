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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ble.CaptureScreen
import com.noop.ble.LiveState.CaptureReconnect
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.Provenance

internal const val ECG_CAPTURE_DURATION_SEC = 45

internal fun ecgCaptureProgressFraction(
    phase: CapturePhase,
    elapsedSeconds: Int,
    durationSeconds: Int = ECG_CAPTURE_DURATION_SEC,
): Float? {
    if (phase != CapturePhase.Arming && phase != CapturePhase.Recording) return null
    if (durationSeconds <= 0) return null
    return (elapsedSeconds.toFloat() / durationSeconds.toFloat()).coerceIn(0f, 1f)
}

internal fun ecgRemainingSeconds(
    elapsedSeconds: Int,
    durationSeconds: Int = ECG_CAPTURE_DURATION_SEC,
): Int = (durationSeconds - elapsedSeconds).coerceAtLeast(0)

@Composable
internal fun GooseEcgCaptureEntry(ble: WhoopBleClient) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GooseProvenanceChip(Provenance.HW)
        GooseGhostButton(
            text = "Capture clasp ECG",
            onClick = { open = true },
            modifier = Modifier.heightIn(min = 48.dp),
        )
    }
    if (open) GooseEcgCaptureSheet(ble) { open = false }
}

@Composable
internal fun GooseEcgLiveBanner(ble: WhoopBleClient) {
    val tokens = GooseTheme.tokens
    val session by ble.claspEcg.state.collectAsStateWithLifecycle()
    val latch by ble.ecgCaptureLifecycleState.collectAsStateWithLifecycle()
    val pill = session.pill ?: if (latch.mayBeRunning) "ECG STOP PENDING" else return
    val stopPending = session.phase in setOf(CapturePhase.Stopping, CapturePhase.StopPending) ||
        (session.pill == null && latch.mayBeRunning)
    val accent = if (stopPending) tokens.signalWarning else tokens.signalLabActive
    val border = if (stopPending) tokens.signalWarning else tokens.borderGridRule
    var open by remember { mutableStateOf(false) }

    GooseLiveStatusPill(
        label = pill,
        accentColor = accent,
        borderColor = border,
        onClick = { open = true },
    )
    if (open) GooseEcgCaptureSheet(ble) { open = false }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun GooseEcgCaptureSheet(ble: WhoopBleClient, onDismiss: () -> Unit) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.ECG_CAPTURE)
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val prefs = remember(context) { PuffinExperiment.from(context) }
    var consent by remember { mutableStateOf(prefs.ecgEnabled) }
    val controller = ble.claspEcg
    val model by controller.state.collectAsStateWithLifecycle()
    val trace by controller.trace.collectAsStateWithLifecycle()
    val note by controller.status.collectAsStateWithLifecycle()
    val live by ble.state.collectAsStateWithLifecycle()
    val reserved by ble.capturePriority.reserved.collectAsStateWithLifecycle()
    val backgroundRetry by ble.backgroundHistoryReconnect.collectAsStateWithLifecycle(initialValue = false)
    val reconnectAction = live.captureReconnectAction(reserved, backgroundRetry)
    DisposableEffect(ble) { onDispose { ble.cancelCaptureReplacement(CaptureScreen.ECG) } }
    val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    val latch by ble.ecgCaptureLifecycleState.collectAsStateWithLifecycle()
    LaunchedEffect(controller, live.connected) { controller.recoverOnOpen() }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isLive = model.phase in setOf(CapturePhase.Arming, CapturePhase.Recording)
    val isStopPending = model.phase in setOf(CapturePhase.Stopping, CapturePhase.StopPending) ||
        (latch.mayBeRunning && !isLive)
    val progressFraction = ecgCaptureProgressFraction(model.phase, model.elapsed)
    val phaseBadgeText = when {
        model.pill != null -> model.pill!!
        model.phase == CapturePhase.Persisting -> "SAVING STRIP"
        model.phase == CapturePhase.Completed -> "STRIP SAVED"
        model.phase == CapturePhase.Failed -> "NO COMPLETED STRIP"
        !live.encryptedBond || !variant.isMG -> "BONDED MG REQUIRED"
        else -> "TOUCH THE CLASP"
    }
    val phaseBadgeColor = when {
        isStopPending || model.phase == CapturePhase.Failed -> tokens.signalWarning
        isLive || model.phase == CapturePhase.Completed -> tokens.signalLabActive
        model.phase == CapturePhase.Persisting -> tokens.signalStrain
        else -> tokens.contentSecondary
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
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
            // Top header: channel honesty contract + HW provenance + phase/countdown badge
            // FlowRow keeps the channel title & HW chip untruncated at 360dp / fontScale = 1.3f.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = EcgHonestyContract.CHANNEL,
                        style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                    )
                    GooseProvenanceChip(Provenance.HW)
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
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(phaseBadgeColor),
                    )
                    Text(
                        text = phaseBadgeText,
                        style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = phaseBadgeColor),
                        maxLines = 1,
                    )
                }
            }

            // 45s micro-tick progress bar during Arming / Recording
            if (progressFraction != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    GooseMicroTickBar(
                        fraction = progressFraction,
                        accent = tokens.signalLabActive,
                        segments = 15,
                        height = 8.dp,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (model.phase == CapturePhase.Arming) "ARMING" else "RECORDING",
                            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.signalLabActive),
                        )
                        Text(
                            text = "${ecgRemainingSeconds(model.elapsed)} s remaining",
                            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        )
                    }
                }
            }

            // Calibrated 3-cell hardware telemetry strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(6.dp))
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp)),
            ) {
                val contactText = when (model.contact) {
                    true -> "ON"
                    false -> "LOST"
                    null -> "—"
                }
                val contactColor = when (model.contact) {
                    true -> tokens.signalLabActive
                    false -> tokens.signalWarning
                    null -> tokens.contentTertiary
                }
                val contactSub = if (model.losses > 0) {
                    "${model.losses} ${if (model.losses == 1) "loss" else "losses"}"
                } else {
                    "Clasp"
                }
                EcgTelemetryCell(
                    label = "CONTACT",
                    value = contactText,
                    sub = contactSub,
                    valueColor = contactColor,
                    subColor = if (model.losses > 0) tokens.signalWarning else tokens.contentTertiary,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
                EcgTelemetryCell(
                    label = "PACKETS",
                    value = "${model.packets}",
                    sub = "${model.samples} smp",
                    valueColor = if (model.packets > 0) tokens.contentPrimary else tokens.contentTertiary,
                    subColor = tokens.contentTertiary,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
                EcgTelemetryCell(
                    label = "CADENCE MS",
                    value = model.cadenceMs?.let { "$it ms" } ?: "—",
                    sub = "R17 · 100 Hz",
                    valueColor = if (model.cadenceMs != null) tokens.contentPrimary else tokens.contentTertiary,
                    subColor = tokens.contentTertiary,
                    modifier = Modifier.weight(1f),
                )
            }

            // Framed oscilloscope well
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(116.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tokens.surfaceInstrument)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp)),
            ) {
                GooseRawTrace(
                    samples = trace,
                    modifier = Modifier.fillMaxWidth().height(116.dp),
                )
            }

            // Styled consent row (>= 48dp touch target, default OFF)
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
                        text = "Allow clasp capture",
                        style = GooseType.CardTitle.copy(fontSize = 14.sp, color = tokens.contentPrimary),
                    )
                    Text(
                        text = if (consent) "ARMED · R17 100 Hz session" else "OFF · opt-in required",
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                }
                Switch(
                    checked = consent,
                    onCheckedChange = {
                        prefs.ecgEnabled = it
                        consent = it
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

            note?.let {
                Text(
                    text = it,
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                )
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
                        text = "History transfer holds this BLE link. Reconnect cleanly to prioritize ECG capture.",
                        style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    )
                    GooseGhostButton(
                        text = "Reconnect for capture",
                        onClick = { ble.reconnectForCapture(CaptureScreen.ECG) },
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

            // Action strip (FlowRow so fontScale = 1.3f never clips)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GoosePrimaryButton(
                    text = "Record",
                    onClick = controller::start,
                    enabled = consent && !live.historyCaptureBlocked && live.encryptedBond && variant.isMG &&
                        !latch.mayBeRunning && !model.blocksHistory && model.phase != CapturePhase.Persisting,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                GooseGhostButton(
                    text = "Stop",
                    onClick = controller::stop,
                    enabled = model.blocksHistory || latch.mayBeRunning,
                    accent = tokens.signalWarning,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                GooseGhostButton(
                    text = "Return",
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun EcgTelemetryCell(
    label: String,
    value: String,
    sub: String,
    valueColor: Color,
    subColor: Color,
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
        Spacer(Modifier.height(2.dp))
        Text(
            text = sub,
            style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = subColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
