package com.noop.ui.goose

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.noop.analytics.EffortScore
import com.noop.data.WorkoutRow
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val STRAIN_SCRUB_AXIS_RATIO = 1.25f
private const val STRAIN_SCRUB_SLOP_FACTOR = 0.5f
private const val BORG_MAX = 21.0

internal data class StrainChronographPoint(
    val ts: Long,
    val xFraction: Float,
    val strain21: Double,
    val bpm: Double,
)

internal data class StrainWorkoutBand(
    val startFrac: Float,
    val endFrac: Float,
    val label: String,
)

internal data class StrainChronographModel(
    val points: List<StrainChronographPoint>,
    val workoutBands: List<StrainWorkoutBand>,
    val targetMin: Double,
    val targetMax: Double,
    val finalStrain21: Double?,
)

internal fun computeCumulativeStrainChronograph(
    hrPoints: List<TimedDatum>,
    dayWindow: EpochWindow,
    workouts: List<WorkoutRow>,
    restingHr: Double,
    maxHr: Double,
    target: StrainTargetBand,
    authoritativeDayStrain0To21: Double?,
    maxJoinGapS: Long = 600L,
): StrainChronographModel {
    val safeStart = dayWindow.startS
    val durS = dayWindow.durationS.coerceAtLeast(1L).toDouble()
    val safeMaxHr = maxHr.takeIf { it.isFinite() && it > 0.0 }?.coerceIn(130.0, 220.0) ?: 190.0
    val safeRhr = restingHr.takeIf { it.isFinite() && it in 30.0..(safeMaxHr - 20.0) } ?: 60.0
    val hrReserve = (safeMaxHr - safeRhr).coerceAtLeast(20.0)

    val workoutSpans = workouts.mapNotNull { w ->
        val lo = max(w.startTs, dayWindow.startS)
        val hi = min(w.endTs, dayWindow.endS)
        if (hi > lo) lo..hi else null
    }
    val workoutBands = workouts.mapNotNull { w ->
        val lo = max(w.startTs, dayWindow.startS)
        val hi = min(w.endTs, dayWindow.endS)
        if (hi <= lo) null else StrainWorkoutBand(
            startFrac = ((lo - safeStart).toDouble() / durS).toFloat().coerceIn(0f, 1f),
            endFrac = ((hi - safeStart).toDouble() / durS).toFloat().coerceIn(0f, 1f),
            label = w.sport,
        )
    }

    val valid = hrPoints
        .filter { it.ts in dayWindow.startS..dayWindow.endS && it.value != null && it.value.isFinite() && it.value in 30.0..240.0 }
        .sortedBy { it.ts }

    val authStrain = authoritativeDayStrain0To21?.takeIf { it.isFinite() && it >= 0.0 }?.coerceIn(0.0, BORG_MAX)
    if (valid.size < 2) {
        return StrainChronographModel(
            points = emptyList(),
            workoutBands = workoutBands,
            targetMin = target.min.coerceIn(0.0, BORG_MAX),
            targetMax = target.max.coerceIn(0.0, BORG_MAX),
            finalStrain21 = authStrain,
        )
    }

    val rawLoads = DoubleArray(valid.size)
    var cumLoad = 0.0
    for (i in valid.indices) {
        if (i > 0) {
            val prev = valid[i - 1]
            val cur = valid[i]
            val dt = cur.ts - prev.ts
            if (dt in 1L..maxJoinGapS) {
                val bpm = prev.value!!
                val pctHrr = ((bpm - safeRhr) / hrReserve) * 100.0
                val inWorkout = workoutSpans.any { prev.ts in it || cur.ts in it }
                if (pctHrr >= EffortScore.effortOutsideWorkoutFloor || inWorkout) {
                    cumLoad += EffortScore.effortWeight(pctHrr) * (dt.toDouble() / 60.0)
                }
            }
        }
        rawLoads[i] = cumLoad
    }

    val rawFinalLoad = rawLoads.last()
    val scale = if (authStrain != null && authStrain > 0.0 && rawFinalLoad > 1e-9) {
        val effort100 = (authStrain / BORG_MAX * 100.0).coerceIn(0.0, 99.99)
        val targetLoad = EffortScore.effortLoadForValue(effort100)
        if (targetLoad.isFinite() && targetLoad > 0.0) targetLoad / rawFinalLoad else 1.0
    } else {
        1.0
    }

    var maxSeen = 0.0
    val points = valid.mapIndexed { idx, sample ->
        val scaledLoad = rawLoads[idx] * scale
        val rawStrain = if (scaledLoad > 0.0) EffortScore.effortScore21(scaledLoad) else 0.0
        val monoStrain = max(maxSeen, rawStrain).coerceIn(0.0, BORG_MAX)
        maxSeen = monoStrain
        StrainChronographPoint(
            ts = sample.ts,
            xFraction = ((sample.ts - safeStart).toDouble() / durS).toFloat().coerceIn(0f, 1f),
            strain21 = monoStrain,
            bpm = sample.value!!,
        )
    }

    return StrainChronographModel(
        points = points,
        workoutBands = workoutBands,
        targetMin = target.min.coerceIn(0.0, BORG_MAX),
        targetMax = target.max.coerceIn(0.0, BORG_MAX),
        finalStrain21 = authStrain ?: points.lastOrNull()?.strain21,
    )
}

internal fun resolveStrainChronographScrubIndex(
    xFraction: Float,
    points: List<StrainChronographPoint>,
): Int? {
    if (points.isEmpty() || !xFraction.isFinite()) return null
    val target = xFraction.coerceIn(0f, 1f)
    var bestIdx = 0
    var bestDist = abs(points[0].xFraction - target)
    for (i in 1 until points.size) {
        val dist = abs(points[i].xFraction - target)
        if (dist < bestDist) {
            bestDist = dist
            bestIdx = i
        }
    }
    return bestIdx
}

@Composable
internal fun GooseStrainChronograph(
    model: StrainChronographModel,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val viewConfig = LocalViewConfiguration.current
    var activeIdx by remember(model) { mutableStateOf<Int?>(null) }
    val currentModel by rememberUpdatedState(model)

    val activePt = activeIdx?.let { model.points.getOrNull(it) }
    val yLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(color = tokens.contentTertiary)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(18.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (activePt != null) {
                val clock = GooseChartTimeMath.formatClockTime(activePt.ts, zone, includeSeconds = false)
                Text(
                    text = "$clock · ${activePt.bpm.roundToInt()} BPM",
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                )
                Text(
                    text = "${GooseLogic.formatStrain(activePt.strain21)} / 21",
                    style = GooseType.MonoValue.copy(color = tokens.signalStrain),
                )
            } else {
                Text(
                    text = if (model.points.isNotEmpty()) "00:00–24:00 CUMULATIVE" else "TARGET CORRIDOR · 0–21",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = "OPTIMAL ${GooseLogic.formatStrain(model.targetMin)}–${GooseLogic.formatStrain(model.targetMax)}",
                    style = GooseType.MonoLabel.copy(color = tokens.signalStrain),
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(104.dp)
                .semantics {
                    contentDescription = activePt?.let {
                        val clock = GooseChartTimeMath.formatClockTime(it.ts, zone, includeSeconds = false)
                        "Cumulative strain ${GooseLogic.formatStrain(it.strain21)} of 21 at $clock"
                    } ?: "24 hour cumulative strain chronograph, target ${GooseLogic.formatStrain(model.targetMin)} to ${GooseLogic.formatStrain(model.targetMax)}"
                }
                .pointerInput(model.points.size) {
                    if (currentModel.points.isEmpty()) return@pointerInput
                    val slop = viewConfig.touchSlop
                    val rightGutterPx = 28.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val plotW = (size.width - rightGutterPx).coerceAtLeast(24f)
                        var engaged = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (!change.pressed) {
                                val dx = abs(change.position.x - down.position.x)
                                val dy = abs(change.position.y - down.position.y)
                                if (engaged || (dx < slop && dy < slop)) {
                                    val hit = resolveStrainChronographScrubIndex(change.position.x / plotW, currentModel.points)
                                    activeIdx = if (!engaged && hit == activeIdx) null else hit
                                }
                                break
                            }
                            val dx = abs(change.position.x - down.position.x)
                            val dy = abs(change.position.y - down.position.y)
                            if (!engaged) {
                                if (dy > slop * STRAIN_SCRUB_SLOP_FACTOR && dy > dx * STRAIN_SCRUB_AXIS_RATIO) {
                                    break
                                }
                                if (dx > slop * STRAIN_SCRUB_SLOP_FACTOR && dx >= dy * STRAIN_SCRUB_AXIS_RATIO) {
                                    engaged = true
                                }
                            }
                            if (engaged) {
                                change.consume()
                                activeIdx = resolveStrainChronographScrubIndex(change.position.x / plotW, currentModel.points)
                            }
                        }
                    }
                },
        ) {
            StrainChronographStaticLayer(
                model = model,
                tokens = tokens,
                textMeasurer = textMeasurer,
                yLabelStyle = yLabelStyle,
            )
            StrainChronographScrubOverlay(
                model = model,
                activeIndexProvider = { activeIdx },
                tokens = tokens,
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 28.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            listOf("00:00", "06:00", "12:00", "18:00", "24:00").forEach { tick ->
                Text(tick, style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
            }
        }
    }
}

@Composable
private fun StrainChronographStaticLayer(
    model: StrainChronographModel,
    tokens: GooseTokens,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    yLabelStyle: androidx.compose.ui.text.TextStyle,
) {
    val staticModifier = remember(model, tokens, textMeasurer, yLabelStyle) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val rightGutter = 28.dp.toPx()
                val plotGap = 4.dp.toPx()
                val plotW = (size.width - rightGutter).coerceAtLeast(24f)
                val axisX = plotW + plotGap
                val topPad = 6.dp.toPx()
                val botPad = 6.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                fun yForStrain(s: Double): Float {
                    val norm = (s / BORG_MAX).toFloat().coerceIn(0f, 1f)
                    return topPad + plotH * (1f - norm)
                }

                val hairline = 0.5.dp.toPx()
                val bandCapStroke = 1.5.dp.toPx()
                val traceStroke = Stroke(width = 1.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val targetDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                val yTicks = listOf(0.0 to "0", 10.0 to "10", 21.0 to "21").map { (v, lbl) ->
                    val gy = yForStrain(v)
                    val m = textMeasurer.measure(lbl, style = yLabelStyle)
                    Triple(gy, m, Offset(axisX, (gy - m.size.height / 2f).coerceIn(0f, (size.height - m.size.height).coerceAtLeast(0f))))
                }

                val targetTopY = yForStrain(model.targetMax)
                val targetBotY = yForStrain(model.targetMin)
                val bandRects = model.workoutBands.map { b ->
                    val x1 = (b.startFrac * plotW).coerceIn(0f, plotW)
                    val x2 = (b.endFrac * plotW).coerceIn(x1, plotW)
                    x1 to max(x2 - x1, 2.dp.toPx())
                }

                val tracePath = Path()
                val fillPath = Path()
                var lastPt: Offset? = null
                if (model.points.isNotEmpty()) {
                    val baseY = topPad + plotH
                    model.points.forEachIndexed { idx, pt ->
                        val px = pt.xFraction * plotW
                        val py = yForStrain(pt.strain21)
                        if (idx == 0) {
                            tracePath.moveTo(px, py)
                            fillPath.moveTo(px, baseY)
                            fillPath.lineTo(px, py)
                        } else {
                            tracePath.lineTo(px, py)
                            fillPath.lineTo(px, py)
                        }
                        lastPt = Offset(px, py)
                    }
                    lastPt?.let { lp ->
                        fillPath.lineTo(lp.x, baseY)
                        fillPath.close()
                    }
                }
                val fallbackY = if (model.points.isEmpty()) model.finalStrain21?.let(::yForStrain) else null
                val dotRadius = 2.75.dp.toPx()

                onDrawBehind {
                    yTicks.forEach { (gy, layout, pos) ->
                        drawLine(tokens.borderHairline, Offset(0f, gy), Offset(plotW, gy), hairline)
                        drawText(layout, topLeft = pos)
                    }
                    if (targetBotY > targetTopY) {
                        drawRect(tokens.chartBandOptimal, Offset(0f, targetTopY), Size(plotW, targetBotY - targetTopY))
                        val ruleColor = tokens.signalStrain.copy(alpha = 0.45f)
                        drawLine(ruleColor, Offset(0f, targetTopY), Offset(plotW, targetTopY), hairline, pathEffect = targetDash)
                        drawLine(ruleColor, Offset(0f, targetBotY), Offset(plotW, targetBotY), hairline, pathEffect = targetDash)
                    }
                    bandRects.forEach { (x1, w) ->
                        drawRect(tokens.chartBandActivity, Offset(x1, topPad), Size(w, plotH))
                        drawLine(tokens.signalStrain.copy(alpha = 0.70f), Offset(x1, topPad), Offset(x1 + w, topPad), bandCapStroke)
                    }
                    if (lastPt != null) {
                        drawPath(fillPath, color = tokens.signalStrain.copy(alpha = 0.12f))
                        drawPath(tracePath, color = tokens.signalStrain, style = traceStroke)
                        drawCircle(tokens.signalStrain, radius = dotRadius, center = lastPt!!)
                    } else if (fallbackY != null) {
                        drawLine(tokens.signalStrain, Offset(0f, fallbackY), Offset(plotW, fallbackY), 1.5.dp.toPx(), pathEffect = targetDash)
                    }
                }
            }
    }
    Spacer(modifier = staticModifier)
}

@Composable
private fun StrainChronographScrubOverlay(
    model: StrainChronographModel,
    activeIndexProvider: () -> Int?,
    tokens: GooseTokens,
) {
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val idx = activeIndexProvider() ?: return@drawBehind
                val pt = model.points.getOrNull(idx) ?: return@drawBehind
                val plotW = (size.width - 28.dp.toPx()).coerceAtLeast(24f)
                val topPad = 6.dp.toPx()
                val botPad = 6.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val sx = floor(pt.xFraction * plotW) + 0.5f
                val norm = (pt.strain21 / BORG_MAX).toFloat().coerceIn(0f, 1f)
                val sy = topPad + plotH * (1f - norm)
                drawLine(tokens.chartCrosshair, Offset(sx, topPad), Offset(sx, topPad + plotH), 1.dp.toPx())
                drawCircle(tokens.chartHaloKnockout, radius = 5.dp.toPx(), center = Offset(sx, sy))
                drawCircle(tokens.signalStrain, radius = 3.dp.toPx(), center = Offset(sx, sy))
            },
    )
}
