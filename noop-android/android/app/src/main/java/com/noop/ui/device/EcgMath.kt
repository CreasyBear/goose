package com.noop.ui.device

import java.util.Locale
import com.noop.mgcore.BeatInterval
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private const val ECG_SCRUB_AXIS_RATIO = 1.25f
private const val ECG_SCRUB_SLOP_FACTOR = 0.5f
private const val ECG_SUCCESSIVE_DELTA_RR_RATIO = 0.20

internal fun Double.ecgNumber(decimals: Int = 1) = EcgNumbers.format(this, decimals)

/** A fixed-decimal number in the root locale, shared with the pages outside this package that print ECG figures. */
internal object EcgNumbers {
    fun format(value: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", value)
}

internal fun ecgInstantaneousBpm(rrMs: Double?): Int? {
    if (rrMs == null || !rrMs.isFinite() || rrMs <= 0.0) return null
    return (60_000.0 / rrMs).roundToInt()
}

internal data class EcgViewportWindow(
    val windowSize: Int,
    val maxWindowStart: Int,
    val clampedStart: Int,
    val clampedSelected: Int,
)

internal fun ecgViewportWindow(
    sampleCount: Int,
    hz: Int,
    windowSeconds: Int,
    requestedStart: Int,
    requestedSelected: Int,
): EcgViewportWindow {
    val safeCount = sampleCount.coerceAtLeast(0)
    val safeHz = hz.coerceAtLeast(1)
    val safeSec = windowSeconds.coerceAtLeast(1)
    val windowSize = (safeHz * safeSec).coerceAtMost(safeCount)
    val maxStart = (safeCount - windowSize).coerceAtLeast(0)
    val start = requestedStart.coerceIn(0, maxStart)
    val selected = if (safeCount <= 0) 0 else requestedSelected.coerceIn(0, safeCount - 1)
    return EcgViewportWindow(
        windowSize = windowSize,
        maxWindowStart = maxStart,
        clampedStart = start,
        clampedSelected = selected,
    )
}

internal fun ecgWindowStartFromFraction(
    fraction: Float,
    sampleCount: Int,
    windowSize: Int,
): Int {
    if (!fraction.isFinite() || sampleCount <= windowSize || windowSize <= 0) return 0
    val maxStart = sampleCount - windowSize
    return (fraction.coerceIn(0f, 1f) * maxStart).roundToInt().coerceIn(0, maxStart)
}

internal fun ecgWindowStartCenteredAtFraction(
    fraction: Float,
    sampleCount: Int,
    windowSize: Int,
    isRtl: Boolean = false,
): Int {
    if (!fraction.isFinite() || sampleCount <= windowSize || windowSize <= 0) return 0
    val clamped = fraction.coerceIn(0f, 1f)
    val logicalFrac = if (isRtl) 1f - clamped else clamped
    val centerSample = logicalFrac * sampleCount.toFloat()
    val rawStart = (centerSample - windowSize * 0.5f).roundToInt()
    return rawStart.coerceIn(0, sampleCount - windowSize)
}

internal data class EcgTachogramBeat(
    val xFraction: Float,
    val yFraction: Float,
    val endMs: Double,
    val rrMs: Double,
    val deltaRrStepOver20Pct: Boolean,
    val connectedToPrevious: Boolean,
)

internal data class EcgDropoutSpan(
    val startFraction: Float,
    val endFraction: Float,
)

internal data class EcgTachogramModel(
    val beats: List<EcgTachogramBeat>,
    val dropouts: List<EcgDropoutSpan>,
    val minRrMs: Double,
    val maxRrMs: Double,
    val stepOver20Count: Int,
)

/**
 * Pure R-R beat-interval tachogram normalization over the full ECG strip (`0..30s`).
 * - Normalizes beat positions across `totalDurationMs = samples.size * 1000.0 / hz`.
 * - Extracts contiguous `null` dropout runs in [samples] for gap shading.
 * - Flags `>20%` successive `ΔRR` purely descriptively on adjacent beats (never clinical classification).
 */
internal fun buildEcgTachogramModel(
    intervals: List<BeatInterval>,
    samples: List<Int?>,
    hz: Int,
): EcgTachogramModel {
    val safeHz = hz.coerceAtLeast(1)
    val totalSamples = samples.size.coerceAtLeast(1)
    val totalDurationMs = (totalSamples.toDouble() * 1000.0) / safeHz.toDouble()

    // Extract contiguous dropout spans from raw sample nulls
    val dropouts = ArrayList<EcgDropoutSpan>()
    var runStart = -1
    for (i in samples.indices) {
        if (samples[i] == null) {
            if (runStart < 0) runStart = i
        } else if (runStart >= 0) {
            dropouts.add(
                EcgDropoutSpan(
                    startFraction = (runStart.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f),
                    endFraction = (i.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f),
                ),
            )
            runStart = -1
        }
    }
    if (runStart >= 0) {
        dropouts.add(
            EcgDropoutSpan(
                startFraction = (runStart.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f),
                endFraction = 1f,
            ),
        )
    }

    val validIntervals = intervals
        .filter { it.endMs.isFinite() && it.ms.isFinite() && it.endMs >= 0.0 && it.ms > 0.0 }
        .sortedBy { it.endMs }
    if (validIntervals.isEmpty()) {
        return EcgTachogramModel(
            beats = emptyList(),
            dropouts = dropouts,
            minRrMs = 400.0,
            maxRrMs = 1200.0,
            stepOver20Count = 0,
        )
    }

    val rawMin = validIntervals.minOf { it.ms }
    val rawMax = validIntervals.maxOf { it.ms }
    val minRr = max(250.0, rawMin - 50.0)
    val maxRr = max(minRr + 200.0, rawMax + 50.0)
    val span = (maxRr - minRr).coerceAtLeast(1.0)

    var stepCount = 0
    val beats = ArrayList<EcgTachogramBeat>(validIntervals.size)
    for (i in validIntervals.indices) {
        val cur = validIntervals[i]
        val prev = if (i > 0) validIntervals[i - 1] else null
        val curStartMs = cur.endMs - cur.ms
        val isAdjacent = prev != null && abs(curStartMs - prev.endMs) <= 25.0
        val stepOver20 = isAdjacent && prev != null && prev.ms > 0.0 &&
            (abs(cur.ms - prev.ms) / prev.ms) > ECG_SUCCESSIVE_DELTA_RR_RATIO
        if (stepOver20) stepCount++
        val xFrac = (cur.endMs / totalDurationMs).toFloat().coerceIn(0f, 1f)
        val yFrac = ((cur.ms - minRr) / span).toFloat().coerceIn(0f, 1f)
        beats.add(
            EcgTachogramBeat(
                xFraction = xFrac,
                yFraction = yFrac,
                endMs = cur.endMs,
                rrMs = cur.ms,
                deltaRrStepOver20Pct = stepOver20,
                connectedToPrevious = isAdjacent,
            ),
        )
    }

    return EcgTachogramModel(
        beats = beats,
        dropouts = dropouts,
        minRrMs = minRr,
        maxRrMs = maxRr,
        stepOver20Count = stepCount,
    )
}

internal fun computeTimelineWindowSpanPx(
    startFrac: Float,
    endFrac: Float,
    trackWidthPx: Float,
    isRtl: Boolean,
): Pair<Float, Float> {
    if (!trackWidthPx.isFinite() || trackWidthPx <= 0f) return 0f to 0f
    val safeStart = if (startFrac.isFinite()) startFrac.coerceIn(0f, 1f) else 0f
    val safeEnd = if (endFrac.isFinite()) endFrac.coerceIn(0f, 1f) else 0f
    val lo = minOf(safeStart, safeEnd)
    val hi = maxOf(safeStart, safeEnd)
    return if (!isRtl) {
        (lo * trackWidthPx).coerceIn(0f, trackWidthPx) to (hi * trackWidthPx).coerceIn(0f, trackWidthPx)
    } else {
        ((1f - hi) * trackWidthPx).coerceIn(0f, trackWidthPx) to ((1f - lo) * trackWidthPx).coerceIn(0f, trackWidthPx)
    }
}

internal fun ecgVisiblePeakFractions(
    peaksMs: List<Double>,
    windowStartSample: Int,
    windowSizeSamples: Int,
    hz: Int,
): List<Float> {
    if (peaksMs.isEmpty() || hz <= 0 || windowSizeSamples <= 1) return emptyList()
    val startMs = windowStartSample * 1000.0 / hz
    val spanMs = (windowSizeSamples - 1) * 1000.0 / hz
    if (spanMs <= 0.0) return emptyList()
    val endMs = startMs + spanMs
    val out = ArrayList<Float>()
    for (p in peaksMs) {
        if (p.isFinite() && p >= startMs && p <= endMs) {
            out.add(((p - startMs) / spanMs).toFloat().coerceIn(0f, 1f))
        }
    }
    return out
}

internal data class EcgSampleRun(
    val startSample: Int,
    val endSample: Int,
)

internal fun computeEcgAmplitudeBounds(samples: List<Int?>): Pair<Int, Int> {
    var minV = Int.MAX_VALUE
    var maxV = Int.MIN_VALUE
    var found = false
    for (i in samples.indices) {
        val v = samples[i] ?: continue
        if (v < minV) minV = v
        if (v > maxV) maxV = v
        found = true
    }
    return if (found) minV to maxV else 0 to 1
}

internal fun mapEcgSampleYFraction(sample: Int, bounds: Pair<Int, Int>): Float {
    val lo = bounds.first.toFloat()
    val span = (bounds.second.toFloat() - lo).coerceAtLeast(1f)
    return 0.94f - 0.88f * ((sample.toFloat() - lo) / span)
}

internal fun partitionEcgSampleRuns(
    samples: List<Int?>,
    maxChunkSamples: Int = 400,
): Pair<List<EcgSampleRun>, List<Int>> {
    if (samples.isEmpty()) return emptyList<EcgSampleRun>() to emptyList()
    val chunkCap = maxChunkSamples.coerceAtLeast(2)
    val runs = ArrayList<EcgSampleRun>()
    val isolatedIndices = ArrayList<Int>()
    var runStart = -1
    var runCount = 0

    fun flushRun(lastIdx: Int) {
        if (runStart >= 0 && runCount >= 2) {
            var segStart = runStart
            while (segStart < lastIdx) {
                val segEnd = minOf(lastIdx, segStart + chunkCap - 1)
                if (segEnd > segStart) {
                    runs.add(EcgSampleRun(segStart, segEnd))
                }
                segStart = segEnd
            }
        }
        runStart = -1
        runCount = 0
    }

    for (i in samples.indices) {
        val v = samples[i]
        if (v == null) {
            flushRun(i - 1)
        } else {
            if (runStart < 0) {
                runStart = i
                runCount = 1
            } else {
                runCount++
            }
            val prevNull = i == 0 || samples[i - 1] == null
            val nextNull = i == samples.lastIndex || samples[i + 1] == null
            if (prevNull && nextNull) isolatedIndices.add(i)
        }
    }
    flushRun(samples.lastIndex)
    return runs to isolatedIndices
}
