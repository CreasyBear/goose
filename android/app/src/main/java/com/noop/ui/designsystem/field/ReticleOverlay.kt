package com.noop.ui.designsystem.field

import com.noop.domain.GooseSessionClocks

import com.noop.ui.designsystem.rememberGooseDateFormats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseLevelFormat
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.levelReadout
import com.noop.ui.designsystem.performGooseClockTick
import com.noop.ui.designsystem.performGooseGestureEnd
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal const val RETICLE_SNAP_WINDOW_SEC: Long = 720L
private const val RETICLE_LARGE_FONT_SCALE = 1.3f
private const val RETICLE_STAGGER_MS = 30f
private const val RETICLE_LABEL_FADE_MS = 90f
private const val RETICLE_BLOOM_TOTAL_MS = 180

@Composable
fun ReticleOverlay(
    focus: State<FieldFocusState>,
    series: PkFieldSeries,
    nowFraction: Float,
    bedtimeFraction: Float,
    modifier: Modifier = Modifier,
    onFocusChange: ((FieldFocusState) -> Unit)? = null,
    onFoveationChange: ((Float) -> Unit)? = null,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val tokens = GooseTheme.tokens
    val highContrast = LocalGooseHighContrast.current
    val reducedMotion = LocalGooseReducedMotion.current
    val dates = rememberGooseDateFormats()
    val zone = GooseSessionClocks.current().zone
    val textMeasurer = rememberTextMeasurer()
    val scope = rememberCoroutineScope()

    val currentSeries by rememberUpdatedState(series)
    val currentOnFocusChange by rememberUpdatedState(onFocusChange)
    val currentOnFoveationChange by rememberUpdatedState(onFoveationChange)
    val currentHighContrast by rememberUpdatedState(highContrast)
    val currentReducedMotion by rememberUpdatedState(reducedMotion)

    val lockAnim = remember { Animatable(0f) }
    val foveationAnim = remember { Animatable(1f) }
    val splitGapAnim = remember { Animatable(1f) }
    val bloomAnim = remember { Animatable(0f) }

    var lockJob by remember { mutableStateOf<Job?>(null) }
    var foveationJob by remember { mutableStateOf<Job?>(null) }

    val focusVal = focus.value
    val isSnapped = focusVal.active && focusVal.snappedMilestone != null

    LaunchedEffect(isSnapped, reducedMotion) {
        val target = if (isSnapped) 0f else 1f
        splitGapAnim.animateTo(
            targetValue = target,
            animationSpec = GooseMotion.specOrSnap(reducedMotion, GooseMotion.lock),
        )
    }

    LaunchedEffect(focusVal.active, reducedMotion) {
        if (focusVal.active) {
            if (reducedMotion) {
                bloomAnim.snapTo(1f)
            } else {
                bloomAnim.snapTo(0f)
                bloomAnim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = RETICLE_BLOOM_TOTAL_MS),
                )
            }
        } else {
            bloomAnim.snapTo(0f)
        }
    }

    val telemetry = remember(
        focusVal.active,
        focusVal.xFraction,
        focusVal.snappedMilestone?.id,
        series,
        nowFraction,
        bedtimeFraction,
        dates,
        tokens,
        textMeasurer,
        density.fontScale,
    ) {
        if (!focusVal.active) {
            null
        } else {
            measureCardinalTelemetry(
                focus = focusVal,
                series = series,
                nowFraction = nowFraction,
                bedtimeFraction = bedtimeFraction,
                formatTime = { epoch -> dates.time(epoch, zone) },
                textMeasurer = textMeasurer,
                primaryColor = tokens.contentPrimary,
                secondaryColor = tokens.contentSecondary,
                tertiaryColor = tokens.contentTertiary,
            )
        }
    }

    val gestureModifier = Modifier.pointerInput(Unit) {
        var armedForHaptic = true
        var latchedEpochSec: Long? = null

        fun computeFocus(px: Float, py: Float): FieldFocusState {
            val w = size.width.toFloat().coerceAtLeast(1f)
            val h = size.height.toFloat().coerceAtLeast(1f)
            val clampedX = px.coerceIn(0f, w)
            val clampedY = py.coerceIn(0f, h)
            val rawFrac = (clampedX / w).coerceIn(0f, 1f)

            val s = currentSeries
            val spanSec = (s.windowEndEpochSec - s.windowStartEpochSec).coerceAtLeast(1L)
            val pointerEpoch = s.windowStartEpochSec + (rawFrac * spanSec).roundToLong()

            val latched = latchedEpochSec
            if (latched != null && abs(pointerEpoch - latched) > RETICLE_SNAP_WINDOW_SEC) {
                armedForHaptic = true
                latchedEpochSec = null
            }

            val nearest = s.milestones.minByOrNull { abs(it.epochSec - pointerEpoch) }
            val snapped = nearest?.takeIf { abs(it.epochSec - pointerEpoch) <= RETICLE_SNAP_WINDOW_SEC }
            if (snapped != null) {
                if (armedForHaptic) {
                    view.performGooseClockTick()
                    armedForHaptic = false
                    latchedEpochSec = snapped.epochSec
                }
            }

            val resolvedFrac = snapped?.xFraction?.coerceIn(0f, 1f) ?: rawFrac
            val resolvedX = (resolvedFrac * w).coerceIn(0f, w)
            return FieldFocusState(
                active = true,
                xPx = resolvedX,
                yPx = clampedY,
                xFraction = resolvedFrac,
                strength = 1f,
                snappedMilestone = snapped,
            )
        }

        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            armedForHaptic = true
            latchedEpochSec = null

            val rm = currentReducedMotion
            val peripheralTarget = GooseMotion.peripheralAlpha(currentHighContrast)

            lockJob?.cancel()
            foveationJob?.cancel()
            lockJob = scope.launch {
                if (rm) {
                    lockAnim.snapTo(1f)
                } else {
                    lockAnim.animateTo(1f, GooseMotion.lock)
                }
            }
            foveationJob = scope.launch {
                if (rm) {
                    foveationAnim.snapTo(peripheralTarget)
                    currentOnFoveationChange?.invoke(peripheralTarget)
                } else {
                    foveationAnim.animateTo(
                        targetValue = peripheralTarget,
                        animationSpec = GooseMotion.attenuate,
                    ) {
                        currentOnFoveationChange?.invoke(value)
                    }
                }
            }

            var latestState = computeFocus(down.position.x, down.position.y)
            currentOnFocusChange?.invoke(latestState)

            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == down.id }
                        ?: event.changes.firstOrNull()
                        ?: break
                    if (!change.pressed) {
                        change.consume()
                        break
                    }
                    change.consume()
                    latestState = computeFocus(change.position.x, change.position.y)
                    currentOnFocusChange?.invoke(latestState)
                }
            } finally {
                view.performGooseGestureEnd()
                currentOnFocusChange?.invoke(
                    latestState.copy(active = false, strength = 0f, snappedMilestone = null),
                )
                val restoreRm = currentReducedMotion
                lockJob?.cancel()
                foveationJob?.cancel()
                lockJob = scope.launch {
                    if (restoreRm) {
                        lockAnim.snapTo(0f)
                    } else {
                        lockAnim.animateTo(0f, GooseMotion.restore)
                    }
                }
                foveationJob = scope.launch {
                    if (restoreRm) {
                        foveationAnim.snapTo(1f)
                        currentOnFoveationChange?.invoke(1f)
                    } else {
                        foveationAnim.animateTo(
                            targetValue = 1f,
                            animationSpec = GooseMotion.restore,
                        ) {
                            currentOnFoveationChange?.invoke(value)
                        }
                    }
                }
            }
        }
    }

    Canvas(modifier = modifier.then(gestureModifier)) {
        val currentFocus = focus.value
        if (!currentFocus.active) return@Canvas

        val isLargeFont = density.fontScale >= RETICLE_LARGE_FONT_SCALE
        val radiusPx = (if (isLargeFont) 56.dp else 44.dp).toPx()
        val lockProgress = lockAnim.value.coerceIn(0f, 1.15f).let {
            if (it == 0f && currentFocus.strength > 0f) 1f else it
        }
        val activeRadiusPx = radiusPx * (0.86f + 0.14f * lockProgress)

        val cx = currentFocus.xPx.coerceIn(0f, size.width)
        val cy = currentFocus.yPx.coerceIn(0f, size.height)
        val center = Offset(cx, cy)

        val hairlineStrokePx = 0.5.dp.toPx()
        val tickLenPx = 6.dp.toPx()
        val centerDotRadiusPx = 1.dp.toPx()
        val splitPatchHalfWidthPx = 10.dp.toPx()
        val splitOffsetPx = 1.5.dp.toPx() * splitGapAnim.value

        val ringColor = if (currentFocus.snappedMilestone != null) {
            tokens.contentPrimary.copy(alpha = 0.72f)
        } else {
            tokens.borderGraticule
        }

        // 0.5dp graticule outer ring
        drawCircle(
            color = ringColor,
            radius = activeRadiusPx,
            center = center,
            style = Stroke(width = hairlineStrokePx),
        )

        // Four 6dp N/E/S/W ticks
        val tickHalf = tickLenPx * 0.5f
        drawLine(ringColor, Offset(cx, cy - activeRadiusPx - tickHalf), Offset(cx, cy - activeRadiusPx + tickHalf), hairlineStrokePx)
        drawLine(ringColor, Offset(cx, cy + activeRadiusPx - tickHalf), Offset(cx, cy + activeRadiusPx + tickHalf), hairlineStrokePx)
        drawLine(ringColor, Offset(cx - activeRadiusPx - tickHalf, cy), Offset(cx - activeRadiusPx + tickHalf, cy), hairlineStrokePx)
        drawLine(ringColor, Offset(cx + activeRadiusPx - tickHalf, cy), Offset(cx + activeRadiusPx + tickHalf, cy), hairlineStrokePx)

        // Leica rangefinder 0.5dp horizontal split patch (3dp total split -> 0dp aligned on milestone snap)
        drawLine(
            color = tokens.contentPrimary.copy(alpha = 0.85f),
            start = Offset(cx - splitPatchHalfWidthPx, cy - splitOffsetPx),
            end = Offset(cx, cy - splitOffsetPx),
            strokeWidth = hairlineStrokePx,
        )
        drawLine(
            color = tokens.contentPrimary.copy(alpha = 0.85f),
            start = Offset(cx, cy + splitOffsetPx),
            end = Offset(cx + splitPatchHalfWidthPx, cy + splitOffsetPx),
            strokeWidth = hairlineStrokePx,
        )

        // 2dp center dot (radius 1dp)
        val dotColor = currentFocus.snappedMilestone?.color ?: tokens.contentPrimary
        drawCircle(
            color = dotColor,
            radius = centerDotRadiusPx,
            center = center,
        )

        val layouts = telemetry ?: return@Canvas
        val bloomTMs = bloomAnim.value * RETICLE_BLOOM_TOTAL_MS
        val baseRingDistPx = activeRadiusPx + 8.dp.toPx()
        val bloomOffsetPx = 4.dp.toPx()
        val edgePadPx = 4.dp.toPx()
        val minGapPx = 4.dp.toPx()
        val rects = resolveCardinalRects(
            cx = cx,
            cy = cy,
            ringDistPx = baseRingDistPx,
            canvasWidth = size.width,
            canvasHeight = size.height,
            edgePadPx = edgePadPx,
            minGapPx = minGapPx,
            forceSecondRing = isLargeFont,
            sizes = layouts.map { it?.size?.let { sz -> sz.width.toFloat() to sz.height.toFloat() } },
        )

        for (idx in 0..3) {
            val layout = layouts[idx] ?: continue
            val rect = rects[idx] ?: continue
            val startMs = idx * RETICLE_STAGGER_MS
            val p = if (reducedMotion) 1f else ((bloomTMs - startMs) / RETICLE_LABEL_FADE_MS).coerceIn(0f, 1f)
            if (p <= 0.01f) continue

            val dirX = when (idx) {
                1 -> 1f
                3 -> -1f
                else -> 0f
            }
            val dirY = when (idx) {
                0 -> -1f
                2 -> 1f
                else -> 0f
            }
            val outShift = -(1f - p) * bloomOffsetPx
            val drawX = (rect.left + dirX * outShift).coerceIn(edgePadPx, (size.width - rect.width - edgePadPx).coerceAtLeast(edgePadPx))
            val drawY = (rect.top + dirY * outShift).coerceIn(edgePadPx, (size.height - rect.height - edgePadPx).coerceAtLeast(edgePadPx))

            drawText(
                textLayoutResult = layout,
                topLeft = Offset(drawX, drawY),
                alpha = p,
            )
        }
    }
}

private fun measureCardinalTelemetry(
    focus: FieldFocusState,
    series: PkFieldSeries,
    nowFraction: Float,
    bedtimeFraction: Float,
    formatTime: (Long) -> String,
    textMeasurer: TextMeasurer,
    primaryColor: Color,
    secondaryColor: Color,
    tertiaryColor: Color,
): List<TextLayoutResult?> {
    val spanSec = (series.windowEndEpochSec - series.windowStartEpochSec).coerceAtLeast(1L)
    val epochSec = focus.snappedMilestone?.epochSec
        ?: (series.windowStartEpochSec + (focus.xFraction.coerceIn(0f, 1f) * spanSec).roundToLong())

    val timeLabel = formatTime(epochSec)
    val northStr = focus.snappedMilestone?.let { "$timeLabel · ${it.label}" } ?: timeLabel

    val (domChannel, domAmount) = series.sampleSummaryAt(focus.xFraction)
    val eastStr = if (domChannel != null && domAmount != null) {
        "${domChannel.label} ${formatTelemetryLevel(domAmount, domChannel.displayUnitLabel)}"
    } else {
        "clear"
    }

    val southStr = focus.snappedMilestone?.detail ?: if (bedtimeFraction in 0f..1f) {
        val bedSec = series.windowStartEpochSec + (bedtimeFraction * spanSec).roundToLong()
        val deltaMin = ((bedSec - epochSec) / 60L).toInt()
        when {
            abs(deltaMin) <= 2 -> "at bedtime"
            deltaMin > 0 -> "${formatMinutesCompact(deltaMin)} to bed"
            else -> "${formatMinutesCompact(-deltaMin)} past bed"
        }
    } else {
        ""
    }

    val westStr = if (nowFraction in 0f..1f) {
        val nowSec = series.windowStartEpochSec + (nowFraction * spanSec).roundToLong()
        val deltaMin = ((epochSec - nowSec) / 60L).toInt()
        when {
            abs(deltaMin) <= 2 -> "NOW"
            deltaMin > 0 -> "+${formatMinutesCompact(deltaMin)}"
            else -> "−${formatMinutesCompact(-deltaMin)}"
        }
    } else {
        ""
    }

    fun measureOrNull(text: String, color: Color): TextLayoutResult? =
        text.takeIf { it.isNotBlank() }?.let {
            textMeasurer.measure(
                text = it,
                style = GooseType.Coordinate.copy(color = color),
                maxLines = 1,
            )
        }

    return listOf(
        measureOrNull(northStr, primaryColor),
        measureOrNull(eastStr, secondaryColor),
        measureOrNull(southStr, tertiaryColor),
        measureOrNull(westStr, tertiaryColor),
    )
}

internal fun resolveCardinalRects(
    cx: Float,
    cy: Float,
    ringDistPx: Float,
    canvasWidth: Float,
    canvasHeight: Float,
    edgePadPx: Float,
    minGapPx: Float,
    forceSecondRing: Boolean,
    sizes: List<Pair<Float, Float>?>,
): List<Rect?> {
    fun buildAt(ringN: Float, ringE: Float, ringS: Float, ringW: Float): MutableList<Rect?> {
        val out = MutableList<Rect?>(4) { null }
        sizes.getOrNull(0)?.let { (w, h) ->
            val left = (cx - w * 0.5f).coerceIn(edgePadPx, (canvasWidth - w - edgePadPx).coerceAtLeast(edgePadPx))
            val top = (cy - ringN - h).coerceIn(edgePadPx, (canvasHeight - h - edgePadPx).coerceAtLeast(edgePadPx))
            out[0] = Rect(left, top, left + w, top + h)
        }
        sizes.getOrNull(1)?.let { (w, h) ->
            val left = (cx + ringE).coerceIn(edgePadPx, (canvasWidth - w - edgePadPx).coerceAtLeast(edgePadPx))
            val top = (cy - h * 0.5f).coerceIn(edgePadPx, (canvasHeight - h - edgePadPx).coerceAtLeast(edgePadPx))
            out[1] = Rect(left, top, left + w, top + h)
        }
        sizes.getOrNull(2)?.let { (w, h) ->
            val left = (cx - w * 0.5f).coerceIn(edgePadPx, (canvasWidth - w - edgePadPx).coerceAtLeast(edgePadPx))
            val top = (cy + ringS).coerceIn(edgePadPx, (canvasHeight - h - edgePadPx).coerceAtLeast(edgePadPx))
            out[2] = Rect(left, top, left + w, top + h)
        }
        sizes.getOrNull(3)?.let { (w, h) ->
            val left = (cx - ringW - w).coerceIn(edgePadPx, (canvasWidth - w - edgePadPx).coerceAtLeast(edgePadPx))
            val top = (cy - h * 0.5f).coerceIn(edgePadPx, (canvasHeight - h - edgePadPx).coerceAtLeast(edgePadPx))
            out[3] = Rect(left, top, left + w, top + h)
        }
        return out
    }

    fun overlaps(a: Rect?, b: Rect?): Boolean {
        if (a == null || b == null) return false
        return a.left < b.right + minGapPx &&
            a.right + minGapPx > b.left &&
            a.top < b.bottom + minGapPx &&
            a.bottom + minGapPx > b.top
    }

    fun hasAnyOverlap(rects: List<Rect?>): Boolean {
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                if (overlaps(rects[i], rects[j])) return true
            }
        }
        return false
    }

    val ring1 = buildAt(ringDistPx, ringDistPx, ringDistPx, ringDistPx)
    if (!forceSecondRing && !hasAnyOverlap(ring1)) return ring1

    // 2nd-ring collision avoidance: push E/W outward by max N/S label height + gap
    val extraStep = maxOf(
        sizes.getOrNull(0)?.second ?: 0f,
        sizes.getOrNull(2)?.second ?: 0f,
    ) + minGapPx * 2f
    val ring2 = buildAt(ringDistPx, ringDistPx + extraStep, ringDistPx, ringDistPx + extraStep)

    // If E or W still collides with N/S near an edge, shift E/W vertically toward center clearance
    for (ewIdx in listOf(1, 3)) {
        val ew = ring2[ewIdx] ?: continue
        val n = ring2[0]
        val s = ring2[2]
        if (overlaps(ew, n) && n != null) {
            val pushedTop = (n.bottom + minGapPx).coerceAtMost((canvasHeight - ew.height - edgePadPx).coerceAtLeast(edgePadPx))
            ring2[ewIdx] = Rect(ew.left, pushedTop, ew.right, pushedTop + ew.height)
        } else if (overlaps(ew, s) && s != null) {
            val pushedTop = (s.top - ew.height - minGapPx).coerceAtLeast(edgePadPx)
            ring2[ewIdx] = Rect(ew.left, pushedTop, ew.right, pushedTop + ew.height)
        }
    }
    return ring2
}

/**
 * A PK level the field prints as a reading (the scrub callout, the `Peak` caption), whole: `83 mg est.`, `4.2 µg est.`
 * ([levelReadout]). A unit no level has, such as `%`, keeps its own number. The axis ticks keep [formatTelemetryAmount].
 */
internal fun formatTelemetryLevel(amount: Double, unitLabel: String): String =
    levelReadout(amount, unitLabel)?.text ?: "${GooseLevelFormat.level(amount)} $unitLabel".trim()

internal fun formatTelemetryAmount(amount: Double, unitLabel: String): String {
    val safe = amount.coerceAtLeast(0.0)
    val num = when {
        unitLabel == "g/dL" -> String.format(Locale.US, "%.2f", safe)
        safe >= 100.0 -> String.format(Locale.US, "%.0f", safe)
        safe >= 10.0 -> String.format(Locale.US, "%.1f", safe)
        else -> String.format(Locale.US, "%.2f", safe)
    }.let { if (unitLabel != "g/dL" && it.contains('.')) it.trimEnd('0').trimEnd('.') else it }
    return "$num $unitLabel".trim()
}

private fun formatMinutesCompact(totalMinutes: Int): String {
    val m = totalMinutes.coerceAtLeast(0)
    val h = m / 60
    val rem = m % 60
    return when {
        h == 0 -> "${rem}m"
        rem == 0 -> "${h}h"
        else -> "${h}h ${rem}m"
    }
}
