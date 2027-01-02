package com.noop.ui.device

import java.util.Locale
import com.noop.mgcore.BeatInterval
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private const val ECG_SUCCESSIVE_DELTA_RR_RATIO = 0.20

internal fun Double.ecgNumber(decimals: Int = 1) = EcgNumbers.format(this, decimals)

/** A fixed-decimal number in the root locale, shared with the pages outside this package that print ECG figures. */
internal object EcgNumbers {
    fun format(value: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", value)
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
