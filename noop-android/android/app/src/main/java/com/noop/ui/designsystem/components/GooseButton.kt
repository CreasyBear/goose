package com.noop.ui.designsystem.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseReducedMotion

private val ButtonHeight = 52.dp
private val ChevronSize = 16.dp
private const val DESTRUCTIVE_FILL = 0.16f

enum class GooseButtonKind {
    /** White with dark text: the one thing this screen is for. At most one on a screen. */
    Main,

    /** The other choice. */
    Secondary,

    /** Delete, discard, clear, forget: whatever loses something. Its label names the thing: "Delete Vial B". */
    Destructive,

    /** Text only: a small action in a header, a section or a line. */
    Quiet,
}

/**
 * The one button. The twin of `GooseButton.swift`: same name, same parameters.
 *
 * - [label] always wraps and is never cut. When the button is off it says what is missing: "Choose how often", "Enter the
 *   amount". Never pass a greyed "Save". The button keeps its full height.
 * - [opensPage] puts a chevron after a quiet button while a tap opens it; [GooseIcon.Down] stands after the label, and any
 *   other [icon] stands before one that acts at once.
 * - [working] keeps the label and puts a turning ring before it. A second tap does nothing.
 * - It asks nothing itself, a destructive one neither.
 *
 * Every kind but quiet is as wide as the room it gets, so one that stands alone fills the page. Beside a main button in
 * [GooseButtonPair] the other one keeps the width of its own words and the main one takes the rest. Two buttons stand 16 apart.
 */
@Composable
fun GooseButton(
    label: String,
    kind: GooseButtonKind,
    modifier: Modifier = Modifier,
    opensPage: Boolean = false,
    icon: GooseIcon? = null,
    enabled: Boolean = true,
    working: Boolean = false,
    spoken: String? = null,
    press: () -> Unit,
) = ButtonFace(label, kind, modifier, opensPage, icon, enabled, working, spoken, oldHeight = null, press = press)

@Composable
fun GooseButton(
    action: GooseAction,
    kind: GooseButtonKind,
    modifier: Modifier = Modifier,
    opensPage: Boolean = false,
    icon: GooseIcon? = null,
    working: Boolean = false,
) = ButtonFace(
    action.label, kind, modifier, opensPage, icon, action.enabled, working,
    spoken = action.spoken.takeIf { it != action.label }, oldHeight = null, press = action.run,
)

/**
 * For the old names only, until their last caller is rebuilt. [oldHeight] keeps the height the caller has today, and a button
 * lower than 52 keeps smaller text with it.
 */
@Composable
internal fun GooseButton(
    label: String,
    kind: GooseButtonKind,
    oldHeight: Dp,
    modifier: Modifier,
    enabled: Boolean,
    press: () -> Unit,
) = ButtonFace(
    label, kind, modifier, opensPage = false, icon = null, enabled = enabled, working = false, spoken = null,
    oldHeight = oldHeight, press = press,
)

@Composable
private fun ButtonFace(
    label: String,
    kind: GooseButtonKind,
    modifier: Modifier,
    opensPage: Boolean,
    icon: GooseIcon?,
    enabled: Boolean,
    working: Boolean,
    spoken: String?,
    oldHeight: Dp?,
    press: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val quiet = kind == GooseButtonKind.Quiet
    val ink = when {
        !enabled -> tokens.textTertiary
        kind == GooseButtonKind.Main -> tokens.textOnMain
        kind == GooseButtonKind.Destructive -> tokens.low
        else -> tokens.textPrimary
    }
    val fill = when {
        quiet -> Color.Transparent
        !enabled -> tokens.raised
        kind == GooseButtonKind.Main -> tokens.textPrimary
        kind == GooseButtonKind.Destructive -> tokens.low.copy(alpha = DESTRUCTIVE_FILL)
        else -> tokens.pressed
    }
    val role = if (quiet || oldHeight != null && oldHeight < ButtonHeight) GooseType.Choice else GooseType.Button
    val source = remember { MutableInteractionSource() }
    Row(
        modifier
            .then(if (!quiet && oldHeight == null) Modifier.fillMaxWidth() else Modifier)
            // The least a finger needs, both ways: 48. A quiet button is laid out this large.
            .widthIn(min = GooseSpacing.TouchTarget)
            .heightIn(min = if (quiet) GooseSpacing.TouchTarget else oldHeight ?: ButtonHeight)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button) { if (!working) press() }
            .goosePress(source)
            .background(fill, CircleShape)
            .padding(horizontal = if (quiet) GooseSpacing.Zero else GooseSpacing.S20, vertical = if (quiet) GooseSpacing.Zero else GooseSpacing.S8),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (working) {
            WorkingRing(ink)
        } else if (icon != null && icon != GooseIcon.Down) {
            GooseIconView(icon, color = ink)
        }
        val trailingIcon = when {
            working -> null
            icon == GooseIcon.Down -> GooseIcon.Down
            opensPage && enabled -> GooseIcon.Forward
            else -> null
        }
        Row(
            Modifier.weight(1f, fill = false),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // No line limit: the label wraps.
            GooseText(label, role.copy(textAlign = TextAlign.Center), Modifier.weight(1f, fill = false), color = ink, spoken = spoken)
            if (trailingIcon != null) {
                GooseIconView(trailingIcon, size = ChevronSize, color = if (quiet && enabled) tokens.textTertiary else ink)
            }
        }
    }
}

/** The ring before the label while a button works. It stands still with reduced motion. */
@Composable
private fun WorkingRing(ink: Color) {
    val angle = if (LocalGooseReducedMotion.current) 0f else {
        val turning by rememberInfiniteTransition(label = "working").animateFloat(
            0f, 360f, infiniteRepeatable(tween(1_000, easing = LinearEasing)), label = "working ring",
        )
        turning
    }
    Canvas(Modifier.size(16.dp).progressSemantics()) {
        val line = 2.dp.toPx()
        drawArc(
            ink, startAngle = angle, sweepAngle = 270f, useCenter = false,
            topLeft = Offset(line / 2, line / 2), size = Size(size.width - line, size.height - line),
            style = Stroke(line, cap = StrokeCap.Round),
        )
    }
}
