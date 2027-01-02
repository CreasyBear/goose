package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.readmodel.FoodEnergyIntent
import com.noop.readmodel.FoodEnergyState
import com.noop.readmodel.FoodEnergyWindow
import com.noop.readmodel.FoodWeekState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Design B Food Energy analysis page (`DC-P3FBW-116`, Screen Row 24, render `food-energy-plan.png`).
 *
 * Contract invariants:
 * - Marks assumed inputs and historical/measured versus projected points explicitly.
 * - Links cleanly to Diet Plan, Profile/assumptions, Food Week, Diet Quality, and Food Settings.
 * - Module invariant: strictly `:design` + `:readmodel` only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun FoodEnergyPage(
    state: FoodEnergyState,
    send: (FoodEnergyIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val isLoading = "loading" in state.missingReasons
    val isFailed = state.missingReasons.any { it == "failed" || it == "unavailable" }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.page)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("food_energy_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S20),
        ) {
            for (window in FoodEnergyWindow.entries) {
                FoodUnderlineTab(
                    label = if (window == FoodEnergyWindow.Day) "Day" else "${window.days} days",
                    selected = state.window == window,
                    onClick = {
                        send(FoodEnergyIntent(PageAction.selectWindow, state.generation, state.dayISO, window.id))
                    },
                )
            }
        }

        if (isLoading) {
            FoodStateBanner(
                title = "Loading energy balance",
                detail = "Reading intake and expenditure telemetry.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isFailed) {
            FoodStateBanner(
                title = "Could not load energy analysis",
                detail = "Try reading ${formatShortDayLabel(state.dayISO)} again.",
                actionLabel = "Try again",
                onAction = {
                    send(FoodEnergyIntent(PageAction.retry, state.generation, state.dayISO, null, null, null, null))
                },
            )
            return@Column
        }

        if (state.window == FoodEnergyWindow.Day) {
            FoodEnergyDay(state, send)
        } else {
            state.history?.let { FoodEnergyHistory(it) }
        }
        FoodEnergyLinks(state, send)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FoodEnergyDay(state: FoodEnergyState, send: (FoodEnergyIntent) -> Unit) {
    val tokens = GooseTheme.tokens
    val consumedKcal = state.consumedKcal
    val expendedKcal = state.expendedKcal
    val balanceKcal = state.balanceKcal
    val timeline = state.timeline
    val ratePerHour = timeline?.rateKcalPerHour ?: state.rate?.times(60.0)
    val range = timeline?.let { axis ->
        axis.cutoffSec?.let { "${formatEpochHm(axis.dayStartSec, state.zoneID)}–${formatEpochHm(it, state.zoneID)}" }
    }
    val missingProfile = "missing_energy_profile" in state.missingReasons
    val measuredKcal = state.measuredKcal
    val predictedKcal = state.predictedKcal
    val coverage = state.coverage

    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24)) {
        // 2. Eaten vs Burned Curve
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            FoodEatenBurnedPlot(
                timeline = state.timeline,
                zoneID = state.zoneID,
                traceEpochSec = state.traceEpochSec,
                eatenKcal = state.eatenKcal,
                burnedKcal = state.burnedKcal,
                emptyCaption = "No energy timeline available for this day",
                hasMeals = consumedKcal != null,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                FoodLegendDot(color = tokens.textPrimary, label = "Eaten")
                FoodLegendDot(color = tokens.signalBurnCool, label = "Burned, est.")
                if (coverage != null && coverage < 0.95) {
                    GooseText(
                        text = "${(coverage * 100.0).roundToInt()}% of day covered",
                        role = GooseType.Detail,
                        color = tokens.textTertiary,
                        digits = true,
                    )
                }
            }
        }

        // 3. Eaten Against Burned (`food-energy-plan.png`)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Eaten against burned", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            FoodSummaryMetricRow(
                title = "Eaten",
                subtitle = if (consumedKcal != null) "Logged on ${formatShortDayLabel(state.dayISO)}" else "Not logged",
                valueText = consumedKcal?.let { "${formatFoodInt(it)} kcal" } ?: "—",
            )
            FoodDivider()
            FoodSummaryMetricRow(
                title = "Burned",
                subtitle = when {
                    missingProfile -> "Profile unavailable"
                    measuredKcal == null -> "No burn estimate for this day"
                    else -> listOfNotNull(
                        range ?: "Elapsed estimate", timeline?.confidenceLabel?.let { "$it confidence" },
                    ).joinToString(" · ")
                },
                valueText = expendedKcal?.let { "${formatFoodInt(it)} kcal est." } ?: "—",
            )
            FoodDivider()
            FoodSummaryMetricRow(
                title = "Net",
                subtitle = "Eaten less burned",
                valueText = balanceKcal?.let { "${if (it >= 0.0) "+" else "−"}${formatFoodInt(abs(it))} kcal est." } ?: "—",
            )
        }

        // 4. What Was Burned (`Measured`, `Predicted whole day`, `Sessions`, `Worked out from`)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "What was burned", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            val elapsedCoverage = timeline?.elapsedCoverage
            FoodSummaryMetricRow(
                title = "Covered time",
                subtitle = elapsedCoverage?.let { "${(it * 100).roundToInt()}% of elapsed time" } ?: "Coverage unavailable",
                valueText = timeline?.coveredKcal?.let { "${formatFoodInt(it)} kcal" } ?: "—",
            )
            FoodDivider()
            FoodSummaryMetricRow(
                title = "Resting burn in gaps",
                subtitle = range?.let { "Uncovered time in $it" },
                valueText = timeline?.uncoveredBasalKcal?.let { "${formatFoodInt(it)} kcal est." } ?: "—",
            )
            FoodDivider()
            FoodSummaryMetricRow(
                title = "Average rate",
                subtitle = "Covered time only",
                valueText = ratePerHour?.let { "${formatFoodOneDecimal(it)} kcal/h" } ?: "—",
            )
            if (predictedKcal != null && (timeline == null || timeline.nowSec != null)) {
                FoodDivider()
                FoodSummaryMetricRow(
                    title = "Projected whole day",
                    subtitle = "04:00 to 04:00 forecast",
                    valueText = "${formatFoodInt(predictedKcal)} kcal est.",
                )
            }
            state.formulaTdeeKcal?.let { allowance ->
                FoodDivider()
                FoodSummaryMetricRow(
                    title = "Formula estimate",
                    subtitle = "Whole day at your activity level",
                    valueText = "${formatFoodInt(allowance)} kcal",
                )
            }
            if (state.bands.isNotEmpty()) {
                state.bands.forEach { band ->
                    key(band) {
                        FoodDivider()
                        val sport = band.substringBefore(':')
                        FoodSummaryMetricRow(
                            title = "In session · $sport",
                            subtitle = "Recorded activity window",
                            valueText = "Included",
                        )
                    }
                }
            }
            FoodDivider()
            val assumptionText = if (missingProfile) {
                "Check your height, weight, age and maximum heart rate"
            } else {
                state.assumptions.mapNotNull { raw ->
                    when (raw.substringBefore(':')) {
                        "bmr_formula" -> when (raw.substringAfter(':')) {
                            "mifflinStJeor" -> "Mifflin–St Jeor"
                            "revisedHarrisBenedict" -> "Revised Harris–Benedict"
                            "katchMcArdle" -> "Katch–McArdle"
                            else -> null
                        }
                        "burn_source" -> state.sourceLabel ?: when (raw.substringAfter(':')) {
                            "strapWornTime" -> "Strap during wear"
                            "appleSplit" -> "Apple Health"
                            "mixed" -> "Several sources"
                            "stepsEstimate" -> "Steps estimate"
                            "loggedActivity" -> "Logged sessions and steps"
                            "profileOnly" -> "Profile only"
                            else -> null
                        }
                        else -> null
                    }
                }.joinToString(" · ").ifEmpty { state.sourceLabel ?: "Source unavailable" }
            }
            FoodNavigableRow(
                title = "Worked out from",
                subtitle = assumptionText,
                trailing = "Profile ›",
                onClick = {
                    send(FoodEnergyIntent(PageAction.selectItem, state.generation, state.dayISO, "profile", null, null, null))
                },
            )
        }
    }
}

@Composable
private fun FoodEnergyLinks(state: FoodEnergyState, send: (FoodEnergyIntent) -> Unit) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24)) {
        // 5. Diet Plan Block (`food-energy-plan.png`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            FoodSectionHeader(title = "Diet plan", count = null, actionLabel = null, onAction = null)
            GooseText(
                text = "A plan sets a target for each day, worked out from what you burn, and shows what is left of it.",
                role = GooseType.Body,
                color = tokens.textSecondary,
            )
            FoodActionPill(
                label = if (state.hasDietPlan) "View plan" else "Set up a plan",
                primary = false,
                testTag = "food_energy_setup_plan_cta",
                onClick = {
                    send(FoodEnergyIntent(PageAction.selectItem, state.generation, state.dayISO, "diet_plan", null, null, null))
                },
            )
        }

        // 6. Related Destinations (`food-energy-plan.png` bottom)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Related", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            FoodNavigableRow(
                title = "Food week",
                subtitle = null,
                trailing = "7 days ›",
                onClick = {
                    send(FoodEnergyIntent(PageAction.selectItem, state.generation, state.dayISO, "food_week", null, null, null))
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Diet quality",
                subtitle = null,
                trailing = "AHEI & nutrients ›",
                onClick = {
                    send(FoodEnergyIntent(PageAction.selectItem, state.generation, state.dayISO, "diet_quality", null, null, null))
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Food settings",
                subtitle = null,
                trailing = "Meals by time ›",
                onClick = {
                    send(FoodEnergyIntent(PageAction.selectItem, state.generation, state.dayISO, "food_settings", null, null, null))
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FoodEnergyHistory(history: FoodWeekState) {
    val tokens = GooseTheme.tokens
    val days = history.days
    val through = history.cutoffSec?.let { formatEpochHm(it, history.zoneID) }
    fun eaten(value: Double?) = value?.let { "Eaten ${formatFoodInt(it)} kcal" } ?: "Eaten —"
    fun burned(value: Double?) = value?.let { "Burned ${formatFoodInt(it)} kcal est." } ?: "Burned —"

    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        val first = days.first()
        val last = days.last()
        val start = formatShortDayLabel(first) + if (first.take(4) == last.take(4)) "" else " ${first.take(4)}"
        GooseText("$start – ${formatShortDayLabel(last)} ${last.take(4)}", GooseType.Detail, color = tokens.textSecondary)
        FoodSectionHeader("Daily averages", null, null, null)
        GooseText("${history.pairedCount} of ${days.size} days with both values", GooseType.Body)
        if (through != null) {
            GooseText("Today through $through", GooseType.Detail, color = tokens.textSecondary, digits = true)
        }
        if (history.pairedCount > 0) {
            GooseText(eaten(history.meanPairedIntake), GooseType.RowTitle, digits = true)
            GooseText(burned(history.meanPairedBurn), GooseType.RowTitle, digits = true)
            history.meanPairedNet?.let { net ->
                val sign = if (net >= 0.0) "+" else "−"
                GooseText("Net $sign${formatFoodInt(abs(net))} kcal est.", GooseType.RowTitle, digits = true)
            }
        } else {
            GooseText("No days to compare yet.", GooseType.Detail, color = tokens.textSecondary)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        FoodSectionHeader("Daily values", null, null, null)
        GooseText(
            "Intake on ${history.measuredDays} of ${days.size} days · Burn estimates on ${history.burnKcal.count { it != null }} of ${days.size}",
            GooseType.Detail, color = tokens.textSecondary,
        )
        GooseText("A dash means no value is available.", GooseType.Detail, color = tokens.textSecondary)
        for (i in days.indices.reversed()) {
            val day = days[i]
            FoodDivider()
            Column(
                modifier = Modifier.fillMaxWidth().testTag("food_energy_day_$day"),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                GooseText(formatShortDayLabel(day), GooseType.RowTitle)
                if (day == history.openDayISO && through != null) {
                    GooseText("Through $through", GooseType.Detail, color = tokens.textSecondary, digits = true)
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    GooseText(eaten(history.kcal[i]), GooseType.Detail, digits = true)
                    GooseText(burned(history.burnKcal[i]), GooseType.Detail, digits = true)
                }
            }
        }
    }
}
