package com.noop.ui.designsystem.field

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.performGooseClockTick
import com.noop.ui.designsystem.performGooseGestureEnd
import java.time.Instant
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Borderless 24-hour circular aperture dial (`00` at bottom, `6` left, `12` top, `18` right)
 * surrounding a centered [centerSlot] (Silly Goose).
 */
@Composable
fun ApertureDial(
    series: PkFieldSeries,
    focus: State<FieldFocusState>,
    nowFraction: Float,
    bedtimeFraction: Float,
    modifier: Modifier = Modifier,
    onFocusChange: ((FieldFocusState) -> Unit)? = null,
    onGhostDrag: ((Float) -> Unit)? = null,
    centerSlot: @Composable BoxScope.() -> Unit = {},
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val zone = remember { ZoneId.systemDefault() }
    val startDayFraction = remember(series.windowStartEpochSec, zone) {
        windowStartDayFraction(series.windowStartEpochSec, zone)
    }

    val nowState = rememberUpdatedState(nowFraction)
    val bedState = rememberUpdatedState(bedtimeFraction)
    val currentSeries by rememberUpdatedState(series)
    val currentStartDayFrac by rememberUpdatedState(startDayFraction)
    val currentOnFocusChange by rememberUpdatedState(onFocusChange)
    val currentOnGhostDrag by rememberUpdatedState(onGhostDrag)

    val labelLayouts = remember(tokens, textMeasurer, density.density, density.fontScale) {
        val labelStyle = GooseType.Coordinate.copy(color = tokens.contentTertiary)
        listOf(
            textMeasurer.measure("00", style = labelStyle, maxLines = 1),
            textMeasurer.measure("6", style = labelStyle, maxLines = 1),
            textMeasurer.measure("12", style = labelStyle, maxLines = 1),
            textMeasurer.measure("18", style = labelStyle, maxLines = 1),
        )
    }
    val currentLabelLayouts by rememberUpdatedState(labelLayouts)

    val dialDrawModifier = remember(series, tokens, labelLayouts, startDayFraction) {
        Modifier.drawWithCache {
            val label00 = labelLayouts[0]
            val label06 = labelLayouts[1]
            val label12 = labelLayouts[2]
            val label18 = labelLayouts[3]

            val labelPadH = maxOf(label06.size.width, label18.size.width) + 10.dp.toPx()
            val labelPadV = maxOf(label00.size.height, label12.size.height) + 10.dp.toPx()
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val radius = (minOf(size.width * 0.5f - labelPadH, size.height * 0.5f - labelPadV))
                .coerceAtLeast(24.dp.toPx())

            val labelGapPx = 6.dp.toPx()
            val rimStrokePx = 0.5.dp.toPx()
            val cardinalTickLenPx = 5.dp.toPx()
            val minorTickLenPx = 2.5.dp.toPx()
            val needleStrokePx = 1.dp.toPx()
            val focusNeedleStrokePx = 1.5.dp.toPx()

            val sleepArcRadius = radius - 3.5.dp.toPx()
            val sleepArcStroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Butt)
            val clearanceStroke = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round)
            val jewelRadiusPx = 2.5.dp.toPx()
            val plannedJewelStroke = Stroke(width = 1.dp.toPx())
            val ghostJewelStroke = Stroke(
                width = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.5.dp.toPx(), 2.dp.toPx())),
            )

            val sleepSegments = buildList<Triple<Float, Float, Color>> {
                val arc = series.sleepArc
                if (arc != null) {
                    if (arc.stages.isNotEmpty()) {
                        for ((s0, s1, stageColor) in arc.stages) {
                            val sweep = ((s1 - s0).coerceIn(0f, 1f)) * 360f
                            if (sweep > 0.2f) {
                                add(Triple(fractionToDialAngleDeg(s0, startDayFraction), sweep, stageColor))
                            }
                        }
                    } else {
                        val sweep = ((arc.endFraction - arc.startFraction).coerceIn(0f, 1f)) * 360f
                        if (sweep > 0.2f) {
                            add(Triple(fractionToDialAngleDeg(arc.startFraction, startDayFraction), sweep, tokens.stageAsleep))
                        }
                    }
                }
            }

            val clearanceArcs = buildClearanceArcs(series, startDayFraction)

            onDrawBehind {
                val nowFrac = nowState.value
                val bedFrac = bedState.value
                val currentFocus = focus.value

                // Borderless 0.5dp circular 24h dial
                drawCircle(
                    color = tokens.borderGraticule,
                    radius = radius,
                    center = center,
                    style = Stroke(width = rimStrokePx),
                )

                // 24 hour ticks around the rim
                for (hour in 0 until 24) {
                    val isCardinal = hour % 6 == 0
                    val angleDeg = 90f + (hour / 24f) * 360f
                    val innerR = radius - if (isCardinal) cardinalTickLenPx else minorTickLenPx
                    val tickColor = if (isCardinal) tokens.borderGraticule else tokens.borderGraticuleFaint
                    drawLine(
                        color = tickColor,
                        start = pointOnCircle(center, innerR, angleDeg),
                        end = pointOnCircle(center, radius, angleDeg),
                        strokeWidth = rimStrokePx,
                    )
                }

                // Cardinal coordinates: 00 bottom, 6 left, 12 top, 18 right
                drawText(
                    textLayoutResult = label00,
                    topLeft = Offset(center.x - label00.size.width * 0.5f, center.y + radius + labelGapPx),
                )
                drawText(
                    textLayoutResult = label06,
                    topLeft = Offset(center.x - radius - labelGapPx - label06.size.width, center.y - label06.size.height * 0.5f),
                )
                drawText(
                    textLayoutResult = label12,
                    topLeft = Offset(center.x - label12.size.width * 0.5f, center.y - radius - labelGapPx - label12.size.height),
                )
                drawText(
                    textLayoutResult = label18,
                    topLeft = Offset(center.x + radius + labelGapPx, center.y - label18.size.height * 0.5f),
                )

                // Sleep-stage arc (3.dp width)
                if (sleepSegments.isNotEmpty() && sleepArcRadius > 8f) {
                    val arcTopLeft = Offset(center.x - sleepArcRadius, center.y - sleepArcRadius)
                    val arcSize = Size(sleepArcRadius * 2f, sleepArcRadius * 2f)
                    for ((startAngleDeg, sweepAngleDeg, segColor) in sleepSegments) {
                        drawArc(
                            color = segColor.copy(alpha = 0.85f),
                            startAngle = startAngleDeg,
                            sweepAngle = sweepAngleDeg,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = sleepArcStroke,
                        )
                    }
                }

                // Compound clearance arcs along the rim
                val ringBaseOffset = if (sleepSegments.isNotEmpty()) 7.5.dp.toPx() else 3.dp.toPx()
                val ringStep = 2.5.dp.toPx()
                for ((angles, styleMeta) in clearanceArcs) {
                    val startFraction = angles[0]
                    val startAngleDeg = angles[2]
                    val sweepAngleDeg = angles[3]
                    val (arcColor, ringIndex) = styleMeta
                    val ringR = (radius - ringBaseOffset - ringIndex * ringStep).coerceAtLeast(8f)
                    val isFutureSpan = nowFrac in 0f..1f && startFraction > nowFrac
                    val alpha = if (isFutureSpan) 0.42f else 0.80f
                    drawArc(
                        color = arcColor.copy(alpha = alpha),
                        startAngle = startAngleDeg,
                        sweepAngle = sweepAngleDeg,
                        useCenter = false,
                        topLeft = Offset(center.x - ringR, center.y - ringR),
                        size = Size(ringR * 2f, ringR * 2f),
                        style = clearanceStroke,
                    )
                }

                // Bedtime hairline needle
                if (bedFrac in 0f..1f) {
                    val bedAngle = fractionToDialAngleDeg(bedFrac, startDayFraction)
                    drawLine(
                        color = tokens.lineBedtime.copy(alpha = 0.90f),
                        start = pointOnCircle(center, (radius - 14.dp.toPx()).coerceAtLeast(8f), bedAngle),
                        end = pointOnCircle(center, radius + 3.dp.toPx(), bedAngle),
                        strokeWidth = needleStrokePx,
                    )
                }

                // NOW hairline needle
                if (nowFrac in 0f..1f) {
                    val nowAngle = fractionToDialAngleDeg(nowFrac, startDayFraction)
                    drawLine(
                        color = tokens.lineNow,
                        start = pointOnCircle(center, (radius - 16.dp.toPx()).coerceAtLeast(8f), nowAngle),
                        end = pointOnCircle(center, radius + 4.dp.toPx(), nowAngle),
                        strokeWidth = needleStrokePx,
                    )
                }

                // 5.dp dose jewels on the rim
                for (jewel in series.jewels) {
                    val angle = fractionToDialAngleDeg(jewel.xFraction, startDayFraction)
                    val pos = pointOnCircle(center, radius, angle)
                    when {
                        jewel.isGhost -> {
                            drawCircle(color = tokens.surfaceVoid, radius = jewelRadiusPx, center = pos)
                            drawCircle(color = jewel.color, radius = jewelRadiusPx, center = pos, style = ghostJewelStroke)
                        }
                        jewel.isPlanned -> {
                            drawCircle(color = tokens.surfaceVoid, radius = jewelRadiusPx, center = pos)
                            drawCircle(color = jewel.color, radius = jewelRadiusPx, center = pos, style = plannedJewelStroke)
                        }
                        else -> {
                            drawCircle(color = tokens.surfaceVoid, radius = jewelRadiusPx + 0.75.dp.toPx(), center = pos)
                            drawCircle(color = jewel.color, radius = jewelRadiusPx, center = pos)
                        }
                    }
                }

                // Active focal scrub angle marker synced with focus.value
                if (currentFocus.active) {
                    val focusAngle = fractionToDialAngleDeg(currentFocus.xFraction, startDayFraction)
                    val markerColor = currentFocus.snappedMilestone?.color ?: tokens.contentPrimary
                    val markerPos = pointOnCircle(center, radius, focusAngle)
                    drawLine(
                        color = markerColor,
                        start = pointOnCircle(center, (radius - 12.dp.toPx()).coerceAtLeast(8f), focusAngle),
                        end = pointOnCircle(center, radius + 5.dp.toPx(), focusAngle),
                        strokeWidth = focusNeedleStrokePx,
                    )
                    drawCircle(
                        color = tokens.surfaceVoid,
                        radius = 3.dp.toPx(),
                        center = markerPos,
                    )
                    drawCircle(
                        color = markerColor,
                        radius = 3.dp.toPx(),
                        center = markerPos,
                        style = Stroke(width = 1.25.dp.toPx()),
                    )
                }
            }
        }
    }

    val gestureModifier = Modifier.pointerInput(Unit) {
        var armedForHaptic = true
        var latchedEpochSec: Long? = null

        fun computeDialGeometry(): Pair<Offset, Float> {
            val w = size.width.toFloat()
            val h = size.height.toFloat()
            val center = Offset(w * 0.5f, h * 0.5f)
            val layouts = currentLabelLayouts
            val padH = maxOf(layouts[1].size.width, layouts[3].size.width) + 10.dp.toPx()
            val padV = maxOf(layouts[0].size.height, layouts[2].size.height) + 10.dp.toPx()
            val radius = (minOf(w * 0.5f - padH, h * 0.5f - padV)).coerceAtLeast(24.dp.toPx())
            return center to radius
        }

        fun angleFromCenter(pos: Offset, center: Offset): Float {
            val rad = atan2((pos.y - center.y).toDouble(), (pos.x - center.x).toDouble())
            return Math.toDegrees(rad).toFloat()
        }

        fun resolveDialFocus(
            pos: Offset,
            center: Offset,
            radius: Float,
            allowSnapTick: Boolean,
        ): FieldFocusState {
            val rawAngle = angleFromCenter(pos, center)
            val rawFrac = dialAngleDegToFraction(rawAngle, currentStartDayFrac)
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
            if (snapped != null && allowSnapTick && armedForHaptic) {
                view.performGooseClockTick()
                armedForHaptic = false
                latchedEpochSec = snapped.epochSec
            }

            val resolvedFrac = snapped?.xFraction?.coerceIn(0f, 1f) ?: rawFrac
            val snappedAngle = fractionToDialAngleDeg(resolvedFrac, currentStartDayFrac)
            val pt = pointOnCircle(center, radius, snappedAngle)
            return FieldFocusState(
                active = true,
                xPx = pt.x,
                yPx = pt.y,
                xFraction = resolvedFrac,
                strength = 1f,
                snappedMilestone = snapped,
            )
        }

        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val (center, radius) = computeDialGeometry()
            val hitRadiusPx = 24.dp.toPx() // >= 48.dp diameter interactive target
            val s = currentSeries

            val ghostHit = if (currentOnGhostDrag != null) {
                s.jewels
                    .filter { it.isGhost }
                    .minByOrNull { jewel ->
                        val p = pointOnCircle(center, radius, fractionToDialAngleDeg(jewel.xFraction, currentStartDayFrac))
                        hypot(down.position.x - p.x, down.position.y - p.y)
                    }
                    ?.takeIf { jewel ->
                        val p = pointOnCircle(center, radius, fractionToDialAngleDeg(jewel.xFraction, currentStartDayFrac))
                        hypot(down.position.x - p.x, down.position.y - p.y) <= hitRadiusPx
                    }
            } else {
                null
            }

            val milestoneHit = if (ghostHit == null && currentOnFocusChange != null) {
                s.milestones.any { m ->
                    val p = pointOnCircle(center, radius, fractionToDialAngleDeg(m.xFraction, currentStartDayFrac))
                    hypot(down.position.x - p.x, down.position.y - p.y) <= hitRadiusPx
                }
            } else {
                false
            }

            val distFromCenter = hypot(down.position.x - center.x, down.position.y - center.y)
            val onDialRim = currentOnFocusChange != null && abs(distFromCenter - radius) <= hitRadiusPx

            if (ghostHit == null && !milestoneHit && !onDialRim) {
                // Leave centerSlot touch targets completely unimpeded
                return@awaitEachGesture
            }

            down.consume()
            armedForHaptic = true
            latchedEpochSec = null

            if (ghostHit != null) {
                view.performGooseClockTick()
                var lastGhostFrac = dialAngleDegToFraction(angleFromCenter(down.position, center), currentStartDayFrac)
                currentOnGhostDrag?.invoke(lastGhostFrac)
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
                        lastGhostFrac = dialAngleDegToFraction(angleFromCenter(change.position, center), currentStartDayFrac)
                        currentOnGhostDrag?.invoke(lastGhostFrac)
                    }
                } finally {
                    view.performGooseGestureEnd()
                }
            } else {
                var latestState = resolveDialFocus(down.position, center, radius, allowSnapTick = true)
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
                        latestState = resolveDialFocus(change.position, center, radius, allowSnapTick = true)
                        currentOnFocusChange?.invoke(latestState)
                    }
                } finally {
                    view.performGooseGestureEnd()
                    currentOnFocusChange?.invoke(
                        latestState.copy(active = false, strength = 0f, snappedMilestone = null),
                    )
                }
            }
        }
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Spacer(modifier = Modifier.fillMaxSize().then(dialDrawModifier).then(gestureModifier))
        centerSlot()
    }
}

private fun buildClearanceArcs(
    series: PkFieldSeries,
    startDayFraction: Float,
): List<Pair<FloatArray, Pair<Color, Int>>> {
    val out = ArrayList<Pair<FloatArray, Pair<Color, Int>>>()
    val maxChannels = minOf(series.channels.size, FIELD_MAX_CHANNELS)
    for (ringIdx in 0 until maxChannels) {
        val ch = series.channels[ringIdx]
        var runStart = -1
        for (i in 0 until FIELD_SAMPLE_COUNT) {
            val active = (ch.samples.getOrNull(i) ?: 0f) > 0.02f
            if (active && runStart < 0) {
                runStart = i
            } else if (!active && runStart >= 0) {
                val f0 = runStart.toFloat() / (FIELD_SAMPLE_COUNT - 1)
                val f1 = (i - 1).toFloat() / (FIELD_SAMPLE_COUNT - 1)
                val sweep = ((f1 - f0).coerceAtLeast(0.004f)) * 360f
                out.add(floatArrayOf(f0, f1, fractionToDialAngleDeg(f0, startDayFraction), sweep) to (ch.color to ringIdx))
                runStart = -1
            }
        }
        if (runStart >= 0) {
            val f0 = runStart.toFloat() / (FIELD_SAMPLE_COUNT - 1)
            val f1 = 1f
            val sweep = ((f1 - f0).coerceAtLeast(0.004f)) * 360f
            out.add(floatArrayOf(f0, f1, fractionToDialAngleDeg(f0, startDayFraction), sweep) to (ch.color to ringIdx))
        }
    }
    return out
}

internal fun windowStartDayFraction(
    windowStartEpochSec: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Float {
    val localTime = Instant.ofEpochSecond(windowStartEpochSec).atZone(zone).toLocalTime()
    return localTime.toSecondOfDay() / 86_400f
}

internal fun fractionToDialAngleDeg(
    xFraction: Float,
    startDayFraction: Float,
): Float {
    val dayFrac = (startDayFraction + xFraction).let { raw ->
        val mod = raw % 1f
        if (mod < 0f) mod + 1f else mod
    }
    val rawAngle = 90f + dayFrac * 360f
    return ((rawAngle % 360f) + 360f) % 360f
}

internal fun dialAngleDegToFraction(
    angleDeg: Float,
    startDayFraction: Float,
): Float {
    val normalizedAngle = ((angleDeg - 90f) % 360f + 360f) % 360f
    val dayFrac = normalizedAngle / 360f
    return ((dayFrac - startDayFraction) % 1f + 1f) % 1f
}

private fun pointOnCircle(center: Offset, radius: Float, angleDeg: Float): Offset {
    val rad = angleDeg * (PI / 180.0)
    return Offset(
        x = center.x + (radius * cos(rad)).toFloat(),
        y = center.y + (radius * sin(rad)).toFloat(),
    )
}
