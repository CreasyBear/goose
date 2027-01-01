package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseStrapState
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Opens the place where sample data is turned off. Null outside sample data. The shell sets it, and [GooseHeader] then draws
 * the chip "Sample data" on every page, so no page passes anything. The twin of `gooseSampleData`.
 */
val LocalGooseSampleData = compositionLocalOf<(() -> Unit)?> { null }

/** The one item at the right of the title line. In sample data the chip "Sample data" stands in the place of [Strap] and of [None]. */
@Immutable
sealed interface GooseHeaderTrailing {
    data object None : GooseHeaderTrailing

    /** Day pages, and the Strap page. [open] is null on the Strap page itself. */
    data class Strap(val state: GooseStrapState, val open: (() -> Unit)? = null) : GooseHeaderTrailing

    /** Every other page: one quiet button. */
    data class Action(
        val action: GooseAction,
        val icon: GooseIcon? = null,
        val modifier: Modifier = Modifier,
    ) : GooseHeaderTrailing
}

/** The second line of a day page. [of] builds it for a day, [month] for the dose calendar. */
@Immutable
data class GooseHeaderDay(
    /** `Tue 22 Dec`, or `December 2026`. */
    val dateText: String,
    val isToday: Boolean,
    val previous: () -> Unit,
    /** Null on today: the arrow is dimmed and off. */
    val next: (() -> Unit)?,
    /** Behind the quiet "Today" of a past day. A month has none. */
    val goToToday: (() -> Unit)?,
    /** Behind the date. A month has none, and then no arrow stands beside it. */
    val openCalendar: (() -> Unit)?,
    /** The date as TalkBack says it: `Tuesday 22 December 2026`. */
    val spokenDate: String,
    /** `Synced 20:40`. It is drawn on today only. */
    val syncedText: String? = null,
) {
    companion object {
        /**
         * The date line of a day page. [today] is the 04:00 day, and no day after it can be chosen. [syncedAt] is when data
         * was last saved on this phone.
         */
        fun of(
            day: LocalDate,
            today: LocalDate,
            syncedAt: Long?,
            now: Long,
            zone: ZoneId,
            select: (LocalDate) -> Unit,
            openCalendar: () -> Unit,
        ): GooseHeaderDay {
            val isToday = !day.isBefore(today)
            return GooseHeaderDay(
                dateText = GooseFormatter.shortDate(day, today = today),
                syncedText = if (isToday) GooseFormatter.synced(syncedAt, now = now, zone = zone) else null,
                isToday = isToday,
                previous = { select(day.minusDays(1)) },
                next = if (isToday) null else ({ select(day.plusDays(1)) }),
                goToToday = { select(today) },
                openCalendar = openCalendar,
                spokenDate = GooseFormatter.longDate(day),
            )
        }

        /** The month of the dose calendar, with its two arrows and nothing else. [month] and what [turn] gives are first days. */
        fun month(month: LocalDate, today: LocalDate, turn: (LocalDate) -> Unit): GooseHeaderDay {
            val shown = YearMonth.from(month)
            val following = shown.plusMonths(1).atDay(1)
            val name = GooseFormatter.month(shown.year, shown.monthValue)
            return GooseHeaderDay(
                dateText = name,
                isToday = following.isAfter(today),
                previous = { turn(shown.minusMonths(1).atDay(1)) },
                next = if (following.isAfter(today)) null else ({ turn(following) }),
                goToToday = null,
                openCalendar = null,
                spokenDate = name,
            )
        }
    }
}

/**
 * What stands at the top of a page. The twin of `GooseHeader.swift`.
 *
 * Line 1 has the back arrow of a pushed page, the title and one item. Line 2 is only for the day. [GoosePage] pins line 1,
 * lets line 2 scroll away and sets [scrolled], so a page only says what stands in it. In sample data the chip "Sample data"
 * stands at the right, or under the last line where a button has that place.
 *
 * - [titleShrinks]: only for a compound's name. It goes to 24, then 20, then onto a second line.
 * - [scrolled]: a hairline under line 1, and on a day page the date in place of the chip.
 */
@Immutable
data class GooseHeader(
    val title: String,
    val titleShrinks: Boolean = false,
    val back: GooseAction? = null,
    val trailing: GooseHeaderTrailing = GooseHeaderTrailing.None,
    val day: GooseHeaderDay? = null,
    val scrolled: Boolean = false,
)

internal const val GOOSE_HEADER_TITLE_TAG = "header.title"
internal const val GOOSE_HEADER_DAY_TAG = "header.day"

/** Line 1 and line 2, each. */
private val HeaderLine = 44.dp

/**
 * An arrow is drawn in the middle of its tap area. The area reaches this far past the margin, so the arrow itself stands on
 * the margin.
 */
private val ArrowReach = 20.dp

/** What is left over at the other side of the back arrow, so the title stands as far from it as on iOS. */
private val BackSpare = 2.dp
private val BackIcon = 24.dp
private val DownIcon = 16.dp

/** The two smaller sizes of a compound's name. */
private val SmallerTitles = listOf(24.sp to 28.sp, 20.sp to 24.sp)

/** Both lines of [header], for a place that is not a [GoosePage]. */
@Composable
fun GooseHeader(header: GooseHeader, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        GooseHeaderTitleLine(header, showsDate = header.scrolled)
        header.day?.let { GooseHeaderDateLine(it) }
        LocalGooseSampleData.current?.let { if (header.trailing is GooseHeaderTrailing.Action) GooseHeaderSampleLine(it) }
    }
}

/**
 * Line 1, on black, with its hairline once the page has scrolled. [showsDate] puts the date in place of the item at the
 * right, once the date line is out of sight.
 */
@Composable
internal fun GooseHeaderTitleLine(
    header: GooseHeader,
    showsDate: Boolean,
    modifier: Modifier = Modifier,
    margin: Dp = GooseSpacing.PageMargin,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier.fillMaxWidth().background(tokens.page)
            .drawWithContent {
                drawContent()
                if (header.scrolled) {
                    val line = GooseSpacing.SurfaceHairlineWidth.toPx()
                    drawRect(tokens.faintLine, Offset(0f, size.height - line), Size(size.width, line))
                }
            }
            .padding(horizontal = margin),
    ) {
        OnOneLineOrTwo(
            back = header.back,
            // A name that shrinks finds its own room.
            stays = header.titleShrinks,
            leads = buildList {
                val title = Modifier.semantics { heading() }.testTag(GOOSE_HEADER_TITLE_TAG)
                add {
                    if (header.titleShrinks) {
                        GooseShrinkingTitle(header.title, title)
                    } else {
                        GooseText(header.title, GooseType.PageTitle, title)
                    }
                }
                if (!header.titleShrinks) {
                    SmallerTitles.forEach { (size, line) ->
                        add {
                            GooseText(
                                header.title,
                                GooseType.PageTitle.copy(
                                    fontSize = size,
                                    lineHeight = line,
                                    letterSpacing = GooseType.PageTitle.letterSpacing * (size.value / GooseType.PageTitle.fontSize.value),
                                ),
                                title,
                                lines = 1,
                            )
                        }
                    }
                }
            },
            item = { HeaderItem(header, showsDate) },
        )
    }
}

/**
 * The title, and the item at the right. When an item stands at the right, the title tries 28, 24, then 20 on one line before
 * putting the item under the title, so neither is cut and descenders stay clear of the scrolled hairline.
 */
@Composable
private fun OnOneLineOrTwo(
    back: GooseAction?,
    stays: Boolean,
    leads: List<@Composable () -> Unit>,
    item: @Composable () -> Unit,
) {
    Layout(
        content = {
            // Unplaced candidates still contribute semantics. The back action belongs to the line once.
            Box { back?.let { BackArrow(it) } }
            leads.forEach { lead -> Box { lead() } }
            Box { item() }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val line = HeaderLine.roundToPx()
        val pad = GooseSpacing.S4.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val arrow = measurables.first()
        val candidates = measurables.subList(1, measurables.lastIndex)
        val right = measurables.last().measure(loose)
        val gap = if (right.width == 0) 0 else GooseSpacing.S12.roundToPx()
        val room = maxOf(0, width - right.width - gap)
        // Use the arrow's layout width after reach, including when the item moves below the title.
        val titleRoom = room - arrow.maxIntrinsicWidth(Constraints.Infinity)
        val singleLineCandidate = when {
            right.width == 0 -> candidates.first()
            stays -> candidates.first().takeIf { it.minIntrinsicWidth(Constraints.Infinity) <= titleRoom }
            else -> candidates.firstOrNull { it.maxIntrinsicWidth(Constraints.Infinity) <= titleRoom }
        }
        val stacked = singleLineCandidate == null
        val leftWidth = if (stacked) width else room
        val button = arrow.measure(loose.copy(maxWidth = leftWidth))
        val title = (singleLineCandidate ?: candidates.first()).measure(loose.copy(maxWidth = leftWidth - button.width))
        val rowHeight = maxOf(button.height, title.height)
        val top = maxOf(rowHeight + pad * 2, line)
        val rowY = (top - rowHeight) / 2
        layout(width, if (stacked) top + right.height + pad else top) {
            button.placeRelative(0, rowY + Alignment.CenterVertically.align(button.height, rowHeight))
            title.placeRelative(button.width, rowY + Alignment.CenterVertically.align(title.height, rowHeight))
            right.placeRelative(width - right.width, if (stacked) top else (top - right.height) / 2)
        }
    }
}

@Composable
private fun BackArrow(back: GooseAction) {
    ArrowButton(
        GooseIcon.Back, back.spoken, "header.back", Modifier.reach(start = ArrowReach, end = BackSpare), size = BackIcon,
        press = back.run.takeIf { back.enabled },
    )
}

/** A compound's name, and the title of a sheet: 28, then 24, then 20, then onto a second line at 20. */
@Composable
internal fun GooseShrinkingTitle(title: String, modifier: Modifier) {
    Layout(
        content = {
            GooseText(title, GooseType.PageTitle)
            SmallerTitles.forEach { (size, line) ->
                GooseText(
                    title,
                    GooseType.PageTitle.copy(
                        fontSize = size, lineHeight = line,
                        letterSpacing = GooseType.PageTitle.letterSpacing * (size.value / GooseType.PageTitle.fontSize.value),
                    ),
                )
            }
        },
        modifier = modifier,
    ) { names, constraints ->
        // Only the one that is used is placed, so TalkBack finds one name.
        val name = names.firstOrNull { it.maxIntrinsicWidth(Constraints.Infinity) <= constraints.maxWidth } ?: names.last()
        val placed = name.measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(placed.width, placed.height) { placed.placeRelative(0, 0) }
    }
}

@Composable
private fun HeaderItem(header: GooseHeader, showsDate: Boolean) {
    val day = header.day
    if (showsDate && day != null) {
        DateButton(day, Alignment.CenterEnd, withArrow = false)
        return
    }
    val openSampleData = LocalGooseSampleData.current
    if (openSampleData != null && header.trailing !is GooseHeaderTrailing.Action) {
        GooseChip(GooseStrapState.Sample, open = openSampleData)
        return
    }
    when (val item = header.trailing) {
        GooseHeaderTrailing.None -> Unit
        is GooseHeaderTrailing.Strap -> GooseChip(item.state, open = item.open)
        is GooseHeaderTrailing.Action -> GooseButton(
            action = item.action, kind = GooseButtonKind.Quiet, icon = item.icon, modifier = item.modifier,
        )
    }
}

/**
 * In sample data, the chip "Sample data" of a page with a button at the right: at the left, 8 under the last line. It scrolls
 * away.
 */
@Composable
internal fun GooseHeaderSampleLine(open: () -> Unit, modifier: Modifier = Modifier, margin: Dp = GooseSpacing.PageMargin) {
    Box(modifier.fillMaxWidth().padding(horizontal = margin).padding(top = GooseSpacing.S8)) {
        GooseChip(GooseStrapState.Sample, hugs = true, open = open)
    }
}

/** Line 2: the date and the sync time, or the date and "Today", then the two arrows at the right edge. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GooseHeaderDateLine(day: GooseHeaderDay, modifier: Modifier = Modifier, margin: Dp = GooseSpacing.PageMargin) {
    Row(
        modifier.fillMaxWidth().heightIn(min = HeaderLine).testTag(GOOSE_HEADER_DAY_TAG).padding(horizontal = margin),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // At large text the second thing goes under the date.
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            DateButton(day, Alignment.CenterStart, withArrow = true, Modifier.align(Alignment.CenterVertically).testTag("date.label"))
            val synced = day.syncedText
            if (!day.isToday && day.goToToday != null) {
                GooseButton(
                    label = "Today", kind = GooseButtonKind.Quiet, spoken = "Go to today",
                    modifier = Modifier.align(Alignment.CenterVertically).testTag("date.today"), press = day.goToToday,
                )
            } else if (day.isToday && synced != null) {
                GooseText(synced, GooseType.Detail, Modifier.align(Alignment.CenterVertically), digits = true)
            }
        }
        val step = if (day.openCalendar == null) "month" else "day"
        ArrowButton(GooseIcon.Back, "Previous $step", "date.prev", press = day.previous)
        ArrowButton(GooseIcon.Forward, "Next $step", "date.next", Modifier.reach(end = ArrowReach), press = day.next)
    }
}

/** The date. It opens the calendar, and has no arrow and no tap when there is none. */
@Composable
private fun DateButton(day: GooseHeaderDay, alignment: Alignment, withArrow: Boolean, modifier: Modifier = Modifier) {
    val open = day.openCalendar
    if (open == null) {
        GooseText(day.dateText, GooseType.Choice, modifier, digits = true, spoken = day.spokenDate)
        return
    }
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            .sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .clickable(source, indication = null, onClickLabel = "Open the calendar", role = Role.Button, onClick = open),
        contentAlignment = alignment,
    ) {
        Row(
            Modifier.goosePress(source),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseText(day.dateText, GooseType.Choice, digits = true, spoken = day.spokenDate)
            if (withArrow) GooseIconView(GooseIcon.Down, size = DownIcon, color = GooseTheme.tokens.textTertiary)
        }
    }
}

/** One arrow in its tap area. With no [press] it is dimmed and off. */
@Composable
private fun ArrowButton(
    icon: GooseIcon,
    spoken: String,
    tag: String,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    press: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            .size(GooseSpacing.TouchTarget)
            .testTag(tag)
            .clickable(source, indication = null, enabled = press != null, role = Role.Button) { press?.invoke() }
            .semantics { contentDescription = spoken },
        contentAlignment = Alignment.Center,
    ) {
        GooseIconView(
            icon, Modifier.goosePress(source), size = size,
            color = if (press == null) tokens.textTertiary else tokens.textPrimary,
        )
    }
}

/** Takes [start] and [end] less room than it has, and reaches that far over its edges. */
private fun Modifier.reach(start: Dp = 0.dp, end: Dp = 0.dp): Modifier = layout { measurable, constraints ->
    val whole = measurable.measure(constraints)
    layout((whole.width - start.roundToPx() - end.roundToPx()).coerceAtLeast(0), whole.height) {
        whole.placeRelative(-start.roundToPx(), 0)
    }
}
