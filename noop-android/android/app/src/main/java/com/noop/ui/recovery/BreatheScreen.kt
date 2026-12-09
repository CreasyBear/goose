package com.noop.ui.recovery

import androidx.compose.runtime.State
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.analytics.BreathPhase
import com.noop.analytics.BreathProtocolCatalog
import com.noop.analytics.BreathProtocolMode
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.today.computeRollingRmssdMs
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

/** Guided breathwork: a paced breath that fills on the inhale and empties on the exhale, over the live beat trace. */
@Composable
fun BreatheScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val lifecycleOwner = LocalLifecycleOwner.current
    val live by viewModel.live.collectAsStateWithLifecycle()
    val bpm by viewModel.bpm.collectAsStateWithLifecycle()

    val playableProtocols = remember {
        BreathProtocolCatalog.watchSubset.filter { it.mode == BreathProtocolMode.PLAYABLE && it.stages.isNotEmpty() }
            .ifEmpty { BreathProtocolCatalog.all.filter { it.stages.isNotEmpty() }.take(6) }
    }
    var selectedIdx by remember { mutableIntStateOf(0) }
    val protocol = playableProtocols[selectedIdx.coerceIn(0, playableProtocols.lastIndex)]

    var running by remember { mutableStateOf(false) }
    var resetNonce by remember { mutableIntStateOf(0) }
    var elapsedSec by remember { mutableLongStateOf(0L) }
    var activePhaseType by remember { mutableStateOf<BreathPhase?>(null) }
    var startBpm by remember { mutableStateOf<Int?>(null) }
    var startRmssdMs by remember { mutableStateOf<Double?>(null) }

    val scopeWindow = remember(live.rrRecent) { live.rrRecent.takeLast(24) }
    val rollingRmssd = remember(scopeWindow) { computeRollingRmssdMs(scopeWindow) }

    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.requestRealtimeHr()
            try {
                awaitCancellation()
            } finally {
                viewModel.releaseRealtimeHr()
            }
        }
    }

    val phaseAccent = when {
        !running -> tokens.contentSecondary
        activePhaseType == BreathPhase.INHALE -> tokens.signalSleep
        activePhaseType == BreathPhase.EXHALE -> tokens.signalRecoveryHigh
        else -> tokens.signalStrain
    }
    val currentBpm = bpm ?: live.heartRate

    LaunchedEffect(running, currentBpm, rollingRmssd) {
        if (running) {
            if (startBpm == null && currentBpm != null) startBpm = currentBpm
            if (startRmssdMs == null && rollingRmssd != null) startRmssdMs = rollingRmssd
        }
    }

    fun reset() {
        running = false
        resetNonce++
        elapsedSec = 0L
        activePhaseType = null
        startBpm = null
        startRmssdMs = null
    }

    // The pacer's clock: 100 ms steps while running and the page is started.
    var elapsedMs by remember(protocol, resetNonce) { mutableLongStateOf(0L) }
    LaunchedEffect(running, protocol, resetNonce, lifecycleOwner) {
        if (!running) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(100L)
                elapsedMs += 100L
            }
        }
    }
    val cycleMs = remember(protocol) { protocol.stages.sumOf { it.durationMs }.coerceAtLeast(1_000) }
    val cadence = remember(protocol) { protocol.stages.joinToString("-") { "${(it.durationMs / 1000.0).roundToInt()}" } }
    val inCycleMs = (elapsedMs % cycleMs).toInt()
    var acc = 0
    var activeStage = protocol.stages.first()
    var stageOffsetMs = 0
    for (stage in protocol.stages) {
        if (inCycleMs < acc + stage.durationMs) {
            activeStage = stage
            stageOffsetMs = inCycleMs - acc
            break
        }
        acc += stage.durationMs
    }
    val stageFraction = (stageOffsetMs.toFloat() / activeStage.durationMs.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    val remainingSec = ((activeStage.durationMs - stageOffsetMs + 999) / 1000).coerceAtLeast(1)
    val hasElapsed = elapsedMs > 0L
    LaunchedEffect(elapsedMs / 1000L) { elapsedSec = elapsedMs / 1000L }
    LaunchedEffect(running, activeStage.type) { activePhaseType = if (running) activeStage.type else null }
    // How full the lungs are: fills on the inhale, empties on the exhale, holds full in between.
    val fill = when {
        !running -> 0f
        activeStage.type == BreathPhase.INHALE -> stageFraction
        activeStage.type == BreathPhase.EXHALE -> 1f - stageFraction
        else -> 1f
    }
    val delta = remember(elapsedSec, startBpm, currentBpm, startRmssdMs, rollingRmssd) {
        formatBreatheBiofeedbackDelta(elapsedSec, startBpm, currentBpm, startRmssdMs, rollingRmssd)
    }

    GoosePageShell(
        title = "Guided breathwork", subtitle = protocol.title, onBack = onBack,
        major = {
            GooseMajorInstrument(
                kicker = protocol.subtitle,
                statusRight = currentBpm?.let { "HR $it bpm" },
                value = if (running) "$remainingSec" else cadence,
                unit = "s".takeIf { running },
                comparison = when {
                    !running -> "Ready"
                    activeStage.type == BreathPhase.INHALE -> "Inhale"
                    activeStage.type == BreathPhase.EXHALE -> "Exhale"
                    else -> "Hold"
                },
                contextLine = String.format(Locale.US, "%02d:%02d", elapsedSec / 60L, elapsedSec % 60L),
                tabs = {
                    GooseUnderlineTabs(
                        items = playableProtocols.indices.map { it to playableProtocols[it].title },
                        selected = selectedIdx,
                        onSelect = { selectedIdx = it; reset() },
                    )
                },
                plot = { plot ->
                    Column(plot, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                        GooseProportionTrack(shares = listOf(GooseProportionShare(fill, phaseAccent)))
                        if (scopeWindow.isEmpty()) {
                            GooseStatusStrip(
                                title = if (live.connected) "Awaiting live beats" else "Strap offline",
                                detail = if (live.connected) "Beat intervals stream while you breathe" else "The pacer runs without a live beat feed",
                                dotColor = if (live.connected) tokens.signalSleep else tokens.contentTertiary,
                            )
                        } else {
                            GooseLiveWaveform(samples = scopeWindow.map { it.toFloat() }, color = phaseAccent, capacity = 24)
                        }
                    }
                },
                source = protocol.edu,
            )
        },
    ) {
        item(key = "breathe_controls") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                GoosePrimaryButton(
                    text = if (running) "Pause" else if (hasElapsed) "Resume" else "Start",
                    icon = if (running) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    onClick = { running = !running },
                    modifier = Modifier.weight(1f),
                )
                GooseGhostButton(text = "Reset", icon = Icons.Rounded.Refresh, enabled = hasElapsed, onClick = { reset() }, modifier = Modifier.weight(1f))
            }
        }
        item(key = "breathe_biofeedback") {
            GooseSection(title = "Live beats", trailingDoor = rollingRmssd?.let { "HRV ${it.roundToInt()} ms" }, showBottomRule = false) {
                Text(protocol.edu, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                if (scopeWindow.isNotEmpty()) {
                    GooseKeyValueRow(key = "Last beats", value = scopeWindow.takeLast(6).joinToString(" · ") + " ms", delta = "${scopeWindow.size} beats")
                }
                if (delta != null) GooseKeyValueRow(key = "Start to now", value = delta, showRule = false)
            }
        }
    }
}

internal fun formatBreatheBiofeedbackDelta(
    elapsedSec: Long,
    startBpm: Int?,
    currentBpm: Int?,
    startRmssdMs: Double?,
    currentRmssdMs: Double?,
): String? {
    if (elapsedSec < 30L) return null
    val parts = ArrayList<String>(2)
    if (startBpm != null && currentBpm != null) {
        val diff = currentBpm - startBpm
        val sign = if (diff > 0) "+" else ""
        parts.add("HR $startBpm→$currentBpm bpm ($sign$diff)")
    }
    if (startRmssdMs != null && currentRmssdMs != null && startRmssdMs.isFinite() && currentRmssdMs.isFinite()) {
        val s = startRmssdMs.roundToInt()
        val c = currentRmssdMs.roundToInt()
        val diff = c - s
        val sign = if (diff > 0) "+" else ""
        parts.add("HRV $s→$c ms ($sign$diff)")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("  ·  ")
}

