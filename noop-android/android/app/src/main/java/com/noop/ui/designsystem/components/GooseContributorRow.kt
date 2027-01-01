package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

private val ContributorRowHeight = 88.dp
private val PointsWidth = 104.dp

/**
 * What moved a score. The twin of `GooseContributorRow.swift`: same name, same parameters.
 *
 * Name and value; a wide track with the points it added or took; then the note.
 *
 * - [points]: added when above 0, taken when below. Null when it is not known.
 * - [note]: `Usual 66 to 86 ms. +12 vs 7 days`. When the value is missing, its reason stands there instead, and there are
 *   no points.
 * - [domain]: `tokens.sleep` or `tokens.strain` for a measurement that has a domain colour. See [GooseRangeTrack].
 * - [open]: opens that measurement for that day. Without it there is no chevron.
 *
 * The points have one width in every row, so every track in the list ends at the same place: 144 short of the row. Above two
 * steps larger the parts stand one under the other, and the track runs over the full width.
 */
@Composable
fun GooseContributorRow(
    name: String,
    shown: GooseShown,
    track: GooseTrack,
    note: String,
    modifier: Modifier = Modifier,
    points: Double? = null,
    share: String? = null,
    domain: Color? = null,
    swatch: Color? = null,
    compound: GooseMark? = null,
    open: (() -> Unit)? = null,
) {
    @Suppress("NAME_SHADOWING")
    val shown = shown.withReason()
    val tokens = GooseTheme.tokens
    val hasValue = shown is GooseShown.Value
    val drawn = if (hasValue) track else track.withoutMarker()
    val moved = points?.takeIf { hasValue && it.isFinite() }
    val movedText = moved?.let { GooseFormatter.points(it) }
    val shareText = share?.takeIf { hasValue && it.isNotEmpty() }
    val stageSwatch = swatch ?: domain?.takeIf {
        it == tokens.stageDeep || it == tokens.stageRem || it == tokens.stageLight || it == tokens.stageAwake
    }
    val titleLabel: @Composable (Modifier) -> Unit = { nameModifier ->
        if (stageSwatch == null) {
            GooseText(name, GooseType.RowTitle, nameModifier)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                StageSwatch(stageSwatch)
                GooseText(name, GooseType.RowTitle, nameModifier.alignByBaseline())
            }
        }
    }
    val value: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
            GooseShownValue(shown)
            GooseReadingChevron(opens = open != null)
        }
    }
    val top: @Composable (Modifier) -> Unit = { nameModifier ->
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(GooseSpacing.S12)) {
            Box(Modifier.weight(1f).alignByBaseline()) { titleLabel(nameModifier) }
            Box(Modifier.alignByBaseline()) { value() }
        }
    }
    val rightSpoken = movedText?.spoken ?: shareText?.let(::gooseSpokenForm)
    Column(
        modifier.readingRow(open, name, shown.aloud(), rightSpoken, if (hasValue) gooseSpokenForm(note) else null)
            .fillMaxWidth().heightIn(min = ContributorRowHeight).padding(vertical = GooseSpacing.S12),
        Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        FirstThatFits(
            Modifier.fillMaxWidth(),
            listOf<@Composable () -> Unit>(
                { top(Modifier) },
                { top(Modifier.breakable(mostLines = 2)) },
                {
                    Row(
                        Modifier.fillMaxWidth(),
                        Arrangement.spacedBy(GooseSpacing.S12),
                        Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            titleLabel(Modifier)
                            GooseShownValue(shown)
                        }
                        GooseReadingChevron(opens = open != null)
                    }
                },
            ),
        )
        if (isLargerThanTwoSteps) {
            // By itself on its line, the track runs over the full width.
            GooseRangeTrack(drawn, GooseTrackWidth.Full, domain = domain, compound = compound)
            if (moved != null && movedText != null) {
                Points(moved, movedText)
            } else if (shareText != null) {
                GooseText(shareText, GooseType.Body, color = tokens.textPrimary)
            }
        } else {
            Row(
                // The chevron and the 4 before it.
                Modifier.fillMaxWidth().padding(end = GooseSpacing.S4 + readingChevronWidth),
                Arrangement.spacedBy(GooseSpacing.S20), Alignment.CenterVertically,
            ) {
                GooseRangeTrack(drawn, GooseTrackWidth.Full, Modifier.weight(1f), domain, compound)
                // More at larger text, and the same in every row.
                Box(Modifier.width(PointsWidth * LocalDensity.current.fontScale.coerceAtLeast(1f)), Alignment.CenterEnd) {
                    if (moved != null && movedText != null) {
                        Points(moved, movedText)
                    } else if (shareText != null) {
                        GooseText(shareText, GooseType.Body, color = tokens.textPrimary)
                    }
                }
            }
        }
        GooseSecondLine(shown, note, GooseTone.None)
    }
}

@Composable
private fun RowScope.StageSwatch(colour: Color) {
    val lift = with(LocalDensity.current) { 2.dp.roundToPx() }
    Box(Modifier.alignBy { it.measuredHeight + lift }.size(12.dp, 6.dp).background(colour, RoundedCornerShape(2.dp)))
}

/** `+16 points` after a small triangle: up and good when it helped the score, down and low when it lowered it. */
@Composable
private fun Points(points: Double, readout: GooseReadout) {
    val tokens = GooseTheme.tokens
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
        // Nothing for `0 points`, also when it was rounded to that.
        if (!readout.text.startsWith("0")) {
            val helped = points > 0
            Canvas(Modifier.size(8.dp, 7.dp)) {
                val tip = if (helped) 0f else size.height
                val foot = size.height - tip
                val triangle = Path().apply {
                    moveTo(size.width / 2, tip)
                    lineTo(size.width, foot)
                    lineTo(0f, foot)
                    close()
                }
                drawPath(triangle, if (helped) tokens.good else tokens.low)
            }
        }
        GooseText(readout, GooseType.Body, color = tokens.textPrimary)
    }
}
