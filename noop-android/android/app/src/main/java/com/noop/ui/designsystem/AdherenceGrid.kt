package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A day's adherence. Each state has its own glyph and value step, so none is told apart by hue alone. */
enum class AdherenceState(val spoken: String) {
    Complete("complete"), Partial("partial"), Missed("missed"), Skipped("skipped"), CycleOff("cycle off"),
    FuturePlanned("planned"), StepUp("step up"), DepotSpan("depot covered"),
}

@Immutable
data class AdherenceGridSpec(val id: String, val days: List<Pair<LocalDate, AdherenceState>>, val spoken: String) {
    /** The last 90 days, oldest first, in week columns. */
    val window: List<Pair<LocalDate, AdherenceState>> get() = days.sortedBy { it.first }.takeLast(90)
}

private val DayLabel = DateTimeFormatter.ofPattern("MMM d", Locale.US)

private val MonthLabel = DateTimeFormatter.ofPattern("MMM", Locale.US)

/**
 * Human month names over the week columns (`Sep`, `Oct`, `Nov`, `Dec`, never `M09`): the first column, and every
 * column holding a month's 1st, keyed by column index. A label never sits within two columns of the previous one.
 */
internal fun adherenceMonthLabels(days: List<LocalDate>, lead: Int): Map<Int, String> {
    val out = LinkedHashMap<Int, String>()
    days.forEachIndexed { index, date ->
        if (index != 0 && date.dayOfMonth != 1) return@forEachIndexed
        val column = (index + lead) / 7
        // A month that starts within two columns of the previous label takes its place, so labels never collide.
        out.keys.lastOrNull()?.takeIf { column - it < 2 }?.let(out::remove)
        out[column] = MonthLabel.format(date)
    }
    return out
}

/** Draws [state]'s glyph into a square cell of side [side] at [origin]. */
internal fun DrawScope.drawAdherenceGlyph(state: AdherenceState, origin: Offset, side: Float, colors: GooseTokens) {
    val inset = side * .12f
    val box = Size(side - inset * 2, side - inset * 2)
    val at = origin + Offset(inset, inset)
    val corner = CornerRadius(side * .18f)
    val hairline = Stroke(1.dp.toPx())
    when (state) {
        AdherenceState.Complete -> drawRoundRect(colors.signalRecoveryHigh, at, box, corner)
        AdherenceState.Partial -> {
            drawRoundRect(colors.signalRecoveryMid, at, box, corner, style = hairline)
            drawRoundRect(colors.signalRecoveryMid, at + Offset(0f, box.height / 2), Size(box.width, box.height / 2), corner)
        }
        AdherenceState.Missed -> {
            drawRoundRect(colors.coreDanger, at, box, corner, style = hairline)
            drawLine(colors.coreDanger, at, at + Offset(box.width, box.height), 1.25.dp.toPx())
            drawLine(colors.coreDanger, at + Offset(box.width, 0f), at + Offset(0f, box.height), 1.25.dp.toPx())
        }
        AdherenceState.Skipped -> drawLine(colors.coreMeta, origin + Offset(side * .22f, side / 2),
            origin + Offset(side * .78f, side / 2), 2.dp.toPx())
        AdherenceState.CycleOff -> drawCircle(colors.coreMeta, side * .1f, origin + Offset(side / 2, side / 2))
        AdherenceState.FuturePlanned -> drawRoundRect(colors.coreMeta, at, box, corner,
            style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx()))))
        AdherenceState.StepUp -> {
            drawRoundRect(colors.signalRecoveryHigh, at, box, corner)
            val notch = Path().apply {
                moveTo(at.x + box.width / 2, at.y + box.height * .2f)
                lineTo(at.x + box.width * .8f, at.y + box.height * .7f)
                lineTo(at.x + box.width * .2f, at.y + box.height * .7f)
                close()
            }
            drawPath(notch, colors.surfaceInstrument)
        }
        AdherenceState.DepotSpan -> drawRect(colors.signalSleep, Offset(origin.x, origin.y + side * .38f), Size(side, side * .24f))
    }
}

/**
 * The 90-day adherence matrix: week columns, weekday rows. Each day is its own button announcing its date and
 * state; [onDayClick] receives the date. A legend names every glyph.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdherenceGrid(spec: AdherenceGridSpec, modifier: Modifier = Modifier, onDayClick: (LocalDate) -> Unit) {
    val colors = GooseTheme.colors
    val window = spec.window
    if (window.isEmpty()) {
        CoreText("No scheduled days yet", role = GooseType.TabularSmall, modifier = modifier, color = colors.coreMeta)
        return
    }
    val first = window.first().first
    val lead = first.dayOfWeek.value - 1
    val columns = (lead + window.size + 6) / 7
    Column(modifier.fillMaxWidth().semantics { contentDescription = spec.spoken }, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val gutter = 14.dp
            val cell = ((maxWidth - gutter) / columns).coerceAtMost(22.dp)
            val months = adherenceMonthLabels(window.map { it.first }, lead)
            Column {
            Row(Modifier.height(16.dp)) {
                Spacer(Modifier.width(gutter))
                for (column in 0 until columns) {
                    Box(Modifier.width(cell).fillMaxHeight(), Alignment.BottomStart) {
                        months[column]?.let {
                            CoreText(it, role = GooseType.AxisTabular, modifier = Modifier.wrapContentWidth(Alignment.Start, unbounded = true),
                                color = colors.coreMeta, maxLines = 1)
                        }
                    }
                }
            }
            Row {
                Column(Modifier.width(gutter)) {
                    listOf("M", "", "W", "", "F", "", "S").forEach {
                        Box(Modifier.size(gutter, cell), Alignment.CenterStart) { if (it.isNotEmpty()) CoreText(it, role = GooseType.AxisTabular, color = colors.coreMeta) }
                    }
                }
                for (column in 0 until columns) {
                    Column {
                        for (row in 0 until 7) {
                            val index = column * 7 + row - lead
                            val day = window.getOrNull(index)
                            if (day == null || index < 0) { Spacer(Modifier.size(cell)); continue }
                            val (date, state) = day
                            val label = "${DayLabel.format(date)}, ${state.spoken}"
                            Box(
                                Modifier.size(cell)
                                    .clickable(role = Role.Button) { onDayClick(date) }
                                    .clearAndSetSemantics { contentDescription = label; role = Role.Button; onClick { onDayClick(date); true } }
                                    .drawBehind { drawAdherenceGlyph(state, Offset.Zero, size.minDimension, colors) },
                            )
                        }
                    }
                }
            }
            }
        }
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            CoreText(DayLabel.format(first), role = GooseType.AxisTabular, color = colors.coreMeta)
            CoreText(DayLabel.format(window.last().first), role = GooseType.AxisTabular, color = colors.coreMeta)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            AdherenceState.entries.forEach { state ->
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
                    Canvas(Modifier.size(14.dp)) { drawAdherenceGlyph(state, Offset.Zero, size.minDimension, colors) }
                    CoreText(state.spoken.replaceFirstChar(Char::uppercase), role = GooseType.AxisTabular, color = colors.contentSecondary)
                }
            }
        }
    }
}
