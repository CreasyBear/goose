package com.noop.ui.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.awaitCancellation

internal fun computeRollingRmssdMs(rrIntervalsMs: List<Int>): Double? {
    if (rrIntervalsMs.size < 2) return null
    var sumSq = 0.0
    var count = 0
    for (i in 1 until rrIntervalsMs.size) {
        val diff = (rrIntervalsMs[i] - rrIntervalsMs[i - 1]).toDouble()
        sumSq += diff * diff
        count++
    }
    return if (count > 0) sqrt(sumSq / count.toDouble()) else null
}

@Composable
fun GooseLiveHrStressScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenStress: () -> Unit,
    onOpenBreathe: () -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val live by viewModel.live.collectAsStateWithLifecycle()
    val bpm by viewModel.bpm.collectAsStateWithLifecycle()
    val connected = live.connected
    val linkState = live.linkState

    val lifecycleOwner = LocalLifecycleOwner.current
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

    val currentBpm = bpm ?: live.heartRate
    val latestRrMs = live.rrRecent.lastOrNull()
    val scopeWindow = remember(live.rrRecent) { live.rrRecent.takeLast(24) }
    val recentStrip = remember(scopeWindow) { scopeWindow.takeLast(6) }
    val rollingRmssd = remember(scopeWindow) { computeRollingRmssdMs(scopeWindow) }
    val nowSec = System.currentTimeMillis() / 1000L
    val syncSubtitle = if (connected) "Connected · $linkState" else GooseSourceLabel.formatSyncRecency(strapChrome.syncAtForStatus, nowSec, null)
    val streamCellValue = when {
        live.streamingLiveHR -> "Live"
        live.connected && currentBpm != null -> "Active"
        live.connected -> "Idle"
        else -> "Paused"
    }

    GoosePageShell(
        title = "Live HR & Stress",
        subtitle = syncSubtitle,
        onBack = onBack,
        major = {
            GooseMajorInstrument(
                kicker = "Real-time heart rate",
                value = currentBpm?.toString() ?: "—",
                unit = if (currentBpm != null) "bpm" else null,
                comparison = rollingRmssd?.let { "RMSSD ${it.roundToInt()} ms" },
                statusRight = streamCellValue,
                plot = { plotModifier ->
                    if (scopeWindow.isEmpty()) {
                        GooseStatusStrip(
                            title = if (connected) "Awaiting live R-R beats" else "Strap not streaming",
                            detail = if (connected) "No beat intervals received on this link yet" else "Connect your strap to stream live beats",
                            actionLabel = if (!connected) "Strap" else null,
                            onAction = if (!connected) onOpenStrapHub else null,
                            modifier = plotModifier,
                        )
                    } else {
                        LiveRrOscilloscopeFrame(
                            samplesMs = scopeWindow,
                            traceColor = if (live.streamingLiveHR) tokens.signalRecoveryHigh else tokens.signalStrain,
                            modifier = plotModifier,
                        )
                    }
                },
                readout = if (recentStrip.isNotEmpty()) {
                    {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = recentStrip.joinToString(" · ") { "$it" } + " ms",
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(GooseSpacing.S8))
                            Text(
                                text = "${scopeWindow.size} beats",
                                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                            )
                        }
                    }
                } else null,
            )
        },
    ) {
        item(key = "live_stats", contentType = "stats") {
            GooseStatStrip(
                cells = listOf(
                    GooseStatCell("BPM", currentBpm?.toString() ?: "—"),
                    GooseStatCell("R-R ms", latestRrMs?.toString() ?: "—"),
                    GooseStatCell("Stream", streamCellValue),
                ),
            )
        }
        item(key = "stress_tools_section", contentType = "tools") {
            GooseSection(title = "Stress & recovery tools") {
                GooseRecordRow(
                    title = "${GooseGlossary.DAYTIME_STRESS} Monitor",
                    subtitle = "Continuous HR + HRV stress curve across your day",
                    onClick = onOpenStress,
                )
                GooseHairlineDivider()
                GooseRecordRow(
                    title = "Guided Breathwork",
                    subtitle = "Relax 4-6, Coherence 5.5, Box 4-4-4-4 & deep exhale",
                    onClick = onOpenBreathe,
                )
                if (!connected) {
                    GooseHairlineDivider()
                    GooseRecordRow(
                        title = "Open Strap Hub",
                        subtitle = "Connect, inspect Bluetooth state, or trigger sync",
                        onClick = onOpenStrapHub,
                    )
                }
                Spacer(Modifier.height(GooseSpacing.S4))
            }
        }
    }
}

@Composable
internal fun LiveRrOscilloscopeFrame(
    samplesMs: List<Int>,
    traceColor: Color,
    modifier: Modifier = Modifier,
) {
    val lo = remember(samplesMs) { ((samplesMs.minOrNull() ?: 600) - 40).coerceAtLeast(300).toFloat() }
    val hi = remember(samplesMs) { ((samplesMs.maxOrNull() ?: 1000) + 40).coerceAtLeast(lo.toInt() + 120).toFloat() }
    GooseLiveWaveform(
        samples = remember(samplesMs) { samplesMs.map { it.toFloat() } },
        color = traceColor,
        capacity = 24,
        range = lo..hi,
        modifier = modifier,
    )
}
