package com.noop.ui.recovery

import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.ChargeProvenance
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.core.runCatchingCancellable
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseMajorChartReadout
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseScrubState
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.DatasetKey
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.biohack.mapPkStepMarkersToChartMarkers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/** One window of Recovery history: the chart series and each driver's value per day. */
internal data class RecoveryTrendsPayload(
    val key: DatasetKey,
    val range: GooseChartRange,
    val series: GooseChartSeries,
    val days: List<LocalDate>,
    val provByDay: Map<LocalDate, ChargeProvenance>,
    val hrvValues: List<Double?>,
    val rhrValues: List<Double?>,
    val sleepValues: List<Double?>,
    val tempValues: List<Double?>,
)

/** What the Recovery page shares between its major and the modules under it: the window, its data and the scrubbed day. */
@Stable
internal class RecoveryHistoryState(initialRange: GooseChartRange, payload: RecoveryTrendsPayload? = null) {
    var range by mutableStateOf(initialRange)
    var payload by mutableStateOf(payload)
    var activeIndex by mutableStateOf<Int?>(null)

    /** The day under the crosshair, or null while nothing is scrubbed. */
    fun scrubbedDay(): LocalDate? {
        val loaded = payload ?: return null
        val index = activeIndex ?: return null
        return if (loaded.series.isBucketedAggregate) loaded.series.points.getOrNull(index)?.let { it.endDay ?: it.day }
        else loaded.days.getOrNull(index)
    }
}

/** Loads the window [RecoveryHistoryState.range] ends on [selectedDate]; the payload is null until it matches. */
@Composable
internal fun rememberRecoveryHistory(
    selectedDate: LocalDate,
    coreRevision: Long,
    initialRange: GooseChartRange,
): RecoveryHistoryState {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    val state = remember(selectedDate, initialRange) { RecoveryHistoryState(initialRange) }
    val range = state.range
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    LaunchedEffect(range) { state.activeIndex = null }
    LaunchedEffect(selectedDate, range, coreRevision, doseRevision) {
        if (state.payload?.range != range) state.payload = null
        state.payload = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val span = range.days
            val startDate = selectedDate.minusDays(span - 1L)
            val lookbackFrom = selectedDate.minusDays(span + 35L).toString()
            val fromIso = startDate.toString()
            val toIso = selectedDate.toString()

            val chargePts = CoreRead.series(CoreRead.Metric.Charge, lookbackFrom, toIso)
            val chargeHistory = chargePts.mapNotNull { pt ->
                if (!pt.value.isFinite()) return@mapNotNull null
                runCatching { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
            }.sortedBy { it.first }
            val provList = CoreChargeProvenance.forRange(fromIso, toIso).orEmpty()
            val provByDay = provList.mapNotNull { p ->
                runCatching { LocalDate.parse(p.day) }.getOrNull()?.let { it to p }
            }.toMap()

            val hrvPoints = CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso)
            val baseSeries = GooseMetricSeriesLoader.buildChartSeries(
                metric = GooseMetricKey.Charge,
                range = range,
                anchorDate = selectedDate,
                zone = zone,
                revision = coreRevision,
                rawPoints = chargePts,
                rawHistory = chargeHistory,
                secondaryRawPoints = hrvPoints,
                provByDay = provByDay,
                sourceIdentity = "recovery",
            )
            val pkMarkers = runCatchingCancellable {
                val snap = PkSnapshotLoader.create(context).loadMultiWeekStepMarkers(
                    windowDays = span.toInt(),
                    endDay = selectedDate,
                    zone = zone,
                )
                mapPkStepMarkersToChartMarkers(snap.markers, baseSeries.points)
            }.getOrDefault(emptyList())
            val series = if (pkMarkers.isNotEmpty()) baseSeries.copy(markers = pkMarkers) else baseSeries

            val days = buildList {
                var d = startDate
                while (!d.isAfter(selectedDate)) {
                    add(d)
                    d = d.plusDays(1)
                }
            }
            fun seriesByDay(m: CoreRead.Metric): Map<LocalDate, Double> =
                CoreRead.series(m, fromIso, toIso).mapNotNull { pt ->
                    if (!pt.value.isFinite()) return@mapNotNull null
                    runCatching { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
                }.toMap()

            val hrvMap = hrvPoints.associate { it.day to it.value }
            val rhrMap = seriesByDay(CoreRead.Metric.RestingHr)
            val restMap = seriesByDay(CoreRead.Metric.Rest)
            val sleepMinMap = seriesByDay(CoreRead.Metric.SleepMinutes)
            val sleepDebtLedger = runCatchingCancellable { CoreSleepDebt.read(from = startDate) }.getOrNull()
            val skinMap = seriesByDay(CoreRead.Metric.SkinTemp)

            RecoveryTrendsPayload(
                key = series.datasetKey,
                range = range,
                series = series,
                days = days,
                provByDay = provByDay,
                // Daily series first: the chart's HRV line and the Recovery page read it, so the cell must show the same figure.
                hrvValues = days.map { d -> hrvMap[d.toString()]?.takeIf(Double::isFinite) ?: provByDay[d]?.terms?.firstOrNull { it.id == "hrv" }?.value },
                rhrValues = days.map { d -> provByDay[d]?.terms?.firstOrNull { it.id == "rhr" }?.value ?: rhrMap[d] },
                sleepValues = days.map { d ->
                    val asleep = sleepMinMap[d]
                    val need = sleepDebtLedger?.asOf(d)?.needMin
                    if (asleep != null && need != null && need > 0.0) {
                        GooseGlossary.sleepSufficiencyPercent(asleep.roundToInt(), need.roundToInt())?.toDouble()
                    } else {
                        provByDay[d]?.terms?.firstOrNull { it.id == "rest" }?.value ?: restMap[d]
                    }
                },
                tempValues = days.map { d -> provByDay[d]?.terms?.firstOrNull { it.id == "skin" }?.value ?: skinMap[d] },
            )
        }
    }

    return state
}

internal const val RECOVERY_MAJOR_TAG = "recovery_major"

/** "Recovery %, with HRV line · 14d avg 86 ms": plain dual-axis caption with the HRV average named by its window (`A14`). */
internal fun recoveryChartLegend(hrvAverageLegend: String?, range: GooseChartRange): String {
    val avg = hrvAverageLegend?.takeIf { it.startsWith("HRV ") && it.endsWith(" avg") }
        ?.removePrefix("HRV ")?.removeSuffix(" avg")?.takeIf { it.isNotBlank() }
    val base = "${GooseGlossary.RECOVERY} %"
    return if (avg != null) "$base, with ${GooseGlossary.HRV} line · ${range.label.lowercase(Locale.US)} avg $avg" else base
}

/** The page's major: today's Recovery as the headline over its history for the chosen window. */
@Composable
internal fun RecoveryMajor(
    headline: RecoveryHeadlineModel,
    state: RecoveryHistoryState,
    source: String?,
    onRangeChanged: (GooseChartRange) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val range = state.range
    val series = state.payload?.series
    val chartSeries = remember(series, range) {
        series?.copy(title = "", restLegendText = recoveryChartLegend(series.restLegendText, range))
    }
    val scrubHolder = chartSeries?.let { rememberGooseScrubState(it.datasetKey) }
    val hasMeasured = chartSeries != null && scrubHolder != null && chartSeries.points.any { it.isMeasured }
    GooseMajorInstrument(
        kicker = GooseGlossary.RECOVERY,
        value = headline.number,
        unit = headline.unit.takeIf { headline.number != "—" },
        statusRight = headline.state.takeIf { headline.comparison == null },
        comparison = headline.comparison,
        contextLine = headline.context,
        modifier = Modifier.testTag(RECOVERY_MAJOR_TAG),
        tabs = {
            GooseUnderlineTabs(
                items = listOf(GooseChartRange.D14, GooseChartRange.D30, GooseChartRange.D90).map { it to it.label },
                selected = range,
                onSelect = { state.range = it; onRangeChanged(it) },
            )
        },
        plot = { plot ->
            if (!hasMeasured) {
                Box(plot, contentAlignment = Alignment.CenterStart) {
                    Text(
                        text = if (chartSeries == null) "Reading…" else "No ${GooseGlossary.RECOVERY} recorded in these ${range.days} days",
                        style = GooseType.Caption.copy(color = tokens.contentTertiary),
                    )
                }
            } else {
                Column(plot) {
                    Row(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S4)) {
                        if (chartSeries!!.secondaryPoints.isNotEmpty()) {
                            Text(
                                text = "${GooseGlossary.HRV} (ms)",
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                maxLines = 1,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = "${GooseGlossary.RECOVERY} (%)",
                            style = GooseType.Caption.copy(color = tokens.contentSecondary),
                            maxLines = 1,
                        )
                    }
                    GooseScrubbableChart(
                        series = chartSeries!!, modifier = Modifier.fillMaxWidth().weight(1f), scrubHolder = scrubHolder!!,
                        showReadout = false, showRangeStrip = false, expandToFillParent = true,
                        onJumpToDay = onJumpToDay, onActiveIndexChanged = { state.activeIndex = it },
                    )
                }
            }
        },
        readout = if (hasMeasured) ({
            GooseMajorChartReadout(
                series = chartSeries!!, scrubHolder = scrubHolder!!, onJumpToDay = onJumpToDay,
            )
        }) else null,
        source = source,
    )
}
