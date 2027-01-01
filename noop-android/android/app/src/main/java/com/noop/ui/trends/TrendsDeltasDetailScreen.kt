package com.noop.ui.trends

import com.noop.biohack.format.GooseFormatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.SkinTempDisplay
import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalStore
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.SampleDayFixture
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.rememberStoredTemperatureUnit
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val TRENDS_DELTAS_SCREEN_TAG = "trends_deltas_detail_screen"
const val TRENDS_DELTAS_RECENT_DAYS = 30
const val TRENDS_DELTAS_BASELINE_DAYS = 90

/** Honest directional classification of a 30d mean compared to the preceding 90d baseline. */
enum class TrendsDeltaDirection {
    FAVORABLE,
    UNFAVORABLE,
    STEADY,
    BUILDING,
}

/** Filter chip selection on `TrendsDeltasDetailScreen`. */
enum class TrendsDeltasFilter {
    ALL,
    SHIFTED,
    BUILDING,
}

/** One physiological metric's 30-day window compared honestly against its preceding 90-day baseline. */
@Immutable
data class TrendsDeltaMetricItem(
    val metric: GooseMetricKey,
    val label: String,
    val recent30Mean: Double?,
    val baseline90Mean: Double?,
    val delta: Double?,
    val deltaText: String,
    val recentMeanText: String,
    val baselineMeanText: String,
    val validDays30: Int,
    val totalDays30: Int = TRENDS_DELTAS_RECENT_DAYS,
    val validDays90: Int,
    val totalDays90: Int = TRENDS_DELTAS_BASELINE_DAYS,
    val gapDays30: Int,
    /** The fewest days the core takes a mean of. */
    val needed: Int,
    val leftOut30: Int = 0,
    val leftOut90: Int = 0,
    val dailySeries30: List<Pair<LocalDate, Double?>>,
    val direction: TrendsDeltaDirection,
    val signal: Signal,
) {
    val isReady: Boolean get() = delta != null
    val coverageBadge: String
        get() = listOfNotNull(
            "$validDays30/${totalDays30}d · $validDays90/${totalDays90}d",
            GooseFormatter.restOrSickLeftOut(leftOut30 + leftOut90),
        ).joinToString(" · ")
    val statusLabel: String
        get() = when (direction) {
            TrendsDeltaDirection.FAVORABLE -> "Improved"
            TrendsDeltaDirection.UNFAVORABLE -> "Shifted"
            TrendsDeltaDirection.STEADY -> "Steady"
            TrendsDeltaDirection.BUILDING -> "Building"
        }
}

/** Snapshot of all canonical physiological deltas (30d vs preceding 90d baseline) for [anchorDate]. */
@Immutable
data class TrendsDeltasSummary(
    val anchorDate: LocalDate,
    val cards: List<TrendsDeltaMetricItem>,
    val system: UnitSystem = UnitSystem.METRIC,
    val temp: TemperatureUnit = TemperatureUnit.CELSIUS,
) {
    val needed: Int get() = cards.firstOrNull()?.needed ?: 0
    val readyCount: Int get() = cards.count { it.isReady }
    val shiftedCount: Int get() = cards.count { it.isReady && it.direction != TrendsDeltaDirection.STEADY }
    val buildingCount: Int get() = cards.count { !it.isReady }
    val totalGapDays30: Int
        get() {
            val recent = cards.firstOrNull()?.dailySeries30 ?: return 0
            if (cards.none { it.validDays30 > 0 }) return recent.size
            return recent.indices.count { idx ->
                cards.none { card -> card.dailySeries30.getOrNull(idx)?.second?.isFinite() == true }
            }
        }
}

private val DELTAS_METRICS: List<GooseMetricKey> = listOf(
    GooseMetricKey.Hrv,
    GooseMetricKey.RestingHr,
    GooseMetricKey.SleepMinutes,
    GooseMetricKey.Charge,
    GooseMetricKey.SpO2,
    GooseMetricKey.RespRate,
    GooseMetricKey.SkinTemp,
)

private fun metricSignalFor(metric: GooseMetricKey): Signal = when (metric) {
    GooseMetricKey.Hrv, GooseMetricKey.Charge -> Signal.Recovery
    GooseMetricKey.SleepMinutes -> Signal.Sleep
    GooseMetricKey.RestingHr, GooseMetricKey.RespRate -> Signal.Strain
    GooseMetricKey.SpO2 -> Signal.Oxygen
    GooseMetricKey.SkinTemp -> Signal.Warning
    else -> Signal.Neutral
}

private fun directionFor(metric: GooseMetricKey, delta: Double?, ready: Boolean): TrendsDeltaDirection {
    if (!ready || delta == null || !delta.isFinite()) return TrendsDeltaDirection.BUILDING
    val deadband = when (metric) {
        GooseMetricKey.SkinTemp -> 0.15
        GooseMetricKey.RespRate -> 0.3
        GooseMetricKey.SleepMinutes -> 10.0
        GooseMetricKey.SpO2 -> 0.5
        GooseMetricKey.RestingHr -> 1.0
        GooseMetricKey.Hrv -> 2.0
        GooseMetricKey.Charge -> 2.0
        else -> 0.5
    }
    if (abs(delta) < deadband) return TrendsDeltaDirection.STEADY
    val better = if (metric.lowerIsBetter) delta < 0.0 else delta > 0.0
    return if (better) TrendsDeltaDirection.FAVORABLE else TrendsDeltaDirection.UNFAVORABLE
}

private fun cardSignalFor(metric: GooseMetricKey, direction: TrendsDeltaDirection): Signal = when (direction) {
    TrendsDeltaDirection.FAVORABLE -> Signal.Recovery
    TrendsDeltaDirection.UNFAVORABLE -> Signal.Warning
    TrendsDeltaDirection.STEADY -> metricSignalFor(metric)
    TrendsDeltaDirection.BUILDING -> Signal.Neutral
}

private fun filterLabel(filter: TrendsDeltasFilter): String = when (filter) {
    TrendsDeltasFilter.ALL -> "All"
    TrendsDeltasFilter.SHIFTED -> "Shifted"
    TrendsDeltasFilter.BUILDING -> "Building"
}

/**
 * The page's cards from the core's answer [changes]: every mean, change and count of days is the core's. [historyByMetric]
 * is the page's own read, and only draws the 30 points of each plot.
 */
fun trendsDeltasSummary(
    changes: CoreRead.MonthChanges,
    historyByMetric: Map<GooseMetricKey, List<Pair<LocalDate, Double>>>,
    anchorDate: LocalDate,
    system: UnitSystem = UnitSystem.METRIC,
    temp: TemperatureUnit = TemperatureUnit.CELSIUS,
): TrendsDeltasSummary {
    val recentStart = anchorDate.minusDays((TRENDS_DELTAS_RECENT_DAYS - 1).toLong())
    val cards = DELTAS_METRICS.mapNotNull { metric ->
        val change = metric.coreReadMetric?.let { changes.metrics[it.key] } ?: return@mapNotNull null
        val raw = historyByMetric[metric].orEmpty()
            .filter { it.second.isFinite() && !it.first.isAfter(anchorDate) && !it.first.isBefore(recentStart) }
            .sortedBy { it.first }
        val drawn = if (metric == GooseMetricKey.SkinTemp && raw.isNotEmpty()) {
            val dominant = SkinTempDisplay.dominantKind(raw.map { it.second })
            raw.filter { SkinTempDisplay.kind(it.second) == dominant }
        } else {
            raw
        }
        val byDay = drawn.associate { it.first to it.second }
        val dailySeries30 = (0L until TRENDS_DELTAS_RECENT_DAYS.toLong()).map { offset ->
            val day = recentStart.plusDays(offset)
            day to byDay[day]
        }
        val delta = change.change
        val direction = directionFor(metric, delta, delta != null)
        TrendsDeltaMetricItem(
            metric = metric,
            label = metric.title,
            recent30Mean = change.recent.mean,
            baseline90Mean = change.earlier.mean,
            delta = delta,
            deltaText = delta?.let { metric.formatDelta(it, system = system, temp = temp) } ?: "—",
            recentMeanText = change.recent.mean?.let { metric.formatValue(it, system = system, temp = temp) } ?: "—",
            baselineMeanText = change.earlier.mean?.let { metric.formatValue(it, system = system, temp = temp) } ?: "—",
            validDays30 = change.recent.days,
            validDays90 = change.earlier.days,
            gapDays30 = TRENDS_DELTAS_RECENT_DAYS - change.recent.days,
            needed = changes.needed,
            leftOut30 = change.recent.leftOut,
            leftOut90 = change.earlier.leftOut,
            dailySeries30 = dailySeries30,
            direction = direction,
            signal = cardSignalFor(metric, direction),
        )
    }
    return TrendsDeltasSummary(anchorDate = anchorDate, cards = cards, system = system, temp = temp)
}

private fun deltaPlotSpec(card: TrendsDeltaMetricItem, zone: ZoneId): PlotSpec {
    val firstDay = card.dailySeries30.firstOrNull()?.first ?: LocalDate.now(zone)
    val lastDay = card.dailySeries30.lastOrNull()?.first ?: firstDay
    val domainStart = firstDay.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    val domainEnd = lastDay.atTime(12, 0).atZone(zone).toInstant().toEpochMilli().coerceAtLeast(domainStart + 1L)

    val seriesSamples = card.dailySeries30.map { (day, value) ->
        val ms = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        PlotSpec.Sample(ms, value, source = "30d", unit = card.metric.unit)
    }
    val lanes = buildList {
        card.baseline90Mean?.let { base ->
            add(
                PlotSpec.Lane(
                    id = "baseline_90d_${card.metric.wireKey}",
                    signal = Signal.Neutral,
                    samples = listOf(
                        PlotSpec.Sample(domainStart, base, source = "90d baseline", unit = card.metric.unit),
                        PlotSpec.Sample(domainEnd, base, source = "90d baseline", unit = card.metric.unit),
                    ),
                    dashed = true,
                ),
            )
        }
        add(
            PlotSpec.Lane(
                id = "series_30d_${card.metric.wireKey}",
                signal = if (card.isReady) card.signal else Signal.Neutral,
                samples = seriesSamples,
                endpoint = true,
            ),
        )
    }
    val allVals = seriesSamples.mapNotNull { it.value } + listOfNotNull(card.baseline90Mean)
    val rawMin = allVals.minOrNull() ?: 0.0
    val rawMax = allVals.maxOrNull() ?: 1.0
    val pad = ((rawMax - rawMin) * 0.14).coerceAtLeast(card.metric.minPadding * 0.5)
    return PlotSpec(
        id = "trends_delta_${card.metric.wireKey}",
        mode = PlotSpec.Mode.Line,
        domain = domainStart..domainEnd,
        lanes = lanes,
        spoken = "${card.label} 30-day trend against 90-day baseline",
        values = (rawMin - pad)..maxOf(rawMin - pad + 1.0, rawMax + pad),
        height = 112.dp,
        scrubEnabled = false,
        axisLabels = true,
        axisFormat = PlotSpec.AxisFormat.CalendarDays,
    )
}

/** The ephemeral harness has no admitted store. Its 90 fixture days can cover only
 * 60 days of the earlier quarter. Report the measured counts without filling gaps.
 * The seeded SampleActivity uses the same CoreRead estimators as the live app.
 */
internal fun trendsChanges(
    anchor: LocalDate,
    days: Int,
    sandbox: SampleDayFixture?,
    readStore: () -> Map<String, CoreRead.MonthChange>?,
): Map<String, CoreRead.MonthChange>? {
    require(days == 7 || days == 30)
    if (sandbox == null) return readStore()
    val priorDays = if (days == 7) 30 else 90
    val start = anchor.minusDays(days - 1L)
    val first = start.minusDays(priorDays.toLong())
    return changeMetrics(days).associate { metric ->
        val points = GooseMetricSeriesLoader.sampleMetricPoints(sandbox, metric, first, anchor)
            .filterNot { it.isOpen }.associate { LocalDate.parse(it.day) to it.value }
        // Only the fixture needs a local equivalent of MeanStretch.week / month / quarter.
        fun side(from: LocalDate, until: LocalDate, needed: Int): CoreRead.MonthSide {
            val measured = points.filterKeys { it >= from && it < until }.values
            return CoreRead.MonthSide(measured.takeIf { it.size >= needed }?.average(), measured.size, 0, needed)
        }
        val recent = side(start, anchor.plusDays(1), if (days == 7) 4 else 14)
        val prior = side(first, start, 14)
        val delta = recent.mean?.let { now -> prior.mean?.let { before -> now - before } }
        requireNotNull(metric.coreReadMetric).key to CoreRead.MonthChange(recent, prior, delta)
    }
}

private fun changeMetrics(days: Int) = DELTAS_METRICS.filter {
    days == 30 || it != GooseMetricKey.SkinTemp && it != GooseMetricKey.RespRate
}

/**
 * Live container for `TrendsDeltasDetailScreen` (`deltas-detail`): loads 120 trailing days
 * of physiological history (30d recent + 90d preceding baseline) off the main thread.
 */
@Composable
fun TrendsDeltasDetailScreen(
    anchorDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val temp = rememberStoredTemperatureUnit()
    val system = remember(context) { UnitPrefs.system(context) }
    val inputs = com.noop.ui.presenter.rememberGooseSnapshotKeyInputs(viewModel)
    var days by rememberSaveable { mutableStateOf(30) }
    var retry by remember { mutableStateOf(0) }
    var changes by remember(anchorDate, inputs, days, retry) { mutableStateOf<Map<String, CoreRead.MonthChange>?>(null) }
    var failed by remember(anchorDate, inputs, days, retry) { mutableStateOf(false) }
    LaunchedEffect(anchorDate, inputs, days, retry) {
        val answer = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val sandbox = if (inputs.sampleSessionToken != "live" || GooseSampleSandbox.isSampleActive(context)) {
                    GooseSampleSandbox.fixtureFor(context, anchorDate, ZoneId.of(inputs.zoneId))
                } else null
                trendsChanges(anchorDate, days, sandbox) {
                    CoreRead.open(context)
                    if (days == 7) CoreRead.weekChanges(anchorDate.toString()) else CoreRead.monthChanges(anchorDate.toString())?.metrics
                }
            }.getOrNull()
        }
        changes = answer
        failed = answer == null
    }
    val metrics = changeMetrics(days)
    val facts = metrics.map { metric ->
        val m = metric.coreReadMetric?.let { changes?.get(it.key) }
        if (m == null) com.noop.ui.TrendFact(metric.title, "—", "Not loaded")
        else {
            fun side(s: CoreRead.MonthSide): String {
                val mean = s.mean?.let { metric.formatValue(it, system = system, temp = temp) } ?: "—"
                val count = if (s.mean == null) "${s.days} of ${s.needed} days needed" else "${s.days} days"
                return "$mean · $count"
            }
            com.noop.ui.TrendFact(metric.title, m.change?.let { metric.formatDelta(it, system = system, temp = temp) } ?: "—",
                "${side(m.earlier)} → ${side(m.recent)} · ${m.recent.leftOut + m.earlier.leftOut} left out")
        }
    }
    Column(
        modifier.fillMaxSize().background(GooseTheme.tokens.surfaceCanvas)
            .safeDrawingPadding().testTag(TRENDS_DELTAS_SCREEN_TAG),
    ) {
        GooseBar(mode = BarMode.Top(back = Action("deltas_back", "Back")),
            title = Core14Type.Title("$days-day change", sizeSp = 22), leading = {}, trailing = {}, send = { onBack() })
        GooseScreen(listState = rememberLazyListState(), modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12)) {
            item {
                if (failed) {
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("retry", "Try again")))) { retry++ }
                } else if (changes == null) {
                    CoreText("Reading changes", role = GooseType.Body, color = GooseTheme.tokens.contentSecondary)
                }
                com.noop.ui.DeltasPage(com.noop.ui.NightComparisonRead(days, if (changes == null) emptyList() else facts)) { intent ->
                    when (intent) {
                        is com.noop.ui.DeltasPageIntent.Window -> days = intent.days
                        is com.noop.ui.DeltasPageIntent.Metric -> metrics.getOrNull(intent.index)?.let(onOpenMetric)
                    }
                }
            }
        }
    }
}

/**
 * Pure Core-21 Slava screen for `deltas-detail`: compares 30-day physiological means against
 * the preceding 90-day baseline with the core's coverage gate and unbridged plot gaps.
 */
@Composable
fun TrendsDeltasDetailScreen(
    summary: TrendsDeltasSummary,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val zone = remember { ZoneId.systemDefault() }
    val listState = rememberLazyListState()
    var filter by rememberSaveable { mutableStateOf(TrendsDeltasFilter.ALL) }

    val visibleCards = remember(summary, filter) {
        when (filter) {
            TrendsDeltasFilter.ALL -> summary.cards
            TrendsDeltasFilter.SHIFTED -> summary.cards.filter { it.isReady && it.direction != TrendsDeltaDirection.STEADY }
            TrendsDeltasFilter.BUILDING -> summary.cards.filter { !it.isReady }
        }
    }
    val heroSignal = when {
        summary.readyCount == 0 -> Signal.Neutral
        summary.shiftedCount > 0 -> Signal.Recovery
        else -> Signal.Oxygen
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .testTag(TRENDS_DELTAS_SCREEN_TAG),
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseBar(
                mode = BarMode.Top(back = Action("deltas_back", "Back")),
                title = Core14Type.Title("30d Deltas", secondary = "vs 90d baseline", sizeSp = 22),
                leading = {},
                trailing = {
                    GoosePill(
                        model = PillSpec(
                            kind = PillSpec.Kind.Chip,
                            actions = listOf(
                                Action(
                                    id = "deltas_coverage_badge",
                                    label = if (summary.readyCount > 0) "${summary.readyCount}/${summary.cards.size} ready" else "<${summary.needed}/${summary.needed} warming",
                                ),
                            ),
                        ),
                        send = {},
                    )
                },
                send = { ev ->
                    if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) onBack()
                },
            )
        }

        GooseScreen(
            listState = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12),
        ) {
            item(key = "deltas_hero", contentType = "hero") {
                GooseSurface(
                    tier = Tier.Instrument,
                    wash = Wash.Hero(heroSignal),
                    rimAccent = heroSignal.takeIf { summary.readyCount > 0 },
                    cornerMark = false,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            CoreText(
                                text = "30D VS 90D BASELINE",
                                role = GooseType.DiagnosticsMono,
                                color = tokens.coreInkTertiary,
                            )
                            CoreText(
                                text = if (summary.buildingCount > 0) "${summary.buildingCount} building" else "All measured",
                                role = GooseType.Caption,
                                color = tokens.coreMeta,
                            )
                        }
                        GooseNumeral(
                            value = if (summary.readyCount > 0) "${summary.readyCount}/${summary.cards.size}" else "—",
                            unit = if (summary.readyCount > 0) "ready" else "warming",
                            type = Core14Type.Focal(40),
                            spoken = "${summary.readyCount} of ${summary.cards.size} metrics meet the ${summary.needed}-day minimum",
                        )
                        GooseSurface(
                            tier = Tier.GraphCanvas,
                            wash = Wash.None,
                            cornerMark = false,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            ) {
                                GooseMeter(
                                    model = MeterSpec(
                                        mode = MeterSpec.Mode.Led,
                                        pips = summary.cards.size.coerceAtLeast(1),
                                        samples = summary.cards.map { c ->
                                            if (c.isReady) 1.0 else (minOf(c.validDays30, c.validDays90).toDouble() / c.needed).coerceIn(0.0, 0.99)
                                        },
                                        domain = 0.0..1.0,
                                        signal = heroSignal,
                                        spoken = "${summary.readyCount} of ${summary.cards.size} baselines ready",
                                    ),
                                )
                                GooseRow(
                                    model = RowSpec(
                                        mode = RowSpec.Mode.StatColumns,
                                        columns = listOf(
                                            RowSpec.Stat("Ready", "${summary.readyCount}"),
                                            RowSpec.Stat("Shifted", "${summary.shiftedCount}"),
                                            RowSpec.Stat("Building", "${summary.buildingCount}"),
                                            RowSpec.Stat("Gaps", "${summary.totalGapDays30}d"),
                                        ),
                                    ),
                                    leading = {},
                                    trailing = {},
                                    send = {},
                                )
                            }
                        }
                        GoosePill(
                            model = PillSpec(
                                kind = PillSpec.Kind.Segmented,
                                actions = TrendsDeltasFilter.entries.map { Action("filter_${it.name}", filterLabel(it)) },
                                selectedId = "filter_${filter.name}",
                            ),
                            send = { ev ->
                                val pickedId = (ev.command as? Event.Command.Select)?.optionId ?: ev.id
                                TrendsDeltasFilter.entries.firstOrNull { "filter_${it.name}" == pickedId }?.let { filter = it }
                            },
                        )
                    }
                }
            }

            if (visibleCards.isEmpty()) {
                item(key = "deltas_empty", contentType = "state") {
                    GooseSurface(
                        tier = Tier.Slab,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S12),
                    ) {
                        Box(Modifier.fillMaxWidth().padding(GooseSpacing.S16)) {
                            GooseState(
                                model = StateSpec(
                                    kind = StateSpec.Kind.Empty,
                                    message = when (filter) {
                                        TrendsDeltasFilter.SHIFTED -> "No measured metrics shifted past their steady band."
                                        TrendsDeltasFilter.BUILDING -> "Every tracked metric meets the ${summary.needed}-day minimum."
                                        TrendsDeltasFilter.ALL -> "No physiological readings recorded in the last 120 days."
                                    },
                                ),
                                send = {},
                            )
                        }
                    }
                }
            } else {
                visibleCards.forEach { card ->
                    item(key = "delta_card_${card.metric.wireKey}", contentType = "delta_card") {
                        TrendsDeltaCardView(
                            card = card,
                            zone = zone,
                            onOpenMetric = { onOpenMetric(card.metric) },
                            modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S12),
                        )
                    }
                }
            }

            item(key = "deltas_method", contentType = "method") {
                GooseSurface(
                    tier = Tier.Slab,
                    wash = Wash.None,
                    cornerMark = false,
                    modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S12),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        CoreText(
                            text = "BASELINE RULE",
                            role = GooseType.DiagnosticsMono,
                            color = tokens.coreInkTertiary,
                        )
                        CoreText(
                            text = "A delta is shown only when both the 30-day window and the preceding 90-day baseline have at least ${summary.needed} measured days. Missing days stay blank instead of being bridged.",
                            size = 13,
                            color = tokens.coreMeta,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrendsDeltaCardView(
    card: TrendsDeltaMetricItem,
    zone: ZoneId,
    onOpenMetric: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val cardWash = when {
        !card.isReady -> Wash.None
        card.direction == TrendsDeltaDirection.STEADY -> Wash.None
        else -> Wash.Active(card.signal)
    }
    GooseSurface(
        tier = Tier.Slab,
        wash = cardWash,
        rimAccent = card.signal.takeIf { card.isReady && card.direction != TrendsDeltaDirection.STEADY },
        cornerMark = false,
        modifier = modifier.testTag("delta_card_${card.metric.wireKey}"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText(
                        text = card.label,
                        role = GooseType.SectionHeading,
                        color = tokens.contentPrimary,
                        maxLines = 1,
                    )
                    CoreText(
                        text = card.coverageBadge,
                        role = GooseType.DiagnosticsMono,
                        color = if (card.isReady) tokens.coreMeta else tokens.signalWarning,
                        maxLines = 2,
                    )
                }
                GoosePill(
                    model = PillSpec(
                        kind = PillSpec.Kind.Chip,
                        actions = listOf(Action("open_${card.metric.wireKey}", card.statusLabel)),
                    ),
                    send = { onOpenMetric() },
                )
            }

            GooseNumeral(
                value = card.deltaText,
                unit = if (card.isReady) "vs 90d" else "min ${card.needed} d",
                type = Core14Type.CardValue,
                spoken = if (card.isReady) {
                    "${card.label} delta ${card.deltaText} versus 90-day baseline"
                } else {
                    "${card.label} building coverage, ${card.coverageBadge}"
                },
            )

            GooseSurface(
                tier = Tier.GraphCanvas,
                wash = Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(Modifier.fillMaxWidth().padding(GooseSpacing.S8)) {
                    if (card.validDays30 > 0) {
                        val spec = remember(card, zone) { deltaPlotSpec(card, zone) }
                        GoosePlot(
                            model = spec,
                            twin = {},
                            modifier = Modifier.fillMaxWidth(),
                            send = {},
                        )
                    } else {
                        GooseState(
                            model = StateSpec(
                                kind = StateSpec.Kind.Empty,
                                message = "No measured days in this 30-day window.",
                            ),
                            send = {},
                        )
                    }
                }
            }

            if (!card.isReady) {
                val minDays = minOf(card.validDays30, card.validDays90)
                GooseMeter(
                    model = MeterSpec(
                        mode = MeterSpec.Mode.Track,
                        samples = listOf((minDays.toDouble() / card.needed).coerceIn(0.0, 1.0)),
                        domain = 0.0..1.0,
                        signal = Signal.Neutral,
                        spoken = "$minDays of ${card.needed} days needed",
                    ),
                )
            }

            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.StatColumns,
                    columns = listOf(
                        RowSpec.Stat("30d mean", card.recentMeanText),
                        RowSpec.Stat("90d base", card.baselineMeanText),
                        RowSpec.Stat("Gaps", "${card.gapDays30}d"),
                        RowSpec.Stat("State", card.statusLabel),
                    ),
                ),
                leading = {},
                trailing = {},
                send = {},
            )
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Compact,
                    title = "Open ${card.label} history",
                    accessory = RowSpec.Accessory.Chevron,
                    action = Action("history_${card.metric.wireKey}", "Open ${card.label} history"),
                ),
                leading = {},
                trailing = {},
                send = { onOpenMetric() },
            )
        }
    }
}
