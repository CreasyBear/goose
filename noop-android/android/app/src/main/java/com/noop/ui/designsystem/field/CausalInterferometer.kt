package com.noop.ui.designsystem.field

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.biohack.CausalInterferometerMath
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.LocalGooseReducedMotion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

// R6-01b-6: the pure statistics live in `:biohack-core` (`com.noop.biohack.CausalInterferometerMath`), the one JVM source
// Swift ports. These names keep every existing caller compiling unchanged; rendering below is untouched.
typealias MetricPolarity = com.noop.biohack.MetricPolarity
typealias EffectSignalTone = com.noop.biohack.EffectSignalTone
typealias WelchEffectSummary = com.noop.biohack.WelchEffectSummary
typealias InterferometerTabSeries = com.noop.biohack.InterferometerTabSeries
typealias AdjustedInterferometerEffect = com.noop.biohack.AdjustedInterferometerEffect

const val INTERFEROMETER_MIN_NIGHTS = CausalInterferometerMath.MIN_NIGHTS
private const val INTERFEROMETER_MORPH_MS = 420
internal const val KDE_GRID_SIZE = 64

/**
 * A KDE computed before composition (Swift `goose.doseDetailCore`): the grid and the two arms' densities on it, each
 * [KDE_GRID_SIZE] long. The interferometer draws it as is instead of evaluating its own.
 *
 * Framing differs on purpose (review R6-02c-2 N-1): Swift's grid spans `[min − 3·bw_with, max + 3·bw_with]` (1 when the
 * with-arm bandwidth is not positive), while the page's own rule, still used for the other tabs, pads by
 * `max(2.2·max(bw_with, bw_without), 0.14·span, 0.5)`. The densities are the same Silverman KDE; the rugs and the band
 * use the grid's own domain, so only the x framing of the first tab changes.
 */
class InterferometerKde(val grid: FloatArray, val with: FloatArray, val without: FloatArray) {
    val usable: Boolean
        get() = grid.size == KDE_GRID_SIZE && with.size == KDE_GRID_SIZE && without.size == KDE_GRID_SIZE &&
            grid.first().isFinite() && grid.last().isFinite() && grid.last() > grid.first()
}

fun silvermanBandwidth(samples: FloatArray): Float = CausalInterferometerMath.silvermanBandwidth(samples)

fun evaluateSilvermanKde(samples: FloatArray, grid: FloatArray): FloatArray =
    CausalInterferometerMath.evaluateSilvermanKde(samples, grid)

fun computeWelchEffect(
    withDose: FloatArray,
    withoutDose: FloatArray,
    polarity: MetricPolarity,
): WelchEffectSummary = CausalInterferometerMath.computeWelchEffect(withDose, withoutDose, polarity)

fun computeAdjustedInterferometerEffects(
    tabs: List<InterferometerTabSeries>,
    minWithNights: Int = INTERFEROMETER_MIN_NIGHTS,
    alpha: Double = 0.05,
): Map<String, AdjustedInterferometerEffect> = CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs, minWithNights, alpha)

fun resolveEffectToneColor(tone: EffectSignalTone, tokens: GooseTokens): Color = when (tone) {
    EffectSignalTone.NEUTRAL_SILVER -> tokens.signalNeutralSilver
    EffectSignalTone.FAVORABLE_EMERALD -> tokens.signalRecoveryHigh
    EffectSignalTone.UNFAVORABLE_AMBER -> tokens.signalAmber
}

private const val SNAP_WITH_NORM = 0
private const val SNAP_WITHOUT_NORM = 1
private const val SNAP_WITH_RUG = 2
private const val SNAP_WITHOUT_RUG = 3
private const val SNAP_FRACS = 4

private data class InterferometerSnapshot(
    val summary: WelchEffectSummary,
    val ciLow: Float,
    val ciHigh: Float,
    val effectAbsMax: Float,
    val isPowered: Boolean,
    val tone: EffectSignalTone,
    val arrays: Array<FloatArray>,
)

private fun blendInterferometerSnapshots(
    from: InterferometerSnapshot,
    to: InterferometerSnapshot,
    fraction: Float,
): InterferometerSnapshot {
    val f = fraction.coerceIn(0f, 1f)
    val a = from.arrays
    val b = to.arrays
    val blendedWith = FloatArray(a[SNAP_WITH_NORM].size) { i -> lerp(a[SNAP_WITH_NORM][i], b[SNAP_WITH_NORM][i], f) }
    val blendedWithout = FloatArray(a[SNAP_WITHOUT_NORM].size) { i -> lerp(a[SNAP_WITHOUT_NORM][i], b[SNAP_WITHOUT_NORM][i], f) }
    val blendedFracs = floatArrayOf(
        lerp(a[SNAP_FRACS][0], b[SNAP_FRACS][0], f),
        lerp(a[SNAP_FRACS][1], b[SNAP_FRACS][1], f),
        lerp(a[SNAP_FRACS][2], b[SNAP_FRACS][2], f),
    )
    return to.copy(
        arrays = arrayOf(
            blendedWith,
            blendedWithout,
            b[SNAP_WITH_RUG],
            b[SNAP_WITHOUT_RUG],
            blendedFracs,
        ),
    )
}

private fun buildInterferometerSnapshot(
    withSamples: FloatArray,
    withoutSamples: FloatArray,
    polarity: MetricPolarity,
    adjustedEffect: AdjustedInterferometerEffect?,
    precomputedKde: InterferometerKde? = null,
): InterferometerSnapshot {
    val summary = adjustedEffect?.welch ?: computeWelchEffect(withSamples, withoutSamples, polarity)
    val ciLow = adjustedEffect?.adjustedCiLow ?: summary.ciLow
    val ciHigh = adjustedEffect?.adjustedCiHigh ?: summary.ciHigh
    val isPowered = adjustedEffect?.isPowered ?: (summary.nWith >= INTERFEROMETER_MIN_NIGHTS && summary.nWith >= 2 && summary.nWithout >= 2)
    val tone = adjustedEffect?.tone ?: if (isPowered) summary.tone else EffectSignalTone.NEUTRAL_SILVER

    val finiteWith = withSamples.filter { it.isFinite() }
    val finiteWithout = withoutSamples.filter { it.isFinite() }
    val combined = finiteWith + finiteWithout

    val kde = precomputedKde?.takeIf { it.usable }
    val (domMin, domMax) = if (kde != null) {
        kde.grid.first() to kde.grid.last()
    } else if (combined.isEmpty()) {
        0f to 1f
    } else {
        val lo = combined.min()
        val hi = combined.max()
        val span = (hi - lo).coerceAtLeast(0f)
        val bw = max(
            if (finiteWith.size >= 2) silvermanBandwidth(withSamples) else 0f,
            if (finiteWithout.size >= 2) silvermanBandwidth(withoutSamples) else 0f,
        )
        val pad = max(bw * 2.2f, max(span * 0.14f, 0.5f))
        (lo - pad) to (hi + pad)
    }

    val domSpan = (domMax - domMin).coerceAtLeast(1e-4f)
    val grid = FloatArray(KDE_GRID_SIZE) { idx ->
        domMin + domSpan * (idx.toFloat() / (KDE_GRID_SIZE - 1))
    }
    val rawWith = kde?.with ?: evaluateSilvermanKde(withSamples, grid)
    val rawWithout = kde?.without ?: evaluateSilvermanKde(withoutSamples, grid)
    val peak = max(rawWith.maxOrNull() ?: 0f, rawWithout.maxOrNull() ?: 0f).coerceAtLeast(1e-6f)

    val withNorm = FloatArray(KDE_GRID_SIZE) { i -> (rawWith[i] / peak).coerceIn(0f, 1f) }
    val withoutNorm = FloatArray(KDE_GRID_SIZE) { i -> (rawWithout[i] / peak).coerceIn(0f, 1f) }

    val withRugs = FloatArray(finiteWith.size) { i -> ((finiteWith[i] - domMin) / domSpan).coerceIn(0f, 1f) }
    val withoutRugs = FloatArray(finiteWithout.size) { i -> ((finiteWithout[i] - domMin) / domSpan).coerceIn(0f, 1f) }

    val effectAbsMax = max(
        abs(ciLow),
        max(abs(ciHigh), abs(summary.meanDiff)),
    ).coerceAtLeast(1f) * 1.2f

    fun effectToFraction(v: Float): Float = (0.5f + 0.5f * (v / effectAbsMax)).coerceIn(0f, 1f)

    return InterferometerSnapshot(
        summary = summary,
        ciLow = ciLow,
        ciHigh = ciHigh,
        effectAbsMax = effectAbsMax,
        isPowered = isPowered,
        tone = tone,
        arrays = arrayOf(
            withNorm,
            withoutNorm,
            withRugs,
            withoutRugs,
            floatArrayOf(effectToFraction(ciLow), effectToFraction(summary.meanDiff), effectToFraction(ciHigh)),
        ),
    )
}

private fun lerp(a: Float, b: Float, f: Float): Float = a + (b - a) * f

private fun populateWavePaths(
    strokePath: Path,
    fillPath: Path,
    curveA: FloatArray,
    curveB: FloatArray,
    blend: Float,
    leftX: Float,
    plotW: Float,
    baselineY: Float,
    plotH: Float,
) {
    strokePath.rewind()
    fillPath.rewind()
    val count = curveA.size
    if (count == 0) return

    var prevX = leftX
    var prevY = baselineY - lerp(curveA[0], curveB[0], blend) * plotH
    strokePath.moveTo(prevX, prevY)
    fillPath.moveTo(leftX, baselineY)
    fillPath.lineTo(prevX, prevY)

    for (i in 1 until count) {
        val x = leftX + (i.toFloat() / (count - 1)) * plotW
        val y = baselineY - lerp(curveA[i], curveB[i], blend) * plotH
        val midX = 0.5f * (prevX + x)
        val midY = 0.5f * (prevY + y)
        strokePath.quadraticBezierTo(prevX, prevY, midX, midY)
        fillPath.quadraticBezierTo(prevX, prevY, midX, midY)
        prevX = x
        prevY = y
    }
    strokePath.lineTo(prevX, prevY)
    fillPath.lineTo(prevX, prevY)
    fillPath.lineTo(leftX + plotW, baselineY)
    fillPath.close()
}

private fun DrawScope.drawRugTicks(
    fractions: FloatArray,
    padX: Float,
    plotW: Float,
    baselineY: Float,
    deltaY: Float,
    color: Color,
    strokeWidth: Float,
) {
    for (rx in fractions) {
        val x = padX + rx * plotW
        drawLine(
            color = color,
            start = Offset(x, baselineY),
            end = Offset(x, baselineY + deltaY),
            strokeWidth = strokeWidth,
        )
    }
}

private fun signedEffectText(value: Float): String {
    if (!value.isFinite()) return "0"
    val tenths = (value * 10f).roundToInt()
    if (tenths != 0) {
        val mag = abs(tenths)
        val digits = if (mag % 10 == 0) "${mag / 10}" else "${mag / 10}.${mag % 10}"
        return (if (tenths > 0) "+" else "−") + digits
    }
    val hundredths = (value * 100f).roundToInt()
    if (hundredths != 0) {
        val mag = abs(hundredths)
        val digits = "0.${mag.toString().padStart(2, '0')}"
        return (if (hundredths > 0) "+" else "−") + digits
    }
    return "0"
}

/**
 * Causal probability interferometer: dual Silverman KDE probability waves (`with` vs `without`)
 * with baseline hairtick rugs, paired above a zero-centered `95% likely range` effect axis colored
 * strictly by [resolveEffectToneColor] (neutral silver when underpowered or not significant).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CausalInterferometer(
    metricLabel: String,
    unit: String,
    withSamples: FloatArray,
    withoutSamples: FloatArray,
    compoundColor: Color,
    polarity: MetricPolarity = MetricPolarity.HIGHER_IS_FAVORABLE,
    modifier: Modifier = Modifier,
    adjustedEffect: AdjustedInterferometerEffect? = null,
    /** A KDE computed off main (Swift); null evaluates one here from the samples. */
    precomputedKde: InterferometerKde? = null,
) {
    val tokens = GooseTheme.tokens
    val reducedMotion = LocalGooseReducedMotion.current
    val highContrast = LocalGooseHighContrast.current

    val withKey = remember(withSamples) { withSamples.toList() }
    val withoutKey = remember(withoutSamples) { withoutSamples.toList() }
    val targetSnapshot = remember(withKey, withoutKey, polarity, adjustedEffect, precomputedKde) {
        buildInterferometerSnapshot(withSamples, withoutSamples, polarity, adjustedEffect, precomputedKde)
    }

    var previousSnapshot by remember { mutableStateOf(targetSnapshot) }
    var activeTarget by remember { mutableStateOf(targetSnapshot) }
    val morph = remember { Animatable(1f) }

    LaunchedEffect(targetSnapshot, reducedMotion) {
        if (targetSnapshot !== activeTarget) {
            previousSnapshot = blendInterferometerSnapshots(previousSnapshot, activeTarget, morph.value)
            activeTarget = targetSnapshot
            if (reducedMotion) {
                morph.snapTo(1f)
            } else {
                morph.snapTo(0f)
                morph.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = INTERFEROMETER_MORPH_MS, easing = FastOutSlowInEasing),
                )
            }
        } else if (reducedMotion && morph.value < 1f) {
            morph.snapTo(1f)
        }
    }

    val subdued = !targetSnapshot.isPowered || targetSnapshot.tone == EffectSignalTone.NEUTRAL_SILVER
    val targetEffectColor = resolveEffectToneColor(targetSnapshot.tone, tokens)
    val effectColorState = animateColorAsState(
        targetValue = targetEffectColor,
        animationSpec = if (reducedMotion) snap() else tween(INTERFEROMETER_MORPH_MS, easing = FastOutSlowInEasing),
        label = "interferometerEffectColor",
    )

    val summary = targetSnapshot.summary
    val signedLow = signedEffectText(targetSnapshot.ciLow)
    val signedHigh = signedEffectText(targetSnapshot.ciHigh)
    val trimmedUnit = unit.trim()
    val unitSuffix = when {
        trimmedUnit.isEmpty() -> ""
        trimmedUnit == "%" -> "%"
        else -> " $trimmedUnit"
    }
    val caption = "$metricLabel · ${summary.nWith} vs ${summary.nWithout} · $signedLow..$signedHigh$unitSuffix"

    val kdeDraw = remember(previousSnapshot, activeTarget, compoundColor, subdued, highContrast, tokens) {
        Modifier.drawWithCache {
            val padX = 8.dp.toPx()
            val plotW = (size.width - padX * 2f).coerceAtLeast(1f)
            val baselineY = size.height - 8.dp.toPx()
            val plotH = (baselineY - 8.dp.toPx()).coerceAtLeast(1f)

            val withStrokePath = Path()
            val withFillPath = Path()
            val withoutStrokePath = Path()
            val withoutFillPath = Path()

            val hairlinePx = 0.5.dp.toPx()
            val rugStrokePx = 0.75.dp.toPx()
            val rugLenPx = 4.dp.toPx()
            val withoutStroke = Stroke(width = if (highContrast) 1.5.dp.toPx() else 1.1.dp.toPx(), cap = StrokeCap.Butt)
            val withCoreStroke = Stroke(width = if (highContrast) 1.8.dp.toPx() else 1.4.dp.toPx(), cap = StrokeCap.Butt)
            val withSubduedStroke = Stroke(width = if (highContrast) 1.5.dp.toPx() else 1.1.dp.toPx(), cap = StrokeCap.Butt)
            val withMidGlow = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Butt)
            val withOuterGlow = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Butt)

            val baselineColor = if (highContrast) tokens.borderGraticule else tokens.borderGraticuleFaint
            val withoutLineColor = tokens.contentTertiary.copy(alpha = if (highContrast) 0.95f else 0.80f)
            val withSubduedColor = tokens.signalNeutralSilver.copy(alpha = if (highContrast) 0.90f else 0.72f)
            val withoutFillBrush = Brush.verticalGradient(
                colors = listOf(tokens.contentTertiary.copy(alpha = 0.12f), Color.Transparent),
                startY = 8.dp.toPx(),
                endY = baselineY,
            )
            val withFillBrush = Brush.verticalGradient(
                colors = listOf(compoundColor.copy(alpha = 0.20f), Color.Transparent),
                startY = 8.dp.toPx(),
                endY = baselineY,
            )
            val withRugColor = if (subdued) tokens.signalNeutralSilver else compoundColor
            val drawKdeCurves = minOf(summary.nWith, summary.nWithout) >= 5

            onDrawBehind {
                val p = morph.value.coerceIn(0f, 1f)

                drawLine(
                    color = baselineColor,
                    start = Offset(padX, baselineY),
                    end = Offset(padX + plotW, baselineY),
                    strokeWidth = hairlinePx,
                )

                if (drawKdeCurves) {
                    populateWavePaths(
                        strokePath = withoutStrokePath,
                        fillPath = withoutFillPath,
                        curveA = previousSnapshot.arrays[SNAP_WITHOUT_NORM],
                        curveB = activeTarget.arrays[SNAP_WITHOUT_NORM],
                        blend = p,
                        leftX = padX,
                        plotW = plotW,
                        baselineY = baselineY,
                        plotH = plotH,
                    )
                    drawPath(path = withoutFillPath, brush = withoutFillBrush)
                    drawPath(path = withoutStrokePath, color = withoutLineColor, style = withoutStroke)

                    populateWavePaths(
                        strokePath = withStrokePath,
                        fillPath = withFillPath,
                        curveA = previousSnapshot.arrays[SNAP_WITH_NORM],
                        curveB = activeTarget.arrays[SNAP_WITH_NORM],
                        blend = p,
                        leftX = padX,
                        plotW = plotW,
                        baselineY = baselineY,
                        plotH = plotH,
                    )
                    if (subdued) {
                        drawPath(path = withStrokePath, color = withSubduedColor, style = withSubduedStroke)
                    } else {
                        drawPath(path = withFillPath, brush = withFillBrush, blendMode = BlendMode.Plus)
                        drawPath(path = withStrokePath, color = compoundColor.copy(alpha = 0.16f), style = withOuterGlow, blendMode = BlendMode.Plus)
                        drawPath(path = withStrokePath, color = compoundColor.copy(alpha = 0.34f), style = withMidGlow, blendMode = BlendMode.Plus)
                        drawPath(path = withStrokePath, color = compoundColor, style = withCoreStroke)
                    }
                }

                // Hairtick rug points: `without` ticks point downward, `with` ticks point upward.
                val withRugAlpha = if (subdued) 0.55f else 0.85f
                if (p < 0.99f) {
                    val prevAlpha = 1f - p
                    drawRugTicks(previousSnapshot.arrays[SNAP_WITHOUT_RUG], padX, plotW, baselineY, rugLenPx, tokens.contentTertiary.copy(alpha = 0.65f * prevAlpha), rugStrokePx)
                    drawRugTicks(previousSnapshot.arrays[SNAP_WITH_RUG], padX, plotW, baselineY, -rugLenPx, withRugColor.copy(alpha = withRugAlpha * prevAlpha), rugStrokePx)
                }
                if (p > 0.01f) {
                    drawRugTicks(activeTarget.arrays[SNAP_WITHOUT_RUG], padX, plotW, baselineY, rugLenPx, tokens.contentTertiary.copy(alpha = 0.65f * p), rugStrokePx)
                    drawRugTicks(activeTarget.arrays[SNAP_WITH_RUG], padX, plotW, baselineY, -rugLenPx, withRugColor.copy(alpha = withRugAlpha * p), rugStrokePx)
                }
            }
        }
    }

    val axisDraw = remember(previousSnapshot, activeTarget, highContrast, tokens) {
        Modifier.drawWithCache {
            val padX = 8.dp.toPx()
            val trackW = (size.width - padX * 2f).coerceAtLeast(1f)
            val midY = size.height * 0.5f
            val midX = padX + trackW * 0.5f
            val hairlinePx = 0.5.dp.toPx()
            val crosshairStrokePx = 1.dp.toPx()
            val crosshairHalfH = 7.dp.toPx()
            val whiskerStrokePx = 1.5.dp.toPx()
            val dotRadiusPx = 2.dp.toPx()
            val axisColor = if (highContrast) tokens.borderGraticule else tokens.borderGraticuleFaint
            val crosshairColor = tokens.borderGraticule

            onDrawBehind {
                val p = morph.value.coerceIn(0f, 1f)
                val effectColor = effectColorState.value
                val ciLoX = padX + lerp(previousSnapshot.arrays[SNAP_FRACS][0], activeTarget.arrays[SNAP_FRACS][0], p) * trackW
                val ciHiX = padX + lerp(previousSnapshot.arrays[SNAP_FRACS][2], activeTarget.arrays[SNAP_FRACS][2], p) * trackW
                val meanX = padX + lerp(previousSnapshot.arrays[SNAP_FRACS][1], activeTarget.arrays[SNAP_FRACS][1], p) * trackW

                drawLine(
                    color = axisColor,
                    start = Offset(padX, midY),
                    end = Offset(padX + trackW, midY),
                    strokeWidth = hairlinePx,
                )
                drawLine(
                    color = crosshairColor,
                    start = Offset(midX, midY - crosshairHalfH),
                    end = Offset(midX, midY + crosshairHalfH),
                    strokeWidth = crosshairStrokePx,
                )
                drawLine(
                    color = effectColor,
                    start = Offset(ciLoX, midY),
                    end = Offset(ciHiX, midY),
                    strokeWidth = whiskerStrokePx,
                    cap = StrokeCap.Butt,
                )
                drawCircle(
                    color = effectColor,
                    radius = dotRadiusPx,
                    center = Offset(meanX, midY),
                )
            }
        }
    }

    val tickColor = if (highContrast) tokens.contentSecondary else tokens.contentTertiary
    val axisTickStyle = remember(tickColor) { GooseType.Coordinate.copy(color = tickColor) }
    val minTickText = signedEffectText(-targetSnapshot.effectAbsMax)
    val maxTickText = "${signedEffectText(targetSnapshot.effectAbsMax)}$unitSuffix"

    val legendWithColor = if (subdued) tokens.signalNeutralSilver else compoundColor
    val legendWithoutColor = tokens.contentTertiary
    val keyStyle = remember(tokens.contentSecondary) { GooseType.Coordinate.copy(color = tokens.contentSecondary) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S4),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                Box(Modifier.size(6.dp).background(legendWithColor, CircleShape))
                Text(text = "Nights after", style = keyStyle, maxLines = 1)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                Box(Modifier.size(6.dp).background(legendWithoutColor, CircleShape))
                Text(text = "Nights without", style = keyStyle, maxLines = 1)
            }
        }
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(96.dp)
                .then(kdeDraw),
        )
        Spacer(Modifier.height(GooseSpacing.S8))
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .then(axisDraw),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GooseSpacing.S8),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = minTickText, style = axisTickStyle, maxLines = 1)
            Text(text = "0", style = axisTickStyle, maxLines = 1)
            Text(text = maxTickText, style = axisTickStyle, maxLines = 1)
        }
        Spacer(Modifier.height(GooseSpacing.S8))
        Text(
            text = caption,
            style = GooseType.Coordinate.copy(color = tokens.contentTertiary),
        )
    }
}
