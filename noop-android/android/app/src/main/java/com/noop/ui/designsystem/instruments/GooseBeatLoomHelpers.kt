package com.noop.ui.designsystem.instruments

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 30s sleep-stage classification rendered on the synchronized BeatLoom stage ribbon. */
enum class BeatLoomStage(val displayName: String) {
    Awake("Awake"),
    Rem("REM"),
    Light("Light"),
    Deep("Deep"),
    Unknown("—"),
}

/** One contiguous sleep-stage segment across the BeatLoom time window (minutes). */
@Immutable
data class BeatLoomStageSegment(
    val startMinute: Float,
    val endMinute: Float,
    val stage: BeatLoomStage,
    val label: String = stage.displayName,
)

/** One R-R interval sample (minutes within window, milliseconds). `isGapAfter` forces an honest break. */
@Immutable
data class BeatLoomSample(
    val minute: Float,
    val rrMs: Float?,
    val isGapAfter: Boolean = false,
)

/** Synchronized secondary comparison lane (e.g. Yesterday `Compare sync` dual-waveform trace). */
@Immutable
data class BeatLoomComparisonLaneSpec(
    val label: String,
    val color: Color,
    val samples: List<BeatLoomSample>,
    val readout: String? = null,
    val subtitle: String? = null,
    val showSyncGlow: Boolean = true,
    val gapRangesMinutes: List<ClosedFloatingPointRange<Float>> = emptyList(),
)

/** Pure immutable spec for Core-21 Instrument 4B — **GooseBeatLoomPlot**. */
@Immutable
data class BeatLoomSpec(
    val id: String,
    val spoken: String,
    val windowMinutes: Float = 60f,
    val samples: List<BeatLoomSample>,
    val gapRangesMinutes: List<ClosedFloatingPointRange<Float>> = emptyList(),
    val gapLabels: List<Pair<ClosedFloatingPointRange<Float>, String>> = emptyList(),
    val stages: List<BeatLoomStageSegment> = emptyList(),
    val playheadMinute: Float? = null,
    val playheadLabel: String? = null,
    val comparisonLane: BeatLoomComparisonLaneSpec? = null,
    val minMs: Float = 700f,
    val maxMs: Float = 1400f,
    val yTicks: List<Int> = listOf(800, 1050, 1300),
    val axisLabels: List<Pair<Float, String>> = emptyList(),
    val height: Dp = 216.dp,
    val fullBleed: Boolean = false,
)

internal const val BEAT_LOOM_GAP_THRESHOLD_MIN: Float = 2.5f / 60f

/**
 * Computes honest gap breaks across [samples] and [explicitGaps].
 * Any delta exceeding `2.5s` (`BEAT_LOOM_GAP_THRESHOLD_MIN`) or explicit gap flag is NEVER bridged.
 */
internal fun computeBeatLoomGaps(
    samples: List<BeatLoomSample>,
    explicitGaps: List<ClosedFloatingPointRange<Float>>,
    maxSampleGapMinutes: Float = 1.25f,
): List<ClosedFloatingPointRange<Float>> {
    val raw = mutableListOf<ClosedFloatingPointRange<Float>>()
    explicitGaps.forEach { if (it.endInclusive - it.start > BEAT_LOOM_GAP_THRESHOLD_MIN) raw.add(it) }
    val sorted = samples.sortedBy { it.minute }
    for (i in 0 until sorted.lastIndex) {
        val a = sorted[i]
        val b = sorted[i + 1]
        val dt = b.minute - a.minute
        if (a.isGapAfter || a.rrMs == null || b.rrMs == null || dt > maxSampleGapMinutes) {
            if (dt > BEAT_LOOM_GAP_THRESHOLD_MIN) raw.add(a.minute..b.minute)
        }
    }
    if (raw.isEmpty()) return emptyList()
    val merged = mutableListOf<ClosedFloatingPointRange<Float>>()
    raw.sortedBy { it.start }.forEach { gap ->
        val prev = merged.lastOrNull()
        if (prev != null && gap.start <= prev.endInclusive) {
            merged[merged.lastIndex] = prev.start..maxOf(prev.endInclusive, gap.endInclusive)
        } else merged.add(gap)
    }
    return merged
}

/** Splits R-R samples into contiguous draw segments broken strictly across every gap range. */
internal fun breakBeatLoomSegments(
    samples: List<BeatLoomSample>,
    gaps: List<ClosedFloatingPointRange<Float>>,
): List<List<BeatLoomSample>> {
    val segments = mutableListOf<List<BeatLoomSample>>()
    var current = mutableListOf<BeatLoomSample>()
    val sorted = samples.sortedBy { it.minute }
    for (s in sorted) {
        val inGap = gaps.any { s.minute > it.start && s.minute < it.endInclusive }
        val prev = current.lastOrNull()
        val crossesGap = prev != null && gaps.any { it.start >= prev.minute && it.endInclusive <= s.minute }
        if (s.rrMs == null || !s.rrMs.isFinite() || inGap) {
            if (current.isNotEmpty()) { segments.add(current); current = mutableListOf() }
            continue
        }
        if (crossesGap || prev?.isGapAfter == true) {
            if (current.isNotEmpty()) { segments.add(current); current = mutableListOf() }
        }
        current.add(s)
    }
    if (current.isNotEmpty()) segments.add(current)
    return segments
}
