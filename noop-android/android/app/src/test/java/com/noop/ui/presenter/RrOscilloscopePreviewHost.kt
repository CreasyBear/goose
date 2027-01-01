package com.noop.ui.presenter

import android.annotation.SuppressLint
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.noop.analytics.spacetime.MicroNightTrace
import com.noop.analytics.spacetime.RrTrace
import com.noop.analytics.spacetime.computeRrAutonomicFacts
import com.noop.ui.designsystem.GoosePlaybackOutputStore
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.RrPlayback
import com.noop.ui.designsystem.RrPlaybackOutput
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.buildRrIntervalsModel
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rrProvenanceLine
import com.noop.ui.designsystem.rrTruncationNotice
import com.noop.ui.designsystem.rrYDomain
import com.noop.ui.twin.GoosePiezoSynth
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Test harness: the R-R screen ([com.noop.ui.instruments.RrOscilloscopeScreen]) over an explicit [RrPaginatedRead], with no
 * DB I/O. It lived in production as `RrOscilloscopePreviewHost` but nothing in the app mounted it, so it moved here
 * unchanged for the tests that drive the real screen through it.
 */

// Lint cannot resolve app types from unit-test sources, so it reads these remembers and their keys as Unit (false positives).
@SuppressLint("RememberReturnType", "OpaqueUnitKey")
@Composable
internal fun RrOscilloscopePreviewHost(
    result: RrPaginatedRead,
    sourceLabel: String,
    zone: ZoneId,
    compare: MicroNightTrace? = null,
    scoredDays: Int = 0,
    isSample: Boolean = false,
    initialOutput: RrPlaybackOutput? = null,
    onStepHour: ((Int) -> Unit)? = null,
    onPlayOutputBeat: ((isPrimary: Boolean, soundEnabled: Boolean, hapticsEnabled: Boolean) -> Unit)? = null,
    onClose: () -> Unit = {},
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val dates = rememberGooseDateFormats()
    val day = remember(result.fromEpochSec, zone) {
        Instant.ofEpochSecond(result.fromEpochSec).atZone(zone).toLocalDate()
    }
    val intervalsModel = remember(result, sourceLabel, scoredDays) {
        buildRrIntervalsModel(
            result = result,
            title = formatSpacetimeClockHm(result.fromEpochSec, zone),
            sourceLabel = sourceLabel,
            scoredDays = scoredDays,
        )
    }
    var compareEnabled by remember(result.fromEpochSec, compare) { mutableStateOf(false) }
    var playbackOutput by remember(isSample, initialOutput) {
        mutableStateOf(initialOutput ?: GoosePlaybackOutputStore.load(context, isSample))
    }
    var isPlaying by remember { mutableStateOf(false) }
    var pulseActive by remember { mutableStateOf(false) }
    var scrubOffsetSec by remember(result.fromEpochSec) { mutableStateOf<Double?>(null) }
    val currentOutput by rememberUpdatedState(playbackOutput)

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        isPlaying = false
        pulseActive = false
        GoosePiezoSynth.stopAll()
    }

    LaunchedEffect(isPlaying, result.fromEpochSec, compare) {
        if (!isPlaying) return@LaunchedEffect
        val startOffset = scrubOffsetSec ?: 0.0
        var pulseResetJob: Job? = null
        try {
            runUnifiedRrPlayback(
                primaryBeats = intervalsModel.trace.beats,
                compareBeats = compare?.beats,
                startOffsetSec = startOffset,
                isCompareEnabled = { compareEnabled },
                isPlaying = { isPlaying },
            ) { isPrimary, _ ->
                if (isPrimary) {
                    pulseResetJob?.cancel()
                    pulseActive = true
                    pulseResetJob = launch {
                        delay(RrPlayback.PULSE_LIT_MS)
                        pulseActive = false
                    }
                }
                val out = currentOutput
                if (out.hapticsEnabled) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (onPlayOutputBeat != null) {
                    onPlayOutputBeat(isPrimary, out.soundEnabled, out.hapticsEnabled)
                } else {
                    GoosePiezoSynth.playPhaseBeat(context, isPrimary, out.soundEnabled, out.hapticsEnabled)
                }
            }
        } finally {
            pulseResetJob?.cancel()
            isPlaying = false
            pulseActive = false
            GoosePiezoSynth.stopAll()
        }
    }

    val activeCompare = compare?.takeIf { compareEnabled }
    val facts = remember(intervalsModel, activeCompare) { computeRrAutonomicFacts(intervalsModel.trace, activeCompare) }
    val provenanceLine = remember(intervalsModel, facts) { rrProvenanceLine(intervalsModel.provenance, facts.rawBeatCount, facts.gapCount) }
    val truncationNotice = remember(intervalsModel, facts) {
        val lastClock = intervalsModel.trace.beats.lastOrNull()?.let {
            formatSpacetimeClockHm(intervalsModel.trace.windowStartSec + it.offsetSec.toLong(), zone)
        }
        rrTruncationNotice(intervalsModel.provenance, facts.rawBeatCount, lastClock)
    }
    val (rrPlot, stagePlot) = remember(intervalsModel, activeCompare) {
        val trace = intervalsModel.trace
        val startMs = trace.windowStartEpochSecMs()
        val endMs = trace.windowEndEpochSecMs()
        val domain = startMs..endMs
        val segs = RrTrace.segments(trace.beats, trace.windowDurationSec)
        val cmpSegs = activeCompare?.let { RrTrace.segments(it.beats, it.windowDurationSec) }.orEmpty()
        val yDom = rrYDomain(segs + cmpSegs)
        val numBeats = String.format(java.util.Locale.US, "%,d", trace.beats.size)
        val runWord = if (segs.size == 1) "run" else "runs"
        val rPlot = PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = domain,
            lanes = listOf(PlotSpec.Lane("primary_rr", Signal.Recovery, segs.flatMap { s ->
                (0 until s.pointCount).map { i ->
                    PlotSpec.Sample(startMs + (s.xFractions[i].toDouble() * trace.windowDurationSec * 1000.0).roundToLong(), s.meanMs[i].toDouble())
                }
            })),
            spoken = "R-R beat intervals over one hour, $numBeats beats in ${segs.size} $runWord",
            id = "rr_oscilloscope",
            values = yDom.start.toDouble()..yDom.endInclusive.toDouble(),
            height = 248.dp,
            axisFormat = PlotSpec.AxisFormat.MinutesSeconds,
        )
        rPlot to null
    }
    val uiModel = RrOscilloscopeUiModel(
        isLoading = false,
        selectedDate = day,
        hourOffset = 0,
        windowStartEpochSec = result.fromEpochSec,
        zone = zone,
        windowClockLabel = "${formatSpacetimeClockHm(result.fromEpochSec, zone)} – ${formatSpacetimeClockHm(result.toEpochSec, zone)}",
        intervalsModel = intervalsModel,
        compareTrace = compare,
        compareEnabled = compareEnabled,
        facts = facts,
        provenanceLine = provenanceLine,
        truncationNotice = truncationNotice,
        rrPlot = rrPlot,
        stagePlot = stagePlot,
        isPlaying = isPlaying,
        pulseActive = pulseActive,
        playbackOutput = playbackOutput,
    )
    com.noop.ui.instruments.RrOscilloscopeScreen(model = uiModel, onEvent = { ev ->
        when (ev) {
            RrOscilloscopeEvent.Back -> {
                isPlaying = false
                GoosePiezoSynth.stopAll()
                onClose()
            }
            RrOscilloscopeEvent.OpenSleepNight -> Unit
            RrOscilloscopeEvent.StopPlayback -> {
                isPlaying = false
                GoosePiezoSynth.stopAll()
            }
            is RrOscilloscopeEvent.StepHour -> {
                isPlaying = false
                compareEnabled = false
                GoosePiezoSynth.stopAll()
                onStepHour?.invoke(ev.delta)
            }
            RrOscilloscopeEvent.ToggleCompare -> if (compare != null) compareEnabled = !compareEnabled
            RrOscilloscopeEvent.CyclePlaybackOutput -> {
                val next = playbackOutput.next()
                playbackOutput = next
                GoosePlaybackOutputStore.save(context, next, isSample)
            }
            RrOscilloscopeEvent.TogglePlayPause -> {
                if (isPlaying) {
                    isPlaying = false
                    GoosePiezoSynth.stopAll()
                } else {
                    isPlaying = true
                }
            }
            is RrOscilloscopeEvent.SetScrubOffset -> {
                scrubOffsetSec = ev.offsetSec
            }
        }
    })
}

private fun MicroNightTrace.windowStartEpochSecMs(): Long = windowStartSec * 1000L
private fun MicroNightTrace.windowEndEpochSecMs(): Long =
    windowStartSec * 1000L + (windowDurationSec * 1000.0).roundToLong()
