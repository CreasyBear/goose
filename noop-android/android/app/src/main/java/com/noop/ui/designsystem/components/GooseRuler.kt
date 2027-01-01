package com.noop.ui.designsystem.components

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.detent
import java.math.BigDecimal
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Changes an amount with a finger. The twin of `GooseRuler.swift`: same name, same parameters.
 *
 * Ticks under a white marker, and two round buttons that show their step and its unit: `−25 mg`, `+25 mg`. The figure
 * above it shows the value, so the ruler does not.
 *
 * - [value]: null while nothing is typed. Then there is no marker, minus is off, and plus gives the first step.
 * - [tick]: what one tick is. A drag ends on a tick. A value between two ticks, such as a typed one, stays as it is until
 *   the finger has moved by half a tick.
 * - [buttonStep]: what a button adds or takes, from the value as it is.
 * - [unit]: the sign after the step, for `GooseFormatter.step`. The value's own unit comes with [format].
 * - [format]: a formatter function that gives the whole readout of a value in [unit], such as an amount. The spoken value is all of
 *   it. Under the ticks stands its number alone, "0.2", because the buttons and the figure have the unit.
 * - [spoken]: what it changes, for TalkBack.
 * - [change]: called at every tick, so that the figure, the plot and the save button change together with it.
 */
@Composable
fun GooseRuler(
    value: Double?,
    tick: Double,
    buttonStep: Double,
    range: ClosedFloatingPointRange<Double>,
    unit: String,
    format: (Double) -> GooseReadout,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    spoken: String? = null,
    change: (Double) -> Unit,
) {
    val rule = RulerRule(value?.takeIf(Double::isFinite), if (tick.isFinite() && tick > 0) tick else 1.0, buttonStep, range)
    val latest by rememberUpdatedState(rule)
    val latestChange by rememberUpdatedState(change)
    val haptic = LocalHapticFeedback.current
    // Where the ruler is while a finger is on it, in ticks.
    var position by remember { mutableStateOf<Double?>(null) }
    var lastDetent by remember { mutableLongStateOf(-55L) }
    val move: (Double) -> Unit = { next ->
        if (next != latest.value) {
            val now = SystemClock.elapsedRealtime()
            if (GooseMotion.detent(0, 1, now - lastDetent, true)) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                lastDetent = now
            }
            latestChange(next)
        }
    }
    // Only a finger that moves sideways. Up and down scrolls the sheet.
    val drag = if (!enabled) Modifier else Modifier.pointerInput(Unit) {
        val pitch = RulerTickPitch.toPx()
        var origin = 0.0
        var moved = 0f
        detectHorizontalDragGestures(
            onDragStart = {
                origin = latest.value ?: latest.low
                moved = 0f
            },
            onDragEnd = { position = null },
            onDragCancel = { position = null },
        ) { touch, amount ->
            touch.consume()
            moved -= amount / pitch
            val at = latest
            val goal = (origin / at.tick + moved).coerceIn(at.low / at.tick, at.high / at.tick)
            position = goal
            // A finger that has not moved by half a tick changes nothing.
            if (abs(moved) >= 0.5f) move(at.nearest(goal)) else if (at.value != null) move(origin)
        }
    }
    val said = rule.value?.let { format(it).spoken } ?: gooseSpokenForm(GooseFormatter.noValue)
    val aloud = Modifier.semantics {
        if (spoken != null) contentDescription = spoken
        stateDescription = said
        val span = rule.low.toFloat()..rule.high.toFloat()
        val ticks = ((rule.high - rule.low) / rule.tick).coerceIn(1.0, 100_000.0).toInt()
        progressBarRangeInfo = ProgressBarRangeInfo((rule.value ?: rule.low).toFloat().coerceIn(span), span, ticks - 1)
        if (enabled) {
            setProgress { goal ->
                val next = latest.nearest(goal / latest.tick)
                val changes = next != latest.value
                move(next)
                changes
            }
        } else {
            disabled()
        }
    }
    GooseRulerFace(
        position = position ?: rule.value?.let { it / rule.tick },
        low = rule.low / rule.tick,
        high = rule.high / rule.tick,
        enabled = enabled,
        canStep = { rule.stepped(it) != null },
        tickLabel = { format(rule.onTick(it.toDouble())).parts.firstOrNull()?.number.orEmpty() },
        stepSpoken = { GooseFormatter.step(it * buttonStep, unit).spoken },
        press = { direction -> latest.stepped(direction)?.let(latestChange) },
        ticks = drag.then(aloud),
        modifier = modifier,
    ) { direction, on ->
        val tokens = GooseTheme.tokens
        // The number over its unit: side by side they are wider than the button.
        GooseFormatter.step(direction * buttonStep, unit).parts.forEach { part ->
            GooseText(part.number, GooseType.Choice, color = if (on) tokens.textPrimary else tokens.textTertiary)
            part.unit?.let { GooseText(it, GooseType.Detail, color = if (on) tokens.textSecondary else tokens.textTertiary) }
        }
    }
}

/**
 * The sums. They are made on the digits the user sees: 0.1 and 0.2 is 0.3, not 0.30000000000000004. An amount is shown
 * with all its digits.
 */
private class RulerRule(val value: Double?, val tick: Double, val buttonStep: Double, range: ClosedFloatingPointRange<Double>) {
    val low = range.start
    val high = range.endInclusive

    /** What a button gives, or null at the end of the range. */
    fun stepped(direction: Int): Double? {
        if (value == null) return if (direction > 0) clamped(buttonStep) else null
        val step = BigDecimal.valueOf(buttonStep).multiply(BigDecimal.valueOf(direction.toLong()))
        return clamped(BigDecimal.valueOf(value).add(step).toDouble()).takeIf { it != value }
    }

    /** The value at a tick, counted from 0, and never outside the range. */
    fun onTick(index: Double): Double = clamped(BigDecimal.valueOf(index).multiply(BigDecimal.valueOf(tick)).toDouble())

    /** The value at the tick nearest to [goal], also counted from 0. */
    fun nearest(goal: Double): Double = onTick(floor(goal + 0.5))

    private fun clamped(number: Double) = number.coerceIn(low, high)
}

/** From one tick to the next. */
internal val RulerTickPitch = 10.dp
private val ButtonSize = 52.dp
private val TicksHeight = 24.dp
private val LabelGap = 4.dp
private val MarkerWidth = 3.dp

/** The marker reaches this far over the ticks and under them, so it is 40 high. */
private val MarkerReach = 8.dp

/** A label nearer than this to the marker is not drawn. */
private val ClearOfMarker = 6.dp

/** The ticks fade out over this much at both ends. Their labels do not. */
private val TickFade = 24.dp

/**
 * The drawing of the ruler: ticks that move under a white marker in the centre, and a round button at each end. Both
 * [GooseRuler] and the old `GooseScale` draw with it.
 *
 * Everything is counted in ticks from 0. [position] is null while nothing is typed: then there is no marker. For
 * [canStep], [stepSpoken], [press] and [stepLabel], -1 is the button on the left and 1 the one on the right. [ticks] has the
 * gesture and the words of the ticks. [centreLabel] is only for the old call.
 */
@Composable
internal fun GooseRulerFace(
    position: Double?,
    low: Double,
    high: Double,
    enabled: Boolean,
    canStep: (Int) -> Boolean,
    tickLabel: (Int) -> String,
    stepSpoken: (Int) -> String,
    press: (Int) -> Unit,
    ticks: Modifier,
    modifier: Modifier = Modifier,
    centreLabel: String? = null,
    stepLabel: @Composable (Int, Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val labelHeight = with(LocalDensity.current) { GooseType.Axis.lineHeight.toDp() }
    val button: @Composable (Int) -> Unit = { direction ->
        val on = enabled && canStep(direction)
        val words = stepSpoken(direction)
        Column(
            Modifier.defaultMinSize(ButtonSize, ButtonSize)
                .figurePressable(GooseAction(words, enabled = on, run = { press(direction) }), clickLabel = null)
                .clearAndSetSemantics { contentDescription = words }
                .background(if (on) tokens.pressed else tokens.raised, CircleShape)
                .padding(horizontal = GooseSpacing.S4),
            Arrangement.Center, Alignment.CenterHorizontally,
        ) { stepLabel(direction, on) }
    }
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(GooseSpacing.S12), Alignment.CenterVertically) {
        button(-1)
        // Under the ticks. A label in the centre stands clear of the marker.
        val labelsAt = MarkerReach + TicksHeight + LabelGap + if (centreLabel == null) 0.dp else MarkerReach
        Canvas(Modifier.weight(1f).then(ticks).height(maxOf(ButtonSize, labelsAt + labelHeight))) {
            val centre = size.width / 2
            val at = position ?: low
            // Far past any amount, and still exact.
            if (size.width <= 0 || !at.isFinite() || abs(at) >= 1e9 || !low.isFinite() || !high.isFinite()) return@Canvas
            val pitch = RulerTickPitch.toPx()
            val half = (centre / pitch).toDouble()
            val middle = (MarkerReach + TicksHeight / 2).toPx()
            val labelTop = labelsAt.toPx()
            // Nothing between these two but the marker, or the label in the centre.
            val clear = (MarkerWidth / 2 + ClearOfMarker).toPx()
            var takenFrom = if (position == null) Float.POSITIVE_INFINITY else centre - clear
            var takenTo = if (position == null) Float.NEGATIVE_INFINITY else centre + clear
            if (centreLabel != null) {
                val text = measurer.measure(centreLabel, GooseType.Axis.copy(color = tokens.textPrimary), softWrap = false)
                drawText(text, topLeft = Offset(centre - text.size.width / 2f, labelTop))
                val room = text.size.width / 2f + 2 * LabelGap.toPx()
                takenFrom = centre - room
                takenTo = centre + room
            }
            val first = max(ceil(at - half), ceil(low)).toInt()
            val last = min(floor(at + half), floor(high)).toInt()
            for (index in first..last) {
                val x = centre + (index - at).toFloat() * pitch
                val large = index % 5 == 0
                val tall = (if (index % 10 == 0) 18.dp else if (large) 14.dp else 10.dp).toPx() / 2
                val ink = if (large && enabled) tokens.textSecondary else tokens.textTertiary
                drawLine(
                    ink.copy(alpha = ink.alpha * (min(x, size.width - x) / TickFade.toPx()).coerceIn(0f, 1f)),
                    Offset(x, middle - tall), Offset(x, middle + tall), (if (large) 1.5.dp else 1.dp).toPx(),
                )
                if (index % 10 != 0) continue
                // A label is there whole or not at all. It does not fade.
                val text = measurer.measure(tickLabel(index), GooseType.Axis.copy(color = tokens.textTertiary), softWrap = false)
                val left = x - text.size.width / 2f
                val right = x + text.size.width / 2f
                if (left >= 0 && right <= size.width && (right < takenFrom || left > takenTo)) drawText(text, topLeft = Offset(left, labelTop))
            }
            if (position != null) {
                val wide = MarkerWidth.toPx()
                // It says "here", as the marker of a range track does, and has its halo.
                if (enabled) drawHereGlow(tokens.nowBeam, Offset(centre, middle))
                drawRoundRect(
                    if (enabled) tokens.nowBeam else tokens.textTertiary,
                    Offset(centre - wide / 2, 0f), Size(wide, (TicksHeight + MarkerReach * 2).toPx()), CornerRadius(wide / 2),
                )
            }
        }
        button(1)
    }
}
