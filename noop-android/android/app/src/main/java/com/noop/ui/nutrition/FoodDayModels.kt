package com.noop.ui.nutrition

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.noop.core.CoreFood
import com.noop.core.runCatchingCancellable
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.formatDayLabel
import com.noop.ui.formatShortDayLabel
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

internal fun mealKcal(meal: CoreFood.Meal): Double =
    (meal.totals["energy_kcal"] ?: meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }).takeIf { it.isFinite() } ?: 0.0

internal fun mealProtein(meal: CoreFood.Meal): Double =
    (meal.totals["protein_g"] ?: meal.entries.sumOf { it.totals["protein_g"] ?: 0.0 }).takeIf { it.isFinite() } ?: 0.0

internal fun mealKindName(kind: String): String =
    formatMealKindLabel(kind).lowercase(Locale.getDefault()).replaceFirstChar { it.titlecase(Locale.getDefault()) }

internal fun mealKindTag(kind: String): String = when (kind.trim().lowercase(Locale.US)) {
    "breakfast" -> "B"
    "lunch" -> "L"
    "dinner" -> "D"
    "snack", "snacks" -> "S"
    else -> kind.trim().take(1).uppercase(Locale.US).ifEmpty { "M" }
}

internal fun formatFoodKcal(value: Double): String = String.format(Locale.US, "%,d", value.roundToInt())

internal fun formatFoodDay(dayKey: String, today: String? = null): String {
    val date = runCatchingCancellable { LocalDate.parse(dayKey) }.getOrNull() ?: return dayKey
    val todayDate = today?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: date
    return formatDayLabel(date, today = todayDate)
}

internal fun formatMealClock(
    epochSec: Long,
    zone: ZoneId,
    dates: GooseDateFormats = NutritionClock.formats,
): String = if (epochSec > 0L) dates.time(epochSec, zone) else "—"

internal data class FoodDayStep(
    val epochSec: Long,
    val kcal: Double,
    val protein: Double,
    val cumulative: Double,
    val meal: CoreFood.Meal,
)

internal fun foodDaySteps(meals: List<CoreFood.Meal>): List<FoodDayStep> {
    var total = 0.0
    return meals.filter { it.entries.isNotEmpty() }
        .sortedWith(compareBy<CoreFood.Meal> { it.start }.thenBy { it.entries.firstOrNull()?.id.orEmpty() })
        .map { meal ->
            val kcal = mealKcal(meal)
            total += kcal
            FoodDayStep(meal.start, kcal, mealProtein(meal), total, meal)
        }
}

internal fun foodStepAt(steps: List<FoodDayStep>, epochSec: Long): FoodDayStep? =
    steps.lastOrNull { it.epochSec <= epochSec }

internal fun foodMealKey(meal: CoreFood.Meal): String =
    "${meal.kind}@${meal.start}#${meal.entries.firstOrNull()?.id.orEmpty()}"

internal fun findFoodMeal(meals: List<CoreFood.Meal>, key: String): CoreFood.Meal? {
    meals.firstOrNull { foodMealKey(it) == key }?.let { return it }
    val kindStart = key.substringBefore('#')
    return meals.filter { "${it.kind}@${it.start}" == kindStart && it.entries.isNotEmpty() }.singleOrNull()
}

internal fun foodItemKey(entry: CoreFood.Entry): String =
    entry.foodId?.takeIf { it.isNotBlank() }?.let { "id:$it" } ?: "name:${entry.name.trim().lowercase(Locale.ROOT)}"

private const val ITEM_ENTRY_SEP = "\u001E"

internal fun foodFrameItem(entry: CoreFood.Entry): String = foodItemKey(entry) + ITEM_ENTRY_SEP + entry.id
internal fun foodFrameItemKey(item: String): String = item.substringBefore(ITEM_ENTRY_SEP)
internal fun foodFrameEntry(entries: List<CoreFood.Entry>, item: String): CoreFood.Entry? {
    val id = item.substringAfter(ITEM_ENTRY_SEP, "")
    val key = foodFrameItemKey(item)
    return entries.firstOrNull { id.isNotEmpty() && it.id == id } ?: entries.firstOrNull { foodItemKey(it) == key }
}

internal data class FoodMealOccurrence(val day: String, val meal: CoreFood.Meal)
internal data class FoodItemOccurrence(val day: String, val meal: CoreFood.Meal, val entry: CoreFood.Entry)

internal fun everyMealOfKind(days: List<CoreFood.Day>, kind: String): List<FoodMealOccurrence> =
    days.flatMap { day ->
        day.meals.filter { it.kind.equals(kind, ignoreCase = true) && it.entries.isNotEmpty() }.map { FoodMealOccurrence(day.day, it) }
    }.sortedWith(compareByDescending<FoodMealOccurrence> { it.meal.start }.thenBy { it.meal.entries.first().id })

internal fun everyItemOccurrence(days: List<CoreFood.Day>, itemKey: String): List<FoodItemOccurrence> =
    days.flatMap { day ->
        day.meals.flatMap { meal -> meal.entries.filter { foodItemKey(it) == itemKey }.map { FoodItemOccurrence(day.day, meal, it) } }
    }.sortedWith(compareByDescending<FoodItemOccurrence> { it.entry.loggedAt }.thenBy { it.entry.id })

internal data class FoodFrame(val day: String, val meal: String? = null, val item: String? = null, val week: Boolean = false) {
    fun encode(): String = listOf(day, meal.orEmpty(), item.orEmpty(), if (week) "w" else "").joinToString(SEP)
    companion object {
        private const val SEP = "\u001F"
        fun decode(raw: String): FoodFrame {
            val parts = raw.split(SEP)
            return FoodFrame(parts[0], parts.getOrNull(1)?.ifEmpty { null }, parts.getOrNull(2)?.ifEmpty { null }, parts.getOrNull(3) == "w")
        }
    }
}

internal const val FOOD_HISTORY_DAYS = 120L

internal fun foodSnapshotLogsFood(snap: FoodEnergySnapshot): Boolean =
    snap.summary.hasLoggedMeals || (snap.summary.otherKcal ?: 0.0) > 0.0 || (snap.week?.loggedDays ?: 0) > 0

internal fun foodHistoryCountLabel(count: Int, todayKey: String): String {
    val since = runCatchingCancellable { LocalDate.parse(todayKey).minusDays(FOOD_HISTORY_DAYS - 1) }.getOrNull()
    return if (since == null) "$count" else "$count SINCE ${formatShortDayLabel(since).uppercase(Locale.US)}"
}

internal data class FoodDayMajorModel(
    val dayKey: String,
    val steps: List<FoodDayStep>,
    val eatenKcal: Double,
    val targetKcal: Double?,
    val burnKcal: Double?,
    val context: String?,
    val planContext: String?,
    val dayStartEpochSec: Long,
    val untimedKcal: Double?,
    val trainingBonusKcal: Double? = null,
) {
    val burnOnly: Boolean get() = steps.isEmpty() && (untimedKcal ?: 0.0) <= 0.0
}

internal fun foodTargetText(targetKcal: Double, trainingBonusKcal: Double?): String =
    "target ${formatFoodKcal(targetKcal)}" +
        (trainingBonusKcal?.takeIf { it.isFinite() && it >= 1.0 }?.let { " · incl. +${formatFoodKcal(it)} training" }.orEmpty())

internal fun burnedWord(dayKey: String): String =
    if (dayKey == LocalDate.now().toString()) "burned so far" else "burned"

// The difference is taken between the two rounded figures on screen, so `2,302 − 1,979` reads 323, never 322 (B-13).
internal fun foodDayComparison(model: FoodDayMajorModel): String {
    if (model.burnOnly) return ""
    val target = model.targetKcal?.roundToInt() ?: return "no target set"
    val eaten = model.eatenKcal.roundToInt()
    return if (eaten <= target) "${formatFoodKcal((target - eaten).toDouble())} left of ${formatFoodKcal(target.toDouble())}"
    else "${formatFoodKcal((eaten - target).toDouble())} over ${formatFoodKcal(target.toDouble())}"
}

private fun untimedSuffix(model: FoodDayMajorModel): String =
    model.untimedKcal?.takeIf { it > 0.0 }?.let { " + ${formatFoodKcal(it)} untimed" }.orEmpty()

internal fun foodDayReadout(model: FoodDayMajorModel, step: FoodDayStep?, zone: ZoneId): String = when {
    model.burnOnly -> model.burnKcal?.let { "${burnedWord(model.dayKey)} ${formatFoodKcal(it)} kcal" } ?: "No burn measured"
    step == null && model.steps.isEmpty() -> "${formatFoodKcal(model.untimedKcal ?: 0.0)} kcal imported without a time"
    step == null -> "Before the first meal · 0 kcal" + untimedSuffix(model)
    else -> {
        val clock = formatMealClock(step.epochSec, zone)
        "$clock ${mealKindName(step.meal.kind)} ${formatFoodKcal(step.kcal)} kcal · " +
            "${step.protein.roundToInt()} g protein · day\u00A0${formatFoodKcal(step.cumulative)}" + untimedSuffix(model)
    }
}

internal fun foodDaySource(model: FoodDayMajorModel): String = buildList {
    if (!model.burnOnly) add("Meals logged")
    if (model.burnKcal != null) add(if (model.burnOnly) "Burn from strap heart rate" else "burn from strap")
    if (!model.burnOnly && model.targetKcal != null) add("target from your plan")
}.joinToString(" · ").ifEmpty { "No strap energy for this day" }

internal fun foodDaySeries(
    model: FoodDayMajorModel,
    zone: ZoneId,
    dates: GooseDateFormats = NutritionClock.formats,
): GooseChartSeries {
    val date = runCatchingCancellable { LocalDate.parse(model.dayKey) }.getOrNull() ?: LocalDate.ofEpochDay(0)
    val start = date.atStartOfDay(zone).toEpochSecond()
    val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
    val span = (end - start).coerceAtLeast(1L).toDouble()
    fun frac(sec: Long) = ((sec - start) / span).coerceIn(0.0, 1.0)
    val points = if (model.burnOnly) emptyList() else buildList {
        add(ChartPoint(xKey = "start", xFraction = 0.0, day = date, epochS = start, value = 0.0))
        var before = 0.0
        model.steps.forEachIndexed { i, s ->
            add(ChartPoint(xKey = "b$i", xFraction = frac(s.epochSec), day = date, epochS = s.epochSec - 1, value = before))
            add(ChartPoint(xKey = "m$i", xFraction = frac(s.epochSec), day = date, epochS = s.epochSec, value = s.cumulative))
            before = s.cumulative
        }
        add(ChartPoint(xKey = "end", xFraction = 1.0, day = date, epochS = end, value = model.steps.lastOrNull()?.cumulative ?: 0.0))
    }
    val markers = model.steps.map { s ->
        val clock = formatMealClock(s.epochSec, zone, dates)
        ChartMarker(
            fraction = frac(s.epochSec),
            instantS = s.epochSec,
            label = "$clock · ${mealKindName(s.meal.kind)}",
        )
    }
    val ticks = listOf(0, 6, 12, 18).map { h ->
        val at = date.atTime(h, 0).atZone(zone).toEpochSecond()
        PositionedXTick(frac(at), dates.time(at, zone), at)
    }
    val reference = if (model.burnOnly) model.burnKcal else model.targetKcal
    val peak = listOfNotNull(model.steps.lastOrNull()?.cumulative, reference, model.burnKcal).maxOrNull()?.takeIf { it > 0.0 } ?: 2000.0
    return GooseChartSeries(
        datasetKey = DatasetKey("food", if (model.burnOnly) "day_burn" else "day_intake", model.dayKey, zone.id, model.steps.size.toLong() * 31L + (model.steps.lastOrNull()?.cumulative?.roundToInt() ?: 0)),
        kicker = if (model.burnOnly) "BURNED" else "EATEN",
        title = formatFoodDay(model.dayKey),
        unit = "kcal",
        markStyle = ChartMarkStyle.LINE,
        colorRole = GooseChartColorRole.STRAIN,
        points = points,
        targetLineValue = reference,
        targetLineLabel = reference?.let { (if (model.burnOnly) "BURNED " else "TARGET ") + formatFoodKcal(it) },
        baselineBand = model.burnKcal?.takeIf { !model.burnOnly && it > 0.0 }?.let {
            ChartBand(low = it - 0.5, high = it + 0.5, label = "BURNED ${formatFoodKcal(it)}", isDashedOutline = true)
        },
        markers = markers,
        xTicks = ticks,
        explicitYDomain = YAxisDomain(0.0, peak * 1.15),
        yFormatter = { formatFoodKcal(it) },
        valueFormatter = { formatFoodKcal(it) },
        supportsDayJump = false,
        supportsNudge = true,
    )
}

internal fun foodHistoryDays(values: List<Pair<String, Double>>): List<Pair<String, Double>> =
    values.groupBy({ it.first }, { it.second }).map { (day, kcal) -> day to kcal.sum() }.sortedBy { it.first }

internal fun foodHistorySeries(
    values: List<Pair<String, Double>>,
    todayKey: String,
    zone: ZoneId,
    metricKey: String,
    style: ChartMarkStyle,
): GooseChartSeries {
    val today = runCatchingCancellable { LocalDate.parse(todayKey) }.getOrNull() ?: LocalDate.now(zone)
    val start = today.minusDays(FOOD_HISTORY_DAYS - 1)
    val points = foodHistoryDays(values).mapIndexed { i, (dayKey, kcal) ->
        val day = runCatchingCancellable { LocalDate.parse(dayKey) }.getOrNull() ?: today
        val offset = ChronoUnit.DAYS.between(start, day).toDouble()
        ChartPoint(xKey = "$dayKey#$i", xFraction = ((offset + 0.5) / FOOD_HISTORY_DAYS).coerceIn(0.0, 1.0), day = day, value = kcal)
    }
    val ticks = listOf(FOOD_HISTORY_DAYS - 1, 60L, 0L).map { back ->
        val d = today.minusDays(back)
        PositionedXTick(((FOOD_HISTORY_DAYS - 1 - back) + 0.5) / FOOD_HISTORY_DAYS, formatShortDayLabel(d))
    }
    return GooseChartSeries(
        datasetKey = DatasetKey("food", metricKey, todayKey, zone.id, values.size.toLong() * 7919L + values.sumOf { it.second }.roundToInt()),
        kicker = "EVERY TIME",
        title = "kcal",
        unit = "kcal",
        markStyle = style,
        colorRole = GooseChartColorRole.STRAIN,
        points = points,
        xTicks = ticks,
        explicitYDomain = YAxisDomain(0.0, (points.mapNotNull { it.value }.maxOrNull() ?: 100.0).coerceAtLeast(1.0) * 1.2),
        yFormatter = { formatFoodKcal(it) },
        valueFormatter = { formatFoodKcal(it) },
        supportsNudge = true,
    )
}

internal fun foodItemReadout(day: String, servings: Int, kcal: Double, todayKey: String): String =
    "${formatFoodDay(day, todayKey)} · " + (if (servings > 1) "$servings servings · " else "") + "${formatFoodKcal(kcal)} kcal"

internal fun foodItemHistorySeries(occurrences: List<FoodItemOccurrence>, todayKey: String, zone: ZoneId): GooseChartSeries =
    foodHistorySeries(occurrences.sortedBy { it.entry.loggedAt }.map { it.day to (it.entry.totals["energy_kcal"] ?: 0.0) }, todayKey, zone, "item_history", ChartMarkStyle.DOTS)

@Composable
internal fun rememberFoodMajorModel(
    dayKey: String,
    meals: List<CoreFood.Meal>,
    eatenKcal: Double,
    proteinG: Double,
    carbsG: Double,
    fatG: Double,
    targetKcal: Double?,
    targetProteinG: Double?,
    targetCarbsG: Double?,
    targetFatG: Double?,
    burnKcal: Double?,
    planContext: String?,
    untimedKcal: Double?,
    zone: ZoneId,
    trainingBonusKcal: Double? = null,
): FoodDayMajorModel = remember(dayKey, meals, eatenKcal, targetKcal, burnKcal, planContext, untimedKcal, zone, trainingBonusKcal) {
    val steps = foodDaySteps(meals)
    val burnOnly = steps.isEmpty() && (untimedKcal ?: 0.0) <= 0.0
    val context = if (burnOnly) null else burnKcal?.let {
        "${burnedWord(dayKey).replaceFirstChar { c -> c.titlecase(Locale.US) }} ${formatFoodKcal(it)} kcal"
    }
    val dayStart = runCatchingCancellable { LocalDate.parse(dayKey).atStartOfDay(zone).toEpochSecond() }.getOrDefault(0L)
    FoodDayMajorModel(dayKey, steps, eatenKcal, targetKcal, burnKcal, context, planContext.takeIf { !burnOnly }, dayStart, untimedKcal, trainingBonusKcal)
}
