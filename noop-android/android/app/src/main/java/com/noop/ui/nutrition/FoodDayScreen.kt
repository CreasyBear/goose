package com.noop.ui.nutrition

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.noop.core.CoreFood
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.field.EmissionSpectrometer
import com.noop.ui.designsystem.field.MacroEmissionSpec
import com.noop.ui.designsystem.field.ThermalFluxEquilibriumField
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.goose.goosePressable
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

internal const val FOOD_DAY_CHART_TAG = "food-day-chart"
internal const val FOOD_MEAL_CHART_TAG = "food-meal-chart"
internal const val FOOD_ITEM_CHART_TAG = "food-item-chart"

@Composable
internal fun FoodSegmentNav(
    segment: FoodEnergySegment,
    onSegment: (FoodEnergySegment) -> Unit,
) {
    GooseUnderlineTabs(
        items = FoodEnergySegment.entries.map { it to it.label },
        selected = segment,
        onSelect = onSegment,
    )
}

@Composable
internal fun UnifiedHistoryLegendItem(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        Box(Modifier.size(GooseSpacing.S8).background(color, GooseShapes.Subtle))
        Text(label, style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FoodDayMajor(
    model: FoodDayMajorModel,
    zone: ZoneId,
    segment: FoodEnergySegment,
    onSegment: (FoodEnergySegment) -> Unit,
    onOpenMeal: (CoreFood.Meal) -> Unit,
    flux: FoodFluxTotals? = null,
) {
    val dates = BindNutritionClock()
    val tokens = GooseTheme.tokens
    val last = model.steps.lastOrNull()
    var activeIdx by remember(model.dayKey, model.steps) { mutableStateOf<Int?>(null) }
    val series = remember(model, zone, dates) { foodDaySeries(model, zone, dates) }
    val step = activeIdx?.let { i -> series.points.getOrNull(i)?.epochS?.let { foodStepAt(model.steps, it) } }
        ?: if (activeIdx == null) last else null

    GooseMajorInstrument(
        kicker = if (model.burnOnly) "ENERGY · 24 H" else "INTAKE · 24 H",
        value = if (model.burnOnly) model.burnKcal?.let(::formatFoodKcal) ?: "—" else formatFoodKcal(model.eatenKcal),
        unit = if (model.burnOnly) "kcal burned" else "kcal eaten",
        statusRight = if (model.burnOnly) "measured" else "logged",
        comparison = foodDayComparison(model).ifEmpty { null },
        contextLine = listOfNotNull(model.context, model.planContext).joinToString(" · ").ifEmpty { null },
        tabs = { FoodSegmentNav(segment, onSegment) },
        plot = { plotMod ->
            if (flux != null) {
                ThermalFluxEquilibriumField(
                    intakeKcal = flux.intakeKcal.toFloat(),
                    burnKcal = flux.burnKcal.toFloat(),
                    figure = GooseFoodEnergyModels.formatSignedBalanceKcal(flux.intakeKcal - flux.burnKcal),
                    caption = GooseFoodEnergyModels.formatThermalFluxWhisper(flux.intakeKcal, flux.burnKcal, flux.isProjectedBurn),
                    modifier = plotMod,
                )
            } else Column(plotMod) {
                GooseScrubbableChart(
                    series = series,
                    modifier = Modifier.weight(1f).testTag(FOOD_DAY_CHART_TAG),
                    plotHeight = GoosePlotHeight.Compact,
                    showReadout = false,
                    showRangeStrip = false,
                    expandToFillParent = true,
                    onActiveIndexChanged = { activeIdx = it },
                )
                Spacer(Modifier.height(GooseSpacing.S8))
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S4),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    if (!model.burnOnly) UnifiedHistoryLegendItem(color = tokens.signalStrain, label = "Eaten")
                    series.targetLineLabel?.let {
                        val clean = it.lowercase(Locale.US).replaceFirstChar { c -> c.titlecase(Locale.US) }
                        UnifiedHistoryLegendItem(color = tokens.signalStrain.copy(alpha = 0.65f), label = clean)
                    }
                    series.baselineBand?.let {
                        val clean = it.label.lowercase(Locale.US).replaceFirstChar { c -> c.titlecase(Locale.US) }
                        UnifiedHistoryLegendItem(color = tokens.borderGridRule, label = clean)
                    }
                }
            }
        },
        readout = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = foodDayReadout(model, step, zone),
                    modifier = Modifier.weight(1f),
                    style = GooseType.Caption.copy(color = tokens.contentPrimary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (step != null && !model.burnOnly) {
                    GooseTextDoor("Open ›", onClick = { onOpenMeal(step.meal) })
                }
            }
        },
        source = foodDaySource(model),
    )
}

@Composable
internal fun FoodMealItem(
    meal: CoreFood.Meal,
    zone: ZoneId,
    title: String,
    leading: String,
    selected: Boolean = false,
    onClick: (() -> Unit)?,
) {
    val names = meal.entries.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" · ")
    GooseRecordRow(
        title = title,
        subtitle = listOf(leading, names).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { null },
        trailingText = "${formatFoodKcal(mealKcal(meal))} kcal" + if (selected) " · this one" else "",
        showChevron = onClick != null,
        onClick = onClick,
    )
}

@Composable
internal fun FoodMealHistoryList(
    occurrences: List<FoodMealOccurrence>?,
    currentKey: String?,
    currentDay: String?,
    today: String,
    zone: ZoneId,
    pageTitle: String,
    onOpen: (FoodMealOccurrence) -> Unit,
) {
    BindNutritionClock()
    if (occurrences == null) {
        Text("Loading…", Modifier.padding(vertical = GooseSpacing.S8), style = GooseType.Caption)
        return
    }
    for (occurrence in WeekEntryPage(occurrences, currentKey?.hashCode()?.toLong(), pageTitle)) {
        val current = occurrence.day == currentDay && foodMealKey(occurrence.meal) == currentKey
        FoodMealItem(
            meal = occurrence.meal,
            zone = zone,
            title = formatFoodDay(occurrence.day, today) + " · " + formatMealClock(occurrence.meal.start, zone),
            leading = mealKindName(occurrence.meal.kind),
            selected = current,
            onClick = if (current) null else ({ onOpen(occurrence) }),
        )
    }
}

@Composable
internal fun FoodMealMajor(
    kind: String,
    meal: CoreFood.Meal?,
    day: String,
    every: List<FoodMealOccurrence>?,
    todayKey: String,
    zone: ZoneId,
    onOpen: (FoodMealOccurrence) -> Unit,
) {
    BindNutritionClock()
    val tokens = GooseTheme.tokens
    val ordered = remember(every) { every?.sortedBy { it.meal.start } }
    val days = remember(ordered) { ordered?.let { o -> foodHistoryDays(o.map { it.day to mealKcal(it.meal) }) } }
    var activeIdx by remember(ordered) { mutableStateOf<Int?>(null) }
    val shownDay = activeIdx?.let { days?.getOrNull(it)?.first }
    val shownMeals = shownDay?.let { d -> ordered?.filter { it.day == d } }.orEmpty()
    val shown = shownMeals.lastOrNull()
    val others = ordered?.filterNot { meal != null && it.day == day && foodMealKey(it.meal) == foodMealKey(meal) }
    val usual = others?.takeIf { it.isNotEmpty() }?.map { mealKcal(it.meal) }?.average()

    GooseMajorInstrument(
        kicker = "${mealKindName(kind)} · every time",
        value = meal?.let { formatFoodKcal(mealKcal(it)) } ?: "—",
        unit = "kcal",
        statusRight = "logged",
        comparison = usual?.let { "usual ${formatFoodKcal(it)}" },
        contextLine = meal?.let { "${formatMealClock(it.start, zone)} · protein ${mealProtein(it).roundToInt()} g · ${it.entries.size} items" },
        plot = { plotMod ->
            Box(plotMod) {
                if (!ordered.isNullOrEmpty()) {
                    val series = remember(ordered, todayKey, zone) {
                        foodHistorySeries(ordered.map { it.day to mealKcal(it.meal) }, todayKey, zone, "meal_history_$kind", ChartMarkStyle.BAR)
                    }
                    GooseScrubbableChart(
                        series = series,
                        modifier = Modifier.testTag(FOOD_MEAL_CHART_TAG),
                        plotHeight = GoosePlotHeight.Standard,
                        showReadout = false,
                        showRangeStrip = false,
                        expandToFillParent = true,
                        onActiveIndexChanged = { activeIdx = it },
                    )
                }
            }
        },
        readout = {
            val text = when {
                ordered == null -> "Reading…"
                shown != null && shownMeals.size > 1 -> "${formatFoodDay(shown.day, todayKey)} · ${shownMeals.size} × ${mealKindName(kind).lowercase(Locale.US)} · ${formatFoodKcal(shownMeals.sumOf { mealKcal(it.meal) })} kcal"
                shown != null -> "${formatFoodDay(shown.day, todayKey)} · ${formatMealClock(shown.meal.start, zone)} · ${formatFoodKcal(mealKcal(shown.meal))} kcal"
                else -> "${formatFoodDay(day, todayKey)} · this one"
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(text, Modifier.weight(1f), style = GooseType.Caption.copy(color = tokens.contentPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (shown != null && !(shown.day == day && meal != null && foodMealKey(shown.meal) == foodMealKey(meal))) {
                    GooseTextDoor("Open ›", onClick = { onOpen(shown) })
                }
            }
        },
        source = "Meals logged",
    )
}

@Composable
internal fun FoodItemHistoryContent(
    name: String,
    occurrences: List<FoodItemOccurrence>?,
    currentEntryId: String?,
    today: String,
    zone: ZoneId,
    onOpen: (FoodItemOccurrence) -> Unit,
) {
    BindNutritionClock()
    val tokens = GooseTheme.tokens
    GooseSection(
        title = "EVERY TIME · ${name.uppercase(Locale.getDefault())}",
        trailingDoor = occurrences?.let { foodHistoryCountLabel(it.size, today) },
    ) {
        if (occurrences == null) {
            Text("Loading…", style = GooseType.Caption)
            return@GooseSection
        }
        if (occurrences.isNotEmpty()) {
            val kcal = occurrences.map { it.entry.totals["energy_kcal"] ?: 0.0 }
            Text("${formatFoodKcal(kcal.average())} kcal average · ${occurrences.map { it.day }.distinct().size} days", style = GooseType.Caption.copy(color = tokens.contentSecondary))
            val series = remember(occurrences, today, zone) { foodItemHistorySeries(occurrences, today, zone) }
            val days = remember(occurrences) { foodHistoryDays(occurrences.map { it.day to (it.entry.totals["energy_kcal"] ?: 0.0) }) }
            var activeIdx by remember(occurrences) { mutableStateOf<Int?>(null) }
            GooseScrubbableChart(
                series = series,
                modifier = Modifier.testTag(FOOD_ITEM_CHART_TAG),
                plotHeight = GoosePlotHeight.Compact,
                showRangeStrip = false,
                onActiveIndexChanged = { activeIdx = it },
            )
            val picked = activeIdx?.let { days.getOrNull(it) }
            if (picked != null) {
                val servings = occurrences.count { it.day == picked.first }
                Text(foodItemReadout(picked.first, servings, picked.second, today), Modifier.padding(vertical = GooseSpacing.S8), style = GooseType.Caption.copy(color = tokens.contentPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        for (o in WeekEntryPage(occurrences, currentEntryId?.hashCode()?.toLong(), "Entries")) {
            val current = o.entry.id == currentEntryId
            val quantity = o.entry.grams?.takeIf { it.isFinite() && it > 0.0 }?.let { "${GooseFoodEnergyModels.formatGramsCompact(it)} g" } ?: o.entry.portionLabel
            GooseRecordRow(
                title = "${formatFoodDay(o.day, today)} · ${formatMealClock(o.entry.loggedAt.takeIf { it > 0 } ?: o.meal.start, zone)}",
                subtitle = listOfNotNull(mealKindName(o.meal.kind), quantity).joinToString(" · "),
                trailingText = "${formatFoodKcal(o.entry.totals["energy_kcal"] ?: 0.0)} kcal" + if (current) " · this one" else "",
                showChevron = !current,
                onClick = if (current) null else ({ onOpen(o) }),
            )
        }
    }
}

internal fun buildEmissionMacroSpecs(
    canonical: CanonicalDayEnergy,
    tokens: GooseTokens,
): List<MacroEmissionSpec> = listOf(
    MacroEmissionSpec(
        label = "Protein",
        currentGrams = canonical.proteinG.toFloat(),
        targetGrams = (canonical.targetProteinG ?: 0.0).toFloat(),
        color = tokens.signalProtein,
    ),
    MacroEmissionSpec(
        label = "Carbs",
        currentGrams = canonical.carbsG.toFloat(),
        targetGrams = (canonical.targetCarbsG ?: 0.0).toFloat(),
        color = tokens.signalFoodWarm,
    ),
    MacroEmissionSpec(
        label = "Fat",
        currentGrams = canonical.fatG.toFloat(),
        targetGrams = (canonical.targetFatG ?: 0.0).toFloat(),
        color = tokens.contentSecondary,
    ),
    MacroEmissionSpec(
        label = "Fibre",
        currentGrams = canonical.fiberG.toFloat(),
        targetGrams = canonical.targetFiberG.toFloat(),
        color = tokens.signalNeutralSilver,
    ),
)

/** The day's two energy totals that place the Food Log equilibrium horizon. Burn may be projected to midnight. */
internal data class FoodFluxTotals(val intakeKcal: Double, val burnKcal: Double, val isProjectedBurn: Boolean)

/** Real totals only: no field without a burn total, and none for a burn-only day that logs no food. */
internal fun foodFluxTotals(intakeKcal: Double?, effectiveBurnKcal: Double?, isProjectedBurn: Boolean, burnOnly: Boolean): FoodFluxTotals? {
    val burn = effectiveBurnKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    if (burnOnly) return null
    val intake = intakeKcal?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    return FoodFluxTotals(intake, burn, isProjectedBurn)
}

@Composable
internal fun FoodLogTabView(
    snap: FoodEnergySnapshot,
    zone: ZoneId,
    swipingOutIds: Set<String> = emptySet(),
    onSelectDay: (String) -> Unit,
    onSegment: (FoodEnergySegment) -> Unit,
    onOpenMeal: (CoreFood.Meal) -> Unit,
    onToggleDayComplete: (Boolean) -> Unit,
    onOpenCapture: () -> Unit,
    onOpenFoodSettings: () -> Unit,
    onOpenWeek: () -> Unit = {},
) {
    BindNutritionClock()
    val tokens = GooseTheme.tokens
    val canonical = remember(snap) { snap.canonicalEnergy() }
    val planContext = remember(snap.dietPlanDay) { GooseFoodEnergyModels.formatPlanDayContextLine(snap.dietPlanDay) }
    val macroSpecs = remember(canonical, tokens) { buildEmissionMacroSpecs(canonical, tokens) }
    val weekBars = remember(snap.week, canonical.targetKcal, snap.dayKey) {
        GooseFoodEnergyModels.buildWeekAdherenceBars(snap.week, canonical.targetKcal, snap.dayKey)
    }
    val otherIntakeText = remember(snap.summary.otherKcal, snap.summary.otherSource) {
        GooseFoodEnergyModels.formatOtherIntakeNote(snap.summary.otherKcal, snap.summary.otherSource)
    }
    val meals = remember(snap.foodDay, swipingOutIds) {
        snap.foodDay?.meals.orEmpty().filter { meal -> meal.entries.any { it.id !in swipingOutIds } }.sortedBy { it.start }
    }
    val major = rememberFoodMajorModel(
        dayKey = snap.dayKey, meals = meals, eatenKcal = canonical.intakeKcal ?: 0.0,
        proteinG = canonical.proteinG, carbsG = canonical.carbsG, fatG = canonical.fatG,
        targetKcal = canonical.targetKcal, targetProteinG = canonical.targetProteinG,
        targetCarbsG = canonical.targetCarbsG, targetFatG = canonical.targetFatG,
        burnKcal = canonical.burnKcal, planContext = planContext,
        untimedKcal = snap.summary.otherKcal, zone = zone,
        trainingBonusKcal = snap.dietPlanDay?.takeIf { it.isTrainingDay }?.activeBonusKcal,
    )
    val logsFood = !major.burnOnly || (snap.week?.loggedDays ?: 0) > 0
    val flux = remember(canonical, major.burnOnly) {
        foodFluxTotals(canonical.intakeKcal, canonical.effectiveBurnKcal, canonical.isProjectedBurn, major.burnOnly)
    }

    GoosePageShell(
        showHeader = false,
        listState = rememberLazyListState(),
        major = { FoodDayMajor(major, zone, FoodEnergySegment.LOG, onSegment, onOpenMeal, flux) },
    ) {
        if (logsFood) {
            item(key = "macros", contentType = "minor") {
                GooseSection(title = "Macros · eaten / target") {
                    EmissionSpectrometer(macros = macroSpecs)
                }
            }
            item(key = "meals", contentType = "minor") {
                GooseSection(title = "MEALS · ${meals.size}", trailingDoor = "+ Add", onTrailingClick = onOpenCapture) {
                    if (otherIntakeText != null) Text(otherIntakeText, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    meals.forEach { meal ->
                        key(foodMealKey(meal)) {
                            FoodMealItem(meal, zone, title = mealKindName(meal.kind), leading = formatMealClock(meal.start, zone), onClick = { onOpenMeal(meal) })
                        }
                    }
                }
            }
            if (weekBars.isNotEmpty()) {
                item(key = "week_adherence", contentType = "minor") {
                    GooseSection(
                        title = "SEVEN-DAY ADHERENCE · ${snap.week?.loggedDays ?: 0} OF 7",
                        trailingDoor = "Week ›",
                        onTrailingClick = onOpenWeek,
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            weekBars.forEach { bar ->
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .goosePressable(pressedScale = 0.96f, role = Role.Button) { onSelectDay(bar.dayKey) }
                                        .padding(vertical = GooseSpacing.S4),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                                ) {
                                    GooseProportionTrack(
                                        shares = listOf(
                                            GooseProportionShare(
                                                bar.fraction,
                                                if (bar.isOverTarget) tokens.signalWarning else if (bar.logged) tokens.signalStrain else tokens.trackSubtle,
                                            ),
                                        ),
                                    )
                                    Text(
                                        text = bar.dayLetter,
                                        style = GooseType.Caption.copy(color = if (bar.isSelected) tokens.contentPrimary else tokens.contentTertiary),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (snap.dietPlanDay != null) {
                item(key = "day_complete", contentType = "minor") {
                    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                        GooseSwitchRow(
                            title = "Day completely logged",
                            subtitle = "Feeds adaptive scale + food burn",
                            checked = snap.dayComplete,
                            onCheckedChange = onToggleDayComplete,
                        )
                    }
                }
            }
        }
    }
}
