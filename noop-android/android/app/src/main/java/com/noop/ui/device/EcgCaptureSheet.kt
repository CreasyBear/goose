package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.CaptureScreen
import com.noop.ble.LiveState.CaptureReconnect
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.EcgHonestyContract
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker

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

/** The door to a clasp ECG capture, wherever a page offers one. */
@Composable
internal fun GooseEcgCaptureEntry(ble: WhoopBleClient) {
    var open by remember { mutableStateOf(false) }
    GooseGhostButton(text = "Capture clasp ECG", onClick = { open = true })
    if (open) GooseEcgCaptureSheet(ble) { open = false }
}

/** One status line while a clasp capture is running or still has to be stopped; nothing otherwise. */
@Composable
internal fun GooseEcgLiveStatus(ble: WhoopBleClient) {
    val tokens = GooseTheme.tokens
    val session by ble.claspEcg.state.collectAsStateWithLifecycle()
    val latch by ble.ecgCaptureLifecycleState.collectAsStateWithLifecycle()
    val label = session.pill ?: if (latch.mayBeRunning) "ECG stop pending" else return
    val stopPending = session.phase in setOf(CapturePhase.Stopping, CapturePhase.StopPending) ||
        (session.pill == null && latch.mayBeRunning)
    var open by remember { mutableStateOf(false) }
    GooseStatusStrip(
        title = label,
        dotColor = if (stopPending) tokens.signalWarning else tokens.signalLabActive,
        actionLabel = "Open",
        onAction = { open = true },
    )
    if (open) GooseEcgCaptureSheet(ble) { open = false }
}

/**
 * The clasp ECG capture sheet: consent (off until the person turns it on), the 45 s progress, contact, packet and
 * cadence figures, the live 100 Hz trace, and Record / Stop. Record stays disabled without a bonded MG strap, while a
 * history transfer holds the link, or while an earlier capture may still be running on the strap.
 */
@OptIn(ExperimentalMaterial3Api::class)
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

    val isLive = model.phase in setOf(CapturePhase.Arming, CapturePhase.Recording)
    val isStopPending = model.phase in setOf(CapturePhase.Stopping, CapturePhase.StopPending) || (latch.mayBeRunning && !isLive)
    val progressFraction = ecgCaptureProgressFraction(model.phase, model.elapsed)
    val phaseText = when {
        model.pill != null -> model.pill!!
        model.phase == CapturePhase.Persisting -> "Saving strip"
        model.phase == CapturePhase.Completed -> "Strip saved"
        model.phase == CapturePhase.Failed -> "No completed strip"
        !live.encryptedBond || !variant.isMG -> "Bonded MG strap required"
        else -> "Touch the clasp"
    }
    val phaseColor = when {
        isStopPending || model.phase == CapturePhase.Failed -> tokens.signalWarning
        isLive || model.phase == CapturePhase.Completed -> tokens.signalLabActive
        model.phase == CapturePhase.Persisting -> tokens.signalStrain
        else -> tokens.contentSecondary
    }

    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        title = EcgHonestyContract.CHANNEL,
        subtitle = "Measured by the strap's clasp electrodes",
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            GooseStatusStrip(
                title = phaseText,
                dotColor = phaseColor,
                detail = progressFraction?.let {
                    "${if (model.phase == CapturePhase.Arming) "Arming" else "Recording"} · ${ecgRemainingSeconds(model.elapsed)} s remaining"
                },
            )
            if (progressFraction != null) {
                GooseProportionTrack(shares = listOf(GooseProportionShare(progressFraction, tokens.signalLabActive)))
            }
            GooseStatStrip(
                cells = listOf(
                    GooseStatCell(
                        label = "Contact",
                        value = when (model.contact) { true -> "On"; false -> "Lost"; null -> "—" },
                        sub = if (model.losses > 0) "${model.losses} ${if (model.losses == 1) "loss" else "losses"}" else "Clasp",
                        valueColor = when (model.contact) { true -> tokens.signalLabActive; false -> tokens.signalWarning; null -> tokens.contentTertiary },
                    ),
                    GooseStatCell(label = "Packets", value = "${model.packets}", sub = "${model.samples} samples"),
                    GooseStatCell(label = "Cadence", value = model.cadenceMs?.let { "$it ms" } ?: "—", sub = "100 Hz"),
                ),
            )
            GooseLiveWaveform(samples = trace.map { it.toFloat() }, color = tokens.contentPrimary, capacity = 400)
            GooseSwitchRow(
                title = "Allow clasp capture",
                subtitle = if (consent) "On · records a 100 Hz session" else "Off · turn on to record",
                checked = consent,
                onCheckedChange = {
                    prefs.ecgEnabled = it
                    consent = it
                },
            )
            note?.let { Text(text = it, style = GooseType.Caption.copy(color = tokens.contentPrimary)) }
            // A history transfer holds the link: offer a clean reconnect that puts the capture first.
            if (reconnectAction != CaptureReconnect.HIDDEN) {
                GooseStatusStrip(
                    title = "History transfer holds the strap link",
                    detail = if (reconnectAction == CaptureReconnect.PENDING) "Reconnect pending, waiting for a clean link" else "Reconnect to put the ECG capture first",
                    dotColor = tokens.signalWarning,
                    detailMaxLines = 2,
                )
                GooseGhostButton(
                    text = "Reconnect for capture",
                    onClick = { ble.reconnectForCapture(CaptureScreen.ECG) },
                    enabled = reconnectAction == CaptureReconnect.AVAILABLE,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            GoosePrimaryButton(
                text = "Record",
                onClick = controller::start,
                enabled = consent && !live.historyCaptureBlocked && live.encryptedBond && variant.isMG &&
                    !latch.mayBeRunning && !model.blocksHistory && model.phase != CapturePhase.Persisting,
                modifier = Modifier.fillMaxWidth(),
            )
            GooseGhostButton(text = "Stop", onClick = controller::stop, enabled = model.blocksHistory || latch.mayBeRunning, modifier = Modifier.fillMaxWidth())
            GooseGhostButton(text = "Return", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
        }
    }
}
