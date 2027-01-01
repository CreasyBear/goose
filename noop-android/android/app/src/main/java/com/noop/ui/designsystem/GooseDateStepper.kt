package com.noop.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.domain.GooseSessionClocks
import com.noop.ui.designsystem.instruments.Core21GraphWell
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

/**
 * The one date bar every door draws at its top (the iPhone's `GooseDateStepper`): `‹ Wed 9 Dec ›` on the leading
 * edge, a `Today` return pill on a past day, and the worded strap pill hard against the trailing edge. It is Today's
 * masthead, moved here so Today, Journal and Food draw the same bar: the same orbs, the same date in the card-title
 * role (15 sp semibold), the same pills, the same test tags and spoken text.
 *
 * [strap] gives the strap pill's words, read inside the bar so only the bar redraws when they change; null words draw
 * no strap pill (a door that has no strap status to give). [isToday] disables `›` and hides the
 * `Today` pill. Tapping the date calls [onChooseDate].
 */
@Composable
fun GooseDateStepper(
    day: LocalDate,
    isToday: Boolean,
    strap: () -> GooseStrapWording?,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onChooseDate: () -> Unit,
    onToday: () -> Unit,
    onStrap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Read here, inside the bar's own scope: a strap state behind [strap] redraws the bar and nothing above it.
    val words = strap()
    Layout(
        modifier = modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget).testTag(GOOSE_DATE_STEPPER_TAG),
        content = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GooseOrb(OrbSpec(OrbSpec.Kind.Navigation, "‹", Action("date.prev", "Previous day"))) { onPrev() }
                // The date is the card-title role, semibold, with tabular figures: 15/20, the iPhone's `GooseDateStepper`.
                CoreText(
                    gooseDateStepperLabel(day),
                    role = GooseType.CardTitle.copy(fontFeatureSettings = "tnum"),
                    modifier = Modifier.heightIn(min = GooseSpacing.TouchTarget)
                        .goosePressable(pressedScale = GooseMotion.PRESS_SCALE, role = Role.Button, onClick = onChooseDate)
                        .padding(horizontal = GooseSpacing.S4)
                        .semantics { heading() }
                        .testTag("date.label")
                        // The whole 48 dp box takes the tap; the 20 dp line sits at its centre, level with ‹ and ›, as the
                        // iPhone's `.frame(minHeight:)`. A text given a taller minimum paints from the top.
                        .wrapContentHeight(),
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                GooseOrb(OrbSpec(OrbSpec.Kind.Navigation, "›", Action("date.next", "Next day", enabled = !isToday))) { if (!isToday) onNext() }
            }
            if (!isToday || words != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!isToday) {
                        GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("date.today", "Today"))), Modifier.testTag("date.today")) { onToday() }
                        if (words != null) Spacer(Modifier.size(GooseSpacing.S8))
                    }
                    if (words != null) {
                        GoosePill(
                            PillSpec(PillSpec.Kind.Glass, listOf(Action("today.strap", words.text)), dot = words.signal),
                            Modifier.testTag("today.strap").semantics { contentDescription = "Strap, ${words.text}" },
                        ) { onStrap() }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leading = measurables[0].measure(loose)
        val trailing = measurables.getOrNull(1)?.measure(loose)
        val minBarHeight = maxOf(GooseSpacing.TouchTarget.roundToPx(), constraints.minHeight)
        val rowWidth = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            leading.width + (trailing?.width ?: 0)
        }
        when {
            trailing == null -> {
                val h = maxOf(leading.height, minBarHeight)
                layout(rowWidth, h) {
                    leading.placeRelative(0, (h - leading.height) / 2)
                }
            }
            leading.width + trailing.width <= rowWidth -> {
                val h = maxOf(leading.height, trailing.height, minBarHeight)
                layout(rowWidth, h) {
                    leading.placeRelative(0, (h - leading.height) / 2)
                    trailing.placeRelative(rowWidth - trailing.width, (h - trailing.height) / 2)
                }
            }
            else -> {
                val gap = GooseSpacing.S4.roundToPx()
                val h = maxOf(leading.height + gap + trailing.height, minBarHeight)
                layout(rowWidth, h) {
                    leading.placeRelative(0, 0)
                    trailing.placeRelative((rowWidth - trailing.width).coerceAtLeast(0), leading.height + gap)
                }
            }
        }
    }
}

/** The bar's row tag. It keeps the name Today's masthead has always had, so every test that finds the bar still does. */
const val GOOSE_DATE_STEPPER_TAG = "today.header"

/** `Wed 9 Dec`: the short date the bar prints. */
internal fun gooseDateStepperLabel(day: LocalDate): String =
    GooseFormatter.shortDate(day, today = GooseSessionClocks.current().capture().civilDate)

private val GooseMonthWeekdayLabels = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

/**
 * Reusable Core-21 Slava 7-column Mon–Sun month calendar grid for `GooseModal.DatePicker`
 * (`date-picker`). Highlights [selectedDate] with an active ring, outlines [today], shows
 * subtle scored/unmeasured day pips, disables future dates, and provides month navigation
 * plus an optional Today shortcut.
 */
@Composable
fun GooseMonthCalendarGrid(
    selectedDate: LocalDate,
    today: LocalDate,
    onSelectDate: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    scoredDates: Set<LocalDate> = emptySet(),
    unmeasuredDates: Set<LocalDate> = emptySet(),
    initialMonth: YearMonth = YearMonth.from(selectedDate),
    cutoffLabel: String = "04:00 cutoff",
    onJumpToToday: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val todayMonth = YearMonth.from(today)
    var displayedMonth by remember(initialMonth) { mutableStateOf(initialMonth) }
    val canAdvanceMonth = displayedMonth.isBefore(todayMonth)

    val monthTitle = remember(displayedMonth) {
        GooseFormatter.month(displayedMonth.year, displayedMonth.monthValue)
    }
    val weeks = remember(displayedMonth) { buildMonthGridWeeks(displayedMonth) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("goose_month_calendar_grid"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                CoreText(
                    text = "BIOLOGICAL DAY",
                    role = GooseType.DiagnosticsMono,
                    color = tokens.sigOxygen,
                    maxLines = 1,
                )
                CoreText(
                    text = monthTitle,
                    role = GooseType.SectionHeading.copy(fontFeatureSettings = "tnum"),
                    color = tokens.contentPrimary,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.semantics { heading() },
                )
            }
            GooseOrb(
                OrbSpec(OrbSpec.Kind.Navigation, "‹", Action("calendar.prev_month", "Previous month")),
                modifier = Modifier.testTag("calendar.prev_month"),
            ) {
                displayedMonth = displayedMonth.minusMonths(1)
            }
            GooseOrb(
                OrbSpec(
                    OrbSpec.Kind.Navigation,
                    "›",
                    Action("calendar.next_month", "Next month", enabled = canAdvanceMonth),
                ),
                modifier = Modifier.testTag("calendar.next_month"),
            ) {
                if (canAdvanceMonth) displayedMonth = displayedMonth.plusMonths(1)
            }
        }

        Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    GooseMonthWeekdayLabels.forEach { label ->
                        CoreText(
                            text = label,
                            role = GooseType.DiagnosticsMono,
                            color = tokens.coreInkTertiary,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(Modifier.height(GooseSpacing.S4))
                weeks.forEach { week ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        week.forEach { date ->
                            if (date == null) {
                                Spacer(Modifier.weight(1f).heightIn(min = 44.dp))
                            } else {
                                val isSelected = date == selectedDate
                                val isToday = date == today
                                val isFuture = date.isAfter(today)
                                val isScored = date in scoredDates
                                val isUnmeasured = date in unmeasuredDates
                                val daySpoken = buildString {
                                    append(gooseDateStepperLabel(date))
                                    if (isToday) append(", today")
                                    if (isSelected) append(", selected")
                                    if (isScored) append(", measured")
                                    else if (isUnmeasured) append(", unmeasured gap")
                                    if (isFuture) append(", future date")
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp)
                                        .semantics(mergeDescendants = true) {
                                            contentDescription = daySpoken
                                            selected = isSelected
                                        }
                                        .testTag("calendar.day.$date")
                                        .then(
                                            if (!isFuture) {
                                                Modifier.goosePressable(
                                                    pressedScale = GooseMotion.PRESS_SCALE,
                                                    role = Role.Button,
                                                    onClick = { onSelectDate(date) },
                                                )
                                            } else {
                                                Modifier
                                            },
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val ringMod = when {
                                        isSelected -> Modifier
                                            .clip(CircleShape)
                                            .background(tokens.sigSleep, CircleShape)
                                        isToday -> Modifier
                                            .clip(CircleShape)
                                            .border(1.dp, tokens.sigOxygen, CircleShape)
                                        else -> Modifier
                                    }
                                    Column(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .then(ringMod),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center,
                                    ) {
                                        CoreText(
                                            text = date.dayOfMonth.toString(),
                                            role = GooseType.TabularSmall,
                                            color = when {
                                                isSelected -> tokens.contentOnPrimarySurface
                                                isFuture -> tokens.coreInkTertiary.copy(alpha = 0.45f)
                                                isToday -> tokens.sigOxygen
                                                else -> tokens.contentPrimary
                                            },
                                            weight = if (isSelected || isToday) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        when {
                                            isScored -> GooseDot(
                                                color = if (isSelected) tokens.contentOnPrimarySurface else tokens.sigMint,
                                                size = 4.dp,
                                            )
                                            isUnmeasured -> GooseDot(
                                                color = if (isSelected) tokens.contentOnPrimarySurface.copy(alpha = 0.7f) else tokens.sigCaffeine,
                                                size = 4.dp,
                                            )
                                            else -> Spacer(Modifier.size(4.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f).widthIn(min = 0.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                CoreText(
                    text = gooseDateStepperLabel(selectedDate),
                    role = GooseType.RowMedium.copy(fontFeatureSettings = "tnum"),
                    color = tokens.sigSleep,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoreText(cutoffLabel, role = GooseType.DiagnosticsMono, color = tokens.coreMeta, maxLines = 1)
                    if (scoredDates.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            GooseDot(tokens.sigMint, size = 5.dp)
                            CoreText("Scored", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1)
                        }
                    }
                    if (unmeasuredDates.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            GooseDot(tokens.sigCaffeine, size = 5.dp)
                            CoreText("Gap", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1)
                        }
                    }
                }
            }
            if (selectedDate != today || onJumpToToday != null) {
                GoosePill(
                    PillSpec(
                        PillSpec.Kind.Glass,
                        listOf(Action("calendar.today", "Today", enabled = selectedDate != today)),
                    ),
                    modifier = Modifier.testTag("calendar.today"),
                ) {
                    displayedMonth = todayMonth
                    if (onJumpToToday != null) onJumpToToday() else onSelectDate(today)
                }
            }
        }
    }
}

private fun buildMonthGridWeeks(month: YearMonth): List<List<LocalDate?>> {
    val first = month.atDay(1)
    val leadingNulls = (first.dayOfWeek.value - DayOfWeek.MONDAY.value + 7) % 7
    val cells = MutableList<LocalDate?>(leadingNulls) { null }
    for (d in 1..month.lengthOfMonth()) cells.add(month.atDay(d))
    while (cells.size % 7 != 0) cells.add(null)
    return cells.chunked(7)
}
