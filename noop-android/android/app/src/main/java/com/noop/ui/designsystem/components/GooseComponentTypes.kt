package com.noop.ui.designsystem.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.LocalGooseReducedMotion

// The small types the components share, the one drawing of an icon and the pressed look. The twin of
// `GooseComponentTypes.swift`: same names, same fields.

/** Something the user can press. [spoken] is what TalkBack says: the label unless given. */
@Immutable
data class GooseAction(
    val label: String,
    val spoken: String = label,
    val enabled: Boolean = true,
    val run: () -> Unit,
)

/** What a value means. A tone other than [None] always comes with a word. */
enum class GooseTone { Good, Middle, Low, None }

/** A compound's colour and shape. [GooseCompoundMark] draws it. */
@Immutable
sealed interface GooseMark {
    /** The compound's place, from 0, as the core gives it: the first four are dots, then squares, rings and square rings. */
    data class Place(val n: Int) : GooseMark

    /** A compound with no curve: the grey ring. */
    data object NoCurve : GooseMark

    /** A compound with a curve that was never logged. It has no place yet, so nothing is drawn. */
    data object NeverLogged : GooseMark
}

/** The icons the components use. [GooseIconView] draws them. */
enum class GooseIcon { Back, Forward, Down, Close, Check, Plus, Minus, Search, Undo, Again }

/**
 * One icon, in a square that grows with the phone's text, up to [most] when that is given. A screen reader skips it: the control
 * it stands in has the words. The Swift twin draws the same lines.
 */
@Composable
fun GooseIconView(
    icon: GooseIcon,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    most: Dp = Dp.Infinity,
    color: Color = GooseTheme.tokens.textPrimary,
) {
    Canvas(modifier.size(minOf(most, size * LocalDensity.current.fontScale))) {
        val unit = this.size.width / 24
        drawPath(iconPath(icon, unit), color, style = Stroke(2 * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** The lines of each icon, on a square of 24 [unit]s. */
private fun iconPath(icon: GooseIcon, unit: Float): Path = Path().apply {
    fun line(vararg points: Pair<Float, Float>) = points.forEachIndexed { index, (x, y) ->
        if (index == 0) moveTo(x * unit, y * unit) else lineTo(x * unit, y * unit)
    }
    fun arc(x: Float, y: Float, radius: Float, start: Float, sweep: Float, moves: Boolean) =
        arcTo(Rect(Offset(x * unit, y * unit), radius * unit), start, sweep, moves)
    when (icon) {
        GooseIcon.Back -> line(15f to 5f, 8f to 12f, 15f to 19f)
        GooseIcon.Forward -> line(9f to 5f, 16f to 12f, 9f to 19f)
        GooseIcon.Down -> line(5f to 9f, 12f to 16f, 19f to 9f)
        GooseIcon.Close -> {
            line(6f to 6f, 18f to 18f)
            line(18f to 6f, 6f to 18f)
        }
        GooseIcon.Check -> line(5f to 13f, 10f to 18f, 19f to 7f)
        GooseIcon.Plus -> {
            line(5f to 12f, 19f to 12f)
            line(12f to 5f, 12f to 19f)
        }
        GooseIcon.Minus -> line(5f to 12f, 19f to 12f)
        GooseIcon.Search -> {
            addOval(Rect(Offset(10f * unit, 10f * unit), 6f * unit))
            line(14.5f to 14.5f, 20f to 20f)
        }
        GooseIcon.Undo -> {
            line(9f to 5f, 4f to 10f, 9f to 15f)
            line(4f to 10f, 15f to 10f)
            arc(15f, 14.5f, 4.5f, -90f, 180f, moves = false)
            lineTo(11f * unit, 19f * unit)
        }
        GooseIcon.Again -> {
            arc(12f, 12f, 7f, 30f, 300f, moves = true)
            line(18f to 4f, 18f to 8.5f, 13.5f to 8.5f)
        }
    }
}

/** The colour of a pressed control when the phone asks for reduced motion. */
private const val PRESSED_ALPHA = 0.7f

/**
 * How a button, an option or a switch looks under a finger: 0.97 of its size. With reduced motion it keeps its size and only
 * its colour dims. A row has a surface of its own instead, see [GooseListRow].
 */
@Composable
internal fun Modifier.goosePress(source: InteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val reduced = LocalGooseReducedMotion.current
    val scale by animateFloatAsState(
        if (pressed && !reduced) GooseMotion.PRESS_SCALE else 1f,
        GooseMotion.specOrSnap(reduced, GooseMotion.press), label = "press",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
        alpha = if (pressed && reduced) PRESSED_ALPHA else 1f
    }
}

/** What stands where a value goes. A dash cannot be written without its reason. */
@Immutable
sealed interface GooseShown {
    data class Value(val readout: GooseReadout) : GooseShown
    data class Missing(val reason: GooseMissing) : GooseShown

    /** It is coming: a bar, never a dash. */
    data object Loading : GooseShown

    /**
     * The value as it must be shown. The formatter gives its dash for something that is not a number. Come as a value,
     * that would be a dash with nothing beside it, so it is a missing value that was not loaded. Every part that shows a
     * [GooseShown] asks this first.
     */
    fun withReason(): GooseShown =
        if (this is Value && readout.parts.any { it.number == GooseFormatter.noValue }) Missing(GooseMissing.NotLoaded) else this

    /** What a screen reader says for it: the value, `No value` and its reason, or `Loading`. */
    fun aloud(): String = when (val shown = withReason()) {
        is Value -> shown.readout.spoken
        is Missing -> "${GooseReadout(listOf(GooseReadoutPart(GooseFormatter.noValue))).spoken}, ${shown.reason.text}"
        Loading -> "Loading"
    }
}

/**
 * A reading on its scale. [band] is the user's usual range or a target, null while there is none. [marker] is this
 * reading, null when it is missing. [earlier] has up to six readings, newest first.
 */
@Immutable
data class GooseTrack(
    val scaleLow: Double,
    val scaleHigh: Double,
    val band: Band? = null,
    val marker: Double? = null,
    val earlier: List<Double> = emptyList(),
    val tone: GooseTone = GooseTone.None,
) {
    @Immutable
    data class Band(val low: Double, val high: Double)
}
