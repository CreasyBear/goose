package com.noop.ui.trends

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import com.noop.analytics.SkinTempDisplay
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.GooseSeriesStats
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.MetricHistoryAdapter
import com.noop.corebridge.MetricHistoryQuery
import com.noop.corebridge.MetricReading
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.ChartDoseMarkTarget
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.MetricPageIntent
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.presenter.rememberGooseSnapshotKeyInputs
import com.noop.ui.recovery.VitalBandsBridge
import com.noop.ui.today.GooseSampleSandbox
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.withContext

internal const val METRIC_HISTORY_MAJOR_TAG = "metric_history_major"

/** Route arguments stay compatible with saved stacks. A bare list passed as
 * initialHistory has no source, unit or revision, so it cannot prime this page. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun GooseMetricDrilldownScreen(
    initialMetric: GooseMetricKey,
    initialRange: GooseChartRange,
    anchorDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    initialShowShadow: Boolean = false,
    initialShowStackedStages: Boolean = false,
    onStateChanged: (
        metric: GooseMetricKey,
        range: GooseChartRange,
        anchor: LocalDate,
        showShadow: Boolean,
        showStackedStages: Boolean,
    ) -> Unit = { _, _, _, _, _ -> },
    onOpenTrendsOverlay: (compoundId: String?) -> Unit = {},
    onOpenDoseMark: (ChartDoseMarkTarget) -> Unit = {},
    initialHistory: List<Pair<LocalDate, Double>>? = null,
    onSelectDay: (LocalDate) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberGooseSnapshotKeyInputs(viewModel)
    val clock = GooseSessionClocks.current().capture()
    val today = clock.logicalDay
    val metric = initialMetric
    var epochDay by rememberSaveable(metric, anchorDate) { mutableLongStateOf(anchorDate.toEpochDay()) }
    val anchor = LocalDate.ofEpochDay(epochDay)
    var range by rememberSaveable(metric, initialRange) {
        mutableStateOf(initialRange.takeIf { metric.supportsRange(it) } ?: GooseChartRange.D30)
    }
    var attempt by remember { mutableIntStateOf(0) }
    val sampleProcess = (context.applicationContext as? com.noop.NoopApplication)?.isSampleProcess == true
    val personal = !sampleProcess && NoopPrefs.stressPersonalBaseline(context)
    val system = GooseMetricSeriesLoader.unitSystemFor(context, metric)
    val temp = UnitPrefs.temperature(context)
    val loading = MetricHistoryRead(
        metric.id, metric.shortLabel, metric.displayUnit(system, temp), GooseFormatter.shortDate(anchor, today),
        anchor, anchor < today, range.days.toInt(),
        (listOf(7, 14, 30, 90) + range.days.toInt()).distinct().sorted().filter { it <= metric.maxRangeDays }, MetricHistoryRead.State.Loading,
    )
    // Reset first on any reader change. produceState alone retains the old
    // projection while the next effect is waiting for its IO dispatcher.
    var read by remember(scope, loading, clock.zone, personal, system, temp, attempt) { mutableStateOf(loading) }
    LaunchedEffect(scope, loading, clock.zone, personal, system, temp, attempt) {
        read = runCatchingCancellable {
            withContext(ioDispatcher + clock.element()) {
                loadMetricPage(context, viewModel, metric, range, loading,
                    clock.zone, today, scope.sampleSessionToken != "live", sampleProcess, personal, system, temp)
            }
        }.getOrElse { loading.copy(state = MetricHistoryRead.State.Failed) }
    }
    LaunchedEffect(metric, range, anchor) {
        onStateChanged(metric, range, anchor, initialShowShadow, initialShowStackedStages)
    }
    MetricPage(read) { intent ->
        when (intent) {
            MetricPageIntent.Back -> onBack()
            MetricPageIntent.Retry -> attempt++
            is MetricPageIntent.Range -> range = GooseChartRange.entries.first { it.days == intent.days.toLong() }
            is MetricPageIntent.Step -> {
                // Only the arrows choose a shared day. Mounting, restoring and changing range also emit onStateChanged.
                val day = anchor.plusDays(intent.offset).coerceAtMost(today)
                epochDay = day.toEpochDay()
                onSelectDay(day)
            }
            is MetricPageIntent.Day -> onJumpToDay(intent.day)
            is MetricPageIntent.Related -> onOpenMetric(GooseMetricKey.fromId(intent.metric), range)
        }
    }
}

private suspend fun loadMetricPage(
    context: Context, viewModel: AppViewModel, metric: GooseMetricKey, range: GooseChartRange,
    page: MetricHistoryRead, zone: ZoneId, today: LocalDate, ephemeral: Boolean, sampleProcess: Boolean,
    personal: Boolean, system: UnitSystem, temp: TemperatureUnit,
): MetricHistoryRead {
    check(GooseSampleSandbox.isSampleActive(context) == ephemeral)
    val sample = ephemeral || sampleProcess
    val unit = when (metric) {
        GooseMetricKey.Stress -> "/3"
        GooseMetricKey.Strain, GooseMetricKey.PeakStrain -> "/21"
        GooseMetricKey.Midsleep -> "min"
        else -> metric.unit
    }
    val query = MetricHistoryQuery(metric.id, unit,
        if (sample) "sample" else viewModel.activeStrapId.ifBlank { "core" }, page.through, zone, page.days)
    val from = minOf(query.start, query.through.minusDays(7))
    val daily = readDailySeries(context, viewModel, metric, range, from, query.through, zone, personal)
    val points = daily.points.map {
        MetricReading(LocalDate.parse(it.day), it.value, it.stepSource ?: it.source ?: query.source,
            it.isOpen, it.alsoFrom, it.device, it.isBeingWorkedOut)
    }
    val finished = points.filterNot { it.open }.map { it.day to it.value }
    val recovery = if (metric == GooseMetricKey.Charge) emptyMap() else runCatchingCancellable {
        readDailySeries(context, viewModel, GooseMetricKey.Charge, range, query.start, query.through,
            zone, personal).points.associate { LocalDate.parse(it.day) to it.value }
    }.getOrDefault(emptyMap())
    val doses = if (ephemeral) {
        val fixture = GooseSampleSandbox.fixtureFor(context, today, zone)
        val events = fixture.biohackStore.dosesForWindow(LogicalDay.start(query.start, zone), LogicalDay.window(query.through, zone).last)
        TrendsAndPhysiologyStore.groupDosesByLogicalDay(events, zone).keys
    } else TrendsAndPhysiologyStore.readDosesByLogicalWindow(context, query.start, query.through, zone).keys
    val week = if (ephemeral) null else GooseBaselines.weekMean(metric, finished, query.through, zone)
    val history = MetricHistoryAdapter.metricHistory(query, points, recovery, doses, week?.mean)
    val mean = if (ephemeral) null else GooseBaselines.mean(metric.catalogKey ?: metric.wireKey, finished, query.start, query.through)
    val band = if (ephemeral) null else VitalBandsBridge.evaluateSeriesViaCore(metric, finished, listOf(query.through), temp).latestPersonalBand
    check(GooseSampleSandbox.isSampleActive(context) == ephemeral)
    fun format(value: Double) = metric.formatValue(value, system = system, temp = temp)
    fun source(point: MetricReading): String = when {
        sample -> "Sample data"
        point.source == "stress.day" -> "Daytime stress from waking heart rate"
        metric == GooseMetricKey.Steps -> point.source
        point.source == "HEALTH CONNECT" || point.source == "health-connect" -> "Health Connect"
        point.source == "apple-health" -> "Apple Health"
        point.source == "IMPORTED" || point.source == "my-whoop" -> "Imported from WHOOP"
        point.source == "strap" -> "From your strap"
        else -> GooseSourceLabel.scoreSource(point.source, point.alsoFrom, point.device, point.beingWorkedOut)
            ?: metric.title
    }
    val slots = history.slots.map { slot ->
        val p = slot.reading
        val number = p?.let {
            if (metric == GooseMetricKey.Midsleep) format(it.value)
            else String.format(Locale.US, "%.${metric.decimals}f", metric.displayMagnitude(it.value, system, temp))
        }
        val note = buildList {
            if (p != null) {
                if (p.open) add(metric.openWord)
                add(source(p))
                slot.recovery?.let { add("Recovery " + GooseMetricKey.Charge.formatValue(it)) }
            }
        }.joinToString(" · ")
        MetricHistoryRead.Slot(slot.day, GooseFormatter.shortDate(slot.day, today), p?.value, number,
            p?.let { format(it.value) }, note, slot.dose)
    }
    val measured = history.slots.mapNotNull { it.reading }
    val values = measured.map { it.value }.sorted()
    val last = history.slots.last()
    return page.copy(
        state = if (measured.isEmpty()) MetricHistoryRead.State.Missing else MetricHistoryRead.State.Ready,
        unit = when (metric) {
            GooseMetricKey.Strain, GooseMetricKey.PeakStrain -> unit
            GooseMetricKey.SkinTemp -> measured.lastOrNull()?.let {
                SkinTempDisplay.unitSymbol(SkinTempDisplay.kind(it.value), temp == TemperatureUnit.FAHRENHEIT)
            } ?: page.unit
            else -> page.unit
        },
        slots = slots, source = measured.map(::source).distinct().joinToString(" · ") +
            (if (metric == GooseMetricKey.Hrv) " · RMSSD only. SDNN is excluded." else ""),
        mean = mean?.mean?.let(::format), delta = metric.formatDelta(history.changeFromWeek, system, temp),
        band = band, bandText = band?.let { format(it.first) + " to " + format(it.second) },
        highest = history.highest, lowest = history.lowest,
        median = GooseSeriesStats.quantile(values, 0.5)?.let(::format),
        percentile = last.reading?.let { GooseSeriesStats.percentileRank(values, it.value) }?.let { formatOrdinal(it) },
        recovery = last.recovery?.let { GooseMetricKey.Charge.formatValue(it) },
    )
}
