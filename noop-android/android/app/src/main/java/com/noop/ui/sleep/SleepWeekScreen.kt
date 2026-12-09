package com.noop.ui.sleep

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreRead
import com.noop.data.NamedWeekRange
import com.noop.data.SleepWeekRecords
import com.noop.data.sleepWeekRecords
import com.noop.data.wakeDate
import com.noop.ui.AppViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.goose.BaselineResult
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.GooseBaselineMath
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.rememberGooseSnapshotKeyInputs
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.NamedWeekArrows
import com.noop.ui.designsystem.namedWeekSubtitle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
internal fun GooseSleepHistoryScreen(anchor: LocalDate, viewModel: AppViewModel,
    onBack: () -> Unit, onOpenNight: (LocalDate, com.noop.core.CoreRead.Night?) -> Unit,
) {
    val context = LocalContext.current
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val today = LocalDate.now(ZoneId.of(inputs.zoneId))
    var epoch by rememberSaveable(anchor) { mutableStateOf(anchor.toEpochDay()) }
    val selected = LocalDate.ofEpochDay(epoch)
    val range = NamedWeekRange.containing(selected, ZoneId.of(inputs.zoneId))
    val records = remember(range, today, inputs.coreRevision, inputs.localEpoch, inputs.readerScope) {
        sleepWeekRecords(context, range, today) { from, to ->
            GooseMetricSeriesLoader.loadSleepNeedMap(viewModel, from, to)
        }
    }
    val data = key(records) { records.collectAsStateWithLifecycle(initialValue = null).value }
    SleepHistoryContent(range, selected, today, data, inputs.coreRevision,
        onSelect = { epoch = it.toEpochDay() }, onBack = onBack, onOpenNight = onOpenNight)
}

internal fun sleepWeekSeries(records: SleepWeekRecords, range: NamedWeekRange, performance: Boolean, revision: Long,
    dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
): GooseChartSeries {
    val series = if (performance) records.performance else records.duration
    val byDay = series.associate { LocalDate.parse(it.day) to it.value }
    val points = (0L..6L).map { index ->
        val date = range.monday.plusDays(index)
        ChartPoint(date.toString(), (index + 0.5) / 7, day = date, value = byDay[date],
            secondaryValue = if (performance) null else records.needMinutes[date.toString()])
    }
    val format: (Double?) -> String = if (performance) GooseLogic::formatPercent else GooseLogic::formatDurationMinutes
    // The usual band is the one the metric pages draw: the 30 days before the last measured day.
    val anchor = points.lastOrNull { it.isMeasured }?.day
    val band = anchor?.let {
        (GooseBaselineMath.rollingPriorBands(byDay.toList(), listOf(it), windowDays = 30, minN = 7).single() as? BaselineResult.Available)
    }?.let { ChartBand(it.low, it.high, "Usual · ${it.priorWindowLabel}", isPersonalRange = true) }
    val stats = sleepWeekStats(points)
    val (ceiling, ticks) = if (performance) 100.0 to listOf(0.0, 50.0, 100.0) else
        GooseTelemetryMath.computeSleepChartCeilingMinutes(maxOf(stats?.max ?: 0.0, band?.high ?: 0.0),
            points.mapNotNull { it.secondaryValue }.maxOrNull() ?: 0.0)

    return GooseChartSeries(
        datasetKey = DatasetKey("sleep", if (performance) "rest" else "sleepMinutes", range.monday.toString(), range.zone.id, revision),
        kicker = if (performance) "Sleep performance" else GooseGlossary.SLEEP_ASLEEP,
        title = "${dates.weekdayDayMonth(range.monday)} – ${dates.weekdayDayMonth(range.monday.plusDays(6))}",
        colorRole = GooseChartColorRole.SLEEP, markStyle = ChartMarkStyle.BAR, unit = if (performance) "%" else "min",
        points = points, baselineBand = band,
        secondaryLabel = GooseGlossary.SLEEP_NEED, secondaryUnit = "min",
        targetLineValue = if (performance) null else points.filter { it.isMeasured }.map { it.secondaryValue }.distinct().singleOrNull(),
        targetLineLabel = GooseGlossary.SLEEP_NEED,
        xTicks = points.map { PositionedXTick(it.xFraction, it.day!!.dayOfWeek.getDisplayName(TextStyle.NARROW, dates.locale)) },
        explicitYDomain = YAxisDomain(0.0, ceiling), explicitYTicks = ticks.sorted(),
        yFormatter = { if (performance) format(it) else if (it == 0.0) "0m" else "${(it / 60).toInt()}h" },
        valueFormatter = { format(it) }, restSummaryValue = format(stats?.avg),
        restLegendText = "${stats?.count ?: 0} of 7 days",
        supportsNudge = true,
    )
}

/** The week's low, average, high and day count over the days that have a figure. */
internal data class SleepWeekStats(val min: Double, val avg: Double, val max: Double, val count: Int)

internal fun sleepWeekStats(points: List<ChartPoint>): SleepWeekStats? {
    val values = points.filter { it.isMeasured }.mapNotNull { it.value }
    return if (values.isEmpty()) null else SleepWeekStats(values.min(), values.average(), values.max(), values.size)
}

/**
 * The sleep week: the average as the major with the seven days under it (time asleep against the need, or
 * performance), the week's low, high and day count, then the recorded nights, each opening its night.
 */
@Composable
internal fun SleepHistoryContent(range: NamedWeekRange, selected: LocalDate, today: LocalDate,
    records: SleepWeekRecords?, revision: Long, onSelect: (LocalDate) -> Unit, onBack: () -> Unit,
    onOpenNight: (LocalDate, CoreRead.Night?) -> Unit,
) {
    val dates = rememberGooseDateFormats()
    var performance by rememberSaveable { mutableStateOf(false) }
    val series = remember(records, range, performance, revision, dates) { records?.let { sleepWeekSeries(it, range, performance, revision, dates) } }
    val stats = series?.let { sleepWeekStats(it.points) }
    val format = series?.valueFormatter ?: { "—" }
    GoosePageShell(
        title = "Sleep week",
        subtitle = namedWeekSubtitle(range),
        onBack = onBack,
        trailing = { NamedWeekArrows(selected, range, today, onSelect) },
        major = {
            GooseMajorInstrument(
                kicker = if (performance) "Average performance" else "Average asleep",
                value = series?.restSummaryValue ?: "—",
                comparison = series?.baselineBand?.let { "usual ${format(it.low)}–${format(it.high)}" },
                contextLine = when {
                    records == null -> "Reading nights…"
                    else -> series?.targetLineValue?.let { "${GooseGlossary.SLEEP_NEED} ${format(it)}" }
                },
                tabs = { GooseUnderlineTabs(listOf(false to "Asleep", true to "Performance"), performance, { performance = it }) },
                plot = { plotModifier ->
                    if (series == null || records == null) Spacer(plotModifier)
                    else GooseScrubbableChart(series = series, modifier = plotModifier, showRangeStrip = false, onJumpToDay = { day ->
                        val members = records.nights.filter { it.wakeDate(range.zone) == day }
                        if (members.size > 1) onSelect(day) else onOpenNight(day, members.singleOrNull())
                    })
                },
            )
        },
    ) {
        if (records == null || series == null) return@GoosePageShell
        item(key = "week_stats") {
            GooseStatStrip(listOf(
                GooseStatCell("Low", stats?.min?.let(format) ?: "—"),
                GooseStatCell("High", stats?.max?.let(format) ?: "—"),
                GooseStatCell("Days", "${stats?.count ?: 0} of 7"),
            ))
        }
        item(key = "week_nights") {
            GooseSection(title = "Nights", trailingDoor = "${records.nights.size} recorded") {
                val members = records.nights.sortedWith(compareByDescending<CoreRead.Night> {
                    it.wakeDate(range.zone) == selected
                }.thenByDescending { it.endTs })
                if (members.isEmpty()) Text("No recorded nights this week", Modifier.padding(vertical = GooseSpacing.S16), style = GooseType.Body)
                val nightCounts = remember(records, range.zone) { records.nights.groupingBy { it.wakeDate(range.zone) }.eachCount() }
                for (night in WeekEntryPage(members, selected.toEpochDay(), "Nights")) {
                    val date = night.wakeDate(range.zone)
                    val dailyValue = series.points.firstOrNull { it.day == date }?.value
                    val time = dates.timeRange(Instant.ofEpochSecond(night.startTs), Instant.ofEpochSecond(night.endTs), range.zone) +
                        if (night.stages.isEmpty()) " · Totals only" else ""
                    GooseRecordRow(title = dates.weekdayDayMonth(date), subtitle = time,
                        trailingText = dailyValue?.takeIf { nightCounts[date] == 1 }?.let(series.valueFormatter),
                        onClick = { onOpenNight(date, night) })
                }
            }
        }
    }
}

/** The Sleep week page's average asleep for the week holding [date], from that week's SleepMinutes [series]: the row that opens the page prints this same figure. */
internal fun sleepWeekAverageMinutes(series: List<CoreRead.Point>, date: LocalDate, zone: ZoneId): Double? =
    sleepWeekStats(sleepWeekSeries(SleepWeekRecords(emptyList(), series, emptyList(), emptyMap()), NamedWeekRange.containing(date, zone), false, 0L).points)?.avg
