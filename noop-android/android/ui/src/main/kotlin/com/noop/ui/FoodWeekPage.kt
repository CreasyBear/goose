package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.readmodel.FoodKcalScale
import com.noop.readmodel.FoodWeekIntent
import com.noop.readmodel.FoodWeekState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle as JavaTimeTextStyle
import java.util.Locale
import kotlin.math.abs

/**
 * Design B Food Week analysis page (`DC-P3FBW-113`, Screen Row 23, render `food-week.png`).
 *
 * Contract invariants (`DC-P3FBW-113`, `DC-P3FBW-160`, `DC-P3FBW-541`):
 * - Separates rolling 7-day intake from calendar Monday..Sunday week.
 * - Missing observations (`kcal[i] == null`) render as baseline dashes rather than zero bars.
 * - Tapping any column or day row emits `PageAction.selectDay` carrying that column's exact ISO date.
 * - Module invariant: strictly `:design` + `:readmodel` only.
 */
@Composable
public fun FoodWeekPage(
    state: FoodWeekState,
    send: (FoodWeekIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val isLoading = "loading" in state.missingReasons
    val isFailed = state.missingReasons.any { it == "failed" || it == "unavailable" }
    val inferredCalendarWeek = state.days.firstOrNull()?.let { first ->
        try {
            LocalDate.parse(first).dayOfWeek == DayOfWeek.MONDAY && state.days.lastOrNull() != state.dayISO
        } catch (_: Exception) {
            false
        }
    } ?: false
    var calendarMode by rememberSaveable(state.days, state.calendarWeek) { mutableStateOf(state.calendarWeek ?: inferredCalendarWeek) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.page)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("food_week_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        if (isLoading) {
            FoodStateBanner(
                title = "Loading week",
                detail = "Reading 7-day intake and expenditure.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isFailed) {
            FoodStateBanner(
                title = "Could not load week",
                detail = "Try reading this 7-day window again.",
                actionLabel = "Try again",
                onAction = {
                    send(FoodWeekIntent(PageAction.retry, state.generation, state.dayISO, null, null, null, null))
                },
            )
            return@Column
        }

        // 1. Window Selector (`7 days` rolling vs `Mon–Sun` calendar week) + Week Stepper Arrows
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S20)) {
                FoodUnderlineTab(
                    label = "7 days",
                    selected = !calendarMode,
                    onClick = {
                        calendarMode = false
                        send(FoodWeekIntent(PageAction.selectWindow, state.generation, state.dayISO, "rolling_7d", null, null, null))
                    },
                )
                FoodUnderlineTab(
                    label = "Mon–Sun",
                    selected = calendarMode,
                    onClick = {
                        calendarMode = true
                        send(FoodWeekIntent(PageAction.selectWindow, state.generation, state.dayISO, "calendar_week", null, null, null))
                    },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                val prevIso = stepIsoDate(state.dayISO, -7L)
                val nextIso = stepIsoDate(state.dayISO, +7L)
                val canAdvance = state.openDayISO == null || (!calendarMode && state.dayISO != state.openDayISO)
                Box(
                    modifier = Modifier
                        .size(GooseSpacing.TouchTarget)
                        .clickable(role = Role.Button) {
                            send(FoodWeekIntent(PageAction.selectDay, state.generation, prevIso, "prev_week", null, null, null))
                        }
                        .semantics { contentDescription = "Previous week" },
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(text = "‹", role = GooseType.SectionTitle, color = tokens.textPrimary)
                }
                Box(
                    modifier = Modifier
                        .size(GooseSpacing.TouchTarget)
                        .clickable(enabled = canAdvance, role = Role.Button) {
                            send(FoodWeekIntent(PageAction.selectDay, state.generation, nextIso, "next_week", null, null, null))
                        }
                        .semantics { contentDescription = "Next week" },
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(text = "›", role = GooseType.SectionTitle, color = if (canAdvance) tokens.textPrimary else tokens.textTertiary)
                }
            }
        }

        // 2. Paired Eaten / Burned 7-Column Plot (`food-week.png`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            val openDay = state.openDayISO
            val cutoff = state.cutoffSec
            val caption = if (openDay != null && cutoff != null) {
                "kcal · ${formatShortDayLabel(openDay)} through ${formatEpochHm(cutoff, state.zoneID)}"
            } else "kcal"
            GooseText(text = caption, role = GooseType.Axis, color = tokens.textTertiary)

            val scale = FoodKcalScale(state.kcal, state.burnKcal)
            val chartHeight = 136.dp
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                FoodKcalAxis(scale, chartHeight)
                state.days.forEachIndexed { idx, dayIso ->
                    val eaten = state.kcal.getOrNull(idx)
                    val burned = state.burnKcal.getOrNull(idx)
                    val isSelected = dayIso == state.dayISO
                    val future = openDay != null && dayIso > openDay
                    val (dowText, domText) = parseWeekdayAndNumber(dayIso)
                    val spokenBar = buildString {
                        append(formatShortDayLabel(dayIso)).append(": ")
                        if (future) append("Upcoming")
                        else if (eaten != null) append("${formatFoodInt(eaten)} kcal eaten") else append("Not logged")
                        if (burned != null) append(", ${formatFoodInt(burned)} kcal burned")
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clickable(enabled = !future, role = Role.Button) {
                                send(FoodWeekIntent(PageAction.selectDay, state.generation, dayIso, dayIso, null, null, null))
                            }
                            .semantics { contentDescription = spokenBar }
                            .testTag("food_week_col_$dayIso"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Bottom,
                    ) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(chartHeight),
                        ) {
                            val inset = FoodPlotInset.toPx()
                            val h = size.height - inset
                            fun barHeight(kcal: Double) = scale.fraction(kcal) * (h - inset)
                            val w = size.width
                            val barW = (w * 0.28f).coerceIn(6.dp.toPx(), 14.dp.toPx())
                            val gap = 3.dp.toPx()
                            val leftX = (w - (barW * 2f + gap)) / 2f
                            val rightX = leftX + barW + gap
                            val corner = CornerRadius(2.dp.toPx())

                            // Horizontal graticules
                            for (tick in scale.ticks) {
                                val y = h - barHeight(tick)
                                drawLine(
                                    color = tokens.coreGraphGridRule,
                                    start = Offset(0f, y),
                                    end = Offset(w, y),
                                    strokeWidth = 1.dp.toPx(),
                                )
                            }

                            if (eaten != null && eaten > 0.0) {
                                val bh = barHeight(eaten)
                                drawRoundRect(
                                    color = tokens.textPrimary,
                                    topLeft = Offset(leftX, h - bh),
                                    size = Size(barW, bh),
                                    cornerRadius = corner,
                                )
                            } else if (eaten == null) {
                                // Missing observation dash (distinct from 0)
                                drawLine(
                                    color = tokens.textTertiary,
                                    start = Offset(leftX, h),
                                    end = Offset(leftX + barW, h),
                                    strokeWidth = 1.5.dp.toPx(),
                                )
                            }

                            if (burned != null && burned > 0.0) {
                                val bh = barHeight(burned)
                                drawRoundRect(
                                    color = tokens.signalBurnCool,
                                    topLeft = Offset(rightX, h - bh),
                                    size = Size(barW, bh),
                                    cornerRadius = corner,
                                )
                            }
                        }

                        Spacer(Modifier.height(GooseSpacing.S8))
                        GooseText(
                            text = dowText,
                            role = GooseType.Axis,
                            color = if (isSelected) tokens.textPrimary else tokens.textTertiary,
                        )
                        GooseText(
                            text = domText,
                            role = GooseType.Axis,
                            color = if (isSelected) tokens.textPrimary else tokens.textTertiary,
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FoodLegendDot(color = tokens.textPrimary, label = "Eaten")
                FoodLegendDot(color = tokens.signalBurnCool, label = "Burned, est.")
                GooseText(
                    text = "${state.measuredDays} of ${state.days.size.coerceAtLeast(7)} days logged",
                    role = GooseType.Detail,
                    color = tokens.textTertiary,
                    digits = true,
                )
            }
        }

        // 3. Average of the Days Logged (`food-week.png`)
        val meanKcal = state.meanPairedIntake ?: state.meanKcal
        val pairedCount = state.pairedCount
        val intakeCount = if (pairedCount > 0) pairedCount else state.measuredDays
        val meanBurn = state.meanPairedBurn
        val meanNet = state.meanPairedNet

        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(
                title = if (pairedCount in 1 until state.measuredDays) "Average of days with both values" else "Average of the days logged",
                count = null, actionLabel = null, onAction = null,
            )
            Spacer(Modifier.height(GooseSpacing.S8))

            FoodSummaryMetricRow(
                title = "Eaten",
                subtitle = "$intakeCount ${if (intakeCount == 1) "day" else "days"}",
                valueText = meanKcal?.let { "${formatFoodInt(it)} kcal" } ?: "—",
            )
            FoodDivider()
            FoodSummaryMetricRow(
                title = "Burned",
                subtitle = when {
                    pairedCount > 0 -> "$pairedCount ${if (pairedCount == 1) "day" else "days"} with both values"
                    "missing_energy_profile" in state.missingReasons -> "Profile unavailable"
                    else -> "No matching day with burn"
                },
                valueText = meanBurn?.let { "${formatFoodInt(it)} kcal est." } ?: "—",
            )
            FoodDivider()
            FoodSummaryMetricRow(
                title = "Net",
                subtitle = "Over days with both values",
                valueText = meanNet?.let { "${if (it >= 0.0) "+" else "−"}${formatFoodInt(abs(it))} kcal est." } ?: "—",
            )
        }

        // 4. Days List (newest to oldest, tapping opens exact dayISO)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Days", count = state.days.size, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            state.days.indices.reversed().forEachIndexed { rowIdx, idx ->
                val dayIso = state.days[idx]
                val eaten = state.kcal.getOrNull(idx)
                val isComplete = state.complete.getOrNull(idx) == true
                val future = state.openDayISO?.let { dayIso > it } == true
                key(dayIso) {
                    if (rowIdx > 0) FoodDivider()
                    val sub = when {
                        future -> "Upcoming"
                        eaten == null -> "Not logged"
                        isComplete -> "Complete day"
                        else -> "Logged"
                    }
                    FoodNavigableRow(
                        title = formatShortDayLabel(dayIso),
                        subtitle = sub,
                        enabled = !future,
                        trailing = if (future) null else if (eaten != null) "${formatFoodInt(eaten)} kcal ›" else "— ›",
                        onClick = {
                            send(FoodWeekIntent(PageAction.selectDay, state.generation, dayIso, dayIso, null, null, null))
                        },
                    )
                }
            }
        }

        // 5. Related Destinations (`food-week.png` bottom)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Related", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            val selectedIndex = state.days.indexOf(state.dayISO)
            val selectedBurn = state.burnKcal.getOrNull(selectedIndex)
            FoodNavigableRow(
                title = "Energy",
                subtitle = null,
                trailing = selectedBurn?.let { "${formatFoodInt(it)} kcal est. burned ›" } ?: "Open ›",
                onClick = {
                    send(FoodWeekIntent(PageAction.selectItem, state.generation, state.dayISO, "food_energy", null, null, null))
                },
            )
            FoodDivider()
            val target = state.targetsKcal.getOrNull(selectedIndex)
            if (!state.hasDietPlan && target != null) {
                FoodSummaryMetricRow(
                    title = "Fixed daily target",
                    subtitle = null,
                    valueText = "${formatFoodInt(target)} kcal",
                )
                FoodDivider()
            }
            FoodNavigableRow(
                title = "Diet plan",
                subtitle = if (state.hasDietPlan && target != null) "Target for ${formatShortDayLabel(state.dayISO)}" else null,
                trailing = when {
                    !state.hasDietPlan -> "None ›"
                    target != null -> "${formatFoodInt(target)} kcal ›"
                    else -> "Open ›"
                },
                onClick = {
                    send(FoodWeekIntent(PageAction.selectItem, state.generation, state.dayISO, "diet_plan", null, null, null))
                },
            )
        }
    }
}

@Composable
internal fun FoodSummaryMetricRow(
    title: String,
    subtitle: String?,
    valueText: String,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GooseSpacing.TouchTarget)
            .padding(vertical = GooseSpacing.S8),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(text = title, role = GooseType.RowTitle, color = tokens.textPrimary)
            if (!subtitle.isNullOrBlank()) {
                GooseText(text = subtitle, role = GooseType.Detail, color = tokens.textTertiary, digits = true)
            }
        }
        GooseText(text = valueText, role = GooseType.Value, color = tokens.textPrimary)
    }
}

private fun parseWeekdayAndNumber(dayIso: String): Pair<String, String> =
    try {
        val d = LocalDate.parse(dayIso)
        val dow = d.dayOfWeek.getDisplayName(JavaTimeTextStyle.SHORT, Locale.US)
        dow to d.dayOfMonth.toString()
    } catch (_: Exception) {
        dayIso.takeLast(2) to ""
    }

private fun stepIsoDate(dayIso: String, deltaDays: Long): String =
    try {
        LocalDate.parse(dayIso).plusDays(deltaDays).toString()
    } catch (_: Exception) {
        dayIso
    }
