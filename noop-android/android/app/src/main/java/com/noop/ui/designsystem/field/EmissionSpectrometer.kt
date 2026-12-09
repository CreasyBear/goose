package com.noop.ui.designsystem.field

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.LocalGooseReducedMotion
import kotlin.math.roundToInt

private const val SPECTROMETER_MAX_FRACTION = 1.15f
private const val SPECTROMETER_TICK_COUNT = 12
private const val SPECTROMETER_TARGET_TICK_INDEX = 10

/**
 * Single macro spectral-emission target and current intake in grams, rendered along an atomic
 * wavelength axis in [EmissionSpectrometer].
 */
@Immutable
data class MacroEmissionSpec(
    val label: String,
    val currentGrams: Float,
    val targetGrams: Float,
    val color: Color,
)

/**
 * Atomic emission spectrometer for macronutrient progress: zero pill bars, zero rounded fills,
 * and zero rings — each macro emits a crisp `1.5.dp` spectral line with a `10.dp` soft additive
 * halo across a calibrated `0%..110%` wavelength axis.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EmissionSpectrometer(
    macros: List<MacroEmissionSpec>,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val highContrast = LocalGooseHighContrast.current
    val reducedMotion = LocalGooseReducedMotion.current

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
    ) {
        macros.forEach { macro ->
            key(macro.label) {
                val safeCurrent = if (macro.currentGrams.isFinite()) macro.currentGrams.coerceAtLeast(0f) else 0f
                val safeTarget = if (macro.targetGrams.isFinite()) macro.targetGrams.coerceAtLeast(0f) else 0f
                val rawRatio = if (safeTarget > 0f) safeCurrent / safeTarget else 0f
                val pct = (rawRatio * 100f).roundToInt().coerceAtLeast(0)
                val remainingGrams = (safeTarget - safeCurrent).coerceAtLeast(0f).roundToInt()
                val toGo = if (remainingGrams <= 0) "at target" else "$remainingGrams g to go"
                val targetFraction = if (safeTarget > 0f) rawRatio.coerceIn(0f, SPECTROMETER_MAX_FRACTION) else 0f

                val animatedFraction = animateFloatAsState(
                    targetValue = targetFraction,
                    animationSpec = GooseMotion.specOrSnap(reducedMotion, GooseMotion.settle),
                    label = "emissionFraction",
                )

                val axisDraw = remember(macro.color, highContrast, tokens) {
                    Modifier.drawWithCache {
                        val padX = 5.dp.toPx()
                        val trackW = (size.width - padX * 2f).coerceAtLeast(1f)
                        val axisY = size.height * 0.56f
                        val hairlinePx = 0.5.dp.toPx()
                        val targetMarkStrokePx = 1.dp.toPx()
                        val tickTop = axisY - 3.dp.toPx()
                        val tickBottom = axisY + 1.dp.toPx()
                        val targetTop = axisY - 7.dp.toPx()
                        val targetBottom = axisY + 5.dp.toPx()
                        val emissionTop = axisY - 9.dp.toPx()
                        val emissionBottom = axisY + 9.dp.toPx()
                        val emissionStrokePx = 1.5.dp.toPx()
                        val haloHalfPx = 5.dp.toPx()

                        val axisColor = if (highContrast) tokens.borderGraticule else tokens.borderGraticuleFaint
                        val targetMarkColor = tokens.borderGraticule
                        val tickXs = FloatArray(SPECTROMETER_TICK_COUNT) { idx ->
                            val tickFrac = idx * 0.1f
                            padX + (tickFrac / SPECTROMETER_MAX_FRACTION) * trackW
                        }
                        val haloColor = macro.color.copy(alpha = if (highContrast) 0.58f else 0.45f)

                        onDrawBehind {
                            val frac = animatedFraction.value.coerceIn(0f, SPECTROMETER_MAX_FRACTION)
                            val emissionX = padX + (frac / SPECTROMETER_MAX_FRACTION) * trackW

                            drawLine(
                                color = axisColor,
                                start = Offset(padX, axisY),
                                end = Offset(padX + trackW, axisY),
                                strokeWidth = hairlinePx,
                            )

                            for (idx in 0 until SPECTROMETER_TICK_COUNT) {
                                val tx = tickXs[idx]
                                if (idx == SPECTROMETER_TARGET_TICK_INDEX) {
                                    drawLine(
                                        color = targetMarkColor,
                                        start = Offset(tx, targetTop),
                                        end = Offset(tx, targetBottom),
                                        strokeWidth = targetMarkStrokePx,
                                        cap = StrokeCap.Butt,
                                    )
                                } else {
                                    drawLine(
                                        color = axisColor,
                                        start = Offset(tx, tickTop),
                                        end = Offset(tx, tickBottom),
                                        strokeWidth = hairlinePx,
                                        cap = StrokeCap.Butt,
                                    )
                                }
                            }

                            val haloLeft = (emissionX - haloHalfPx).coerceAtLeast(0f)
                            val haloRight = (emissionX + haloHalfPx).coerceAtMost(size.width)
                            if (haloRight > haloLeft) {
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, haloColor, Color.Transparent),
                                        startX = emissionX - haloHalfPx,
                                        endX = emissionX + haloHalfPx,
                                    ),
                                    topLeft = Offset(haloLeft, emissionTop),
                                    size = Size(haloRight - haloLeft, emissionBottom - emissionTop),
                                    blendMode = BlendMode.Plus,
                                )
                            }

                            drawLine(
                                color = macro.color,
                                start = Offset(emissionX, emissionTop),
                                end = Offset(emissionX, emissionBottom),
                                strokeWidth = emissionStrokePx,
                                cap = StrokeCap.Butt,
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {
                            contentDescription = "${macro.label}: ${safeCurrent.roundToInt()} of ${safeTarget.roundToInt()} grams, $pct percent, $toGo"
                        },
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        Row(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = macro.label,
                                style = GooseType.Label.copy(color = tokens.contentPrimary),
                            )
                            Text(
                                text = "${safeCurrent.roundToInt()} / ${safeTarget.roundToInt()} g",
                                style = GooseType.Label.copy(color = tokens.contentSecondary),
                            )
                        }
                        Text(
                            text = "$pct% · $toGo",
                            style = GooseType.Coordinate.copy(color = tokens.contentTertiary),
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                    Spacer(Modifier.height(GooseSpacing.S4))
                    Spacer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(24.dp)
                            .then(axisDraw),
                    )
                }
            }
        }
    }
}
