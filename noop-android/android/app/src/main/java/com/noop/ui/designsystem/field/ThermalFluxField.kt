package com.noop.ui.designsystem.field

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseOdometer
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.LocalTime
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import kotlin.math.sin

private const val FLUX_MIN_INTERFACE_Y = 0.12f
private const val FLUX_MAX_INTERFACE_Y = 0.88f
private const val FLUX_AXIS_START_HOUR = 6
private const val FLUX_AXIS_END_HOUR = 23
private const val FLUX_AXIS_HOURS = FLUX_AXIS_END_HOUR - FLUX_AXIS_START_HOUR

/**
 * Normalised vertical collision coordinate (`0.12..0.88`) where warm intake descending from top
 * meets cool strap-burn ascending from bottom. Returns `0.5f` when both inputs are non-positive or
 * non-finite.
 */
fun computeFluxInterfaceY(intakeKcal: Float, burnKcal: Float): Float {
    if (!intakeKcal.isFinite() || !burnKcal.isFinite()) return 0.5f
    val intake = intakeKcal.coerceAtLeast(0f)
    val burn = burnKcal.coerceAtLeast(0f)
    val total = intake + burn
    return if (total > 0f) {
        (intake / total).coerceIn(FLUX_MIN_INTERFACE_Y, FLUX_MAX_INTERFACE_Y)
    } else {
        0.5f
    }
}

/**
 * Rounded intake-to-burn percentage pair `(inPct, outPct)` strictly summing to `100`
 * (or `50 to 50` when both inputs are non-positive or non-finite).
 */
fun computeEquilibriumRatio(intakeKcal: Float, burnKcal: Float): Pair<Int, Int> {
    if (!intakeKcal.isFinite() || !burnKcal.isFinite()) return 50 to 50
    val intake = intakeKcal.coerceAtLeast(0f)
    val burn = burnKcal.coerceAtLeast(0f)
    val total = intake + burn
    if (total <= 0f) return 50 to 50
    val inPct = ((intake / total) * 100f).roundToInt().coerceIn(0, 100)
    return inPct to (100 - inPct)
}

internal fun computeFluxScaleMaxKcal(intakeKcal: Float, burnKcal: Float): Int {
    val raw = maxOf(
        if (intakeKcal.isFinite()) intakeKcal.coerceAtLeast(0f) else 0f,
        if (burnKcal.isFinite()) burnKcal.coerceAtLeast(0f) else 0f,
    )
    if (raw <= 0f) return 2000
    val step = when {
        raw <= 400f -> 100
        raw <= 3000f -> 200
        else -> 500
    }
    return ceil((raw / step).toDouble()).toInt().coerceAtLeast(1) * step
}

private fun sanitizeCumulativeSeries(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
    if (points.isEmpty()) return emptyList()
    val sorted = points.mapNotNull { (x, y) ->
        if (x.isFinite() && y.isFinite()) x.coerceIn(0f, 1f) to y.coerceAtLeast(0f) else null
    }.sortedBy { it.first }
    if (sorted.isEmpty()) return emptyList()
    val out = ArrayList<Pair<Float, Float>>(sorted.size)
    var runningMax = 0f
    for ((x, y) in sorted) {
        runningMax = maxOf(runningMax, y)
        if (out.isNotEmpty() && abs(out.last().first - x) < 1e-4f) {
            out[out.lastIndex] = x to runningMax
        } else {
            out.add(x to runningMax)
        }
    }
    return out
}

internal fun resolveFluxIntakeCurve(
    intakeKcal: Float,
    intakeSeries: List<Pair<Float, Float>>,
): List<Pair<Float, Float>> {
    val safeTotal = if (intakeKcal.isFinite()) intakeKcal.coerceAtLeast(0f) else 0f
    val clean = sanitizeCumulativeSeries(intakeSeries)
    if (clean.isEmpty()) return emptyList()
    val out = ArrayList<Pair<Float, Float>>(clean.size + 2)
    if (clean.first().first > 0f) out.add(0f to 0f)
    out.addAll(clean)
    val endKcal = maxOf(out.last().second, safeTotal)
    if (out.last().first < 1f) out.add(1f to endKcal)
    return out
}

internal fun resolveFluxBurnCurve(
    burnKcal: Float,
    burnSeries: List<Pair<Float, Float>>,
): List<Pair<Float, Float>> {
    val clean = sanitizeCumulativeSeries(burnSeries)
    if (clean.isEmpty()) return emptyList()
    val out = ArrayList<Pair<Float, Float>>(clean.size + 1)
    if (clean.first().first > 0f) out.add(0f to clean.first().second)
    out.addAll(clean)
    return out
}

internal fun evaluateFluxStepAt(curve: List<Pair<Float, Float>>, fraction: Float): Float {
    if (curve.isEmpty()) return 0f
    val f = fraction.coerceIn(0f, 1f)
    return curve.lastOrNull { it.first <= f + 1e-4f }?.second ?: curve.first().second
}

internal fun evaluateFluxLinearAt(curve: List<Pair<Float, Float>>, fraction: Float): Float {
    if (curve.isEmpty()) return 0f
    val f = fraction.coerceIn(0f, 1f)
    if (f <= curve.first().first) return curve.first().second
    if (f >= curve.last().first) return curve.last().second
    for (i in 1 until curve.size) {
        val (x0, y0) = curve[i - 1]
        val (x1, y1) = curve[i]
        if (f <= x1) {
            val span = (x1 - x0).coerceAtLeast(1e-5f)
            val alpha = ((f - x0) / span).coerceIn(0f, 1f)
            return y0 + (y1 - y0) * alpha
        }
    }
    return curve.last().second
}

private fun formatFluxKcal(kcal: Float): String =
    String.format(Locale.US, "%,d", kcal.coerceAtLeast(0f).roundToInt())

/**
 * Cumulative daytime energy intake (`Eaten`, stepped by meal) and cumulative strap expenditure
 * (`Burned`, monotonic trajectory) plotted on `0..max kcal` across `6 AM..11 PM`.
 */
@Composable
fun ThermalFluxField(
    intakeKcal: Float,
    burnKcal: Float,
    modifier: Modifier = Modifier,
    intakeSeries: List<Pair<Float, Float>> = emptyList(),
    burnSeries: List<Pair<Float, Float>> = emptyList(),
    isProjectedBurn: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    val highContrast = LocalGooseHighContrast.current
    val dates = rememberGooseDateFormats()
    val textMeasurer = rememberTextMeasurer()

    val safeIntake = if (intakeKcal.isFinite()) intakeKcal.coerceAtLeast(0f) else 0f
    val safeBurn = if (burnKcal.isFinite()) burnKcal.coerceAtLeast(0f) else 0f
    val intakeCurve = remember(safeIntake, intakeSeries) { resolveFluxIntakeCurve(safeIntake, intakeSeries) }
    val burnCurve = remember(safeBurn, burnSeries) { resolveFluxBurnCurve(safeBurn, burnSeries) }
    val hasIntakeCurve = intakeCurve.size >= 2
    val hasBurnCurve = burnCurve.size >= 2
    val hasTimeSeries = hasIntakeCurve || hasBurnCurve

    val peakIntake = maxOf(safeIntake, intakeCurve.maxOfOrNull { it.second } ?: 0f)
    val peakBurn = maxOf(safeBurn, burnCurve.maxOfOrNull { it.second } ?: 0f)
    val (inPct, outPct) = computeEquilibriumRatio(safeIntake, safeBurn)

    val tickColor = tokens.contentSecondary
    val tickStyle = remember(tickColor) { GooseType.Coordinate.copy(color = tickColor) }
    val scaleMaxKcal = remember(peakIntake, peakBurn) { computeFluxScaleMaxKcal(peakIntake, peakBurn) }
    val maxTickText = remember(scaleMaxKcal) { String.format(Locale.US, "%,d", scaleMaxKcal) }
    val midTickText = remember(scaleMaxKcal) { String.format(Locale.US, "%,d", scaleMaxKcal / 2) }

    var scrubFraction by remember(intakeCurve, burnCurve) { mutableStateOf<Float?>(null) }
    val scrubState = rememberUpdatedState(scrubFraction)

    val plotModifier = remember(
        intakeCurve,
        burnCurve,
        safeIntake,
        safeBurn,
        hasIntakeCurve,
        hasBurnCurve,
        hasTimeSeries,
        isProjectedBurn,
        scaleMaxKcal,
        highContrast,
        tokens,
        maxTickText,
        midTickText,
        tickStyle,
        textMeasurer,
    ) {
        Modifier.drawWithCache {
                val maxLayout = textMeasurer.measure(maxTickText, style = tickStyle, maxLines = 1)
                val midLayout = textMeasurer.measure(midTickText, style = tickStyle, maxLines = 1)
                val zeroLayout = textMeasurer.measure("0", style = tickStyle, maxLines = 1)
                val yGutterW = maxOf(maxLayout.size.width, midLayout.size.width, zeroLayout.size.width).toFloat() + 8.dp.toPx()
                val w = size.width.coerceAtLeast(1f)
                val plotW = (w - yGutterW).coerceAtLeast(1f)
                val h = size.height.coerceAtLeast(1f)
                val scaleMax = scaleMaxKcal.toFloat().coerceAtLeast(1f)

                fun xFor(frac: Float): Float = (frac.coerceIn(0f, 1f) * plotW)
                fun yFor(kcal: Float): Float = (h * (1f - (kcal / scaleMax).coerceIn(0f, 1f))).coerceIn(0f, h)

                val warmLinePath = Path()
                val warmFillPath = Path()
                if (hasIntakeCurve) {
                    val startX = xFor(intakeCurve.first().first)
                    val startY = yFor(intakeCurve.first().second)
                    warmLinePath.moveTo(startX, startY)
                    warmFillPath.moveTo(startX, h)
                    warmFillPath.lineTo(startX, startY)
                    var prevY = startY
                    for (i in 1 until intakeCurve.size) {
                        val currX = xFor(intakeCurve[i].first)
                        val currY = yFor(intakeCurve[i].second)
                        warmLinePath.lineTo(currX, prevY)
                        warmLinePath.lineTo(currX, currY)
                        warmFillPath.lineTo(currX, prevY)
                        warmFillPath.lineTo(currX, currY)
                        prevY = currY
                    }
                    warmFillPath.lineTo(xFor(intakeCurve.last().first), h)
                    warmFillPath.close()
                }

                val coolLinePath = Path()
                val coolFillPath = Path()
                if (hasBurnCurve) {
                    val startX = xFor(burnCurve.first().first)
                    val startY = yFor(burnCurve.first().second)
                    coolLinePath.moveTo(startX, startY)
                    coolFillPath.moveTo(startX, h)
                    coolFillPath.lineTo(startX, startY)
                    for (i in 1 until burnCurve.size) {
                        val currX = xFor(burnCurve[i].first)
                        val currY = yFor(burnCurve[i].second)
                        coolLinePath.lineTo(currX, currY)
                        coolFillPath.lineTo(currX, currY)
                    }
                    coolFillPath.lineTo(xFor(burnCurve.last().first), h)
                    coolFillPath.close()
                }

                val projectionPath = if (
                    isProjectedBurn &&
                    hasBurnCurve &&
                    burnCurve.last().first < 0.98f &&
                    safeBurn > burnCurve.last().second
                ) {
                    Path().apply {
                        moveTo(xFor(burnCurve.last().first), yFor(burnCurve.last().second))
                        lineTo(plotW, yFor(safeBurn))
                    }
                } else {
                    null
                }

                val strokePx = if (highContrast) 2.dp.toPx() else 1.5.dp.toPx()
                val lineStroke = Stroke(width = strokePx, cap = StrokeCap.Round)
                val dashStroke = Stroke(
                    width = strokePx,
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())),
                )
                val hairlinePx = 0.5.dp.toPx()
                val gridColor = if (highContrast) tokens.borderGraticule.copy(alpha = 0.50f) else tokens.borderGraticuleFaint
                val fillAlpha = if (highContrast) 0.22f else 0.14f

                val warmBrush = Brush.verticalGradient(
                    colors = listOf(tokens.signalFoodWarm.copy(alpha = fillAlpha), Color.Transparent),
                    startY = 0f,
                    endY = h,
                )
                val coolBrush = Brush.verticalGradient(
                    colors = listOf(tokens.signalBurnCool.copy(alpha = fillAlpha), Color.Transparent),
                    startY = 0f,
                    endY = h,
                )

                val gridYs = floatArrayOf(h * 0.25f, h * 0.50f, h * 0.75f, h)
                val xRuleFracs = floatArrayOf(0f, 6f / FLUX_AXIS_HOURS, 12f / FLUX_AXIS_HOURS, 1f)
                val maxTickOrigin = Offset((w - maxLayout.size.width).coerceAtLeast(plotW), 0f)
                val midTickOrigin = Offset((w - midLayout.size.width).coerceAtLeast(plotW), ((h - midLayout.size.height) * 0.5f).coerceAtLeast(0f))
                val zeroTickOrigin = Offset((w - zeroLayout.size.width).coerceAtLeast(plotW), (h - zeroLayout.size.height).coerceAtLeast(0f))
                val dotRadius = 3.5.dp.toPx()
                val totalMarkerWidth = 10.dp.toPx()

                onDrawBehind {
                    drawRect(color = tokens.surfaceVoid)
                    for (gy in gridYs) {
                        drawLine(gridColor, Offset(0f, gy), Offset(plotW, gy), strokeWidth = hairlinePx)
                    }
                    if (hasTimeSeries) {
                        for (fx in xRuleFracs) {
                            val gx = xFor(fx)
                            drawLine(gridColor, Offset(gx, 0f), Offset(gx, h), strokeWidth = hairlinePx)
                        }
                    }

                    if (hasBurnCurve) {
                        drawPath(coolFillPath, brush = coolBrush)
                    }
                    if (hasIntakeCurve) {
                        drawPath(warmFillPath, brush = warmBrush)
                    }
                    if (hasBurnCurve) {
                        drawPath(coolLinePath, color = tokens.signalBurnCool, style = lineStroke)
                        projectionPath?.let { p ->
                            drawPath(p, color = tokens.signalBurnCool.copy(alpha = 0.65f), style = dashStroke)
                        }
                    } else if (safeBurn > 0f) {
                        // Totals-only burn: plot an honest right-edge day total marker instead of a synthetic ramp.
                        val byTotal = yFor(safeBurn)
                        drawLine(
                            color = tokens.signalBurnCool.copy(alpha = 0.72f),
                            start = Offset((plotW - totalMarkerWidth).coerceAtLeast(0f), byTotal),
                            end = Offset(plotW, byTotal),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round,
                        )
                        drawCircle(tokens.signalBurnCool, radius = dotRadius, center = Offset(plotW, byTotal))
                    }
                    if (hasIntakeCurve) {
                        drawPath(warmLinePath, color = tokens.signalFoodWarm, style = lineStroke)
                    } else if (safeIntake > 0f) {
                        val iyTotal = yFor(safeIntake)
                        drawLine(
                            color = tokens.signalFoodWarm.copy(alpha = 0.72f),
                            start = Offset((plotW - totalMarkerWidth).coerceAtLeast(0f), iyTotal),
                            end = Offset(plotW, iyTotal),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round,
                        )
                        drawCircle(tokens.signalFoodWarm, radius = dotRadius, center = Offset(plotW, iyTotal))
                    }

                    if (hasTimeSeries) {
                        scrubState.value?.let { f ->
                            val sx = xFor(f)
                            drawLine(tokens.contentPrimary.copy(alpha = 0.75f), Offset(sx, 0f), Offset(sx, h), strokeWidth = hairlinePx * 2f)
                            if (hasBurnCurve) {
                                val by = yFor(evaluateFluxLinearAt(burnCurve, f))
                                drawCircle(tokens.signalBurnCool, radius = dotRadius, center = Offset(sx, by))
                            }
                            if (hasIntakeCurve) {
                                val iy = yFor(evaluateFluxStepAt(intakeCurve, f))
                                drawCircle(tokens.signalFoodWarm, radius = dotRadius, center = Offset(sx, iy))
                            }
                        }
                    }

                    drawText(maxLayout, topLeft = maxTickOrigin)
                    drawText(midLayout, topLeft = midTickOrigin)
                    drawText(zeroLayout, topLeft = zeroTickOrigin)
                }
            }
    }

    val scrubReadout = if (!hasTimeSeries) {
        null
    } else {
        scrubFraction?.let { frac ->
            val totalSec = FLUX_AXIS_START_HOUR * 3600L + (frac * FLUX_AXIS_HOURS * 3600f).roundToLong()
            val clock = dates.time(LocalTime.ofSecondOfDay(totalSec.coerceIn(0L, 86_399L)))
            val eatenAt = formatFluxKcal(evaluateFluxStepAt(intakeCurve, frac))
            val burnedAt = formatFluxKcal(evaluateFluxLinearAt(burnCurve, frac))
            when {
                hasIntakeCurve && hasBurnCurve -> "$clock · Eaten $eatenAt · Burned $burnedAt kcal"
                hasIntakeCurve -> "$clock · Eaten $eatenAt kcal · Burned ${formatFluxKcal(safeBurn)} day total"
                else -> "$clock · Burned $burnedAt kcal · Eaten ${formatFluxKcal(safeIntake)} day total"
            }
        }
    }

    val restReadout = when {
        hasIntakeCurve && hasBurnCurve -> "Eaten ${formatFluxKcal(safeIntake)} · Burned ${formatFluxKcal(safeBurn)} kcal"
        hasIntakeCurve -> "Eaten ${formatFluxKcal(safeIntake)} · Burned ${formatFluxKcal(safeBurn)} · day total"
        hasBurnCurve -> "Eaten ${formatFluxKcal(safeIntake)} day total · Burned ${formatFluxKcal(safeBurn)} kcal"
        else -> "Eaten ${formatFluxKcal(safeIntake)} · Burned ${formatFluxKcal(safeBurn)} · day totals"
    }

    val scrubModifiers = if (hasTimeSeries) {
        Modifier
            .pointerInput(intakeCurve, burnCurve) {
                detectTapGestures { pos ->
                    val w = size.width.coerceAtLeast(1).toFloat()
                    val tapped = (pos.x / w).coerceIn(0f, 1f)
                    val current = scrubState.value
                    scrubFraction = if (current != null && abs(current - tapped) < 0.04f) null else tapped
                }
            }
            .pointerInput(intakeCurve, burnCurve) {
                detectHorizontalDragGestures(
                    onDragStart = { pos ->
                        val w = size.width.coerceAtLeast(1).toFloat()
                        scrubFraction = (pos.x / w).coerceIn(0f, 1f)
                    },
                    onHorizontalDrag = { change, _ ->
                        val w = size.width.coerceAtLeast(1).toFloat()
                        scrubFraction = (change.position.x / w).coerceIn(0f, 1f)
                        change.consume()
                    },
                )
            }
    } else {
        Modifier
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                modifier = Modifier
                    .weight(1f)
                    .semantics(mergeDescendants = true) {
                        contentDescription = "Eaten and Burned series key"
                    },
            ) {
                Box(Modifier.size(6.dp).background(tokens.signalFoodWarm, CircleShape))
                Text("Eaten", style = tickStyle, maxLines = 1)
                Text("·", style = tickStyle, maxLines = 1)
                Box(Modifier.size(6.dp).background(tokens.signalBurnCool, CircleShape))
                Text("Burned", style = tickStyle, maxLines = 1)
            }
            Spacer(Modifier.width(GooseSpacing.S8))
            Text(
                text = "kcal",
                style = tickStyle,
                maxLines = 1,
            )
        }
        Text(
            text = scrubReadout ?: restReadout,
            style = GooseType.Coordinate.copy(
                color = if (scrubReadout != null) tokens.contentPrimary else tokens.contentSecondary,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 148.dp)
                .semantics {
                    contentDescription = "Day energy balance $inPct percent eaten to $outPct percent burned"
                }
                .then(scrubModifiers)
                .then(plotModifier),
        )
        if (hasTimeSeries) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = GooseSpacing.S32),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                listOf(6, 12, 18, 23).forEach { hour ->
                    Text(
                        text = dates.hourLabel(hour),
                        style = tickStyle,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private const val FLUX_WARM_CONTOURS = 14
private const val FLUX_COOL_CONTOURS = 20
internal const val FLUX_EQUILIBRIUM_FIELD_TAG = "thermal_flux_equilibrium_field"

/**
 * Contour baselines (px) for the equilibrium field: [FLUX_WARM_CONTOURS] warm intake lines stacked from the top edge
 * down to the horizon, [FLUX_COOL_CONTOURS] cool burn lines from the bottom edge up to it. The last line of each set
 * sits on the horizon, so both fields meet there. Only the two day totals place the horizon; there is no time axis.
 */
internal fun thermalFluxContourBaselines(heightPx: Float, intakeKcal: Float, burnKcal: Float): Pair<FloatArray, FloatArray> {
    val h = heightPx.coerceAtLeast(0f)
    val eq = h * computeFluxInterfaceY(intakeKcal, burnKcal)
    val warm = FloatArray(FLUX_WARM_CONTOURS) { i -> eq * i / (FLUX_WARM_CONTOURS - 1f) }
    val cool = FloatArray(FLUX_COOL_CONTOURS) { j -> h - (h - eq) * j / (FLUX_COOL_CONTOURS - 1f) }
    return warm to cool
}

/**
 * `r206` Thermal Flux equilibrium field: a warm intake field above and a cool strap-burn field below meet at a
 * luminous horizon placed by `intake / (intake + burn)`, with the net balance figure centred on it. Driven only by
 * the day's two totals: it has no time axis, so it never invents meal times or an intraday burn ramp (timed series
 * live on the Energy tab). Paints no background of its own, so Pure OLED stays `#000000`; the wave always holds
 * still at `t = 0` (0 fps while idle).
 */
@Composable
fun ThermalFluxEquilibriumField(
    intakeKcal: Float,
    burnKcal: Float,
    figure: String,
    caption: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val highContrast = LocalGooseHighContrast.current
    val textMeasurer = rememberTextMeasurer()
    val safeIntake = if (intakeKcal.isFinite()) intakeKcal.coerceAtLeast(0f) else 0f
    val safeBurn = if (burnKcal.isFinite()) burnKcal.coerceAtLeast(0f) else 0f
    val (inPct, outPct) = computeEquilibriumRatio(safeIntake, safeBurn)

    // Held at t = 0: a static ledger figure does not earn a per-frame contour redraw (battery).
    val phase = rememberFieldClock(frozen = true)

    val labelStyle = remember(tokens) { GooseType.Coordinate.copy(color = tokens.contentSecondary) }
    val fieldModifier = remember(safeIntake, safeBurn, inPct, outPct, tokens, highContrast, labelStyle, textMeasurer) {
        Modifier.drawWithCache {
            val w = size.width.coerceAtLeast(1f)
            val h = size.height.coerceAtLeast(1f)
            val (warmYs, coolYs) = thermalFluxContourBaselines(h, safeIntake, safeBurn)
            val eq = warmYs.last()
            val unit = 1.dp.toPx()
            val stepPx = 3.dp.toPx()
            val alphaBoost = if (highContrast) 1.4f else 1f
            val warm = tokens.signalFoodWarm
            val cool = tokens.signalBurnCool
            val glowHalf = 26.dp.toPx()
            val glow = Brush.verticalGradient(
                0f to warm.copy(alpha = 0f),
                0.5f to tokens.contentPrimary.copy(alpha = 0.18f),
                1f to cool.copy(alpha = 0f),
                startY = eq - glowHalf,
                endY = eq + glowHalf,
            )
            val intakeLayout = textMeasurer.measure("intake", style = labelStyle.copy(color = warm), maxLines = 1)
            val burnLayout = textMeasurer.measure("burn", style = labelStyle.copy(color = cool), maxLines = 1)
            val edge = GooseSpacing.S8.toPx()
            val warmColors = Array(warmYs.size) { i -> warm.copy(alpha = ((0.05f + i / (FLUX_WARM_CONTOURS - 1f) * 0.35f) * alphaBoost).coerceAtMost(1f)) }
            val warmStrokes = Array(warmYs.size) { i -> Stroke(width = (0.5f + i / (FLUX_WARM_CONTOURS - 1f) * 0.9f) * unit) }
            val coolColors = Array(coolYs.size) { j -> cool.copy(alpha = ((0.04f + j / (FLUX_COOL_CONTOURS - 1f) * 0.30f) * alphaBoost).coerceAtMost(1f)) }
            val coolStrokes = Array(coolYs.size) { j -> Stroke(width = (0.5f + j / (FLUX_COOL_CONTOURS - 1f) * 0.9f) * unit) }
            val horizonColor = tokens.contentPrimary.copy(alpha = 0.9f)
            val horizonStroke = Stroke(width = 0.8f * unit)
            val glowSize = androidx.compose.ui.geometry.Size(w, glowHalf * 2f)
            val path = Path()

            fun contour(baseY: Float, f: Float, t: Float, phaseIndex: Int, warmSide: Boolean) {
                path.rewind()
                var x = 0f
                while (true) {
                    val xd = x / unit
                    val a = if (warmSide) {
                        (1.5f + f * 9f) * sin(xd / 38f + t * 0.6f + phaseIndex * 0.7f) + f * 3f * sin(xd / 17f - t * 0.9f)
                    } else {
                        (1.5f + f * 9f) * sin(xd / 41f - t * 0.5f + phaseIndex * 0.6f) + f * 3f * sin(xd / 19f + t * 0.8f)
                    }
                    val y = (baseY + a * unit).coerceIn(0f, h)
                    if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                    if (x >= w) break
                    x = (x + stepPx).coerceAtMost(w)
                }
            }

            onDrawBehind {
                val t = phase.value
                warmYs.forEachIndexed { i, y0 ->
                    contour(y0, i / (FLUX_WARM_CONTOURS - 1f), t, i, warmSide = true)
                    drawPath(path, color = warmColors[i], style = warmStrokes[i])
                }
                coolYs.forEachIndexed { j, y1 ->
                    contour(y1, j / (FLUX_COOL_CONTOURS - 1f), t, j, warmSide = false)
                    drawPath(path, color = coolColors[j], style = coolStrokes[j])
                }
                drawRect(glow, topLeft = Offset(0f, eq - glowHalf), size = glowSize)
                path.rewind()
                var x = 0f
                while (true) {
                    val xd = x / unit
                    val y = eq + 2f * unit * sin(xd / 30f + t) * sin(xd / 13f - t * 1.3f)
                    if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                    if (x >= w) break
                    x = (x + stepPx).coerceAtMost(w)
                }
                drawPath(path, color = horizonColor, style = horizonStroke)
                drawText(intakeLayout, topLeft = Offset(edge, edge))
                drawText(burnLayout, topLeft = Offset(w - burnLayout.size.width - edge, h - burnLayout.size.height - edge))
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 180.dp)
            .testTag(FLUX_EQUILIBRIUM_FIELD_TAG)
            .semantics(mergeDescendants = true) {
                contentDescription = "Energy balance $figure kcal, $inPct percent eaten to $outPct percent burned. $caption"
            }
            .then(fieldModifier),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.Bottom) {
                // The Monument figure clamps its font scale like every other Monument readout.
                GooseOdometer(text = figure, style = GooseType.Monument, color = tokens.contentPrimary)
                Spacer(Modifier.width(GooseSpacing.S8))
                Text(
                    "kcal",
                    style = GooseType.MonumentUnit.copy(color = tokens.contentSecondary),
                    modifier = Modifier.padding(bottom = GooseSpacing.S4),
                    maxLines = 1,
                )
            }
            // The in : out share rides the caption, never the horizon, so it cannot cross the figure (A-04).
            Text(
                "$caption · $inPct\u00A0:\u00A0$outPct",
                style = GooseType.Coordinate.copy(color = tokens.contentSecondary),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
