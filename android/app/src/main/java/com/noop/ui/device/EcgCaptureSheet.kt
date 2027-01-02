package com.noop.ui.device

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.Context
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.sample.inSample
import com.noop.ui.ECGRead
import com.noop.ui.ECGCapturePage
import com.noop.ui.ECGCapturePageIntent
import com.noop.corebridge.MarkersAndECGAdapter
import com.noop.corebridge.MarkersAndECGAdapter.Recording
import com.noop.ble.CaptureScreen
import com.noop.ble.LiveState.CaptureReconnect
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.EcgHonestyContract
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreStatRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseCoreSwitchRow
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GoosePeekingSheetDeck
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.Core21GraphWell

internal fun ecgSampleActive(context: Context): Boolean =
    inSample() || com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)

@Composable
internal fun ecgInSample(): Boolean {
    if (inSample()) return true
    val admission = NoopApplication.writerAdmissionOrNull(LocalContext.current) ?: return false
    val mode by admission.sessionMode.collectAsStateWithLifecycle()
    return mode == ProcessWriterAdmission.SessionMode.EPHEMERAL_SAMPLE
}

/** The controller serializes hardware work. Keep the submitted start until
 * the actor publishes a phase, so an immediate dismissal still requests stop. */
internal class EcgCaptureLifetime(private val stop: () -> Unit) {
    private var submitted = false
    private var stopRequested = false

    fun start(submit: () -> Unit) {
        submitted = true
        stopRequested = false
        submit()
    }

    fun observed(phase: CapturePhase) {
        if (phase != CapturePhase.Idle) submitted = false
    }

    fun requestStop() {
        submitted = false
        stopRequested = true
        stop()
    }

    fun dispose(phase: CapturePhase) {
        if (!stopRequested && (submitted || phase == CapturePhase.Arming || phase == CapturePhase.Recording)) {
            requestStop()
        }
    }
}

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
    if (ecgInSample()) {
        CoreText("Recording is unavailable in Sample.", size = 14, color = GooseTheme.colors.contentSecondary)
        return
    }
    var open by remember { mutableStateOf(false) }
    GooseCoreActionPill(label = "Capture clasp ECG", onClick = { open = true })
    if (open) GooseEcgCaptureSheet(ble) { open = false }
}

/** One status line while a clasp capture is running or still has to be stopped; nothing otherwise. */
@Composable
internal fun GooseEcgLiveStatus(ble: WhoopBleClient) {
    if (ecgInSample()) return
    var open by remember { mutableStateOf(false) }
    if (open) {
        GooseEcgCaptureSheet(ble) { open = false }
        return
    }
    val session by ble.claspEcg.state.collectAsStateWithLifecycle()
    val latch by ble.ecgCaptureLifecycleState.collectAsStateWithLifecycle()
    val label = session.pill ?: if (latch.mayBeRunning) "ECG stop pending" else return
    val stopPending = session.phase in setOf(CapturePhase.Stopping, CapturePhase.StopPending) ||
        (session.pill == null && latch.mayBeRunning)
    GooseState(
        model = StateSpec(
            kind = StateSpec.Kind.StatusBanner,
            message = label,
            action = Action("ecg_live_open", "Open"),
            status = if (stopPending) StateSpec.Status.Warning else StateSpec.Status.Syncing,
        ),
    ) { open = true }
}

/**
 * The clasp ECG capture sheet: consent (off until the person turns it on), the 45 s progress, contact, packet and
 * cadence figures, the live 100 Hz trace, and Record / Stop. Record stays disabled without a bonded MG strap, while a
 * history transfer holds the link, or while an earlier capture may still be running on the strap.
 */
@Composable
internal fun GooseEcgCaptureSheet(ble: WhoopBleClient, onDismiss: () -> Unit) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.ECG_CAPTURE)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        GooseEcgCaptureSheetContent(ble = ble, onDismiss = onDismiss)
    }
}

/** Why there is no trace to see. */
internal fun ecgNoTraceLine(isLive: Boolean, connected: Boolean, canRecord: Boolean): String = when {
    isLive -> "No trace yet. Keep a finger on the clasp."
    !connected -> "The strap is not connected."
    !canRecord -> "Recording needs a bonded MG strap."
    else -> "The trace shows while a strip is recorded. Tap Record and rest a finger on the clasp."
}

/** Pure peeking-sheet body for [GooseEcgCaptureSheet], directly mountable in render tests. */
@Composable
internal fun GooseEcgCaptureSheetContent(ble: WhoopBleClient, onDismiss: () -> Unit) {
    if (ecgInSample()) {
        Box(Modifier.fillMaxSize().background(GooseTheme.tokens.page).padding(GooseSpacing.PageMargin),
            contentAlignment = Alignment.Center) {
            ECGCapturePage(ECGRead(sample = true)) { if (it == ECGCapturePageIntent.Close) onDismiss() }
        }
        return
    }
    val colors = GooseTheme.colors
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
    val lifetime = remember(controller) { EcgCaptureLifetime(controller::stop) }
    LaunchedEffect(model.phase) { lifetime.observed(model.phase) }
    DisposableEffect(ble, controller) {
        onDispose {
            lifetime.dispose(controller.state.value.phase)
            ble.cancelCaptureReplacement(CaptureScreen.ECG)
        }
    }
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
    val phaseSignal = when {
        isStopPending || model.phase == CapturePhase.Failed -> Signal.Warning
        isLive || model.phase == CapturePhase.Completed -> Signal.Recovery
        model.phase == CapturePhase.Persisting -> Signal.Strain
        else -> Signal.Neutral
    }
    val phaseColor = when {
        isStopPending || model.phase == CapturePhase.Failed -> colors.signalWarning
        isLive || model.phase == CapturePhase.Completed -> colors.signalLabActive
        model.phase == CapturePhase.Persisting -> colors.signalStrain
        else -> colors.contentSecondary
    }

    val tokens = GooseTheme.tokens
    val badgeLabel = when {
        isLive -> "Recording"
        isStopPending -> "Stop pending"
        !live.connected -> "○ Offline"
        !live.encryptedBond || !variant.isMG -> "Clasp required"
        else -> "Standby"
    }
    val badgeColor = when {
        isLive -> tokens.sigMint
        isStopPending || model.phase == CapturePhase.Failed -> tokens.signalWarning
        else -> tokens.coreMeta
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(tokens.coreScrim)
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
            GoosePeekingSheetDeck(
                eyebrow = "Hardware telemetry",
                title = Core14Type.Title("Clasp", "ECG", 22, maxLines = 1),
                wash = Wash.Hero(phaseSignal),
                rimAccent = if (isStopPending || model.phase == CapturePhase.Failed) Signal.Warning else null,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = GooseSpacing.S8)
                    .clickable(enabled = false) {},
                onDismiss = onDismiss,
                trailing = {
                    GooseBadgeTag(badgeLabel, badgeColor, mono = true)
                },
                footer = {
                    val gate = MarkersAndECGAdapter.recording(
                        sample = false, connected = live.connected, bondedMG = live.encryptedBond && variant.isMG,
                        busy = live.historyCaptureBlocked || latch.mayBeRunning || model.blocksHistory ||
                            model.phase == CapturePhase.Persisting, consent = consent,
                    )
                    val reason = when (gate) {
                        Recording.OFFLINE -> "Connect the strap to record."
                        Recording.NEEDS_MG -> "A bonded MG strap is required."
                        Recording.BUSY -> "Wait for the current transfer or recording to finish."
                        Recording.NEEDS_CONSENT -> "Allow clasp capture to record."
                        Recording.SAMPLE -> "Recording is unavailable in Sample."
                        Recording.READY -> null
                    }
                    ECGCapturePage(ECGRead(sample = false, refusal = reason,
                        canStop = model.blocksHistory || latch.mayBeRunning)) { intent ->
                        when (intent) {
                            ECGCapturePageIntent.Start -> if (gate == Recording.READY && !ecgSampleActive(context)) {
                                lifetime.start(controller::start)
                            }
                            ECGCapturePageIntent.Stop -> lifetime.requestStop()
                            ECGCapturePageIntent.Close -> onDismiss()
                        }
                    }
                },
            ) {
                GooseSurface(tier = Tier.Instrument, wash = Wash.Hero(phaseSignal), cornerMark = false) {
                    Column(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    ) {
                        GooseCoreStatusRow(
                            title = phaseText,
                            detail = progressFraction?.let {
                                "${if (model.phase == CapturePhase.Arming) "Arming" else "Recording"} · ${ecgRemainingSeconds(model.elapsed)} s remaining"
                            } ?: "Measured by the strap's clasp electrodes",
                            dotColor = phaseColor,
                        )
                        if (progressFraction != null) {
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Track,
                                    samples = listOf(progressFraction.toDouble()),
                                    domain = 0.0..1.0,
                                    signal = Signal.Recovery,
                                    spoken = "Capture progress ${(progressFraction * 100).toInt()} percent",
                                ),
                            )
                        }
                        val traceSamples = trace.takeLast(400).map { it.toDouble() }
                        Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                            if (traceSamples.size >= 2) {
                                val lo = traceSamples.minOrNull() ?: -1.0
                                val hi = traceSamples.maxOrNull()?.let { if (it > lo) it else lo + 1.0 } ?: 1.0
                                Column(
                                    Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                                ) {
                                    GooseMeter(
                                        MeterSpec(
                                            mode = MeterSpec.Mode.Spark,
                                            samples = traceSamples,
                                            domain = lo..hi,
                                            signal = Signal.Recovery,
                                            spoken = "Live clasp ECG waveform",
                                            height = GooseSpacing.S32,
                                        ),
                                    )
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        CoreText("25 mm/s · 10 mm/mV", role = GooseType.AxisTabular, color = tokens.coreInkTertiary)
                                        CoreText("Single lead · 100 Hz", role = GooseType.AxisTabular, color = tokens.coreMeta)
                                    }
                                }
                            } else {
                                CoreText(
                                    ecgNoTraceLine(isLive, live.connected, canRecord = live.encryptedBond && variant.isMG),
                                    role = GooseType.Caption,
                                    color = tokens.coreMeta,
                                    modifier = Modifier.padding(GooseSpacing.S16),
                                )
                            }
                        }
                        GooseCoreStatRow(
                            cells = listOf(
                                "Contact" to when (model.contact) { true -> "On"; false -> "Lost"; null -> "—" },
                                "Packets" to "${model.packets}",
                                "Cadence" to (model.cadenceMs?.let { "$it ms" } ?: "—"),
                            ),
                        )
                    }
                }

                GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                        GooseCoreSwitchRow(
                            title = "Allow clasp capture",
                            subtitle = if (consent) "On · records a 100 Hz session" else "Off · turn on to record",
                            checked = consent,
                            onCheckedChange = {
                                prefs.ecgEnabled = it
                                consent = it
                            },
                        )
                        note?.let {
                            CoreText(
                                text = it,
                                size = 12,
                                color = colors.contentPrimary,
                                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                            )
                        }
                        if (reconnectAction != CaptureReconnect.HIDDEN) {
                            GooseCoreStatusRow(
                                title = "History transfer holds the strap link",
                                detail = if (reconnectAction == CaptureReconnect.PENDING) "Reconnect pending, waiting for a clean link" else "Reconnect to put the ECG capture first",
                                dotColor = colors.signalWarning,
                            )
                            GooseCoreActionPill(
                                label = "Reconnect for capture",
                                enabled = reconnectAction == CaptureReconnect.AVAILABLE,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                                onClick = { ble.reconnectForCapture(CaptureScreen.ECG) },
                            )
                        }
                    }
                }
            }
        }
}
