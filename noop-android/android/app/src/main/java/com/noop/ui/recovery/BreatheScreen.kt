package com.noop.ui.recovery

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.analytics.BreathPhase
import com.noop.analytics.BreathProtocolCatalog
import com.noop.analytics.BreathProtocolMode
import com.noop.ui.AppViewModel
import com.noop.ui.BreathRead
import com.noop.ui.BreathePage
import com.noop.ui.BreathePageIntent
import com.noop.ui.VitalsScaffold
import com.noop.ui.presenter.BreatheSessionTimerState
import com.noop.ui.presenter.PhysiologyPresenter
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.rememberVitalsSource
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun BreatheScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    val source = rememberVitalsSource()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    val patterns = remember {
        BreathProtocolCatalog.pickerProtocols.filter { p ->
            p.mode == BreathProtocolMode.PLAYABLE && p.stages.isNotEmpty() && p.stages.all { it.durationMs > 0 }
        }
    }
    var selected by rememberSaveable(source) { mutableIntStateOf(0) }
    var minutes by rememberSaveable(source) { mutableIntStateOf(5) }
    var vibrate by rememberSaveable(source) {
        mutableStateOf(source.sample || !source.canRead || PhysiologyPresenter.breathHapticsEnabled(context))
    }
    var start by remember(source) { mutableStateOf<Long?>(null) }
    var elapsed by remember(source) { mutableLongStateOf(0L) }
    val pattern = patterns.getOrNull(selected) ?: run {
        VitalsScaffold("Breathing", onBack) {
            com.noop.ui.designsystem.CoreText("Breathing patterns are unavailable.", size = 16)
        }
        return
    }
    val running = start != null
    val live = liveHeartRead(viewModel, enabled = running)
    var initialBpm by remember(source, start) { mutableStateOf<Int?>(null) }
    var initialHrv by remember(source, start) { mutableStateOf<Double?>(null) }
    LaunchedEffect(start, live.bpm, live.hrvMs) {
        if (running && initialBpm == null) initialBpm = live.bpm
        if (running && initialHrv == null) initialHrv = live.hrvMs
    }
    val vibration by rememberUpdatedState(vibrate)
    LaunchedEffect(start, pattern, owner) {
        val origin = start ?: return@LaunchedEffect
        val timer = BreatheSessionTimerState().startOrResume(origin)
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var last = -1
            while (start == origin) {
                elapsed = timer.currentElapsedMs(SystemClock.elapsedRealtime())
                if (elapsed >= minutes * 60_000L) {
                    start = null
                    break
                }
                val phase = pattern.phaseAt(elapsed)
                if (last != phase.index && vibration) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                last = phase.index
                delay(100)
            }
        }
    }
    val phase = pattern.phaseAt(elapsed)
    val pacer = BreathRead(pattern.title, String.format(Locale.US, "%02d:%02d", elapsed / 60000, elapsed / 1000 % 60),
        running, if (running) phase.label else "Ready", if (running) phase.expansion else 0.5f, minutes, vibrate)
    val delta = formatBreatheBiofeedbackDelta(elapsed / 1000, initialBpm, live.bpm, initialHrv, live.hrvMs)
    VitalsScaffold("Breathing", onBack) {
        BreathePage(live.copy(pacer = pacer, note = delta ?: live.note)) { intent ->
            when (intent) {
                BreathePageIntent.Start -> if (start == null) {
                    elapsed = 0
                    start = SystemClock.elapsedRealtime()
                }
                BreathePageIntent.Stop -> start = null
                BreathePageIntent.Pattern -> if (start == null) {
                    selected = (selected + 1) % patterns.size
                    elapsed = 0
                }
                BreathePageIntent.Length -> if (start == null) {
                    minutes = when (minutes) { 1 -> 3; 3 -> 5; 5 -> 10; else -> 1 }
                    elapsed = 0
                }
                BreathePageIntent.Vibration -> {
                    vibrate = !vibrate
                    if (source.canUseHardware && !GooseSampleSandbox.isSampleActive(context)) {
                        PhysiologyPresenter.setBreathHapticsEnabled(context, vibrate)
                    }
                }
            }
        }
    }
}

private data class PacerPhase(val index: Int, val label: String, val expansion: Float)

private fun com.noop.analytics.BreathProtocol.phaseAt(elapsed: Long): PacerPhase {
    var offset = (elapsed % cycleDurationMs).toInt()
    var expansion = 0f
    for ((index, stage) in stages.withIndex()) {
        if (offset < stage.durationMs) {
            val fraction = offset.toFloat() / stage.durationMs
            val label = when (stage.type) {
                BreathPhase.INHALE -> { expansion = fraction; "Inhale" }
                BreathPhase.EXHALE -> { expansion = 1f - fraction; "Exhale" }
                BreathPhase.HOLD -> "Hold"
                BreathPhase.TEXT_ONLY -> stage.label ?: "Breathe"
            }
            return PacerPhase(index, "$label · ${(stage.durationMs - offset + 999) / 1000}s", expansion)
        }
        if (stage.type == BreathPhase.INHALE) expansion = 1f
        if (stage.type == BreathPhase.EXHALE) expansion = 0f
        offset -= stage.durationMs
    }
    return PacerPhase(0, "Ready", 0f)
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
