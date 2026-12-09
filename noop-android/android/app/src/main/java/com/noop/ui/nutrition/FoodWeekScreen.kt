package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.noop.core.CoreFood
import com.noop.core.DayKey
import com.noop.data.readFoodWeekDays
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.PointQuality
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.formatDayLabel
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.roundToInt

internal const val FOOD_WEEK_CHART_TAG = "food-week-chart"

internal fun foodWeekMonday(day: LocalDate): LocalDate =
    day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

internal fun foodWeekSubtitle(monday: LocalDate): String =
    "${formatDayLabel(monday, today = monday)} – ${formatDayLabel(monday.plusDays(6), today = monday.plusDays(6))}"

internal data class FoodWeekDay(
    val date: LocalDate,
    val eatenKcal: Double?,
    val proteinG: Double?,
    val burnKcal: Double?,
    val future: Boolean,
    val burnUnread: Boolean = false,
) {
    val key: String get() = DayKey.format(date)
}

internal data class FoodWeekModel(
    val monday: LocalDate,
    val days: List<FoodWeekDay>,
    val targetKcal: Double?,
    val targetProteinG: Double?,
) {
    val logged: List<FoodWeekDay> get() = days.filter { it.eatenKcal != null }
    val burnOnly: Boolean get() = logged.isEmpty()
    val meanEaten: Double? get() = logged.mapNotNull { it.eatenKcal }.takeIf { it.isNotEmpty() }?.average()
    val meanProtein: Double? get() = logged.mapNotNull { it.proteinG }.takeIf { it.isNotEmpty() }?.average()
    val meanBurn: Double? get() = days.mapNotNull { it.burnKcal }.takeIf { it.isNotEmpty() }?.average()
}

internal fun buildFoodWeek(
    monday: LocalDate,
    today: LocalDate,
    foodDays: Map<String, CoreFood.Day?>,
    burnByDay: Map<String, Double>,
    targetKcal: Double?,
    targetProteinG: Double?,
    zone: ZoneId,
): FoodWeekModel {
    val earliestBurn = burnByDay.keys.minOrNull()
    val days = (0L..6L).map { offset ->
        val date = monday.plusDays(offset)
        val key = DayKey.format(date)
        if (date > today) return@map FoodWeekDay(date, null, null, null, future = true)
        val summary = foodDays[key]?.let { extractNutritionDaySummary(it, key, zone) }
        val logged = summary != null && (summary.hasLoggedMeals || (summary.otherKcal ?: 0.0) > 0.0) && summary.totalKcal > 0.0
        FoodWeekDay(
            date = date,
            eatenKcal = summary?.totalKcal?.takeIf { logged },
            proteinG = summary?.proteinG?.takeIf { logged },
            burnKcal = burnByDay[key]?.takeIf { it.isFinite() && it > 0.0 },
            future = false,
            burnUnread = burnByDay[key] == null && earliestBurn != null && key < earliestBurn,
        )
    }
    return FoodWeekModel(monday, days, targetKcal, targetProteinG)
}

internal fun foodWeekReadout(day: FoodWeekDay?, model: FoodWeekModel): String {
    if (day == null) return "Pick a day"
    val parts = mutableListOf(formatDayLabel(day.date, today = day.date))
    if (day.future) return parts.single() + " · still to come"
    day.eatenKcal?.let { parts += "eaten ${formatFoodKcal(it)} kcal" }
    day.proteinG?.let { protein ->
        val gap = model.targetProteinG?.let { target ->
            val diff = (protein - target).roundToInt()
            when {
                diff < 0 -> ", ${-diff} g under target"
                diff > 0 -> ", $diff g over target"
                else -> ", on target"
            }
        }.orEmpty()
        parts += "protein ${protein.roundToInt()} g$gap"
    }
    parts += day.burnKcal?.let { "burned ${formatFoodKcal(it)}" } ?: if (day.burnUnread) "burn not read this far back" else "no burn measured"
    return parts.joinToString(" · ")
}

internal fun foodWeekSeries(model: FoodWeekModel, zone: ZoneId): GooseChartSeries {
    val points = model.days.mapIndexed { i, day ->
        val v = if (day.future) null else if (model.burnOnly) day.burnKcal else day.eatenKcal
        ChartPoint(
            xKey = day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.US),
            xFraction = (i + 0.5) / 7.0,
            day = day.date,
            value = v,
            secondaryValue = if (model.burnOnly) null else day.proteinG,
        )
    }
    val protein = if (model.burnOnly || model.meanProtein == null) emptyList() else points.map { p ->
        p.copy(value = p.secondaryValue, min = p.secondaryValue, max = p.secondaryValue, quality = if (p.secondaryValue != null) PointQuality.SCORED else PointQuality.GAP)
    }
    val peak = listOfNotNull(points.mapNotNull { it.value }.maxOrNull(), model.targetKcal.takeIf { !model.burnOnly }).maxOrNull()
    return GooseChartSeries(
        datasetKey = DatasetKey("food", if (model.burnOnly) "week_burn" else "week_eaten", DayKey.format(model.monday), zone.id, 0L),
        kicker = if (model.burnOnly) "BURNED" else "EATEN",
        title = foodWeekSubtitle(model.monday),
        unit = "kcal",
        markStyle = ChartMarkStyle.BAR,
        colorRole = if (model.burnOnly) GooseChartColorRole.NEUTRAL else GooseChartColorRole.STRAIN,
        points = points,
        secondaryPoints = protein,
        secondaryLabel = "PROTEIN".takeIf { protein.isNotEmpty() },
        secondaryUnit = "g".takeIf { protein.isNotEmpty() },
        targetLineValue = model.targetKcal.takeIf { !model.burnOnly },
        targetLineLabel = model.targetKcal.takeIf { !model.burnOnly }?.let { "TARGET ${formatFoodKcal(it)}" },
        explicitYDomain = peak?.let { YAxisDomain(0.0, it * 1.12) },
        yFormatter = { formatFoodKcal(it) },
        valueFormatter = { formatFoodKcal(it) },
        supportsNudge = true,
    )
}

@Composable
internal fun FoodWeekContent(
    snap: FoodEnergySnapshot,
    monday: LocalDate,
    zone: ZoneId,
    coreRevision: Long,
    onOpenDay: (String) -> Unit,
    loadDays: (suspend (LocalDate) -> Map<String, CoreFood.Day?>)? = null,
) {
    val context = LocalContext.current
    var foodDays by remember(monday) { mutableStateOf<Map<String, CoreFood.Day?>?>(null) }
    LaunchedEffect(monday, coreRevision) {
        foodDays = loadDays?.invoke(monday) ?: readFoodWeekDays(context, monday)
    }
    val today = DayKey.parseOrNull(snap.todayKey) ?: LocalDate.now(zone)
    val burnByDay = remember(snap.energyDetail, snap.energyPlan) {
        buildMap {
            snap.energyPlan?.burnedByDay?.let { putAll(it) }
            snap.energyDetail?.summaries?.forEach { s -> s.total?.let { put(s.day, it) } }
        }
    }
    val model = remember(foodDays, burnByDay, snap.targetKcal, snap.targetProteinG, monday, today) {
        foodDays?.let { buildFoodWeek(monday, today, it, burnByDay, snap.targetKcal, snap.targetProteinG, zone) }
    }
    FoodWeekBody(model, monday, onOpenDay, zone)
}

@Composable
internal fun FoodWeekBody(
    model: FoodWeekModel?,
    monday: LocalDate,
    onOpenDay: (String) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    GoosePageShell(
        showHeader = false,
        listState = rememberLazyListState(),
        major = { FoodWeekMajor(model, monday, onOpenDay, zone) },
    ) {
        if (model != null) {
            item(key = "days", contentType = "minor") {
                GooseSection(
                    title = "Days",
                    trailingDoor = if (model.burnOnly) null else "${model.logged.size} OF ${model.days.count { !it.future }} LOGGED",
                ) {
                    val shown = model.days.filterNot { it.future }.asReversed()
                    shown.forEach { day ->
                        val subtitle = listOfNotNull(
                            day.proteinG?.let { "protein ${it.roundToInt()} g" },
                            day.burnKcal?.let { "burned ${formatFoodKcal(it)}" },
                        ).joinToString(" · ").ifEmpty {
                            when {
                                model.burnOnly && day.burnUnread -> "burn not read this far back"
                                model.burnOnly -> "no burn measured"
                                else -> "nothing logged"
                            }
                        }
                        val value = if (model.burnOnly) day.burnKcal else day.eatenKcal
                        GooseRecordRow(
                            title = formatDayLabel(day.date, today = day.date),
                            subtitle = subtitle,
                            trailingText = value?.let { "${formatFoodKcal(it)} kcal" } ?: "—",
                            onClick = { onOpenDay(day.key) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun FoodWeekMajor(
    model: FoodWeekModel?,
    monday: LocalDate,
    onOpenDay: (String) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val tokens = GooseTheme.tokens
    var activeIdx by remember(monday) { mutableStateOf<Int?>(null) }
    val defaultDay = model?.days?.lastOrNull { !it.future && (it.eatenKcal != null || it.burnKcal != null) }
        ?: model?.days?.lastOrNull { !it.future }
    val selected = activeIdx?.let { model?.days?.getOrNull(it) } ?: defaultDay
    val burnOnly = model?.burnOnly ?: false

    val context = when {
        model == null -> "Reading the week…"
        burnOnly -> model.meanBurn?.let { "${model.days.count { it.burnKcal != null }} days with strap burn" } ?: "No burn measured this week"
        else -> listOfNotNull(
            model.meanProtein?.let { "protein ${it.roundToInt()} g/day" + (model.targetProteinG?.let { t -> " · target ${t.roundToInt()}" } ?: "") },
            model.meanBurn?.let { "burned ${formatFoodKcal(it)}/day" },
        ).joinToString(" · ")
    }
    val source = buildList {
        if (!burnOnly) add("Meals logged")
        if (model?.meanBurn != null) add(if (burnOnly) "Burn from strap heart rate" else "burn from strap")
        if (!burnOnly && model?.targetKcal != null) add("targets from your plan")
    }.joinToString(" · ").ifEmpty { "No strap energy this week" }

    GooseMajorInstrument(
        kicker = if (burnOnly) "BURNED · MON – SUN" else "EATEN · MON – SUN",
        value = (if (burnOnly) model?.meanBurn else model?.meanEaten)?.let(::formatFoodKcal) ?: "—",
        unit = if (burnOnly) "kcal/day burned" else "kcal/day eaten",
        statusRight = if (burnOnly) "measured" else "logged",
        comparison = if (burnOnly) null else model?.targetKcal?.let { "target ${formatFoodKcal(it)}" },
        contextLine = context,
        plot = { plotMod ->
            Box(plotMod) {
                if (model != null) {
                    val series = remember(model, zone) { foodWeekSeries(model, zone) }
                    Column {
                        GooseScrubbableChart(
                            series = series,
                            modifier = Modifier.testTag(FOOD_WEEK_CHART_TAG),
                            plotHeight = GoosePlotHeight.Compact,
                            showReadout = false,
                            showRangeStrip = false,
                            expandToFillParent = true,
                            onActiveIndexChanged = { activeIdx = it },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S4),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (model.burnOnly) {
                                UnifiedHistoryLegendItem(color = tokens.contentSecondary, label = "Burned kcal")
                            } else {
                                UnifiedHistoryLegendItem(color = tokens.signalStrain, label = "Eaten kcal")
                                if (series.secondaryPoints.isNotEmpty()) UnifiedHistoryLegendItem(color = tokens.contentPrimary, label = "Protein g")
                                series.targetLineLabel?.let {
                                    val cleanTarget = it.lowercase(Locale.US).replaceFirstChar { c -> c.titlecase(Locale.US) }
                                    UnifiedHistoryLegendItem(color = tokens.signalStrain.copy(alpha = 0.65f), label = "- - $cleanTarget")
                                }
                            }
                        }
                    }
                }
            }
        },
        readout = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (model == null) "Reading…" else foodWeekReadout(selected, model),
                    modifier = Modifier.weight(1f),
                    style = GooseType.Caption.copy(color = tokens.contentPrimary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (selected != null && !selected.future) {
                    GooseTextDoor("Open day ›", onClick = { onOpenDay(selected.key) })
                }
            }
        },
        source = source,
    )
}
