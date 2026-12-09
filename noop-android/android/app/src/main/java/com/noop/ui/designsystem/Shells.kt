package com.noop.ui.designsystem

import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import com.noop.ui.GooseDockItem
import com.noop.ui.GooseTab
import com.noop.ui.goose.LocalGooseMajorHeight
import com.noop.ui.goose.gooseMajorHeight

/** Whisper floating bottom dock: delegates to [com.noop.ui.goose.GooseFloatingPillDock]. */
@Composable
fun GooseWhisperDock(
    selected: GooseTab,
    onSelect: (GooseDockItem) -> Unit,
    modifier: Modifier = Modifier,
) = com.noop.ui.goose.GooseFloatingPillDock(
    selected = selected,
    onSelect = onSelect,
    modifier = modifier,
)

/**
 * The bottom of a page that is also a docked root tab ([asTab]: Doses, Food) is the dock's line, so its rows and
 * bottom strips sit above the dock; a pushed page ends at the navigation bar.
 */
fun Modifier.gooseDockClearance(asTab: Boolean): Modifier =
    (if (asTab) padding(bottom = GooseSpacing.DockedPageClearance) else this).navigationBarsPadding()

/**
 * The page: a sticky 56 dp header (or none for a root tab), the [major] instrument on the first 3/5 of the screen,
 * then the minors. [modifier] applies in both header modes. A root tab sets [showHeader] false and needs no title,
 * and sets [reserveBottomDock] so its last row clears the dock. A null [onBack] drops the header's Back door.
 */
@Composable
fun GoosePageShell(
    title: String = "",
    subtitle: String? = null,
    onBack: (() -> Unit)? = {},
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    reserveBottomDock: Boolean = false,
    listState: LazyListState = rememberLazyListState(),
    trailing: (@Composable () -> Unit)? = null,
    major: (@Composable () -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) = com.noop.ui.goose.GoosePageShell(
    title = title,
    subtitle = subtitle,
    onBack = onBack,
    modifier = modifier,
    showHeader = showHeader,
    bottomPadding = if (reserveBottomDock) GooseSpacing.DockClearance else GooseSpacing.Section,
    listState = listState,
    trailing = trailing,
    major = major,
    content = content,
)

/**
 * Standard 56 dp subpage header with top status-bar window insets and bottom hairline (`A7`). A null [onBack]
 * drops the Back door (a docked root tab).
 */
@Composable
fun GoosePageHeader(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)?,
    trailing: (@Composable () -> Unit)? = null,
) = com.noop.ui.goose.GooseSubpageHeader(
    title = title,
    subtitle = subtitle,
    onBack = onBack,
    instrumentMode = true,
    trailing = trailing,
)

internal const val MAJOR_KICKER_TAG = "goose_major_kicker"
internal const val MAJOR_HEADLINE_TAG = "goose_major_headline"
internal const val MAJOR_CHOICE_TAG = "goose_major_choice"
internal const val MAJOR_PLOT_TAG = "goose_major_plot"
/** A major's headline when there is no value (DESIGN-SPEC-R5 §9). */
internal const val NO_VALUE = "—"
internal const val MAJOR_READOUT_TAG = "goose_major_readout"
internal const val MAJOR_SOURCE_TAG = "goose_major_source"

/** The plot never shrinks below this; past it the major grows instead (LAYOUT-GRAMMAR 2.10). */
internal val MajorPlotMinHeight = 140.dp

/** Shared major-instrument height (`0.58` of first screen, clamped `400..540 dp`). */
@Composable
fun gooseMajorHeight() = gooseMajorHeight(LocalConfiguration.current.screenHeightDp.dp)

/** The choice row and the readout row hold a 48 dp door, so each is 48 dp whether or not a door is there. */
internal val MajorTouchRow = 48.dp

/**
 * The page's one subject instrument (LAYOUT-GRAMMAR 2.3). Its rows sit at the same place on every page, empty or not:
 * kicker (24), headline with unit, comparison and a context line (64), choice row (48), the elastic [plot], the
 * scrub [readout] (48) and a one-line [source] (28). Choice and readout take the full 48 dp touch height so a door
 * in either never moves the rows below. It holds the major height even while loading, so the page never jumps.
 * [plot] receives the modifier that gives it the remaining height. A page with nothing to switch passes
 * [showChoiceRow] false, so the choice row is not reserved and the plot takes its 48 dp; [tabs] is ignored then.
 */
@Composable
fun GooseMajorInstrument(
    kicker: String,
    value: String,
    plot: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    statusRight: String? = null,
    unit: String? = null,
    comparison: String? = null,
    contextLine: String? = null,
    tabs: (@Composable () -> Unit)? = null,
    readout: (@Composable () -> Unit)? = null,
    source: String? = null,
    useMonumentOdometer: Boolean = false,
    liveRegionPolite: Boolean = false,
    allowIntrinsicPlotHeight: Boolean = false,
    showChoiceRow: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val shellHeight = LocalGooseMajorHeight.current
    val height = if (shellHeight.isSpecified) shellHeight else gooseMajorHeight(LocalConfiguration.current.screenHeightDp.dp)
    val edge = Modifier.padding(horizontal = GooseSpacing.PageEdge)
    // Unbounded so a parent with room to spare never stretches the elastic plot past the major height.
    Column(modifier.fillMaxWidth().wrapContentHeight(align = Alignment.Top, unbounded = true).heightIn(min = height)) {
        Row(
            edge.fillMaxWidth().heightIn(min = 24.dp).testTag(MAJOR_KICKER_TAG),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(kicker.uppercase(), Modifier.weight(1f).padding(bottom = 2.dp), style = GooseType.Overline, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (statusRight != null) Text(statusRight.uppercase(), Modifier.padding(bottom = 2.dp), style = GooseType.Overline, maxLines = 1)
        }
        Column(edge.fillMaxWidth().heightIn(min = 64.dp).testTag(MAJOR_HEADLINE_TAG)) {
            // §1.7: the comparison sits right of the headline when it fits beside it, else drops under it; never cut.
            Layout(
                modifier = Modifier.fillMaxWidth(),
                content = {
                    Row(verticalAlignment = Alignment.Bottom) {
                        if (value == NO_VALUE) {
                            // §9: no value is a thin Space Grotesk Light em-dash at Ink500, never a bright Monument bar (B-05).
                            Text(NO_VALUE, style = GooseType.Headline.copy(fontWeight = FontWeight.Light, color = tokens.contentTertiary), maxLines = 1)
                        } else if (useMonumentOdometer) {
                            GooseOdometer(
                                text = value,
                                style = GooseType.Monument,
                                color = tokens.contentPrimary,
                                liveRegionPolite = liveRegionPolite,
                            )
                        } else {
                            Text(value, style = GooseType.Headline, maxLines = 1)
                        }
                        if (unit != null) {
                            Spacer(Modifier.width(GooseSpacing.S8))
                            Text(
                                unit,
                                Modifier.padding(bottom = GooseSpacing.S4),
                                style = if (useMonumentOdometer) {
                                    GooseType.MonumentUnit.copy(color = tokens.contentSecondary)
                                } else {
                                    GooseType.Caption.copy(color = tokens.contentSecondary)
                                },
                                maxLines = 1,
                            )
                        }
                    }
                    if (comparison != null) {
                        Text(comparison, Modifier.padding(bottom = GooseSpacing.S4), style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    }
                },
            ) { measurables, constraints ->
                val width = constraints.maxWidth
                val head = measurables[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
                val gap = GooseSpacing.S12.roundToPx()
                val cmp = measurables.getOrNull(1)
                val beside = cmp != null && head.width + gap + cmp.maxIntrinsicWidth(Constraints.Infinity) <= width
                val cmpPlaced = cmp?.measure(Constraints(maxWidth = if (beside) width - head.width - gap else width))
                val height = if (beside) maxOf(head.height, cmpPlaced!!.height) else head.height + (cmpPlaced?.height ?: 0)
                layout(width, height) {
                    if (beside) {
                        head.place(0, height - head.height)
                        cmpPlaced!!.place(width - cmpPlaced.width, height - cmpPlaced.height)
                    } else {
                        head.place(0, 0)
                        cmpPlaced?.place(0, head.height)
                    }
                }
            }
            if (contextLine != null) {
                // Two lines at most, broken only between `·` clauses (A-03).
                Text(keepClausesWhole(contextLine), style = GooseType.Caption.copy(color = tokens.contentSecondary), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (showChoiceRow) {
            Box(Modifier.fillMaxWidth().heightIn(min = MajorTouchRow).testTag(MAJOR_CHOICE_TAG), contentAlignment = Alignment.CenterStart) {
                tabs?.invoke()
            }
        }
        val plotModifier = if (allowIntrinsicPlotHeight) {
            edge.fillMaxWidth().heightIn(min = MajorPlotMinHeight).testTag(MAJOR_PLOT_TAG)
        } else {
            edge.weight(1f).fillMaxWidth().heightIn(min = MajorPlotMinHeight).testTag(MAJOR_PLOT_TAG)
        }
        plot(plotModifier)
        Box(edge.fillMaxWidth().heightIn(min = MajorTouchRow).testTag(MAJOR_READOUT_TAG), contentAlignment = Alignment.CenterStart) {
            readout?.invoke()
        }
        Box(edge.fillMaxWidth().heightIn(min = 28.dp).testTag(MAJOR_SOURCE_TAG), contentAlignment = Alignment.CenterStart) {
            if (source != null) Text(source, style = GooseType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(GooseSpacing.S8))
    }
}

/**
 * Joins the words inside each ` · ` clause with no-break spaces, so a wrapped line breaks only between clauses. A line
 * of one clause is left as it is, free to wrap at any space.
 */
internal fun keepClausesWhole(line: String): String =
    if (" · " !in line) line else line.split(" · ").joinToString(" · ") { it.replace(' ', '\u00A0') }

/** The one modal sheet: colours, shape, header and the landscape blocker are owned here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseModalSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState,
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) = com.noop.ui.goose.GooseModalSheet(
    onDismissRequest = onDismissRequest,
    sheetState = sheetState,
    modifier = modifier,
    title = title,
    subtitle = subtitle,
    content = content,
)

/** The one confirm dialog. */
@Composable
fun GooseConfirmDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) = com.noop.ui.goose.GooseConfirmDialog(
    onDismissRequest = onDismissRequest,
    confirmButton = confirmButton,
    modifier = modifier,
    dismissButton = dismissButton,
    title = title,
    text = text,
)

/**
 * The one Undo bar: void surface, 0.5 dp graticule hairline, the message and a 48 dp Undo door. It takes every touch
 * that lands on it, so a tap on the bar never falls through to the row beneath. The caller owns when it shows.
 */
@Composable
fun GooseUndoSnackbar(
    message: String,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
    undoLabel: String = "Undo",
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier
            .fillMaxWidth()
            .background(tokens.surfaceVoid, GooseShapes.Control)
            .border(0.5.dp, tokens.borderGraticule, GooseShapes.Control)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            }
            .padding(start = GooseSpacing.S16, end = GooseSpacing.S8),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            Modifier.weight(1f).padding(vertical = GooseSpacing.S12),
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(GooseSpacing.S8))
        GooseTextDoor(text = undoLabel, onClick = onUndo)
    }
}
