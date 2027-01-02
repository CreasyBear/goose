package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseDoseMark
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.SpineShapes
import com.noop.ui.designsystem.goosePressScale
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * What stands under one day of a month. The core decides both; [GooseMonth] only draws them. [marks] has two at most, in
 * the order they are drawn, and none when nothing was due. [spoken] is the day and its counts as TalkBack says them:
 * `Tue 22 Dec, today, 2 taken, 1 planned`.
 */
@Immutable
data class GooseMonthDay(val marks: List<GooseDoseMark>, val spoken: String? = null)

/** The days of one month in rows of seven, Monday first. A place outside the month is null. */
@Immutable
internal class GooseMonthGrid(month: LocalDate) {
    val first: LocalDate = month.withDayOfMonth(1)
    private val lead = first.dayOfWeek.value - 1

    /** The Monday of the first row, also when it belongs to the month before. */
    val monday: LocalDate = first.minusDays(lead.toLong())

    val weeks: List<List<LocalDate?>> = List((lead + first.lengthOfMonth() + 6) / 7) { week ->
        List(7) { column ->
            val day = week * 7 + column - lead
            if (day in 0 until first.lengthOfMonth()) first.plusDays(day.toLong()) else null
        }
    }

    val previous: LocalDate get() = first.minusMonths(1)
    val next: LocalDate get() = first.plusMonths(1)

    companion object {
        /** The day a tap on [day] chooses, or nothing when it is after [latest]. */
        fun choice(day: LocalDate, latest: LocalDate?): LocalDate? = if (latest != null && day > latest) null else day
    }
}

/** A day in a month, at least. */
private val DayHeight = 48.dp

/** The longest name in the key with its mark, at the standard text size. */
private val KeyColumn = 104.dp

private val MarkSize = 8.dp

/**
 * A month as a grid. The twin of `GooseMonth.swift`: same name, same parameters.
 *
 * With [marks] it is the dose calendar: each day has its marks, and a key under the grid names them. The page's header
 * has the month's name and its arrows.
 *
 * Without [marks] it is the date picker behind every date line. It has the month's name and arrows itself, and a day after
 * [latest], or after [today] when none is given, is off.
 *
 * [month], and what [turn] gives, are the first day of a month.
 *
 * It stands inside the page's margin. On a narrow phone the days go over it, so nothing around it may clip them.
 */
@Composable
fun GooseMonth(
    month: LocalDate,
    today: LocalDate,
    choose: (LocalDate) -> Unit,
    turn: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    marks: Map<LocalDate, GooseMonthDay> = emptyMap(),
    chosen: LocalDate? = null,
    latest: LocalDate? = null,
) {
    val grid = remember(month) { GooseMonthGrid(month) }
    val isPicker = marks.isEmpty()
    val limit = latest ?: if (isPicker) today else null
    Column(modifier.fillMaxWidth()) {
        if (isPicker) {
            MonthLine(grid, limit, turn)
            Spacer(Modifier.height(GooseSpacing.S8))
        }
        Column(Modifier.monthWidth()) {
            // Each day says its own weekday.
            Row(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S4).clearAndSetSemantics {}) {
                repeat(7) { column ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        GooseText(GooseFormatter.weekday(grid.monday.plusDays(column.toLong())), GooseType.Axis)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                grid.weeks.forEach { week ->
                    Row(Modifier.fillMaxWidth()) {
                        week.forEach { day ->
                            if (day == null) {
                                Spacer(Modifier.weight(1f).height(DayHeight))
                            } else {
                                MonthDay(
                                    day = day,
                                    marked = marks[day],
                                    isPicker = isPicker,
                                    isChosen = day == chosen,
                                    today = today,
                                    target = GooseMonthGrid.choice(day, limit),
                                    choose = choose,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
        if (!isPicker) MonthKey(hasToday = today.withDayOfMonth(1) == grid.first, today = today)
    }
}

/**
 * Gives the days seven tap areas beside each other where the margins leave less. They go over the margin by the same amount on
 * both sides, and never past the edge of the screen. What stands above and below keeps the margin.
 */
private fun Modifier.monthWidth(): Modifier = layout { measurable, constraints ->
    val own = constraints.maxWidth
    val wide = max(own, min(own + (GooseSpacing.PageMargin * 2).roundToPx(), (GooseSpacing.TouchTarget * 7).roundToPx()))
    val placed = measurable.measure(constraints.copy(minWidth = wide, maxWidth = wide))
    layout(own, placed.height) { placed.place((own - wide) / 2, 0) }
}

@Composable
private fun MonthLine(grid: GooseMonthGrid, limit: LocalDate?, turn: (LocalDate) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        GooseText(
            monthName(grid.first),
            GooseType.Choice,
            Modifier.weight(1f).padding(end = GooseSpacing.S8).semantics { heading() },
            color = GooseTheme.tokens.textPrimary,
        )
        MonthArrow(grid.previous, forward = false, limit = limit, turn = turn)
        MonthArrow(grid.next, forward = true, limit = limit, turn = turn)
    }
}

private fun monthName(month: LocalDate): String = GooseFormatter.month(month.year, month.monthValue)

@Composable
private fun MonthArrow(month: LocalDate, forward: Boolean, limit: LocalDate?, turn: (LocalDate) -> Unit) {
    val tokens = GooseTheme.tokens
    val target = GooseMonthGrid.choice(month, limit)
    Box(
        Modifier
            .size(GooseSpacing.TouchTarget)
            .monthPress(enabled = target != null, isChosen = false) { target?.let(turn) }
            .semantics { contentDescription = monthName(month) },
        contentAlignment = Alignment.CenterEnd,
    ) {
        GooseIconView(if (forward) GooseIcon.Forward else GooseIcon.Back, color = if (target == null) tokens.textTertiary else tokens.textPrimary)
    }
}

@Composable
private fun MonthDay(
    day: LocalDate,
    marked: GooseMonthDay?,
    isPicker: Boolean,
    isChosen: Boolean,
    today: LocalDate,
    target: LocalDate?,
    choose: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val shown = marked?.marks.orEmpty().take(2)
    val words = marked?.spoken ?: buildList {
        add(GooseFormatter.longDate(day))
        if (day == today) add(GooseFormatter.dayTitle(day, today))
        shown.forEach { add(it.text) }
    }.joinToString(", ")
    Box(
        modifier
            .heightIn(min = DayHeight)
            .monthPress(enabled = target != null, isChosen = isChosen) { target?.let(choose) }
            .semantics {
                contentDescription = words
                if (isChosen) selected = true
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.clearAndSetSemantics {},
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(
                day.dayOfMonth.toString(),
                GooseType.Body,
                if (day == today) Modifier.drawBehind { todayBeam(-GooseSpacing.S8.toPx(), tokens.nowBeam) } else Modifier,
                color = if (target == null) tokens.textTertiary else tokens.textPrimary,
                digits = true,
            )
            if (!isPicker) {
                Row(Modifier.height(MarkSize), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    shown.forEach { DoseMarkGlyph(it) }
                }
            }
        }
    }
}

/** The chosen day sits on Pressed. A press shrinks a little, or with reduced motion only takes the colour. */
@Composable
private fun Modifier.monthPress(enabled: Boolean, isChosen: Boolean, press: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val isPressed by source.collectIsPressedAsState()
    val onPressed = isChosen || (isPressed && LocalGooseReducedMotion.current)
    return this
        .goosePressScale(enabled = enabled)
        .background(if (onPressed) GooseTheme.tokens.pressed else Color.Transparent, SpineShapes.Pill)
        .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = press)
}

@Composable
private fun MonthKey(hasToday: Boolean, today: LocalDate) {
    val tokens = GooseTheme.tokens
    val column = KeyColumn * LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = GooseSpacing.S12)) {
        val gap = GooseSpacing.S12
        val columns = floor((maxWidth + gap) / (column + gap)).toInt().coerceAtLeast(1)
        // Null is the beam of today.
        val items: List<GooseDoseMark?> = if (hasToday) GooseDoseMark.entries + listOf(null) else GooseDoseMark.entries
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            items.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { mark ->
                        Row(
                            Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (mark != null) {
                                DoseMarkGlyph(mark)
                                GooseText(mark.text, GooseType.Detail)
                            } else {
                                Canvas(Modifier.size(MarkSize)) { todayBeam(size.width / 2f, tokens.nowBeam) }
                                GooseText(GooseFormatter.dayTitle(today, today), GooseType.Detail)
                            }
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** The now beam, short: this day is today. [x] is its middle. */
private fun DrawScope.todayBeam(x: Float, white: Color) {
    val height = 18.dp.toPx()
    val halo = 6.dp.toPx()
    val top = (size.height - height) / 2f
    // The halo fades to both sides, and in steps to both ends.
    val steps = 6
    repeat(steps) { step ->
        val strength = 0.3f * (1f - abs(step + 0.5f - steps / 2f) / (steps / 2f))
        drawRect(
            Brush.horizontalGradient(
                listOf(white.copy(alpha = 0f), white.copy(alpha = strength), white.copy(alpha = 0f)),
                startX = x - halo,
                endX = x + halo,
            ),
            topLeft = Offset(x - halo, top + height * step / steps),
            size = Size(halo * 2f, height / steps),
        )
    }
    val core = 1.5.dp.toPx()
    drawRect(white, Offset(x - core / 2f, top), Size(core, height))
}

/** One mark of the dose calendar. They differ by shape; the colour only repeats it. */
@Composable
private fun DoseMarkGlyph(mark: GooseDoseMark) {
    val colour = markColour(mark, GooseTheme.tokens)
    Canvas(Modifier.size(MarkSize)) {
        val line = 1.25.dp.toPx()
        val radius = size.minDimension / 2f
        when (mark) {
            GooseDoseMark.Taken -> drawCircle(colour, radius)
            GooseDoseMark.TakenLate -> {
                drawCircle(colour, radius - line / 2f, style = Stroke(line))
                drawCircle(colour, 1.5.dp.toPx())
            }
            GooseDoseMark.PartTaken -> {
                drawCircle(colour, radius - line / 2f, style = Stroke(line))
                drawArc(colour, startAngle = -90f, sweepAngle = 180f, useCenter = true)
            }
            GooseDoseMark.Missed -> {
                val edge = 1.dp.toPx()
                val far = size.width - edge
                val stroke = 1.75.dp.toPx()
                drawLine(colour, Offset(edge, edge), Offset(far, far), stroke, StrokeCap.Round)
                drawLine(colour, Offset(far, edge), Offset(edge, far), stroke, StrokeCap.Round)
            }
            GooseDoseMark.Skipped -> {
                val thick = 2.dp.toPx()
                drawRect(colour, Offset(0f, center.y - thick / 2f), Size(size.width, thick))
            }
            GooseDoseMark.Planned -> drawCircle(colour, radius - line / 2f, style = Stroke(line))
        }
    }
}

private fun markColour(mark: GooseDoseMark, tokens: GooseTokens): Color = when (mark) {
    GooseDoseMark.Taken, GooseDoseMark.TakenLate, GooseDoseMark.Skipped -> tokens.textPrimary
    GooseDoseMark.PartTaken, GooseDoseMark.Missed -> tokens.middle
    GooseDoseMark.Planned -> tokens.textTertiary
}
