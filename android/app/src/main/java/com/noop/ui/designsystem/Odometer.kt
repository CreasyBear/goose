package com.noop.ui.designsystem

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

internal fun widestDigitAdvancePx(advancesPx: IntArray): Int {
    var widest = 0
    for (advance in advancesPx) {
        if (advance > widest) widest = advance
    }
    return widest
}

/**
 * Tabular-locked odometer readout that prevents horizontal jitter on proportional faces by
 * pinning every digit cell `'0'..'9'` to the widest measured digit advance, and rolls changed
 * digits vertically along a `0..9` strip using [GooseMotion.settle] (snapping under reduced motion).
 */
@Composable
fun GooseOdometer(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = GooseType.Monument,
    color: Color = GooseTheme.tokens.contentPrimary,
    clampMonumentScale: Boolean = (style.fontSize == GooseType.Monument.fontSize),
    liveRegionPolite: Boolean = false,
) {
    val baseDensity = LocalDensity.current
    val effectiveDensity = if (clampMonumentScale) {
        val clamped = clampedMonumentFontScale(baseDensity.fontScale)
        if (clamped == baseDensity.fontScale) baseDensity else Density(baseDensity.density, clamped)
    } else {
        baseDensity
    }
    CompositionLocalProvider(LocalDensity provides effectiveDensity) {
        val reducedMotion = LocalGooseReducedMotion.current
        val density = LocalDensity.current
        val textMeasurer = rememberTextMeasurer()
        val resolvedStyle = remember(style, color) { style.copy(color = color) }

        val (slotWidthPx, slotHeightPx) = remember(
            textMeasurer,
            resolvedStyle,
            density.density,
            density.fontScale,
        ) {
            val advances = IntArray(10) { digit ->
                textMeasurer.measure(
                    text = digit.toString(),
                    style = resolvedStyle,
                    maxLines = 1,
                ).size.width
            }
            val widest = widestDigitAdvancePx(advances)
            val height = textMeasurer.measure(
                text = "0",
                style = resolvedStyle,
                maxLines = 1,
            ).size.height
            widest to height
        }

        val slotWidthDp = with(density) { slotWidthPx.toDp() }
        val slotHeightDp = with(density) { slotHeightPx.toDp() }

        Row(
            modifier = modifier.semantics(mergeDescendants = true) {
                contentDescription = text
                if (liveRegionPolite) {
                    liveRegion = LiveRegionMode.Polite
                }
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (index in text.indices) {
                val ch = text[index]
                key(index) {
                    if (ch in '0'..'9') {
                        val digit = ch - '0'
                        val anim = remember { Animatable(digit.toFloat()) }
                        LaunchedEffect(digit, reducedMotion) {
                            val target = digit.toFloat()
                            if (anim.value != target) {
                                anim.animateTo(
                                    targetValue = target,
                                    animationSpec = GooseMotion.specOrSnap(reducedMotion, GooseMotion.settle),
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .width(slotWidthDp)
                                .height(slotHeightDp)
                                .clipToBounds()
                                .clearAndSetSemantics {},
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Column(
                                modifier = Modifier
                                    .wrapContentHeight(align = Alignment.Top, unbounded = true)
                                    .offset { IntOffset(x = 0, y = -(anim.value * slotHeightPx).roundToInt()) },
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                for (d in 0..9) {
                                    Box(
                                        modifier = Modifier
                                            .width(slotWidthDp)
                                            .height(slotHeightDp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = d.toString(),
                                            style = resolvedStyle,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.wrapContentWidth(unbounded = true),
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .height(slotHeightDp)
                                .clearAndSetSemantics {},
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = ch.toString(),
                                style = resolvedStyle,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}
