package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.roundToInt

/**
 * Something that was logged, or sleep that is planned, at its own moment. It is never a time of day: a program can have a dose at
 * any interval. [until] is the end of a session, or of planned sleep.
 */
@Immutable
data class GooseEvent(val at: Long, val kind: Kind, val until: Long? = null) {
    @Immutable
    sealed interface Kind {
        data class Dose(val mark: GooseMark) : Kind
        data object Meal : Kind

        /** [name] stands beside the block. */
        data class Session(val name: String) : Kind

        /** A block like a session's, in Sleep, with "Planned sleep" beside it. On Sleep planner. */
        data object PlannedSleep : Kind
    }
}

private const val PLANNED_SLEEP = "Planned sleep"
private val EventRow = 16.dp
private val EventMark = 8.dp
private val MealWidth = 2.dp
private val MealHeight = 12.dp
private val EventGap = 2.dp

/** One part: its left edge and what is placed there. */
private class EventPiece(val left: Float, val placeable: Placeable)

/**
 * What was logged, under a plot, on the same clock: a dose as its compound's mark, a meal as a short white bar, a session as a
 * block 8 high in Strain with its name beside it. Sleep that is planned is the same block in Sleep. The twin of
 * `GooseEventLine.swift`: same name, same parameters.
 *
 * Every event stands at its own moment. Two that would touch stand one above the other, and so do a block and its name where
 * neither side of the block has room. With no event there is no line. [spoken] is what a screen reader says
 * for the whole line. Without it the line is skipped, because the page lists the same events in words. In a stack
 * over days it needs the [zone] of its moments.
 */
@Composable
fun GooseEventLine(
    events: List<GooseEvent>,
    start: Long,
    end: Long,
    modifier: Modifier = Modifier,
    spoken: String? = null,
    zone: ZoneId? = null,
) {
    val shown = remember(events, start, end) { GooseEventRows.shown(events, start, end) }
    if (shown.isEmpty()) return
    val tokens = GooseTheme.tokens
    val stack = LocalGooseStackPlace.current?.axis
    val span = remember(start, end, zone, stack) {
        // Without a zone it cannot say to which day a moment belongs, so among days it keeps to its own clock.
        GoosePlotSpan(GooseChartAxis.Clock(start, end, zone ?: ZoneOffset.UTC), stack.takeIf { zone != null || it is GooseChartAxis.Clock })
    }
    Layout(
        content = {
            for (event in shown) {
                when (val kind = event.kind) {
                    is GooseEvent.Kind.Dose -> Box { GooseCompoundMark(mark = kind.mark) }
                    GooseEvent.Kind.Meal -> Spacer(Modifier.background(tokens.textPrimary, CircleShape))
                    is GooseEvent.Kind.Session -> EventBlock(tokens.strain, kind.name)
                    GooseEvent.Kind.PlannedSleep -> EventBlock(tokens.sleep, PLANNED_SLEEP)
                }
            }
        },
        modifier = modifier.fillMaxWidth().clearAndSetSemantics { if (spoken != null) contentDescription = spoken },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        fun x(moment: Long): Float = ((span.place(GoosePlotPosition.Moment(moment)) ?: 0.0) * width).toFloat()
        var next = 0
        var rowHeight = EventRow.roundToPx()
        // What stands together in one row: an event, and by itself a name that has no room beside its block.
        val pieces = shown.flatMap { event ->
            when (event.kind) {
                is GooseEvent.Kind.Dose -> {
                    val mark = measurables[next++].measure(Constraints())
                    listOf(listOf(EventPiece(x(event.at) - mark.width / 2f, mark)))
                }
                GooseEvent.Kind.Meal -> {
                    val bar = measurables[next++].measure(Constraints.fixed(MealWidth.roundToPx(), MealHeight.roundToPx()))
                    listOf(listOf(EventPiece(x(event.at) - bar.width / 2f, bar)))
                }
                is GooseEvent.Kind.Session, GooseEvent.Kind.PlannedSleep -> {
                    val left = maxOf(0f, x(event.at))
                    val right = minOf(width.toFloat(), maxOf(left + MealWidth.toPx(), x(event.until ?: event.at)))
                    val block = measurables[next++].measure(Constraints.fixed(maxOf(1, (right - left).roundToInt()), EventMark.roundToPx()))
                    val margin = GooseSpacing.PageMargin.toPx()
                    val name = measurables[next++].measure(Constraints(maxWidth = maxOf(0, (width - 2 * margin).toInt())))
                    rowHeight = maxOf(rowHeight, name.height)
                    // Beside the block at the right, at its left where the plot ends, or above it.
                    val after = right + GooseSpacing.S4.toPx()
                    val before = left - GooseSpacing.S4.toPx() - name.width
                    val above = minOf(maxOf(margin, left), maxOf(margin, width - margin - name.width))
                    when {
                        after + name.width <= width - margin -> listOf(listOf(EventPiece(left, block), EventPiece(after, name)))
                        before >= margin -> listOf(listOf(EventPiece(left, block), EventPiece(before, name)))
                        else -> listOf(listOf(EventPiece(left, block)), listOf(EventPiece(above, name)))
                    }
                }
            }
        }
        val spans = pieces.map { event -> event.minOf { it.left } to event.maxOf { it.left + it.placeable.width } }
        val rows = GooseEventRows.rows(spans, EventGap.toPx())
        val height = rowHeight * (rows.max() + 1)
        layout(width, height) {
            pieces.forEachIndexed { index, event ->
                val middle = height - rowHeight * (rows[index] + 0.5f)
                for (piece in event) piece.placeable.place(piece.left.roundToInt(), (middle - piece.placeable.height / 2f).roundToInt())
            }
        }
    }
}

/** Two parts, as the line places them: the block and its name. */
@Composable
private fun EventBlock(colour: Color, name: String) {
    Spacer(Modifier.background(colour))
    GooseText(name, GooseType.Axis, color = GooseTheme.tokens.textSecondary)
}

/** Which events a line shows, and the row each stands in. */
internal object GooseEventRows {
    /** The events of this clock, oldest first. A session that began before it, or runs past it, is on it. */
    fun shown(events: List<GooseEvent>, start: Long, end: Long): List<GooseEvent> = events
        .filter { (it.kind as? GooseEvent.Kind.Dose)?.mark != GooseMark.NeverLogged && maxOf(it.at, it.until ?: it.at) >= start && it.at <= end }
        .sortedBy { it.at }

    /** The lowest row, from 0, where each span stands clear of the ones before it. */
    fun rows(spans: List<Pair<Float, Float>>, gap: Float): List<Int> {
        val ends = mutableListOf<Float>()
        return spans.map { (left, right) ->
            val free = ends.indexOfFirst { it + gap <= left }
            if (free >= 0) {
                ends[free] = right
                free
            } else {
                ends.add(right)
                ends.lastIndex
            }
        }
    }
}
