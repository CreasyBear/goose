package com.noop.ui.trends

import com.noop.biohack.format.noWeekChange
import com.noop.biohack.format.GooseUncomparedMetric
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.presenter.loadSnapshot
import com.noop.ui.presenter.rememberGooseSnapshot
import com.noop.ui.presenter.rememberGooseSnapshotKeyInputs

import com.noop.data.GooseSnapshotKeyInputs
import com.noop.data.GooseSnapshotKeys

import com.noop.domain.ChartMarkStyle
import com.noop.domain.ChartMarker

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseChartMath
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseChartSeries
import com.noop.prefs.TemperatureUnit
import com.noop.ui.presenter.TrendsPresenter
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.glossary.GooseGlossary
import com.noop.biohack.logicalDayNow
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.withContext

internal data class TrendsExplorerSnapshot(
    val heroDetail: GooseMetricSeriesLoader.LoadedMetricDetail,
)

internal suspend fun loadTrendsExplorerSnapshot(
    context: Context,
    viewModel: AppViewModel,
    explorerAnchor: LocalDate,
    selectedMetric: GooseMetricKey,
    effectiveRange: GooseChartRange,
    coreRevision: Long,
    zone: ZoneId,
    dates: GooseDateFormats = GooseMetricSeriesLoader.tickDates,
): TrendsExplorerSnapshot = withContext(ioDispatcher) {
    TrendsExplorerSnapshot(
        heroDetail = GooseMetricSeriesLoader.loadMetricDetail(
            context = context,
            viewModel = viewModel,
            metric = selectedMetric,
            range = effectiveRange,
            anchorDate = explorerAnchor,
            revision = coreRevision,
            zone = zone,
            includeOverlayHrvForCharge = selectedMetric == GooseMetricKey.Charge,
            includeInsights = false,
            includeShadow = false,
            dates = dates,
        ),
    )
}

internal fun TrendsExplorerSnapshot.approxBytes(): Long =
    4_096L + 96L * (heroDetail.series.points.size + heroDetail.rawHistory.size +
        heroDetail.provenanceByDay.size + heroDetail.sleepStageStacks.size + heroDetail.spo2TagByDay.size)

/** One metric's latest value, its distance from the 7 days before it (`GooseBaselines.SEVEN_DAY_LABEL`), and the last 14 values for a sparkline. */
internal data class TrendsRowSummary(
    val latest: Double?,
    val latestDay: LocalDate?,
    val delta: Double?,
    val spark: List<Double?>,
    /** [GooseMetricKey.dayNote] of the latest value. */
    val note: String? = null,
    /** [delta] could not be worked out: the days it leaves out could not be read. */
    val comparisonNotLoaded: Boolean = false,
    /** `goose.trends` answers this row and could not be read. The phone makes no row in its place. */
    val notLoaded: Boolean = false,
)

internal val EMPTY_TRENDS_ROW = TrendsRowSummary(null, null, null, emptyList())

/** Same window for the headline and the rows, so one metric shows one latest value and one delta everywhere. */
internal fun trendsRowSummary(
    raw: List<Pair<LocalDate, Double>>,
    anchor: LocalDate,
    baseline: Double?,
    openDays: Set<LocalDate> = emptySet(),
): TrendsRowSummary {
    val window = raw
        .filter { !it.first.isAfter(anchor) && it.first.isAfter(anchor.minusDays(30)) && it.second.isFinite() }
        .sortedBy { it.first }
    val latest = window.lastOrNull() ?: return EMPTY_TRENDS_ROW
    val spark = window.takeLast(14).map { it.second }
    if (latest.first != anchor) {
        return TrendsRowSummary(
            latest = null,
            latestDay = latest.first,
            delta = null,
            spark = spark,
        )
    }
    return TrendsRowSummary(
        latest = latest.second,
        latestDay = latest.first,
        // A day that is not over is not compared with whole days.
        delta = baseline?.takeUnless { latest.first in openDays }?.let { latest.second - it },
        spark = spark,
    )
}

internal data class TrendsRowsSnapshot(
    val anchor: LocalDate,
    val byMetric: Map<GooseMetricKey, TrendsRowSummary>,
    val journalDays: Int,
    /** The Sleep tab's debt balance for [anchor] in the glossary's words, so the Debt row quotes the same number. */
    val sleepDebtBalance: String? = null,
) {
    fun approxBytes(): Long = 1_024L + 256L * byMetric.size
}

/** The core ledger's balance (negative minutes are debt) as "48m debt" or "On target", never a signed number. */
internal fun sleepDebtText(balanceMin: Double): String =
    GooseGlossary.formatSleepDebt(if (balanceMin.isFinite()) (-balanceMin).roundToInt() else 0)

internal suspend fun loadTrendsRowsSnapshot(
    context: Context,
    viewModel: AppViewModel,
    anchor: LocalDate,
    coreRevision: Long,
    zone: ZoneId,
): TrendsRowsSnapshot = withContext(ioDispatcher) {
    val sampleActive = com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)
    val points = GooseMetricKey.trendsSwitcherMetrics.associateWith { m ->
        runCatchingCancellable { GooseMetricSeriesLoader.loadDayPoints(context, viewModel, m, anchor, coreRevision, zone) }.getOrNull()
    }
    val raws = points.mapValues { (_, pts) -> pts?.map { LocalDate.parse(it.day) to it.value } }
    // goose.trends owns the change of every row it covers. The phone works none out, except for sample data.
    val swift = if (sampleActive) null else {
        TrendsPresenter.loadTrendsSnapshot(
            context,
            raws.mapNotNull { (m, raw) -> raw?.let { m.name to it } }.toMap(),
            anchor,
            zone,
        )
    }
    val byMetric = raws.mapValues { (m, raw) ->
        if (raw == null) return@mapValues EMPTY_TRENDS_ROW
        val summary = TrendsPresenter.rowSummary(swift, m.name)?.let {
            TrendsRowSummary(it.latest, it.latestDay, it.delta, it.spark, comparisonNotLoaded = it.comparisonNotLoaded)
        }
        val coreOwns = !sampleActive && TrendsPresenter.coversMetric(m.name)
        val openDays = points[m].orEmpty().filter { it.isOpen }.map { LocalDate.parse(it.day) }.toSet()
        val row = summary ?: if (coreOwns) {
            // With no answer at all the row says so; an answer without this metric has nothing for it.
            EMPTY_TRENDS_ROW.copy(notLoaded = swift == null && raw.isNotEmpty())
        } else runCatchingCancellable {
            // Sleep debt, sleep consistency and daytime stress: the core leaves their change out, so there is none. Sample
            // data has no core, and so no mean either.
            trendsRowSummary(raw, anchor, null, openDays)
        }.getOrDefault(EMPTY_TRENDS_ROW)
        row.copy(note = points[m].orEmpty().lastOrNull { it.day == row.latestDay?.toString() }?.let(m::dayNote))
    }
    if (sampleActive) {
        return@withContext TrendsRowsSnapshot(anchor, byMetric, 18, sleepDebtText(-12.0))
    }
    val journal = runCatchingCancellable {
        TrendsAndPhysiologyStore.readJournalDays(context, anchor.minusDays(29).toString(), anchor.toString())
            .map { it.day }.distinct().size
    }.getOrDefault(0)
    val debt = runCatchingCancellable { GooseMetricSeriesLoader.loadSleepDebtLedger(anchor) }
        .getOrNull()?.takeIf { it.balanceText.isNotBlank() }?.let { sleepDebtText(it.balanceMin) }
    TrendsRowsSnapshot(anchor, byMetric, journal, debt)
}

/** Core revision only (the snapshot key ignores dose and food logs), shared by the screen and the prewarm. */
internal fun trendsRowsSnapshotKey(inputs: GooseSnapshotKeyInputs, anchor: LocalDate, today: LocalDate) =
    GooseSnapshotKeys.trends(inputs, anchor.toEpochDay(), today.toEpochDay(), "rows", GooseChartRange.D30.toString(), false)

/** The rows' numbers come from a cached snapshot keyed like the hero's, so a return to the tab paints them at once. */
@Composable
internal fun rememberTrendsRowsSnapshot(viewModel: AppViewModel, anchor: LocalDate): TrendsRowsSnapshot? {
    val context = LocalContext.current
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val zone = ZoneId.of(inputs.zoneId)
    val cache = viewModel.gooseSnapshots
    val key = trendsRowsSnapshotKey(inputs, anchor, com.noop.biohack.logicalDayNow(zone))
    var snapshot by rememberGooseSnapshot<TrendsRowsSnapshot>(cache, key)
    LaunchedEffect(key) {
        snapshot = cache.loadSnapshot(key, approxBytes = TrendsRowsSnapshot::approxBytes) {
            loadTrendsRowsSnapshot(context, viewModel, anchor, inputs.coreRevision, zone)
        }
    }
    // The previous date's rows stay on screen until the new ones arrive: never dashes.
    return snapshot
}

/** One metric row: its reading, its last 14 values and the colour its sparkline draws with. */
internal data class TrendsRowView(
    val metric: GooseMetricKey,
    val value: String,
    val accent: Color,
    val onChart: Boolean,
    val onOpen: () -> Unit,
    val sparkValues: List<Double?> = emptyList(),
)

/** A door under the metric rows to another page. */
internal data class TrendsDoor(val title: String, val trailing: String?, val subtitle: String? = null, val onClick: () -> Unit)

/** "Lowest", "Highest" and the usual range (the day's target for Strain) for the window the chart shows. */
internal fun trendsFigureCells(metric: GooseMetricKey, series: GooseChartSeries, system: UnitSystem, temp: TemperatureUnit): List<GooseStatCell> {
    val stats = series.windowStats ?: GooseChartMath.windowStatsFromPoints(series.points) ?: return emptyList()
    val fmt = { v: Double -> metric.formatValue(v, system = system, temp = temp) }
    val band = series.baselineBand?.let { it.low to it.high } ?: series.perPointBands.lastOrNull { it != null }
    return listOfNotNull(
        GooseStatCell("Lowest", fmt(stats.min)),
        GooseStatCell("Highest", fmt(stats.max)),
        band?.let { GooseStatCell(usualBandName(metric), compactBand(fmt(it.first), fmt(it.second))) },
    )
}

/** "62–78 ms" from "62 ms" and "78 ms": a unit both ends share is said once; anything else stays whole. */
internal fun compactBand(low: String, high: String): String {
    val unit = low.substringAfterLast(' ', "").takeIf { it.isNotEmpty() && it == high.substringAfterLast(' ', "") && !it.first().isDigit() }
    return if (unit != null) "${low.removeSuffix(" $unit")}–${high.removeSuffix(" $unit")} $unit"
    else if (low.endsWith("%") && high.endsWith("%")) "${low.removeSuffix("%")}–$high"
    else "$low–$high"
}

/** "62–78 ms": the personal band the chart draws, from the last point that has one. */
internal fun usualBandText(metric: GooseMetricKey, series: GooseChartSeries, system: UnitSystem, temp: TemperatureUnit): String? {
    val format = { v: Double -> metric.formatValue(v, system = system, temp = temp) }
    val band = series.baselineBand?.let { it.low to it.high }
        ?: series.perPointBands.lastOrNull { it != null }
        ?: return null
    return "${format(band.first)}–${format(band.second)}"
}

/** The shaded band is the person's usual range, except for Strain, where it is the day's target. */
internal fun usualBandName(metric: GooseMetricKey): String = if (metric == GooseMetricKey.Strain) "Target" else "Usual"

/*
 * A row's reading. Sleep debt is the Sleep tab's balance in words; skin temperature is a deviation and says so
 * ("−0.9 °F vs usual"), so it never reads as a body temperature; the rest add their distance from the 7-day baseline.
 */
private fun trendsRowReading(m: GooseMetricKey, s: TrendsRowSummary?, debtBalance: String?, system: UnitSystem, temp: TemperatureUnit): String {
    if (m == GooseMetricKey.SleepDebt && debtBalance != null) return debtBalance
    if (s?.notLoaded == true) return GooseMissing.NotLoaded.text
    val latest = s?.latest ?: run {
        val lastSpark = s?.spark?.filterNotNull()?.lastOrNull()
        return if (lastSpark != null) {
            val prior = if (m == GooseMetricKey.SleepDebt) sleepDebtText(lastSpark) else m.formatValue(lastSpark, system = system, temp = temp)
            "— · prev $prior"
        } else {
            "—"
        }
    }
    if (m == GooseMetricKey.SleepDebt) return sleepDebtText(latest)
    val value = m.formatValue(latest, system = system, temp = temp)
    if (m == GooseMetricKey.SkinTemp && abs(latest) < 20.0) return "$value vs usual"
    val delta = m.formatDelta(s.delta, system, temp)
    val reading = when {
        s.comparisonNotLoaded -> "$value  ${GooseFormatter.comparisonNotLoaded(GooseBaselines.SEVEN_DAY_LABEL)}"
        delta == null || delta == value -> value
        else -> "$value  $delta ${GooseBaselines.SEVEN_DAY_LABEL}"
    }
    return listOfNotNull(reading, s.note).joinToString(" \u00B7 ")
}

/** A row's reading, and for the three rows that have no change from the week before, the core's reason. */
internal fun trendsRowValueText(m: GooseMetricKey, s: TrendsRowSummary?, debtBalance: String?, system: UnitSystem, temp: TemperatureUnit): String {
    val reading = trendsRowReading(m, s, debtBalance, system, temp)
    val why = when (m) {
        GooseMetricKey.SleepDebt -> GooseUncomparedMetric.SleepDebt
        GooseMetricKey.Sri -> GooseUncomparedMetric.SleepConsistency
        GooseMetricKey.Stress -> GooseUncomparedMetric.DaytimeStress
        else -> null
    }
    // A row with no reading says that, and nothing about a change.
    val hasReading = s?.latest != null || (m == GooseMetricKey.SleepDebt && debtBalance != null)
    return if (why == null || !hasReading) reading else "$reading · ${GooseFormatter.noWeekChange(why)}"
}
