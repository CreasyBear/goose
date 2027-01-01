package com.noop.ui.designsystem

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/**
 * Focal dot-matrix numeral that keeps the `5×7` matrix face at large accessibility scales (`fontScale >= 1.3f`) by
 * clamping the numeral's scale, shrinking horizontally if needed to fit narrow widths without wrapping or clipping,
 * and placing [unit] beneath it at full user font scale. Below `1.3x`, delegates to [GooseNumeral].
 *
 * Kept as it is for screens not rebuilt yet. New code calls `GooseFigure`, which has one limit for larger text.
 */
@Composable
fun GooseFittedDotMatrixNumeral(
    value: String,
    unit: String,
    sizeSp: Int,
    spoken: String,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    if (density.fontScale >= 1.3f) {
        val tokens = GooseTheme.tokens
        val baseFontSp = sizeSp * 0.72f
        val clampedScale = clampedMonumentFontScale(density.fontScale)
        Column(modifier) {
            BoxWithConstraints {
                val baseEmPx = baseFontSp * density.density * clampedScale
                val baseLayout = layoutDotMatrix(value, baseEmPx)
                val shrinkFactor = if (baseLayout != null && constraints.hasBoundedWidth && baseLayout.widthPx > constraints.maxWidth) {
                    (constraints.maxWidth / baseLayout.widthPx).coerceAtLeast(0.65f)
                } else 1f
                val heroFontSp = GooseType.HeroTile.fontSize.value.coerceAtLeast(1f)
                val effectiveScale = (baseFontSp * shrinkFactor / heroFontSp) * clampedScale
                CompositionLocalProvider(LocalDensity provides Density(density.density, effectiveScale)) {
                    GooseDotMatrixText(
                        text = value,
                        style = GooseType.HeroTile,
                        color = tokens.contentPrimary,
                        semanticText = spoken,
                    )
                }
            }
            CoreText(unit, role = GooseType.UnitMedium, color = tokens.contentSecondary)
        }
    } else {
        GooseNumeral(
            value = value,
            unit = unit,
            type = Core14Type.Focal(sizeSp),
            spoken = spoken,
            modifier = modifier,
        )
    }
}
