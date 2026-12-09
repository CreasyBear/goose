package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.noop.biohack.DoseEvent
import com.noop.core.DayKey
import com.noop.data.NamedWeekRange
import com.noop.data.WorkoutRow
import com.noop.ui.GooseLogic
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartOverlaySeries
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.ChartScrubState
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.GooseActivityRow
import com.noop.ui.goose.GooseHairlineRow
import com.noop.ui.goose.GooseInstrumentPanel
import com.noop.ui.goose.GooseScrubbableChart as SpineScrubbableChart
import com.noop.ui.goose.GooseSubpageHeader
import com.noop.ui.goose.GooseType as SpineType
import com.noop.ui.goose.GooseUnderlineTabs as SpineUnderlineTabs
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.PreparedPointListChart
import com.noop.ui.goose.ScrubMode
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.goose.rememberGooseDateFormats
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class WeekLevel(
    val compoundId: String,
    val name: String,
    val points: List<Offset>,
    val peaks: Map<LocalDate, String>,
)

private val shortDate = DateTimeFormatter.ofPattern("MMM d", Locale.US)
internal val weekDayLabel: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val dayInitial = DateTimeFormatter.ofPattern("EEE")
private val dayTick = DateTimeFormatter.ofPattern("EEE d")

@Composable
internal fun NamedWeekHeader(
    title: String, selected: LocalDate, range: NamedWeekRange, today: LocalDate,
    onSelect: (LocalDate) -> Unit, onBack: () -> Unit,
) {
    GooseSubpageHeader(title = title, subtitle = namedWeekSubtitle(range), onBack = onBack,
        trailing = { NamedWeekArrows(selected, range, today, onSelect) })
}

internal fun namedWeekSubtitle(range: NamedWeekRange): String {
    val sunday = range.monday.plusDays(6)
    return "${range.monday.format(shortDate)} – ${sunday.format(shortDate)} ${sunday.year}"
}

@Composable
internal fun NamedWeekArrows(selected: LocalDate, range: NamedWeekRange, today: LocalDate, onSelect: (LocalDate) -> Unit) {
    val sunday = range.monday.plusDays(6)
    IconButton(onClick = { onSelect(selected.minusWeeks(1)) }) {
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Previous week", tint = GooseTheme.tokens.contentPrimary)
    }
    val canAdvance = sunday < today
    IconButton(enabled = canAdvance, onClick = { onSelect(minOf(today, selected.plusWeeks(1))) }) {
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Next week",
            tint = if (canAdvance) GooseTheme.tokens.contentPrimary else GooseTheme.tokens.contentTertiary)
    }
}

@Composable
internal fun NamedWeekPanel(
    week: NamedWeek?, selected: LocalDate, today: LocalDate, substances: Boolean,
    onSelect: (LocalDate) -> Unit, onRetry: () -> Unit, history: Boolean, onHistory: (Boolean) -> Unit,
    target: ClosedFloatingPointRange<Double>? = null, levels: List<WeekLevel> = emptyList(),
    onOpenWorkout: ((WorkoutRow) -> Unit)? = null, onOpenDose: ((String) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    SpineUnderlineTabs(listOf(false to "Week", true to "8 weeks"), history, onHistory, tokens.surfaceInstrument)
    if (week == null) {
        Text("Loading week…", Modifier.padding(16.dp), style = GooseType.Caption)
        return
    }
    if (history) {
        GooseInstrumentPanel(title = if (substances) "ENTRIES AND NIGHT RHR" else "AVERAGE DAY STRAIN") {
            for (item in week.history.asReversed()) {
                val value = if (substances) {
                    if (week.dosesReadable) "${weekCount(item.doses, "entry", "entries")} · ${weekCount(item.loggedDays, "day")}" else "Entries unavailable"
                } else "${GooseLogic.formatStrain(item.averageStrain)} · ${item.measuredDays}/7 days"
                GooseHairlineRow(title = "${item.monday.format(shortDate)} – ${item.monday.plusDays(6).format(shortDate)}",
                    trailingText = value,
                    subtitle = if (substances) rhrSummary(item) else null,
                    onClick = {
                        onHistory(false)
                        onSelect(minOf(today, item.monday.plusDays((selected.dayOfWeek.value - 1).toLong())))
                    })
            }
        }
        return
    }

    val summary = week.history.last()
    val subtitle = if (substances) {
        if (week.dosesReadable) "${weekCount(summary.doses, "entry", "entries")} · ${weekCount(summary.loggedDays, "logged day")}" else "Entries unavailable"
    } else "${GooseLogic.formatStrain(summary.averageStrain)} avg strain · ${summary.measuredDays} of 7 days"
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(subtitle, style = SpineType.EditorialTitle)
        Text(if (substances) rhrSummary(summary) else week.reference?.let {
            "Usual ${GooseLogic.formatStrain(it.start)}–${GooseLogic.formatStrain(it.endInclusive)} · ${week.referenceCount} days in prior 8 weeks"
        } ?: "Usual range · 0 measured days in prior 8 weeks", style = GooseType.Caption)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            if (substances) WeekDayStrip(week, selected, today, levels, onSelect)
            else StrainWeekChart(week, selected, today, target, onSelect)
        }
        val day = week.days[selected.dayOfWeek.value - 1]
        val dayValue = if (substances) day.nightRhr?.let { "night RHR $it bpm" } ?: "no night RHR"
            else "strain ${GooseLogic.formatStrain(day.strain)} / 21"
        Text("${selected.format(weekDayLabel)} · $dayValue", style = GooseType.TabularSmall)
        val marks = buildList {
            if (!substances) add(GooseLogic.formatSessionCount(day.workouts.size))
            if (week.dosesReadable && (substances || week.days.any { it.doses.isNotEmpty() })) add(weekCount(day.doses.size, "dose"))
            if (!substances && target != null) add("target ${GooseLogic.formatStrain(target.start)}–${GooseLogic.formatStrain(target.endInclusive)}")
        }
        if (marks.isNotEmpty()) Text(marks.joinToString(" · "), style = GooseType.Caption)
        if (week.days.any { it.workouts.isNotEmpty() || it.doses.isNotEmpty() }) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!substances && week.days.any { it.workouts.isNotEmpty() }) {
                    Text("Sessions", style = GooseType.Caption, color = tokens.signalStrain)
                }
                if (week.days.any { it.doses.isNotEmpty() }) {
                    Text("Doses", style = GooseType.Caption, color = tokens.contentSecondary)
                }
            }
        }
        // The selected day's own workouts and doses, as the prototype's selected-day block.
        if (!substances && onOpenWorkout != null && onOpenDose != null) {
            StrainWeekEntries(day.workouts, day.doses, remember { ZoneId.systemDefault() }, onOpenWorkout, onOpenDose)
        }
        if (levels.isNotEmpty()) {
            Text("Estimated levels · each curve scaled to its weekly peak", style = GooseType.Caption)
            for (level in WeekEntryPage(levels, selected.toEpochDay(), "Compounds")) {
                val peak = level.peaks[selected] ?: continue
                Text("${level.name} · $peak day peak", style = GooseType.Caption,
                    color = GooseCompoundColors.forCompound(level.compoundId, tokens))
            }
        }
        if (!week.dosesReadable) GooseHairlineRow(title = "Entries unavailable", trailingText = "Retry", onClick = onRetry)
    }
    GooseHairlineDivider()
}

internal fun weekCount(count: Int, singular: String, plural: String = "${singular}s") =
    "$count ${if (count == 1) singular else plural}"

private fun rhrSummary(summary: NamedWeekSummary): String = summary.meanRhr?.let {
    String.format(Locale.getDefault(), "%.1f bpm avg", it) + " · " + weekCount(summary.nights, "night")
} ?: "No measured nights"

internal const val STRAIN_WEEK_CHART_TAG = "strain-week-chart"

/** The strain week as one shared bar series: usual band, and the selected day's target as two rules over its own slot. */
internal fun strainWeekSeries(week: NamedWeek, selected: LocalDate, target: ClosedFloatingPointRange<Double>?): GooseChartSeries {
    val points = week.days.mapIndexed { i, day ->
        ChartPoint(xKey = day.date.format(dayInitial), xFraction = (i + 0.5) / 7.0, day = day.date, value = day.strain)
    }
    val selectedIndex = selected.dayOfWeek.value - 1
    val rules = target?.let { range ->
        listOf(range.start, range.endInclusive).mapIndexed { n, value ->
            ChartOverlaySeries(
                id = "target-$n", label = "TARGET", colorRole = GooseChartColorRole.NEUTRAL,
                points = listOf(0.04, 0.96).map { edge ->
                    ChartPoint(xKey = "target-$n", xFraction = (selectedIndex + edge) / 7.0, value = value)
                },
            )
        }
    }.orEmpty()
    return GooseChartSeries(
        datasetKey = DatasetKey("strain", "week_strain", DayKey.format(week.days.first().date), ZoneId.systemDefault().id, 0L),
        kicker = "STRAIN",
        title = "Day strain",
        unit = "",
        markStyle = ChartMarkStyle.BAR,
        colorRole = GooseChartColorRole.STRAIN,
        points = points,
        overlaySeries = rules,
        baselineBand = week.reference?.let { ChartBand(it.start, it.endInclusive, "USUAL", isPersonalRange = true) },
        xTicks = week.days.mapIndexed { i, day -> PositionedXTick((i + 0.5) / 7.0, day.date.format(dayTick)) },
        explicitYDomain = YAxisDomain(0.0, 21.0),
        explicitYTicks = listOf(0.0, 10.0, 21.0),
        yFormatter = { GooseLogic.formatStrain(it) },
        valueFormatter = { GooseLogic.formatStrain(it) },
        restSummaryValue = GooseLogic.formatStrain(week.history.last().averageStrain),
    )
}

@Composable
private fun StrainWeekChart(
    week: NamedWeek, selected: LocalDate, today: LocalDate,
    target: ClosedFloatingPointRange<Double>?, onSelect: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val series = remember(week, selected, target) { strainWeekSeries(week, selected, target) }
    val holder = rememberGooseScrubState(series.datasetKey)
    val selectedIndex = selected.dayOfWeek.value - 1
    val hasWorkouts = week.days.any { it.workouts.isNotEmpty() }
    val hasDoses = week.days.any { it.doses.isNotEmpty() }
    // The selected day's column is tinted here, not pinned in the scrub state: a seeded pin would take the first Back press.
    Column(Modifier.fillMaxWidth().drawBehind {
        val slot = (size.width - 42.dp.toPx()) / 7f
        drawRect(tokens.surfaceSlab, Offset(selectedIndex * slot, 0f), Size(slot, size.height))
    }) {
        SpineScrubbableChart(
            series = series,
            modifier = Modifier.testTag(STRAIN_WEEK_CHART_TAG),
            plotHeight = 114.dp,
            scrubHolder = holder,
            showHeader = false,
            showRangeStrip = false,
            onActiveIndexChanged = { index ->
                val date = index?.let { week.days.getOrNull(it)?.date }
                when {
                    date == null -> Unit
                    date > today -> holder.dismiss()
                    date != selected -> onSelect(date)
                    else -> Unit
                }
            },
        )
        // Per-day numbers under their bars: the plot is the width minus the chart's 42 dp axis gutter.
        Row(Modifier.fillMaxWidth().padding(end = 42.dp)) {
            week.days.forEachIndexed { i, day ->
                val label = day.date.format(weekDayLabel)
                Column(
                    Modifier.weight(1f).selectable(i == selectedIndex, enabled = day.date <= today, onClick = {
                        PreparedPointListChart(series.points).hitAtCanonicalIndex(i)?.let {
                            holder.state = ChartScrubState(series.datasetKey, ScrubMode.Pinned(it))
                        }
                        onSelect(day.date)
                    }).semantics { contentDescription = label },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(day.strain?.let { GooseLogic.formatStrain(it) } ?: " ", style = GooseType.Caption, color = tokens.signalStrain)
                    if (hasWorkouts || hasDoses) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (hasWorkouts) WeekMark(day.workouts.size, tokens.signalStrain)
                        if (hasWorkouts && hasDoses) Text("·", style = GooseType.Caption, color = tokens.contentTertiary)
                        if (hasDoses) WeekMark(day.doses.size, tokens.contentSecondary)
                    }
                    Spacer(Modifier.fillMaxWidth().height(2.dp).background(
                        if (i == selectedIndex) tokens.contentPrimary else tokens.borderHairline))
                }
            }
        }
    }
}

@Composable
private fun WeekDayStrip(
    week: NamedWeek, selected: LocalDate, today: LocalDate, levels: List<WeekLevel>, onSelect: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val currentSelect by rememberUpdatedState(onSelect)
    val selectedIndex = selected.dayOfWeek.value - 1
    val plotHeight = 100.dp
    val hasDoses = week.days.any { it.doses.isNotEmpty() }
    Column(Modifier.fillMaxWidth().semantics { contentDescription = "Week chart" }
        .pointerInput(week.days.first().date, today) {
            fun selectAt(x: Float) {
                val index = (x * 7 / size.width).toInt().coerceIn(0, 6)
                week.days[index].date.takeIf { it <= today }?.let(currentSelect)
            }
            detectHorizontalDragGestures(onDragStart = { selectAt(it.x) }) { change, _ ->
                selectAt(change.position.x)
            }
        }) {
        Box(Modifier.fillMaxWidth()) {
            Canvas(Modifier.fillMaxWidth().height(plotHeight).align(Alignment.TopCenter)) {
                val cell = size.width / 7
                val floor = size.height - 2.dp.toPx()
                drawRect(tokens.surfaceSlab, Offset(selectedIndex * cell, 0f), Size(cell, size.height))
                drawLine(tokens.borderGridRule, Offset(0f, floor), Offset(size.width, floor))
                val rhr = week.days.mapNotNull { it.nightRhr }
                val lo = (rhr.minOrNull() ?: 0) - 2
                val hi = (rhr.maxOrNull() ?: 0) + 2
                var previous: Offset? = null
                week.days.forEachIndexed { index, day ->
                    val point = day.nightRhr?.let { Offset((index + .5f) * cell, floor * (hi - it) / (hi - lo)) }
                    if (point != null) {
                        previous?.let { drawLine(tokens.contentPrimary, it, point, 1.dp.toPx()) }
                        drawCircle(tokens.contentPrimary, 3.dp.toPx(), point)
                    }
                    previous = point
                }
            }
            if (levels.isNotEmpty()) Canvas(Modifier.fillMaxWidth().padding(top = plotHeight).height(38.dp)) {
                for (level in levels) {
                    val color = GooseCompoundColors.forCompound(level.compoundId, tokens)
                    var last: Offset? = null
                    for (sample in level.points) {
                        val next = Offset(sample.x * size.width, (1f - sample.y) * size.height)
                        last?.let { drawLine(color, it, next, 1.5.dp.toPx()) }
                        last = next
                    }
                }
            }
            Row(Modifier.fillMaxWidth()) {
                week.days.forEachIndexed { i, day ->
                    val label = day.date.format(weekDayLabel)
                    val ink = if (i == selectedIndex) tokens.contentPrimary else tokens.contentSecondary
                    Column(Modifier.weight(1f).selectable(i == selectedIndex, enabled = day.date <= today,
                        onClick = { onSelect(day.date) }).semantics { contentDescription = label },
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(plotHeight + if (levels.isEmpty()) 2.dp else 40.dp))
                        Text(day.nightRhr?.toString() ?: " ", style = GooseType.Caption, color = ink)
                        Text(day.date.format(dayInitial), style = GooseType.Caption, color = ink)
                        Text(day.date.dayOfMonth.toString(), style = GooseType.TabularSmall, color = ink)
                        if (hasDoses) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            WeekMark(day.doses.size, tokens.contentSecondary)
                        }
                        Spacer(Modifier.fillMaxWidth().height(2.dp).background(
                            if (i == selectedIndex) tokens.contentPrimary else tokens.borderHairline))
                    }
                }
            }
        }
    }
}

@Composable
private fun WeekMark(count: Int, color: androidx.compose.ui.graphics.Color) {
    Text(if (count > 0) count.toString() else " ", style = GooseType.Caption, color = color)
}

@Composable
internal fun <T> WeekEntryPage(entries: List<T>, key: Long?, title: String): List<T> {
    val perPage = 4
    if (entries.size <= perPage) return entries
    var requested by rememberSaveable(key) { mutableIntStateOf(0) }
    val last = entries.lastIndex / perPage
    val page = requested.coerceIn(0, last)
    val start = page * perPage
    val end = minOf(start + perPage, entries.size)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("$title · ${start + 1}–$end of ${entries.size}", Modifier.weight(1f), style = GooseType.Caption)
        IconButton(enabled = page > 0, onClick = { requested = page - 1 }) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Previous $title", tint = GooseTheme.tokens.contentPrimary)
        }
        IconButton(enabled = page < last, onClick = { requested = page + 1 }) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Next $title", tint = GooseTheme.tokens.contentPrimary)
        }
    }
    return entries.subList(start, end)
}

@Composable
internal fun StrainWeekEntries(
    workouts: List<WorkoutRow>, doses: List<DoseEvent>, zone: ZoneId,
    onWorkout: (WorkoutRow) -> Unit, onDose: (String) -> Unit,
) {
    workouts.take(2).forEach { workout -> GooseActivityRow(workout = workout, zone = zone, onClick = { onWorkout(workout) }) }
    WeekDoseRows(doses.takeLast(2), zone, onDose)
}

@Composable
internal fun WeekDoseRows(doses: List<DoseEvent>, zone: ZoneId, onDose: (String) -> Unit) {
    val dates = rememberGooseDateFormats()
    val tokens = GooseTheme.tokens
    val ordered = remember(doses) { doses.sortedWith(compareByDescending<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id }) }
    for (dose in WeekEntryPage(ordered, ordered.firstOrNull()?.takenAtEpochSec, "Entries")) {
        GooseHairlineRow(
            title = GooseGlossary.formatDoseTitle(dose),
            subtitle = dates.time(dose.takenAtEpochSec, zone),
            leadingDotColor = GooseCompoundColors.forCompound(dose.compoundId, tokens),
            onClick = { onDose(dose.id) },
        )
        GooseHairlineDivider()
    }
}
