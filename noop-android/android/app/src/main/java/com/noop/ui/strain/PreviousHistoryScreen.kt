package com.noop.ui.strain

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.goose.ChartPoint
import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.trends.GooseLongitudinalOverlayMath
import com.noop.ui.GooseRoute
import com.noop.ui.biohack.formatDoseWhen
import com.noop.ui.designsystem.pinnedHistoryScrubSaver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubStateHolder
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.goose.ScrubReadout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.time.Instant
import java.time.LocalDate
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
    val zone = ZoneId.systemDefault()
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var attempt by remember { mutableIntStateOf(0) }
    val reader = remember(context, doseId, zone, doseRevision, coreRevision, attempt) {
        readHistory {
            val loader = PkSnapshotLoader.create(context)
            val (compound, doses) = loader.loadDoseHistory(doseId) ?: return@readHistory null
            val anchor = doses.first { it.id == doseId }
            val day = com.noop.biohack.pk.DoseNight.wakeDate(anchor.takenAtEpochSec, zone)
            val overlay = compound?.let {
                runCatchingCancellable { loader.loadBiometricOverlay(it.id, day, windowDays = 30, includeForecast = false) }
            }
            val history = doseHistory(doseId, doses, compound?.id, overlay?.getOrNull(), doseRevision, zone)
            if (overlay?.isFailure == true) history.copy(chartStatus = "Couldn’t load night measurements.", canRetry = true) else history
        }
    }
    val state by reader.collectAsStateWithLifecycle(HistoryPageState.Loading)
    PreviousHistoryContent("Previous doses", state, zone, onBack, onOpen, onRetry = { attempt++ })
}

@Composable
internal fun PreviousSessionsScreen(
    target: GooseDrilldownRoute.Workout, viewModel: AppViewModel, onBack: () -> Unit, onOpen: (GooseRoute) -> Unit,
) {
    val zone = ZoneId.systemDefault()
    val revision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    var attempt by remember { mutableIntStateOf(0) }
    val reader = remember(target, zone, workouts, recentDays, revision, attempt) {
        readHistory {
            val all = if (target.findIn(workouts) != null) workouts else viewModel.readWorkoutHistory()
            val history = sessionHistory(target, all, revision, zone) ?: return@readHistory null
            val day = Instant.ofEpochSecond(target.startTs).atZone(zone).toLocalDate()
            val (summary, mornings) = runCatchingCancellable {
                loadSportBounceBackSnapshotOffMain(all, recentDays, LocalDate.now(zone), zone)
            }.getOrElse { return@readHistory history.copy(chartStatus = "Couldn’t load recovery history.", canRetry = true) }
            history.copy(
                bounceBack = summary.profiles.firstOrNull { it.sport.equals(history.subject, ignoreCase = true) },
                comparison = GooseSportBounceBackCalculator.evaluateSessionComparison(day.toString(), target.sport, summary, mornings),
            )
        }
    }
    val state by reader.collectAsStateWithLifecycle(HistoryPageState.Loading)
    PreviousHistoryContent("Previous sessions", state, zone, onBack, onOpen, onRetry = { attempt++ })
}

/** A plain door row on the page edge. */
@Composable
internal fun HistoryLink(label: String, onClick: () -> Unit) {
    GooseRecordRow(title = label, onClick = onClick, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge))
}

@Composable
internal fun PreviousHistoryNav(options: List<String>, selected: String, onSelect: (String) -> Unit) {
    GooseUnderlineTabs(options.map { it to it }, selected, onSelect)
}

private const val HISTORY_PAGE_SIZE = 6

/** Previous doses or sessions: the trend with this entry in it, the full log six to a page, and what the sport costs. */
@Composable
internal fun PreviousHistoryContent(
    title: String, state: HistoryPageState, zone: ZoneId,
    onBack: () -> Unit, onOpen: (GooseRoute) -> Unit, onRetry: () -> Unit,
) {
    val history = (state as? HistoryPageState.Content)?.history
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val edge = Modifier.padding(horizontal = GooseSpacing.PageEdge)
    val subtitle = history?.let { "${it.subject} · ${formatDoseWhen(it.anchor.instant, zone)}" }
    if (history == null) {
        GoosePageShell(title = title, subtitle = subtitle, onBack = onBack) {
            item(key = "history_status") {
                Text(
                    when (state) {
                        HistoryPageState.Loading -> "Loading history…"
                        HistoryPageState.Failed -> "Couldn’t load history."
                        else -> "This entry is no longer available."
                    },
                    edge.padding(vertical = GooseSpacing.S16), style = GooseType.Body.copy(color = tokens.contentSecondary),
                )
                if (state == HistoryPageState.Failed) HistoryLink("Retry", onRetry)
            }
        }
        return
    }
    val records = history.records
    val noun = if (history.doses) "dose" else "session"
    val count = "${records.size} $noun${if (records.size == 1) "" else "s"}"
    val tabs = listOfNotNull("Overview", "Log", history.bounceBack?.let { "Sport cost" })
    var tab by rememberSaveable(history.anchor.id) { mutableStateOf("Overview") }
    var selectedId by rememberSaveable(history.anchor.id) { mutableStateOf(history.anchor.id) }
    val shown = tab.takeIf { it in tabs } ?: "Overview"
    val chart = history.chart
    val scrubHolder = chart?.let { series ->
        val saver = remember(series) { pinnedHistoryScrubSaver(series) }
        rememberSaveable(series.datasetKey, saver = saver) { GooseScrubStateHolder(series.datasetKey) }
    }
    @Composable fun record(row: HistoryRecord, selected: Boolean = false, onClick: () -> Unit) {
        GooseRecordRow(
            title = dates.weekdayDayTime(Instant.ofEpochSecond(row.instant), zone), subtitle = row.summary, subtitleMaxLines = 2,
            leadingDotColor = if (selected) tokens.contentPrimary else null, onClick = onClick, modifier = edge,
        )
        GooseHairlineDivider()
    }
    GoosePageShell(
        title = title, subtitle = subtitle, onBack = onBack,
        major = if (shown == "Overview" && chart != null) ({
            val measured = chart.points.mapNotNull { it.value }
            val band = chart.baselineBand
            GooseMajorInstrument(
                kicker = chart.title,
                value = if (history.doses) chart.points.lastOrNull()?.value?.let(chart.yFormatter) ?: "—" else chart.restSummaryValue,
                unit = chart.unit.takeIf { it.isNotBlank() },
                comparison = when {
                    !history.doses && band != null -> "Usual ${chart.valueFormatter(band.low)}–${chart.valueFormatter(band.high)}"
                    history.doses -> "30 days"
                    else -> null
                },
                contextLine = "${measured.size} of ${chart.points.size} measured",
                tabs = { PreviousHistoryNav(tabs, shown) { tab = it } },
                plot = { plot ->
                    GooseScrubbableChart(
                        chart, modifier = plot, scrubHolder = requireNotNull(scrubHolder), showRangeStrip = false,
                        customReadoutFor = { _, point -> historyReadout(chart, point, dates) },
                    )
                },
                source = chart.longitudinalOverlay?.takeIf { it.depotPoints.isNotEmpty() }?.let { "Estimated level · ${it.unitLabel}" },
            )
        }) else null,
    ) {
        if (shown != "Overview" || chart == null) item(key = "history_tabs") { PreviousHistoryNav(tabs, shown) { tab = it } }
        when (shown) {
            "Log" -> item(key = "history_log") {
                val anchorIndex = records.indexOfFirst { it.id == selectedId }
                val current = if (anchorIndex < 0) 0 else anchorIndex / HISTORY_PAGE_SIZE
                val last = records.lastIndex / HISTORY_PAGE_SIZE
                Text("$count · Page ${current + 1} of ${last + 1}", edge.padding(vertical = GooseSpacing.S16), style = GooseType.CardTitle)
                if (anchorIndex < 0) Text("The selected entry is no longer here.", edge, style = GooseType.Body)
                for (i in current * HISTORY_PAGE_SIZE until minOf((current + 1) * HISTORY_PAGE_SIZE, records.size)) {
                    val row = records[i]
                    record(row, selected = row.id == selectedId) {
                        selectedId = row.id
                        onOpen(row.destination)
                    }
                }
                if (last > 0) Row(edge.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    GooseTextDoor("Newest", onClick = { selectedId = records.first().id }.takeIf { current > 0 })
                    GooseTextDoor("Newer", onClick = { selectedId = records[(current - 1) * HISTORY_PAGE_SIZE].id }.takeIf { current > 0 })
                    GooseTextDoor("Older", onClick = { selectedId = records[(current + 1) * HISTORY_PAGE_SIZE].id }.takeIf { current < last })
                    GooseTextDoor("Oldest", onClick = { selectedId = records.last().id }.takeIf { current < last })
                }
            }
            "Sport cost" -> item(key = "history_sport_cost") { history.bounceBack?.let { SportCost(it, history.comparison) } }
            else -> item(key = "history_overview") {
                Column(Modifier.fillMaxWidth()) {
                    if (chart != null) HistoryFigures(history, chart)
                    else GooseSection(title = history.subject) { GooseKeyValueRow(key = "Recorded", value = count, showRule = false) }
                    history.chartStatus?.let { Text(it, edge.padding(vertical = GooseSpacing.S16), style = GooseType.Body) }
                    if (history.canRetry) HistoryLink("Retry", onRetry)
                    Text("This $noun", edge.padding(top = GooseSpacing.S16), style = GooseType.Overline)
                    record(history.anchor) { onOpen(history.anchor.destination) }
                    if (records.size == 1) {
                        Text("Only recorded $noun.", edge.padding(vertical = GooseSpacing.S16), style = GooseType.Body)
                    } else {
                        records.getOrNull(records.indexOf(history.anchor) + 1)?.let { prior ->
                            Text("Previous $noun", edge.padding(top = GooseSpacing.S16), style = GooseType.Overline)
                            record(prior) { onOpen(prior.destination) }
                        }
                        HistoryLink("View all $count") { tab = "Log" }
                    }
                    history.compoundHistory?.let { route ->
                        GooseHairlineDivider()
                        HistoryLink("Compound history") { onOpen(route) }
                    }
                }
            }
        }
    }
}

/** The scrubbed point, with the estimated level at that instant when the history carries one. */
private fun historyReadout(series: GooseChartSeries, point: ChartPoint, dates: GooseDateFormats): ScrubReadout =
    GooseLongitudinalOverlayMath.enrichReadoutWithDepot(
        ScrubReadout(
            primaryLabel = point.day?.let(dates::dayMonthYear) ?: point.xKey, contextLabel = series.title,
            valueText = point.value?.let(series.valueFormatter) ?: "—", isGapOrMissing = point.value == null,
        ),
        series.longitudinalOverlay, point.xFraction.toFloat(),
    )

/** The three figures under the history chart. */
@Composable
private fun HistoryFigures(history: PreviousHistory, series: GooseChartSeries) {
    val measured = remember(series) { series.points.mapNotNull { it.value } }
    GooseStatStrip(
        if (history.doses) listOf(
            GooseStatCell("Nights", measured.size.toString(), "of ${series.points.size}"),
            GooseStatCell("14-day avg", series.restSummaryValue, "resting HR"),
            GooseStatCell("Doses", series.markers.count { it.label == "Dose" }.toString(), "in 30 days"),
        ) else listOf(
            GooseStatCell("Sessions", history.records.size.toString(), history.subject),
            GooseStatCell("Scored", measured.size.toString(), "sessions"),
            GooseStatCell("Peak", measured.maxOrNull()?.let(series.valueFormatter) ?: "—", "strain / 21"),
        ),
        showTopRule = false,
    )
}
