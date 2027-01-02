package com.noop.ui.designsystem.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

private val MetricRowHeight = 64.dp

/** The least room for a value, so that the tracks of a list stand in line. */
private val MetricValueWidth = 88.dp

/**
 * One measurement in a list: name and comparison, range track, value, chevron. The twin of `GooseMetricRow.swift`: same
 * name, same parameters.
 *
 * - [note]: a comparison (`+12 vs 7 days`), a target (`Target 14 to 18`) or a limit (`Above 50 mg`). When the value is
 *   missing, its reason stands there instead.
 * - [noteTone]: puts a dot before the note.
 * - [shown]: the whole readout. Without a value the track has no marker.
 * - [domain]: `tokens.sleep` or `tokens.strain` for a measurement that has a domain colour. See [GooseRangeTrack].
 * - [compound]: the mark of the compound whose level it is, "Caffeine at bed". The band has its colour.
 * - [open]: opens that measurement for that day, from anywhere in the row. Without it there is no chevron. Its room is
 *   kept, so that the tracks of a list stay in line.
 *
 * At larger text room is found in this order: the track gets narrower, the name takes a second line, the value moves
 * under the name. Above two steps larger the parts stand one under the other. Nothing is ever cut off.
 *
 * The page draws the hairline between two rows.
 */
@Composable
fun GooseMetricRow(
    name: String,
    shown: GooseShown,
    modifier: Modifier = Modifier,
    note: String? = null,
    noteTone: GooseTone = GooseTone.None,
    track: GooseTrack? = null,
    domain: Color? = null,
    compound: GooseMark? = null,
    open: (() -> Unit)? = null,
) {
    @Suppress("NAME_SHADOWING")
    val shown = shown.withReason()
    val drawn = if (shown is GooseShown.Value) track else track?.withoutMarker()
    val rowTrack: @Composable (Dp) -> Unit = { width ->
        if (drawn != null) GooseRangeTrack(drawn, GooseTrackWidth.Row, Modifier.width(width), domain, compound)
    }
    // Name and note, track, value, chevron.
    val beside: @Composable (Dp, Boolean) -> Unit = { trackWidth, wraps ->
        Row(
            Modifier.fillMaxWidth().heightIn(min = MetricRowHeight).padding(vertical = if (wraps) GooseSpacing.S12 else GooseSpacing.S8),
            Arrangement.spacedBy(GooseSpacing.S12), Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), Arrangement.spacedBy(GooseSpacing.S4)) {
                GooseText(name, GooseType.RowTitle, if (wraps) Modifier.breakable(mostLines = 2) else Modifier)
                GooseSecondLine(shown, note, noteTone, if (wraps) Modifier.breakable() else Modifier)
            }
            rowTrack(trackWidth)
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.widthIn(min = MetricValueWidth), Alignment.CenterEnd) { GooseShownValue(shown) }
                GooseReadingChevron(opens = open != null)
            }
        }
    }
    val under: @Composable (Boolean) -> Unit = { stacked ->
        Row(
            Modifier.fillMaxWidth().heightIn(min = MetricRowHeight).padding(vertical = GooseSpacing.S12),
            Arrangement.spacedBy(GooseSpacing.S12), Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), Arrangement.spacedBy(GooseSpacing.S4)) {
                GooseText(name, GooseType.RowTitle)
                GooseShownValue(shown)
                if (stacked && drawn != null) GooseRangeTrack(drawn, GooseTrackWidth.Full, domain = domain, compound = compound)
                GooseSecondLine(shown, note, noteTone)
            }
            if (!stacked) rowTrack(TrackNarrowRowWidth)
            GooseReadingChevron(opens = open != null)
        }
    }
    Box(modifier.readingRow(open, name, shown.aloud(), note?.takeIf { shown is GooseShown.Value }?.let(::gooseSpokenForm))) {
        if (isLargerThanTwoSteps) {
            // Above two steps larger: name, value, track, then the note.
            under(true)
        } else {
            FirstThatFits(
                Modifier.fillMaxWidth(),
                listOf<@Composable () -> Unit>(
                    { beside(TrackRowWidth, false) },
                    { beside(TrackNarrowRowWidth, false) },
                    { beside(TrackNarrowRowWidth, true) },
                    { under(false) },
                ),
            )
        }
    }
}

// --- Shared with `GooseContributorRow` ---

/** The caller's note, or the reason of a missing value. Null while the value is coming. */
internal fun GooseShown.secondLine(note: String?): String? = when (this) {
    is GooseShown.Value -> note
    is GooseShown.Missing -> reason.text
    GooseShown.Loading -> null
}

/** The line under a measurement's name: the note, the reason of a missing value, or the bar while it is coming. */
@Composable
internal fun GooseSecondLine(shown: GooseShown, note: String?, tone: GooseTone, modifier: Modifier = Modifier) {
    val line = shown.secondLine(note)
    if (shown == GooseShown.Loading) {
        // As high as the line that will come.
        Box(modifier.widthIn(min = 88.dp), Alignment.CenterStart) {
            GooseText(GooseFormatter.noValue, GooseType.Detail, color = Color.Transparent)
            GoosePlaceholder(width = 88.dp)
        }
    } else if (line != null) {
        val dot = shown is GooseShown.Value && tone != GooseTone.None
        Row(modifier, Arrangement.spacedBy(GooseSpacing.S8)) {
            if (dot) GooseNoteDot(tone)
            GooseText(line, GooseType.Detail, Modifier.alignByBaseline())
        }
    }
}

/** The one chevron of every row: 16, and as much larger as the text is, up to 24. */
private val ChevronSize = 16.dp
private val MostChevron = 24.dp

/** How wide [GooseReadingChevron] is at the user's text size. */
internal val readingChevronWidth: Dp
    @Composable
    @ReadOnlyComposable
    get() = minOf(MostChevron, ChevronSize * LocalDensity.current.fontScale)

/** A chevron says that the row opens something. A row without one opens nothing. Without [opens] its room is kept. */
@Composable
internal fun GooseReadingChevron(opens: Boolean) = GooseIconView(
    GooseIcon.Forward, Modifier.alpha(if (opens) 1f else 0f), ChevronSize, MostChevron, GooseTheme.tokens.textTertiary,
)

/**
 * A row that is one thing to TalkBack, and one button when it opens something. Pressed, a row on the page takes the next
 * surface up, across the whole width: over the side margins too.
 */
@Composable
internal fun Modifier.readingRow(open: (() -> Unit)?, vararg words: String?): Modifier {
    val said = words.filterNotNull().joinToString(", ")
    if (open == null) return clearAndSetSemantics { contentDescription = said }
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val raised = GooseTheme.tokens.raised
    return this
        .clickable(source, indication = null, role = Role.Button, onClick = open)
        .drawBehind {
            if (pressed) {
                val margin = GooseSpacing.PageMargin.toPx()
                drawRect(raised, Offset(-margin, 0f), Size(size.width + 2 * margin, size.height))
            }
        }
        .clearAndSetSemantics { contentDescription = said }
}
