package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.readmodel.FoodDayIntent
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodEnergyTimeline
import com.noop.readmodel.FoodKcalScale
import com.noop.readmodel.FoodMealSummary
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.SpineShapes
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.isLargerThanTwoSteps
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Design B Journal -> Food day page (`DC-P3FBW-003`, Screen Row 3).
 *
 * Module invariant: depends strictly on `:design` and `:readmodel` (zero `:app`, `:data`,
 * `:core-bridge`, `Context`, `JSONObject`, or `material3` imports).
 */
@Composable
public fun FoodDayPage(
    state: FoodDayState,
    send: (FoodDayIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val energyKcal = state.energyKcal
    val goalKcal = state.goalKcal
    val proteinStateG = state.proteinG
    val isLoading = "loading" in state.missingReasons
    val isFailed = state.missingReasons.any { it == "failed" || it == "unavailable" || it.startsWith("error:") }
    val hasMeals = state.meals.isNotEmpty() || (energyKcal != null && energyKcal > 0.0)
    val latestBurnKcal = state.timeline?.totalKcal ?: state.burnedKcal.lastOrNull { it != null }
    val netKcal = if (energyKcal != null && latestBurnKcal != null) energyKcal - latestBurnKcal else null
    val formattedDate = formatShortDayLabel(state.dayISO)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.page)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("food_day_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        if (isLoading) {
            FoodStateBanner(
                title = "Loading food log",
                detail = "Reading meals and energy balance for $formattedDate.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isFailed) {
            FoodStateBanner(
                title = "Could not load this day",
                detail = "Your saved meals are intact. Try reading $formattedDate again.",
                actionLabel = "Try again",
                onAction = {
                    send(FoodDayIntent(PageAction.retry, state.generation, state.dayISO, null, null, null, null))
                },
            )
            return@Column
        }

        // 1. Hero Readout (Eaten vs Burned & Target)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GooseText(
                    text = if (!state.complete && state.timeline?.nowSec != null) "Eaten so far" else "Eaten",
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                )
                val targetLabel = when {
                    goalKcal != null && goalKcal > 0.0 -> "Target ${formatFoodInt(goalKcal)} kcal"
                    state.hasDietPlan -> "Diet plan"
                    else -> "No target set"
                }
                GooseText(
                    text = targetLabel,
                    role = GooseType.Detail,
                    color = tokens.textSecondary,
                    digits = true,
                )
            }

            if (isLargerThanTwoSteps) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    FoodHeroEatenFigure(energyKcal = energyKcal)
                    FoodHeroBurnSummary(latestBurnKcal = latestBurnKcal, netKcal = netKcal, missingReasons = state.missingReasons)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    FoodHeroEatenFigure(energyKcal = energyKcal)
                    FoodHeroBurnSummary(latestBurnKcal = latestBurnKcal, netKcal = netKcal, missingReasons = state.missingReasons)
                }
            }
        }

        // 2. Stepwise Eaten vs Burned 24h Plot + Day / 7 days Selector
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            FoodEatenBurnedPlot(
                timeline = state.timeline,
                zoneID = state.zoneID,
                traceEpochSec = state.traceEpochSec,
                eatenKcal = state.eatenKcal,
                burnedKcal = state.burnedKcal,
                emptyCaption = if ("past_day" in state.missingReasons) "Not logged" else "Drawn from your first meal",
                hasMeals = hasMeals,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S20),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FoodUnderlineTab(
                    label = "Day",
                    selected = true,
                    onClick = {
                        send(FoodDayIntent(PageAction.selectWindow, state.generation, state.dayISO, "day", null, null, null))
                    },
                )
                FoodUnderlineTab(
                    label = "7 days",
                    selected = false,
                    onClick = {
                        send(FoodDayIntent(PageAction.selectWindow, state.generation, state.dayISO, "week", null, null, null))
                    },
                )
            }

            if (hasMeals || latestBurnKcal != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FoodLegendDot(color = tokens.textPrimary, label = "Eaten")
                    FoodLegendDot(color = tokens.signalBurnCool, label = "Burned, est.")
                }
            }
        }

        // 3. Nutrients Section
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(
                title = "Nutrients",
                count = null,
                actionLabel = "Set targets ›",
                onAction = {
                    send(FoodDayIntent(PageAction.edit, state.generation, state.dayISO, "targets", null, null, null))
                },
            )
            Spacer(Modifier.height(GooseSpacing.S8))

            val totalKcal = energyKcal?.takeIf { it > 0.0 }
            val proteinG = proteinStateG ?: state.meals.mapNotNull { it.proteinG }.takeIf { it.isNotEmpty() }?.sum()
            val carbsG = state.meals.mapNotNull { it.carbsG }.takeIf { it.isNotEmpty() }?.sum()
            val fatG = state.meals.mapNotNull { it.fatG }.takeIf { it.isNotEmpty() }?.sum()

            FoodMacroNutrientRow(
                name = "Protein",
                grams = if (hasMeals) proteinG else null,
                kcalPerGram = 4.0,
                totalKcal = totalKcal,
            )
            FoodDivider()
            FoodMacroNutrientRow(
                name = "Carbs",
                grams = if (hasMeals) carbsG else null,
                kcalPerGram = 4.0,
                totalKcal = totalKcal,
            )
            FoodDivider()
            FoodMacroNutrientRow(
                name = "Fat",
                grams = if (hasMeals) fatG else null,
                kcalPerGram = 9.0,
                totalKcal = totalKcal,
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Diet quality",
                subtitle = if (hasMeals) "AHEI and EFSA nutrient coverage" else "Too few days",
                trailing = "›",
                onClick = {
                    send(FoodDayIntent(PageAction.selectItem, state.generation, state.dayISO, "diet_quality", null, null, null))
                },
            )
        }

        // 4. Meals Section (renders real projected FoodMealSummary rows; never substitutes zero-kcal numbered placeholders)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            // The energy trace runs oldest first. Show the most recent meal first for Repeat,
            // keeping the projected order when two meals share their latest entry time.
            val mealRows: List<FoodMealSummary> = state.meals.sortedByDescending { it.epochSec }

            FoodSectionHeader(
                title = "Meals",
                count = mealRows.size.takeIf { it > 0 },
                actionLabel = null,
                onAction = null,
            )

            if (mealRows.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    GooseText(
                        text = if ("past_day" in state.missingReasons) "No meals on this day" else "No meals yet",
                        role = GooseType.RowTitle,
                        color = tokens.textPrimary,
                    )
                    GooseText(
                        text = "Log one, and its energy, protein, carbs and fat are added up here.",
                        role = GooseType.Body,
                        color = tokens.textSecondary,
                    )
                }
                FoodActionPill(
                    label = if ("past_day" in state.missingReasons) "Log food for $formattedDate" else "Log food",
                    primary = false,
                    enabled = true,
                    testTag = "food_day_log_cta",
                    onClick = {
                        send(FoodDayIntent(PageAction.edit, state.generation, state.dayISO, "capture", null, null, null))
                    },
                )
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    mealRows.forEachIndexed { index, meal ->
                        key(meal.id) {
                            if (index > 0) FoodDivider()
                            val timePart = if (meal.epochSec > 0L) formatEpochHm(meal.epochSec, state.zoneID) else null
                            val macroParts = buildList {
                                if (timePart != null) add(timePart)
                                meal.proteinG?.let { add("protein ${it.roundToInt()}") }
                                meal.carbsG?.let { add("carbs ${it.roundToInt()}") }
                                meal.fatG?.let { add("fat ${it.roundToInt()} g") }
                            }.joinToString(", ")

                            FoodNavigableRow(
                                title = meal.title,
                                subtitle = macroParts.ifBlank { meal.slot ?: "Logged meal" },
                                trailing = if (meal.kcal > 0.0) "${formatFoodInt(meal.kcal)} kcal ›" else "›",
                                onClick = {
                                    send(
                                        FoodDayIntent(
                                            PageAction.openMealDetail,
                                            state.generation,
                                            state.dayISO,
                                            meal.id,
                                            meal.epochSec.takeIf { it > 0L },
                                            null,
                                            null,
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }

                val repeatable = mealRows.first()
                val repeatLabel = if (repeatable.kcal > 0.0) {
                    "Log ${formatFoodInt(repeatable.kcal)} kcal ${repeatable.title} again"
                } else {
                    "Log ${repeatable.title} again"
                }
                FoodActionPill(
                    label = repeatLabel,
                    primary = false,
                    enabled = true,
                    testTag = "food_day_repeat_cta",
                    onClick = {
                        send(
                            FoodDayIntent(
                                PageAction.confirm,
                                state.generation,
                                state.dayISO,
                                repeatable.id,
                                null,
                                null,
                                "repeat:${repeatable.id}",
                            ),
                        )
                    },
                )
            }
        }

        // 5. Can Be Undone Section (rendered when active undo receipts exist)
        if (state.undoTokens.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                FoodSectionHeader(
                    title = "Can be undone",
                    count = state.undoTokens.size,
                    actionLabel = null,
                    onAction = null,
                )
                Spacer(Modifier.height(GooseSpacing.S8))
                state.undoTokens.forEachIndexed { idx, token ->
                    key(token) {
                        if (idx > 0) FoodDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = GooseSpacing.TouchTarget)
                                .clickable(role = Role.Button) {
                                    send(FoodDayIntent(PageAction.undo, state.generation, state.dayISO, token, null, null, token))
                                }
                                .padding(vertical = GooseSpacing.S8),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = GooseSpacing.S12)) {
                                GooseText(
                                    text = "Recent food change",
                                    role = GooseType.RowTitle,
                                    color = tokens.textPrimary,
                                )
                                GooseText(
                                    text = "Available for 15 minutes",
                                    role = GooseType.Detail,
                                    color = tokens.textTertiary,
                                )
                            }
                            GooseText(
                                text = "Undo",
                                role = GooseType.Choice,
                                color = tokens.textPrimary,
                            )
                        }
                    }
                }
            }
        }

        // 6. Plans and Records Section
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Plans and records", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            FoodToggleRow(
                title = "Day completely logged",
                subtitle = "Counts toward adaptive energy expenditure",
                checked = state.complete,
                enabled = state.source != "sample",
                onToggle = {
                    send(
                        FoodDayIntent(
                            PageAction.confirm,
                            state.generation,
                            state.dayISO,
                            "day_complete",
                            null,
                            (!state.complete).toString(),
                            "toggle_complete:${state.dayISO}",
                        ),
                    )
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Diet plan",
                subtitle = null,
                trailing = when {
                    !state.hasDietPlan -> "None ›"
                    goalKcal != null -> "${formatFoodInt(goalKcal)} kcal ›"
                    else -> "Open ›"
                },
                onClick = {
                    send(FoodDayIntent(PageAction.selectItem, state.generation, state.dayISO, "diet_plan", null, null, null))
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Energy burned",
                subtitle = null,
                trailing = if (latestBurnKcal != null) "${formatFoodInt(latestBurnKcal)} kcal est. ›" else "— ›",
                onClick = {
                    send(FoodDayIntent(PageAction.selectItem, state.generation, state.dayISO, "food_energy", null, null, null))
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Quick note",
                subtitle = null,
                trailing = "Open ›",
                onClick = {
                    send(FoodDayIntent(PageAction.openQuickNote, state.generation, state.dayISO, null, null, null, null))
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Food settings",
                subtitle = null,
                trailing = "Meals by time ›",
                onClick = {
                    send(FoodDayIntent(PageAction.selectItem, state.generation, state.dayISO, "food_settings", null, null, null))
                },
            )
        }

        Spacer(Modifier.height(GooseSpacing.DockedPageClearance))
    }
}

@Composable
private fun FoodHeroEatenFigure(energyKcal: Double?) {
    val tokens = GooseTheme.tokens
    if (energyKcal != null) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseDotMatrixText(
                text = formatFoodInt(energyKcal),
                style = GooseType.HeroNight,
                color = tokens.textPrimary,
                unitForSemantics = "kcal",
                testTag = "food_day_hero_kcal",
            )
            GooseText(
                text = "kcal",
                role = GooseType.FigureUnit,
                color = tokens.textSecondary,
                modifier = Modifier.padding(bottom = GooseSpacing.S4),
            )
        }
    } else {
        Box(
            modifier = Modifier
                .padding(vertical = GooseSpacing.S12)
                .width(GooseSpacing.S32)
                .height(3.dp)
                .background(tokens.textTertiary)
                .semantics { contentDescription = "Not logged" },
        )
    }
}

@Composable
private fun FoodHeroBurnSummary(
    latestBurnKcal: Double?,
    netKcal: Double?,
    missingReasons: List<String>,
) {
    val tokens = GooseTheme.tokens
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        GooseText(
            text = "Burned",
            role = GooseType.Detail,
            color = tokens.textTertiary,
        )
        if (latestBurnKcal != null) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                GooseText(
                    text = formatFoodInt(latestBurnKcal),
                    role = GooseType.Value,
                    color = tokens.textPrimary,
                )
                GooseText(
                    text = "kcal est.",
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                )
            }
            if (netKcal != null) {
                val sign = if (netKcal >= 0.0) "+" else "−"
                GooseText(
                    text = "Net $sign${formatFoodInt(abs(netKcal))} kcal est.",
                    role = GooseType.Detail,
                    color = tokens.textSecondary,
                    digits = true,
                )
            }
        } else {
            GooseText(text = "—", role = GooseType.Value, color = tokens.textTertiary)
            val reason = when {
                "no_strap" in missingReasons -> "No strap paired"
                "missing_energy_profile" in missingReasons -> "Profile unavailable"
                else -> "Burn unavailable"
            }
            GooseText(text = reason, role = GooseType.Detail, color = tokens.textTertiary)
        }
    }
}

@Composable
private fun FoodMacroNutrientRow(
    name: String,
    grams: Double?,
    kcalPerGram: Double,
    totalKcal: Double?,
) {
    val tokens = GooseTheme.tokens
    val logged = grams != null
    val shareFraction = if (grams != null && totalKcal != null && totalKcal > 0.0) {
        ((grams * kcalPerGram) / totalKcal).coerceIn(0.0, 1.0)
    } else {
        null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GooseSpacing.TouchTarget)
            .padding(vertical = GooseSpacing.S8),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(text = name, role = GooseType.RowTitle, color = tokens.textPrimary)
            val sub = when {
                !logged -> "Not logged"
                shareFraction != null -> "${(shareFraction * 100.0).roundToInt()}% of energy"
                else -> "Logged"
            }
            GooseText(text = sub, role = GooseType.Detail, color = tokens.textTertiary, digits = true)
        }
        if (logged && shareFraction != null && !isLargerThanTwoSteps) {
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .padding(horizontal = GooseSpacing.S12),
            ) {
                GooseMeter(
                    model = MeterSpec(
                        mode = MeterSpec.Mode.Track,
                        samples = listOf(shareFraction),
                        domain = 0.0..1.0,
                        signal = Signal.Neutral,
                        spoken = "$name ${(shareFraction * 100.0).roundToInt()} percent of energy",
                        height = GooseSpacing.TrackThin,
                        colorOverride = tokens.sigSilver,
                    ),
                )
            }
        }
        if (grams != null) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                GooseText(text = formatFoodInt(grams), role = GooseType.Value, color = tokens.textPrimary)
                GooseText(text = "g", role = GooseType.Body, color = tokens.textSecondary)
            }
        } else {
            GooseText(text = "—", role = GooseType.Value, color = tokens.textTertiary)
        }
    }
}

// -----------------------------------------------------------------------------
// Shared Design B `:ui` Food Primitives (package-internal to `com.noop.ui`)
// -----------------------------------------------------------------------------

internal val FoodPlotInset = 10.dp

@Composable
internal fun FoodKcalAxis(scale: FoodKcalScale, height: Dp) {
    val tokens = GooseTheme.tokens
    Layout(
        modifier = Modifier.height(height).padding(end = GooseSpacing.S8),
        content = {
            scale.ticks.forEach {
                GooseText(text = formatFoodInt(it), role = GooseType.Axis, color = tokens.textTertiary, digits = true)
            }
        },
    ) { labels, constraints ->
        val places = labels.map { it.measure(constraints.copy(minHeight = 0, minWidth = 0)) }
        val width = places.maxOfOrNull { it.width } ?: 0
        val inset = FoodPlotInset.toPx()
        layout(width, constraints.maxHeight) {
            places.forEachIndexed { i, place ->
                val y = constraints.maxHeight - inset - scale.fraction(scale.ticks[i]) * (constraints.maxHeight - 2 * inset)
                place.place(width - place.width, (y - place.height / 2f).roundToInt())
            }
        }
    }
}

@Composable
internal fun FoodEatenBurnedPlot(
    timeline: FoodEnergyTimeline?,
    zoneID: String,
    traceEpochSec: List<Long>,
    eatenKcal: List<Double?>,
    burnedKcal: List<Double?>,
    emptyCaption: String,
    hasMeals: Boolean,
    height: Dp = 168.dp,
) {
    val tokens = GooseTheme.tokens
    val scale = FoodKcalScale(eatenKcal, burnedKcal)
    val start = timeline?.dayStartSec ?: traceEpochSec.firstOrNull()
    val end = timeline?.dayEndSec ?: traceEpochSec.lastOrNull()
    val hasTrace = scale.ticks.isNotEmpty()
    val now = timeline?.nowSec
    val bed = timeline?.bedtimeSec
    val gaps = timeline?.points?.filter { it.estimatedGap }?.map { it.epochSec }?.toSet().orEmpty()
    fun fraction(at: Long): Float? {
        if (timeline != null) return timeline.fraction(at)
        if (start == null || end == null || start >= end || at !in start..end) return null
        return (at - start).toFloat() / (end - start)
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            GooseText(text = "kcal", role = GooseType.Axis, color = tokens.textTertiary)
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                if (now != null) GooseText("Now ${formatEpochHm(now, zoneID)}", role = GooseType.Axis, color = tokens.nowBeam)
                if (bed != null) GooseText("Bed ${formatEpochHm(bed, zoneID)}", role = GooseType.Axis, color = tokens.bedWord)
            }
        }
        Row(Modifier.fillMaxWidth()) {
            FoodKcalAxis(scale, height)
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxWidth().height(height).semantics {
                        contentDescription = if (hasTrace) "Eaten against burned energy curve" else emptyCaption
                    }) {
                        val w = size.width
                        val inset = FoodPlotInset.toPx()
                        val baseline = size.height - inset
                        fun y(kcal: Double) = baseline - scale.fraction(kcal) * (baseline - inset)
                        fun x(epoch: Long): Float? = fraction(epoch)?.times(w)
                        scale.ticks.forEach { tick ->
                            drawLine(tokens.coreGraphGridRule, Offset(0f, y(tick)), Offset(w, y(tick)), strokeWidth = 1.dp.toPx())
                        }
                        fun marker(epoch: Long?, color: Color) {
                            val at = epoch?.let { x(it) } ?: return
                            drawLine(color, Offset(at, inset), Offset(at, baseline), strokeWidth = 1.25.dp.toPx())
                        }
                        marker(bed, tokens.bedBeam.copy(alpha = 0.55f))
                        marker(now, tokens.nowBeam.copy(alpha = 0.75f))

                        val dashed = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx()))
                        var previousBurn: Offset? = null
                        traceEpochSec.forEachIndexed { i, epoch ->
                            val kcal = burnedKcal.getOrNull(i) ?: return@forEachIndexed
                            val point = Offset(x(epoch) ?: return@forEachIndexed, y(kcal))
                            previousBurn?.let { prev ->
                                drawLine(tokens.signalBurnCool, prev, point, strokeWidth = 2.dp.toPx(),
                                    pathEffect = if (epoch in gaps) dashed else null)
                            }
                            previousBurn = point
                        }
                        previousBurn?.let { drawCircle(tokens.signalBurnCool, radius = 3.dp.toPx(), center = it) }

                        val step = Path()
                        var last: Offset? = null
                        if (hasMeals) traceEpochSec.forEachIndexed { i, epoch ->
                            val kcal = eatenKcal.getOrNull(i) ?: return@forEachIndexed
                            val point = Offset(x(epoch) ?: return@forEachIndexed, y(kcal))
                            val prev = last
                            if (prev == null) step.moveTo(point.x, point.y) else {
                                step.lineTo(point.x, prev.y)
                                step.lineTo(point.x, point.y)
                            }
                            last = point
                        }
                        last?.let { point ->
                            drawPath(step, color = tokens.textPrimary, style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round))
                            drawCircle(tokens.page, radius = 4.dp.toPx(), center = point)
                            drawCircle(tokens.textPrimary, radius = 4.dp.toPx(), center = point, style = Stroke(width = 2.dp.toPx()))
                        }
                    }
                    if (!hasTrace) GooseText(emptyCaption, role = GooseType.Detail, color = tokens.textTertiary)
                }
                if (start != null && end != null && end > start) {
                    val intervals = if (isLargerThanTwoSteps) 2 else 4
                    val ticks = (0..intervals).map { start + (end - start) * it / intervals }
                    Layout(modifier = Modifier.fillMaxWidth(), content = {
                        ticks.forEach { GooseText(formatEpochHm(it, zoneID), role = GooseType.Axis, color = tokens.textTertiary) }
                    }) { labels, constraints ->
                        val places = labels.map { it.measure(constraints.copy(minWidth = 0)) }
                        val width = constraints.maxWidth
                        layout(width, places.maxOf { it.height }) {
                            places.forEachIndexed { i, place ->
                                val x = (fraction(ticks[i]) ?: 0f) * width - place.width / 2f
                                place.place(x.roundToInt().coerceIn(0, width - place.width), 0)
                            }
                        }
                    }
                }
            }
        }
        if (gaps.isNotEmpty()) {
            GooseText("Dashed segments show estimated resting burn in gaps", role = GooseType.Detail, color = tokens.textSecondary)
        }
    }
}

@Composable
internal fun FoodSectionHeader(
    title: String,
    count: Int?,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseText(text = title, role = GooseType.SectionTitle, color = tokens.textPrimary)
            if (count != null) {
                GooseText(
                    text = count.toString(),
                    role = GooseType.SectionTitle,
                    color = tokens.textTertiary,
                    digits = true,
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            Box(
                modifier = Modifier
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = GooseSpacing.S4),
                contentAlignment = Alignment.CenterEnd,
            ) {
                GooseText(text = actionLabel, role = GooseType.Choice, color = tokens.textPrimary)
            }
        }
    }
}

@Composable
internal fun FoodNavigableRow(
    title: String,
    subtitle: String?,
    trailing: String?,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GooseSpacing.TouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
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
            GooseText(
                text = title,
                role = GooseType.RowTitle,
                color = if (enabled) tokens.textPrimary else tokens.textTertiary,
            )
            if (!subtitle.isNullOrBlank()) {
                GooseText(
                    text = subtitle,
                    role = GooseType.Detail,
                    color = tokens.textTertiary,
                    digits = true,
                )
            }
        }
        if (!trailing.isNullOrBlank()) {
            GooseText(
                text = trailing,
                role = GooseType.Body,
                color = if (enabled) tokens.textSecondary else tokens.textTertiary,
                digits = true,
            )
        }
    }
}

@Composable
internal fun FoodToggleRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onToggle: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GooseSpacing.TouchTarget)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onToggle)
            .padding(vertical = GooseSpacing.S8),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = GooseSpacing.S16),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(
                text = title,
                role = GooseType.RowTitle,
                color = if (enabled) tokens.textPrimary else tokens.textTertiary,
            )
            if (!subtitle.isNullOrBlank()) {
                GooseText(
                    text = subtitle,
                    role = GooseType.Body,
                    color = tokens.textTertiary,
                )
            }
        }
        // Design B 52x32dp concentric switch pill (outer radius 16dp = inner thumb radius 14dp + 2dp padding)
        val trackColor = when {
            !enabled -> tokens.raised
            checked -> tokens.good
            else -> tokens.coreSwitchWell
        }
        Box(
            modifier = Modifier
                .width(52.dp)
                .height(32.dp)
                .clip(SpineShapes.Pill)
                .background(trackColor)
                .padding(2.dp),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(SpineShapes.Pill)
                    .background(if (enabled) tokens.textPrimary else tokens.textTertiary),
            )
        }
    }
}

@Composable
internal fun FoodActionPill(
    label: String,
    primary: Boolean,
    enabled: Boolean = true,
    destructive: Boolean = false,
    modifier: Modifier = Modifier.fillMaxWidth(),
    testTag: String? = null,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val bg = when {
        !enabled -> tokens.raised.copy(alpha = 0.55f)
        destructive -> tokens.raised
        primary -> tokens.textPrimary
        else -> tokens.raised
    }
    val fg = when {
        !enabled -> tokens.textTertiary
        destructive -> tokens.signalDestructive
        primary -> tokens.textOnMain
        else -> tokens.textPrimary
    }
    Box(
        modifier = modifier
            .heightIn(min = GooseSpacing.coreCTA)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clip(SpineShapes.Pill)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = GooseSpacing.S20, vertical = GooseSpacing.S12),
        contentAlignment = Alignment.Center,
    ) {
        GooseText(
            text = label,
            role = GooseType.Button,
            color = fg,
        )
    }
}

@Composable
internal fun FoodUnderlineTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .heightIn(min = GooseSpacing.TouchTarget)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(vertical = GooseSpacing.S8),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        GooseText(
            text = label,
            role = GooseType.Choice,
            color = if (selected) tokens.textPrimary else tokens.textSecondary,
        )
        Box(
            modifier = Modifier
                .width(28.dp)
                .height(2.dp)
                .background(if (selected) tokens.textPrimary else Color.Transparent),
        )
    }
}

@Composable
internal fun FoodChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = GooseSpacing.TouchTarget)
            .clip(SpineShapes.Pill)
            .background(if (selected) tokens.page else tokens.raised)
            .then(
                if (selected) Modifier.border(1.5.dp, tokens.textPrimary, SpineShapes.Pill) else Modifier,
            )
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S8),
        contentAlignment = Alignment.Center,
    ) {
        GooseText(
            text = label,
            role = GooseType.Choice,
            color = if (enabled) tokens.textPrimary else tokens.textTertiary,
        )
    }
}

@Composable
internal fun FoodLegendDot(
    color: Color,
    label: String,
) {
    val tokens = GooseTheme.tokens
    Row(
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(SpineShapes.Pill)
                .background(color),
        )
        GooseText(text = label, role = GooseType.Detail, color = tokens.textSecondary)
    }
}

@Composable
internal fun FoodDivider() {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(GooseSpacing.SurfaceHairlineWidth)
            .background(tokens.faintLine),
    )
}

@Composable
internal fun FoodStateBanner(
    title: String,
    detail: String,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SpineShapes.Slab)
            .background(tokens.sheet)
            .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, SpineShapes.Slab)
            .padding(GooseSpacing.S20),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseText(text = title, role = GooseType.RowTitle, color = tokens.textPrimary)
        GooseText(text = detail, role = GooseType.Body, color = tokens.textSecondary)
        if (actionLabel != null && onAction != null) {
            FoodActionPill(label = actionLabel, primary = false, onClick = onAction)
        }
    }
}

private val SHORT_DAY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", Locale.US)

internal fun formatFoodInt(value: Double): String {
    if (!value.isFinite()) return "—"
    return NumberFormat.getIntegerInstance(Locale.US).format(value.roundToInt())
}

internal fun formatFoodOneDecimal(value: Double): String {
    if (!value.isFinite()) return "—"
    return String.format(Locale.US, "%.1f", value)
}

internal fun formatShortDayLabel(dayISO: String): String =
    try {
        LocalDate.parse(dayISO).format(SHORT_DAY_FMT)
    } catch (_: Exception) {
        dayISO
    }

fun formatEpochHm(epochSec: Long, zoneID: String): String =
    try {
        val z = ZoneId.of(zoneID)
        val lt = Instant.ofEpochSecond(epochSec).atZone(z).toLocalTime()
        String.format(Locale.US, "%02d:%02d", lt.hour, lt.minute)
    } catch (_: Exception) {
        val lt = Instant.ofEpochSecond(epochSec).atZone(ZoneId.of("UTC")).toLocalTime()
        String.format(Locale.US, "%02d:%02d", lt.hour, lt.minute)
    }
