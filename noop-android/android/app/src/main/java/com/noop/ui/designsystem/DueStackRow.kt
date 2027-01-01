package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** A due dose, or a [stackCount] > 1 group taken together, ready for one-tap check-off. */
@Immutable
data class DueStackRowSpec(
    val id: String,
    val title: String,
    val dose: String,
    val unit: String,
    val stackCount: Int = 1,
    /** Suggested injection site, when the route has one. */
    val site: String? = null,
    /** Tabular U-100 syringe draw, e.g. `"12 U"`. */
    val draw: String? = null,
    /** The due time, a bare clock: `"09:00"`. Whether it has passed is [overdue], never a word inside it. */
    val due: String? = null,
    val taken: Boolean = false,
    /** The open undo window after a check-off (5 s for a single dose, 15 m for a stack). */
    val undo: Undo? = null,
    /** A schedule that is not due yet: when it next is (`"Next in 5 days"`), printed quietly where a time would be. */
    val upcoming: String? = null,
    /** The due time has passed and the dose is not taken: `Overdue` under the time, in the warning ink. */
    val overdue: Boolean = false,
    /** What must be answered before the dose can be taken (`Choose a vial`). The row then opens the choice and takes nothing. */
    val choose: String? = null,
    /** What was already logged by hand, said before the dose is taken (`Logged by hand: 2.5 mg at 08:00`). */
    val byHand: String? = null,
) {
    data class Undo(val receiptId: String, val remaining: String, val label: String = "Undo")
}

/** Compound accessible name: what, how much, where, when and whether it is taken. */
internal fun DueStackRowSpec.spokenName(): String = listOfNotNull(
    title,
    stackCount.takeIf { it > 1 }?.let { "$it doses" },
    "$dose $unit",
    site?.let { "site $it" },
    draw?.let { "draw $it" },
    due?.let { if (overdue) "Overdue $it" else it },
    upcoming,
    choose?.takeIf { !taken },
    byHand,
).joinToString(", ")

/**
 * One row of the due stack. Tapping anywhere on the row checks the dose (or the whole stack) off with a single
 * [Event.Command.Activate]; an open undo window shows a tabular countdown action.
 */
@Composable
fun DueStackRow(spec: DueStackRowSpec, modifier: Modifier = Modifier, send: Send) {
    val colors = GooseTheme.colors
    val choose = spec.choose?.takeIf { !spec.taken }
    Row(
        modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = GooseSpacing.TouchTarget)
                .then(
                    if (choose != null) Modifier.clickable(role = Role.Button) { send(Event(spec.id, Event.Command.Activate)) }
                    else Modifier.toggleable(spec.taken, role = Role.Checkbox) { send(Event(spec.id, Event.Command.Activate)) },
                )
                .clearAndSetSemantics {
                    contentDescription = spec.spokenName()
                    stateDescription = if (spec.taken) "Taken" else "Due"
                },
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Nothing can be checked off until the choice is made.
            if (choose == null) CheckGlyph(spec.taken)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    CoreText(spec.title, role = GooseType.CardTitle, modifier = Modifier.weight(1f, fill = false), weight = FontWeight.SemiBold,
                        color = if (spec.taken) colors.coreMeta else colors.contentPrimary, maxLines = 2)
                    if (spec.stackCount > 1) Tag("×${spec.stackCount}")
                }
                DoseLine(spec)
                spec.byHand?.let { CoreText(it, role = GooseType.Caption, color = colors.contentSecondary) }
            }
            // As the iPhone's `DueStackRow`: the time is a compact row value on one line, and an overdue dose says so
            // under it in a small warning label. A schedule not due yet prints when it next is, quietly, on one line.
            // A taken dose drops its time: the Undo pill stands in its place while the window is open.
            val open = !spec.taken && spec.undo == null
            val due = spec.due?.takeIf { open }
            if (due != null) {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    CoreText(due, role = GooseType.VitalNumber, color = colors.contentPrimary, maxLines = 1)
                    if (spec.overdue) {
                        CoreText("Overdue", role = GooseType.Caption, color = colors.signalWarning, weight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            } else spec.upcoming?.takeIf { open }?.let {
                CoreText(it, role = GooseType.TabularSmall, color = colors.contentSecondary, maxLines = 1)
            }
        }
        choose?.let {
            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("${spec.id}.choose", it)))) { send(Event(spec.id, Event.Command.Activate)) }
        }
        spec.undo?.let { undo ->
            GoosePill(
                PillSpec(PillSpec.Kind.Glass, listOf(Action("${spec.id}.undo", "${undo.label} ${undo.remaining}")), command = Event.Command.Undo(undo.receiptId)),
                send = send,
            )
        }
    }
}

/** The dose line's parts in reading order: the amount, the site, the draw. */
internal fun DueStackRowSpec.doseParts(): List<String> =
    listOfNotNull(listOf(dose, unit).filter { it.isNotBlank() }.joinToString(" "), site, draw)

/**
 * The amount, then the site and draw tags, on one line while one line holds them. When it cannot (a long stack amount,
 * a large text size beside the 18 sp time), the parts that do not fit flow to a new line at a part boundary: no part is
 * cut, hidden or shrunk. (The iPhone's `ViewThatFits` falls back to one part per line; this moves only what does not
 * fit, so the row grows less.) Each part is its own node, so it never splits across lines of the flow; only a part
 * wider than the whole line (font scale 2 on a narrow phone) wraps inside, at a word.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DoseLine(spec: DueStackRowSpec) {
    val parts = spec.doseParts()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText(parts.first(), role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary)
        parts.drop(1).forEach { Tag(it) }
    }
}

/** A quiet, non-interactive tabular tag inside the row's own tap target. It wraps at a word rather than cut one. */
@Composable
private fun Tag(text: String) {
    val colors = GooseTheme.colors
    val shape = RoundedCornerShape(GooseConcentricRadius.inner(GooseRadius.coreField, GooseSpacing.S8))
    CoreText(
        text, role = GooseType.AxisTabular,
        modifier = Modifier.background(colors.coreRecess, shape).padding(horizontal = 6.dp, vertical = 1.dp),
        color = colors.contentSecondary,
    )
}

/** Ring when due; filled disc with a drawn check when taken: shape and value, not colour alone. */
@Composable
private fun CheckGlyph(taken: Boolean) {
    val colors = GooseTheme.colors
    Box(Modifier.size(28.dp).then(if (taken) Modifier.background(colors.signalRecoveryHigh, CircleShape) else Modifier), Alignment.Center) {
        Canvas(Modifier.size(28.dp)) {
            if (!taken) {
                drawCircle(colors.coreMeta, size.minDimension / 2 - 1.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                return@Canvas
            }
            val check = Path().apply {
                moveTo(size.width * .28f, size.height * .52f)
                lineTo(size.width * .44f, size.height * .68f)
                lineTo(size.width * .74f, size.height * .36f)
            }
            drawPath(check, colors.surfaceInstrument, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
