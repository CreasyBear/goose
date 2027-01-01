package com.noop.ui.strain

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.biohack.formatDoseWhen
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.domain.GooseChartSeries
import com.noop.domain.GooseSessionClocks
import com.noop.ui.designsystem.GooseCoreProportionBar
import com.noop.ui.designsystem.GooseDot
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePeekingSheetDeck
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.presenter.GooseRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.time.Instant
import java.time.ZoneId

internal sealed interface HistoryPageState {
    data object Loading : HistoryPageState
    data object Missing : HistoryPageState
    data object Failed : HistoryPageState
    data class Content(val history: PreviousHistory) : HistoryPageState
}

private fun readHistory(read: suspend () -> PreviousHistory?): Flow<HistoryPageState> = flow<HistoryPageState> {
    emit(read()?.let(HistoryPageState::Content) ?: HistoryPageState.Missing)
}.catch { error ->
    if (error !is Exception) throw error
    emit(HistoryPageState.Failed)
}.flowOn(Dispatchers.Default)

@Composable
internal fun PreviousDosesScreen(doseId: String, onBack: () -> Unit, onOpen: (GooseRoute) -> Unit) {
    val context = LocalContext.current.applicationContext
    val zone = GooseSessionClocks.current().zone
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    var attempt by remember { mutableIntStateOf(0) }
    val reader = remember(context, doseId, zone, doseRevision, coreRevision, attempt) {
        readHistory {
            val loader = if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
                val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context, zone = zone)
                PkSnapshotLoader(fixture.biohackStore, com.noop.ui.today.SamplePkTelemetrySource(fixture), Dispatchers.IO)
            } else {
                PkSnapshotLoader.create(context) ?: return@readHistory null
            }
            val (compound, doses) = loader.loadDoseHistory(doseId) ?: return@readHistory null
            val anchor = doses.first { it.id == doseId }
            val day = com.noop.domain.nightAfterDose(anchor.takenAtEpochSec, zone)
            val overlay = compound?.let {
                runCatchingCancellable { loader.loadBiometricOverlay(it.id, day, windowDays = 30) }
            }
            val history = doseHistory(doseId, doses, compound?.id, overlay?.getOrNull(), doseRevision, zone)
            if (overlay?.isFailure == true) history.copy(chartStatus = "Couldn’t load night measurements.", canRetry = true) else history
        }
    }
    val state by reader.collectAsStateWithLifecycle(HistoryPageState.Loading)
    PreviousHistoryContent("Previous doses", state, zone, onBack, onOpen, onRetry = { attempt++ })
}

/** A plain door row on the page edge. */
@Composable
internal fun HistoryLink(label: String, onClick: () -> Unit) {
    GooseRow(
        RowSpec(RowSpec.Mode.Standard, label, accessory = RowSpec.Accessory.Chevron, action = Action("hist_link_$label", label)),
        {},
        {},
    ) { onClick() }
}

@Composable
internal fun PreviousHistoryNav(options: List<String>, selected: String, onSelect: (String) -> Unit) {
    GoosePill(
        PillSpec(
            kind = PillSpec.Kind.Segmented,
            actions = options.map { Action(it, it) },
            selectedId = selected,
        ),
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
    ) { event ->
        val opt = (event.command as? Event.Command.Select)?.optionId ?: return@GoosePill
        onSelect(opt)
    }
}

private const val HISTORY_PAGE_SIZE = 6

/** Previous doses on Core-14: [GooseSurface] hero [GoosePlot] and a paginated log. */
@Composable
internal fun PreviousHistoryContent(
    title: String, state: HistoryPageState, zone: ZoneId,
    onBack: () -> Unit, onOpen: (GooseRoute) -> Unit, onRetry: () -> Unit,
) {
    val history = (state as? HistoryPageState.Content)?.history
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val slabModifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)
    val subtitle = history?.let { "${it.subject} · ${formatDoseWhen(it.anchor.instant, zone)}" }
    val listState = rememberLazyListState()
    if (history == null) {
        GooseScreen(
            mode = ScreenMode.Utility,
            listState = listState,
            modifier = Modifier.navigationBarsPadding(),
        ) {
            item(key = "history_top") {
                GooseBar(
                    mode = BarMode.Top(back = Action("hist_back", "Back")),
                    title = Core14Type.Title(title, subtitle.orEmpty()),
                    leading = {},
                    trailing = {},
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                ) { event ->
                    if (event.command == Event.Command.Pop) onBack()
                }
            }
            item(key = "history_status") {
                GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = slabModifier) {
                    Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        CoreText(
                            text = when (state) {
                                HistoryPageState.Loading -> "Loading history…"
                                HistoryPageState.Failed -> "Couldn’t load history."
                                else -> "This entry is no longer available."
                            },
                            size = 14,
                            color = tokens.contentSecondary,
                        )
                        if (state == HistoryPageState.Failed) {
                            HistoryLink("Retry", onRetry)
                        }
                    }
                }
            }
        }
        return
    }
    val records = history.records
    val noun = if (history.doses) "dose" else "session"
    val count = "${records.size} $noun${if (records.size == 1) "" else "s"}"
    val tabs = listOf("Overview", "Log")
    var tab by rememberSaveable(history.anchor.id) { mutableStateOf("Overview") }
    var selectedId by rememberSaveable(history.anchor.id) { mutableStateOf(history.anchor.id) }
    val shown = tab.takeIf { it in tabs } ?: "Overview"
    val chart = history.chart
    var scrubMs by rememberSaveable(history.anchor.id) { mutableStateOf<Long?>(null) }

    @Composable
    fun record(row: HistoryRecord, selected: Boolean = false, onClick: () -> Unit) {
            GooseRow(
                RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = dates.weekdayDayTime(Instant.ofEpochSecond(row.instant), zone),
                    subtitle = row.summary,
                    accessory = RowSpec.Accessory.Chevron,
                    action = Action("hist_rec_${row.id}", row.summary),
                ),
                modifier = Modifier,
                leading = { if (selected) CoreText("•", size = 14, color = tokens.signalStrain) },
                trailing = {},
                horizontalPadding = 0.dp,
                subtitleMaxLines = 2,
            ) { onClick() }
    }

    GooseScreen(
        mode = ScreenMode.Instrument,
        listState = listState,
        modifier = Modifier.navigationBarsPadding(),
    ) {
        item(key = "history_bar") {
            val anchorWhen = dates.weekdayDayTime(Instant.ofEpochSecond(history.anchor.instant), zone)
            val anchorSub = subtitle ?: "${history.subject} · $anchorWhen"
            GooseBar(
                mode = BarMode.Top(back = Action("hist_back", "Back")),
                title = Core14Type.Title(title, anchorSub),
                leading = {},
                trailing = {},
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            ) { event ->
                if (event.command == Event.Command.Pop) onBack()
            }
        }
        item(key = "history_nav") {
            PreviousHistoryNav(tabs, shown) { tab = it }
        }
        when (shown) {
            "Log" -> item(key = "history_log") {
                GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = slabModifier) {
                    Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        val anchorIndex = records.indexOfFirst { it.id == selectedId }
                        val current = if (anchorIndex < 0) 0 else anchorIndex / HISTORY_PAGE_SIZE
                        val last = records.lastIndex / HISTORY_PAGE_SIZE
                        CoreText("$count · Page ${current + 1} of ${last + 1}", size = 15, weight = FontWeight.SemiBold)
                        if (anchorIndex < 0) {
                            CoreText("The selected entry is no longer here.", size = 14, color = tokens.contentSecondary)
                        }
                        for (i in current * HISTORY_PAGE_SIZE until minOf((current + 1) * HISTORY_PAGE_SIZE, records.size)) {
                            val row = records[i]
                            record(row, selected = row.id == selectedId) {
                                selectedId = row.id
                                onOpen(row.destination)
                            }
                        }
                        if (last > 0) {
                            Row(Modifier.fillMaxWidth().padding(top = GooseSpacing.S8), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8, Alignment.CenterHorizontally)) {
                                GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("pg_newest", "Newest", enabled = current > 0)))) {
                                    selectedId = records.first().id
                                }
                                GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("pg_newer", "Newer", enabled = current > 0)))) {
                                    selectedId = records[(current - 1) * HISTORY_PAGE_SIZE].id
                                }
                                GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("pg_older", "Older", enabled = current < last)))) {
                                    selectedId = records[(current + 1) * HISTORY_PAGE_SIZE].id
                                }
                                GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("pg_oldest", "Oldest", enabled = current < last)))) {
                                    selectedId = records.last().id
                                }
                            }
                        }
                    }
                }
            }
            else -> {
                if (chart != null) {
                    item(key = "history_hero") {
                        val measured = chart.points.mapNotNull { it.value }
                        val band = chart.baselineBand
                        val headlineValue = if (history.doses) {
                            chart.points.lastOrNull()?.value?.let(chart.yFormatter) ?: "—"
                        } else {
                            chart.restSummaryValue
                        }
                        val comparison = when {
                            !history.doses && band != null -> "Usual ${chart.valueFormatter(band.low)}–${chart.valueFormatter(band.high)}"
                            history.doses -> "30 days"
                            else -> null
                        }
                        // Never display an orphaned "Estimated level · µg" label beneath a bpm HR curve.
                        val sourceNote: String? = null
                        val sig = if (history.doses) Signal.Recovery else Signal.Strain
                        val samples = chart.points.mapIndexed { idx, pt ->
                            val ms = pt.epochS?.times(1000L)
                                ?: pt.day?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()
                                ?: idx.toLong() * 86_400_000L
                            PlotSpec.Sample(ms, pt.value?.takeIf(Double::isFinite), unit = chart.unit)
                        }
                        val domStart = samples.firstOrNull()?.epochMs ?: 0L
                        val domEnd = samples.lastOrNull()?.epochMs?.coerceAtLeast(domStart + 86_400_000L) ?: (domStart + 86_400_000L)
                        val minV = chart.explicitYDomain?.low ?: ((measured.minOrNull() ?: 0.0) - 2.0)
                        val maxV = chart.explicitYDomain?.high ?: ((measured.maxOrNull() ?: 10.0) + 2.0).coerceAtLeast(minV + 1.0)
                        val envBands = band?.let {
                            listOf(PlotSpec.EnvelopeBand(listOf(PlotSpec.BandPoint(domStart, it.low, it.high), PlotSpec.BandPoint(domEnd, it.low, it.high)), sig, 0.14f))
                        }.orEmpty()
                        // Stagger/suppress redundant text labels so weekly dashed dose lines never cut through step-up labels (e.g. "250 µg → 500 µg").
                        val minLabelGapMs = 10L * 86_400_000L
                        val markers = buildList {
                            var lastLabeledMs: Long? = null
                            chart.markers
                                .mapNotNull { m -> m.instantS?.times(1000L)?.takeIf { it in domStart..domEnd }?.let { it to m } }
                                .sortedBy { it.first }
                                .forEach { (ms, m) ->
                                    val isStepLabel = m.label.isNotBlank() && !m.label.equals("Dose", ignoreCase = true)
                                    val canShowLabel = isStepLabel && (lastLabeledMs == null || (ms - lastLabeledMs!!) >= minLabelGapMs)
                                    if (canShowLabel) lastLabeledMs = ms
                                    add(PlotSpec.VerticalMarker(ms, if (canShowLabel) m.label else null, sig, dashed = true))
                                }
                        }
                        val scrubbedSample = scrubMs?.let { ms -> samples.minByOrNull { kotlin.math.abs(it.epochMs - ms) } }
                        val activeComparison = scrubbedSample?.let {
                            dates.dayMonthYear(Instant.ofEpochMilli(it.epochMs).atZone(zone).toLocalDate())
                        } ?: comparison
                        GooseSurface(tier = Tier.Instrument, wash = Wash.Hero(sig), cornerMark = false, modifier = slabModifier) {
                            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    CoreText(chart.title, role = GooseType.DiagnosticsMono, color = tokens.contentSecondary)
                                    CoreText("${measured.size} of ${chart.points.size} measured", role = GooseType.DiagnosticsMono, color = tokens.contentTertiary)
                                }
                                val displayVal = scrubbedSample?.value?.let(chart.valueFormatter) ?: headlineValue
                                GooseNumeral(displayVal, chart.unit.takeIf { it.isNotBlank() }, Core14Type.Focal(40), "${chart.title} $displayVal")
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    CoreText(activeComparison ?: "", Modifier.weight(1f), size = 12, color = tokens.contentSecondary)
                                    if (scrubbedSample != null) {
                                        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "×", Action("hist_clear_scrub", "Clear"))) {
                                            scrubMs = null
                                        }
                                    }
                                }
                                Core21GraphWell(
                                    modifier = Modifier.fillMaxWidth(),
                                    recessed = true,
                                ) {
                                    Box(Modifier.fillMaxWidth().padding(GooseSpacing.S8)) {
                                        GoosePlot(
                                            PlotSpec(
                                                mode = PlotSpec.Mode.Line,
                                                domain = domStart..domEnd,
                                                lanes = listOf(PlotSpec.Lane("prev_hist_lane", sig, samples, endpoint = true)),
                                                cursor = scrubMs,
                                                spoken = "${chart.title}, ${measured.size} of ${chart.points.size} measured",
                                                id = "previous_history_plot",
                                                values = minV..maxV,
                                                height = 136.dp,
                                                bands = envBands,
                                                markers = markers,
                                                axisFormat = PlotSpec.AxisFormat.CalendarDays,
                                                pinCursorOnRelease = true,
                                            ),
                                            twin = {},
                                            modifier = Modifier.fillMaxWidth(),
                                        ) { event ->
                                            val scrub = event.command as? Event.Command.Scrub ?: return@GoosePlot
                                            scrubMs = scrub.epochMs
                                        }
                                    }
                                }
                                if (sourceNote != null) {
                                    CoreText(sourceNote, size = 12, color = tokens.contentTertiary)
                                }
                            }
                        }
                    }
                }
                item(key = "history_figures") {
                    val plottedDoseCount = chart?.let { series ->
                        val pts = series.points.mapIndexed { idx, pt ->
                            pt.epochS?.times(1000L)
                                ?: pt.day?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()
                                ?: idx.toLong() * 86_400_000L
                        }
                        val domStart = pts.firstOrNull() ?: 0L
                        val domEnd = pts.lastOrNull()?.coerceAtLeast(domStart + 86_400_000L) ?: (domStart + 86_400_000L)
                        series.markers.count { m ->
                            val ms = m.instantS?.times(1000L)
                            ms != null && ms in domStart..domEnd && m.label.equals("Dose", ignoreCase = true)
                        }
                    }
                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = slabModifier) {
                        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            if (chart != null) HistoryFigures(history, chart, plottedDoseCount)
                            else {
                                CoreText(history.subject, size = 14, weight = FontWeight.SemiBold)
                                GooseRow(RowSpec(RowSpec.Mode.Compact, "Recorded", accessory = RowSpec.Accessory.Value(count)), Modifier, {}, {}, horizontalPadding = 0.dp) {}
                            }
                            history.chartStatus?.let {
                                CoreText(it, size = 13, color = tokens.contentSecondary)
                            }
                            if (history.canRetry) {
                                HistoryLink("Retry", onRetry)
                            }
                        }
                    }
                }
                item(key = "history_overview") {
                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = slabModifier) {
                        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            CoreText("This $noun", size = 14, weight = FontWeight.SemiBold)
                            val thisWhen = dates.weekdayDayTime(Instant.ofEpochSecond(history.anchor.instant), zone)
                            CoreText(
                                "${history.subject} · $thisWhen",
                                size = 13,
                                color = tokens.contentSecondary,
                            )
                            record(history.anchor) { onOpen(history.anchor.destination) }
                            if (records.size == 1) {
                                CoreText("Only recorded $noun.", size = 13, color = tokens.contentSecondary)
                            } else {
                                records.getOrNull(records.indexOf(history.anchor) + 1)?.let { prior ->
                                    CoreText("Previous $noun", size = 14, weight = FontWeight.SemiBold, modifier = Modifier.padding(top = GooseSpacing.S8))
                                    record(prior) { onOpen(prior.destination) }
                                }
                                HistoryLink("View all $count") { tab = "Log" }
                            }
                            history.compoundHistory?.let { route ->
                                HistoryLink("Compound history") { onOpen(route) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The three figures under the history chart. */
@Composable
private fun HistoryFigures(
    history: PreviousHistory,
    series: GooseChartSeries,
    plottedDoseCount: Int? = null,
) {
    val measured = remember(series) { series.points.mapNotNull { it.value } }
    val doseCount = plottedDoseCount ?: series.markers.count { it.instantS != null && it.label.equals("Dose", ignoreCase = true) }
    GooseRow(
        RowSpec(
            mode = RowSpec.Mode.StatColumns,
            columns = if (history.doses) listOf(
                RowSpec.Stat("Nights", "${measured.size} / ${series.points.size}"),
                RowSpec.Stat("14-day avg", series.restSummaryValue),
                RowSpec.Stat("Doses (30d)", doseCount.toString()),
            ) else listOf(
                RowSpec.Stat("Sessions", history.records.size.toString()),
                RowSpec.Stat("Scored", measured.size.toString()),
                RowSpec.Stat("Peak", measured.maxOrNull()?.let(series.valueFormatter) ?: "—"),
            ),
        ),
        leading = {},
        trailing = {},
    ) {}
}

/** One logged dose entry on the selected biological day in [PreviousDosesLogDeck]. */
internal data class PreviousDoseLogEntry(
    val id: String,
    val timeLabel: String,
    val routeAndFormLabel: String,
    val amountLabel: String,
)

/** One day rollup row inside the recent history block of [PreviousDosesLogDeck]. */
internal data class PreviousDoseDaySummary(
    val dayLabel: String,
    val totalMg: Double,
    val totalLabel: String,
)

/**
 * Core-21 `GoosePeekingSheetDeck` view for **S13 · Previous doses** matching iOS/Doop parity:
 * hero active compound level, selected biological day entries & sum, and multi-day recent history bars.
 */
@Composable
internal fun PreviousDosesLogDeck(
    compoundName: String,
    activeAmountText: String,
    activeUnit: String,
    nowLabel: String,
    metaLabel: String,
    logDayTitle: String,
    logDayTotalLabel: String,
    todayEntries: List<PreviousDoseLogEntry>,
    recentDays: List<PreviousDoseDaySummary>,
    recentTimeLabel: String,
    zoneAbbrev: String = "",
    signal: Signal = Signal.Caffeine,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val accent = when (signal) {
        Signal.Caffeine -> tokens.sigCaffeine
        Signal.Recovery -> tokens.sigMint
        Signal.Sleep -> tokens.sigSleep
        Signal.Sema -> tokens.sigSema
        else -> tokens.sigCaffeine
    }
    val maxDayMg = recentDays.maxOfOrNull { it.totalMg }?.takeIf { it > 0.0 } ?: 1.0
    GoosePeekingSheetDeck(
        eyebrow = "DOSE HISTORY · $zoneAbbrev",
        title = Core14Type.Title("Previous", "doses", sizeSp = 22),
        onDismiss = onDismiss,
        modifier = modifier,
        wash = Wash.Active(signal),
        footer = {
            GooseCoreActionPill(
                label = "Done",
                solid = true,
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        GooseSurface(
            tier = Tier.Instrument,
            wash = Wash.Hero(signal),
            cornerMark = false,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText(compoundName, role = GooseType.CardTitle, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    GooseNumeral(
                        value = activeAmountText,
                        unit = activeUnit,
                        type = Core14Type.Focal(40),
                        spoken = "$compoundName $activeAmountText $activeUnit",
                    )
                }
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText(nowLabel, role = GooseType.AxisTabular, color = tokens.contentSecondary, maxLines = 1)
                    CoreText(metaLabel, role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1, textAlign = TextAlign.End)
                }
            }
        }
        GooseSurface(
            tier = Tier.Slab,
            wash = Wash.None,
            cornerMark = false,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    CoreText(logDayTitle, role = GooseType.CardTitle, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    CoreText(logDayTotalLabel, role = GooseType.AxisTabular, color = accent, weight = FontWeight.SemiBold)
                }
                todayEntries.forEachIndexed { idx, entry ->
                    if (idx > 0) {
                        Box(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(tokens.coreDivider))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    ) {
                        GooseDot(accent, size = GooseSpacing.S8)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            CoreText(entry.timeLabel, role = GooseType.AxisTabular, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                            CoreText(entry.routeAndFormLabel, role = GooseType.Caption, color = tokens.coreInkTertiary)
                        }
                        CoreText(entry.amountLabel, role = GooseType.AxisTabular, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    }
                }
            }
        }
        GooseSurface(
            tier = Tier.Slab,
            wash = Wash.None,
            cornerMark = false,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    CoreText("Recent history", role = GooseType.CardTitle, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    CoreText(recentTimeLabel, role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                }
                recentDays.forEach { day ->
                    val frac = (day.totalMg / maxDayMg).toFloat().coerceIn(0f, 1f)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        CoreText(day.dayLabel, role = GooseType.Caption, color = tokens.contentSecondary, modifier = Modifier.width(88.dp), maxLines = 1)
                        GooseCoreProportionBar(
                            fraction = frac,
                            fillColor = accent,
                            trackColor = tokens.coreDivider,
                            modifier = Modifier.weight(1f),
                        )
                        CoreText(
                            day.totalLabel,
                            role = GooseType.AxisTabular,
                            color = tokens.contentPrimary,
                            modifier = Modifier.width(64.dp),
                            textAlign = TextAlign.End,
                            maxLines = 1,
                        )
                    }
                }
                CoreText(
                    "Doses are grouped by biological day starting at 04:00 $zoneAbbrev.",
                    role = GooseType.Caption,
                    color = tokens.coreInkTertiary,
                )
            }
        }
    }
}
