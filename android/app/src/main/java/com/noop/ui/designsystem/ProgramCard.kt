package com.noop.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseMissing
import java.util.Locale

/** One protocol card: a daily stack, a stepped titration, an on/off cycle or an N-of-1 trial. */
@Immutable
data class ProgramCardSpec(
    val id: String,
    val kind: Kind,
    val title: String,
    /** Phase or cadence, e.g. `"Step 2 of 4"`, `"Week 3 · On"`. */
    val phase: String,
    val level: Level? = null,
    /** Whole-percent adherence over the program so far; null before the first scheduled dose. */
    val adherencePercent: Int? = null,
    /** Change against the 14-day baseline; null while the baseline is still calibrating. */
    val baselineDelta: Double? = null,
    val deltaUnit: String = "",
    val deltaLabel: String = "vs 14d Baseline",
    /** The program has started and none of its doses was due yet. Only then does the card say so in place of a share. */
    val nothingDueYet: Boolean = false,
) {
    enum class Kind(val spoken: String) { DailyStack("Daily stack"), SteppedTitration("Titration"), OnOffCycle("Cycle"), NofOneTrial("N-of-1 trial") }
    enum class Level(val label: String) { Peak("Peak"), Trough("Trough") }
}

internal fun formatSignedDelta(delta: Double): String = when {
    delta > 0 -> "+" + "%.1f".format(Locale.US, delta)
    delta < 0 -> "−" + "%.1f".format(Locale.US, -delta)
    else -> "0.0"
}

/** What stands for the share while the core gives none. Null: the line above says how many were taken, or there is nothing to say. */
private val ProgramCardSpec.withoutShare: String? get() = GooseMissing.NothingDue.text.takeIf { nothingDueYet }

internal fun ProgramCardSpec.spokenName(): String = listOfNotNull(
    title,
    kind.spoken,
    phase,
    level?.label,
    adherencePercent?.let { "$it percent adherence" } ?: withoutShare,
    baselineDelta?.let { "${formatSignedDelta(it)} $deltaUnit $deltaLabel".replace("  ", " ") } ?: "Calibrating",
).joinToString(", ")

/**
 * The program card. Its concentric inset well holds the tabular adherence reading and the baseline delta, or an
 * honest `Calibrating` when the baseline is not yet established. The whole card is one tap target.
 */
@Composable
fun ProgramCard(spec: ProgramCardSpec, modifier: Modifier = Modifier, send: Send) {
    val colors = GooseTheme.colors
    val padding = GooseSpacing.S16
    val activate = { send(Event(spec.id, Event.Command.Activate)) }
    GooseSurface(Tier.Slab, Wash.None, cornerMark = false, modifier = modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button, onClick = activate)
                .clearAndSetSemantics {
                    contentDescription = spec.spokenName()
                    role = Role.Button
                    onClick { activate(); true }
                }
                .padding(padding),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                CoreText(spec.title, role = GooseType.CardTitle, modifier = Modifier.weight(1f), color = colors.contentPrimary, weight = FontWeight.SemiBold, maxLines = 2)
                spec.level?.let { Badge(it.label, if (it == ProgramCardSpec.Level.Peak) colors.coreIndex else colors.coreMeta) }
            }
            Badge(spec.phase, colors.contentSecondary)
            // R_inner = R_outer - padding: the well's corners run parallel to the slab's.
            val well = RoundedCornerShape(GooseConcentricRadius.inner(GooseRadius.coreSlab, padding))
            Row(
                Modifier.fillMaxWidth().background(colors.coreRecess, well).padding(GooseSpacing.S12),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                // The two numbers share a baseline, as the iPhone's `.lastTextBaseline` well: Space Grotesk 30/36 and
                // Inter 18/24 set bottom to bottom would leave the delta about 3.5 dp low.
                // Without a share it is empty and keeps the other number at its place.
                Column(Modifier.alignBy(LastBaseline), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val share = spec.adherencePercent
                    val words = spec.withoutShare
                    if (share != null || words != null) CoreText("Adherence", role = GooseType.Caption, color = colors.coreMeta)
                    // The card's number: a card value, its `%` in the one unit style (the iPhone's `ProgramCard`).
                    if (share != null) GooseNumeral(share.toString(), "%", Core14Type.CardValue, spoken = "$share percent adherence")
                    else if (words != null) CoreText(words, role = GooseType.VitalNumber, color = colors.coreMeta)
                }
                Column(Modifier.alignBy(LastBaseline), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    CoreText(spec.deltaLabel, role = GooseType.Caption, color = colors.coreMeta)
                    val delta = spec.baselineDelta
                    if (delta == null) CoreText("Calibrating", role = GooseType.VitalNumber, color = colors.coreMeta)
                    // `−3.0 bpm` is one compact row value, its unit in the same text (the iPhone's `ProgramCard`).
                    else GooseNumeral(
                        listOf(formatSignedDelta(delta), spec.deltaUnit).filter(String::isNotBlank).joinToString(" "),
                        null, Core14Type.RowValue(compact = true), spoken = "",
                    )
                }
            }
        }
    }
}

/** A text badge: label, value-contrast ink on the recessed well. Text, so state never rests on colour alone. */
@Composable
private fun Badge(text: String, ink: androidx.compose.ui.graphics.Color) {
    val shape = RoundedCornerShape(GooseConcentricRadius.inner(GooseRadius.coreField, GooseSpacing.S4))
    CoreText(
        text, role = GooseType.AxisTabular,
        modifier = Modifier.background(GooseTheme.colors.coreRecess, shape).padding(horizontal = 8.dp, vertical = 2.dp),
        color = ink, maxLines = 1,
    )
}
