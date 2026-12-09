package com.noop.ui.designsystem

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.ui.goose.GooseHairlineRow
import com.noop.ui.goose.GooseInstrumentKvRow
import com.noop.ui.goose.gooseBleedPageEdge

/** True inside a [GooseSection] body, which already pads the page edge; a full-bleed primitive there pulls itself out. */
internal val LocalInsideGooseSection = staticCompositionLocalOf { false }

/**
 * A minor module (LAYOUT-GRAMMAR 2.4): 16 dp edge, 16 dp above and below, the caps label with one optional door on
 * the right, the content, then a 0.5 dp hairline. Modules stack on hairlines, never as cards inside cards.
 */
@Composable
fun GooseSection(
    title: String,
    modifier: Modifier = Modifier,
    trailingDoor: String? = null,
    onTrailingClick: (() -> Unit)? = null,
    showBottomRule: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16)) {
            GooseSectionLabel(title = title, trailing = trailingDoor, onTrailingClick = onTrailingClick)
            Spacer(Modifier.height(GooseSpacing.S8))
            CompositionLocalProvider(LocalInsideGooseSection provides true) { content() }
        }
        if (showBottomRule) GooseHairlineDivider()
    }
}

/** The caps section label with an optional count (plain) or door (with [onTrailingClick]) on the right. */
@Composable
fun GooseSectionLabel(
    title: String,
    modifier: Modifier = Modifier,
    trailing: String? = null,
    onTrailingClick: (() -> Unit)? = null,
) = com.noop.ui.goose.GooseSectionLabel(title = title, trailing = trailing, onTrailingClick = onTrailingClick, modifier = modifier)

/** The 0.5 dp rule between rows and modules. */
@Composable
fun GooseHairlineDivider(modifier: Modifier = Modifier) = com.noop.ui.goose.GooseHairlineDivider(modifier = modifier)

/**
 * Key on the left, mono value on the right, an optional delta: 40 dp, 48 dp when tappable. A chevron only on a row
 * that opens a page; [expanded] draws the expand glyph for a row that opens in place.
 */
@Composable
fun GooseKeyValueRow(
    key: String,
    value: String,
    modifier: Modifier = Modifier,
    delta: String? = null,
    valueColor: Color = GooseTheme.tokens.contentPrimary,
    deltaColor: Color = GooseTheme.tokens.contentSecondary,
    onClick: (() -> Unit)? = null,
    showChevron: Boolean = false,
    expanded: Boolean? = null,
    showRule: Boolean = true,
    keyMaxLines: Int = 1,
) = GooseInstrumentKvRow(
    key = key,
    keyMaxLines = keyMaxLines,
    value = value,
    delta = delta,
    deltaColor = deltaColor,
    valueColor = valueColor,
    showRule = showRule,
    onClick = onClick,
    modifier = modifier,
    showChevron = showChevron,
    expanded = expanded,
)

/**
 * A record: 56 dp minimum, title and subtitle (with a semantic [subtitleColor]), a trailing value or figure, a figure
 * below the subtitle, and a chevron (opens a page) or the expand glyph ([expanded], opens in place). A timed record
 * sets [timeText]: it sits in a fixed 52 dp mono column, so every timed title starts at x 68.
 */
@Composable
fun GooseRecordRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    timeText: String? = null,
    leadingDotColor: Color? = null,
    subtitleColor: Color? = null,
    subtitleMaxLines: Int = 2,
    trailingText: String? = null,
    trailingColor: Color = GooseTheme.tokens.contentPrimary,
    trailingContent: (@Composable () -> Unit)? = null,
    belowContent: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    showChevron: Boolean = true,
    expanded: Boolean? = null,
    onTrailingClick: (() -> Unit)? = null,
    pulseRingColor: Color? = null,
) = GooseHairlineRow(
    title = title,
    subtitle = subtitle,
    leadingDotColor = leadingDotColor,
    trailingText = trailingText,
    trailingColor = trailingColor,
    showChevron = showChevron,
    onClick = onClick,
    modifier = modifier.goosePressScale(
        enabled = onClick != null && onTrailingClick == null,
        pressedScale = GooseMotion.PRESS_SCALE,
        reducedMotion = LocalGooseReducedMotion.current,
    ),
    subtitleMaxLines = subtitleMaxLines,
    expanded = expanded,
    subtitleColor = subtitleColor,
    trailingContent = trailingContent,
    belowContent = belowContent,
    onTrailingClick = onTrailingClick,
    timeText = timeText,
    pulseRingColor = pulseRingColor,
    applyPressScale = false,
)

/** One stat in a [GooseStatStrip]: label, value, optional sub line; tappable when [GooseStatCell.onClick] is set. */
typealias GooseStatCell = com.noop.ui.goose.GooseStatCell

/**
 * Two to five aligned stats on one 64 dp strip between hairlines; three or four reflow two by two past 1.15x font
 * scale, five short ones stay one row. The strip owns the 16 dp page edge, so it is placed full-bleed and never padded;
 * inside a [GooseSection] it pulls itself out of the section's padding, so its first cell sits on the 16 dp edge either
 * way. Turn off a rule that would stack on the rule of the section or major next to it.
 */
@Composable
fun GooseStatStrip(
    cells: List<GooseStatCell>,
    modifier: Modifier = Modifier,
    showTopRule: Boolean = true,
    showBottomRule: Boolean = true,
) = com.noop.ui.goose.GooseStatStrip(
    cells = cells,
    modifier = if (LocalInsideGooseSection.current) modifier.gooseBleedPageEdge() else modifier,
    showTopRule = showTopRule,
    showBottomRule = showBottomRule,
)
