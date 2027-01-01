package com.noop.ui.designsystem

import kotlin.math.hypot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

// One curve geometry for every PK plot (the AGSL field mirrors the same maths in GOOSE_FIELD_AGSL): uniform
// Catmull-Rom through the samples, distance to the curve measured perpendicular to it, and a visual-only ease on
// an instantaneous onset. Stored PK samples and every printed number stay untouched.

/** Uniform Catmull-Rom value between [p1] (`t = 0`) and [p2] (`t = 1`). */
fun catmullRom(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
    val t2 = t * t
    val t3 = t2 * t
    return 0.5f * (2f * p1 + (-p0 + p2) * t + (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 + (-p0 + 3f * p1 - 3f * p2 + p3) * t3)
}

/** d/dt of [catmullRom]: the curve's slope per sample step. */
fun catmullRomSlope(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float =
    0.5f * ((-p0 + p2) + 2f * (2f * p0 - 5f * p1 + 4f * p2 - p3) * t + 3f * (-p0 + 3f * p1 - 3f * p2 + p3) * t * t)

/**
 * Distance from a pixel to a curve, given the pixel's vertical offset from the curve and the curve's slope there
 * (px per px). Measuring only vertically thins a line wherever it climbs or falls steeply; this keeps its width.
 */
fun perpendicularCurveDistance(verticalOffsetPx: Float, slope: Float): Float =
    abs(verticalOffsetPx) / hypot(1f, slope)

/**
 * Appends a smooth Catmull-Rom curve through [points] to this path, which must already stand on `points[0]`.
 * Control points are kept inside [bounds], so the curve never overshoots below zero or past its lane.
 */
fun Path.smoothThrough(points: List<Offset>, bounds: Rect) {
    if (points.size < 2) return
    val last = points.lastIndex
    for (i in 0 until last) {
        val p0 = points[(i - 1).coerceAtLeast(0)]
        val p1 = points[i]
        val p2 = points[i + 1]
        val p3 = points[(i + 2).coerceAtMost(last)]
        cubicTo(
            (p1.x + (p2.x - p0.x) / 6f).coerceIn(bounds.left, bounds.right),
            (p1.y + (p2.y - p0.y) / 6f).coerceIn(bounds.top, bounds.bottom),
            (p2.x - (p3.x - p1.x) / 6f).coerceIn(bounds.left, bounds.right),
            (p2.y - (p3.y - p1.y) / 6f).coerceIn(bounds.top, bounds.bottom),
            p2.x,
            p2.y,
        )
    }
}

/** An open smooth curve through [points]. */
fun smoothCurvePath(points: List<Offset>, bounds: Rect): Path = Path().apply {
    if (points.isEmpty()) return@apply
    moveTo(points[0].x, points[0].y)
    smoothThrough(points, bounds)
}

/** How long a drawn onset takes to rise when the model jumps from nothing to a level in one sample. */
const val PK_VISUAL_ONSET_EASE_SEC = 15L * 60L

/**
 * Display copy of [values] with every instantaneous onset (a sample at ~0 followed by one at a large share of the
 * curve's peak that is already its local top) eased in over [easeSec], so the plot rises instead of snapping up a
 * right-angle step. Only drawn shapes use it: the stored curve, its peak and every printed value keep reading [values].
 */
fun easeVisualOnsets(values: DoubleArray, stepSec: Long, easeSec: Long = PK_VISUAL_ONSET_EASE_SEC): DoubleArray {
    val out = values.copyOf()
    val peak = values.maxOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return out
    val window = (easeSec.toDouble() / stepSec.coerceAtLeast(1L)).roundToInt().coerceAtLeast(1)
    for (i in 1 until values.size) {
        val before = values[i - 1]
        val after = values[i]
        // Instantaneous: from ~nothing to a large share of the peak in one sample, already at its local top (a
        // first-order absorption curve is still climbing at the next sample and is drawn exactly as modelled).
        val climbing = i + 1 < values.size && values[i + 1] > after
        if (before > peak * 0.02 || after - before < peak * 0.20 || climbing) continue
        for (k in 0 until window) {
            val idx = i + k
            if (idx >= out.size) break
            val s = (k + 1).toDouble() / (window + 1)
            out[idx] = values[idx] * s * s * (3.0 - 2.0 * s)
        }
    }
    return out
}
