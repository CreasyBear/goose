package com.noop.ui.trends

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.noop.core.CoreJournal
import com.noop.core.runCatchingCancellable
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.DayWindow
import com.noop.ui.designsystem.DoseMarks
import com.noop.ui.GooseSnapshotKeyInputs
import com.noop.ui.GooseSnapshotKeys
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.attachDoseMarks
import com.noop.ui.designsystem.chartWindowStats
import com.noop.ui.loadSnapshot
import com.noop.ui.rememberGooseSnapshot
import com.noop.ui.rememberGooseSnapshotKeyInputs
import com.noop.ui.logicalDayNow
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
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
)

internal val EMPTY_TRENDS_ROW = TrendsRowSummary(null, null, null, emptyList())

/** Same window for the headline and the rows, so one metric shows one latest value and one delta everywhere. */
internal fun trendsRowSummary(raw: List<Pair<LocalDate, Double>>, anchor: LocalDate, baseline: Double?): TrendsRowSummary {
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
        delta = baseline?.let { latest.second - it },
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
    val byMetric = GooseMetricKey.trendsSwitcherMetrics.associateWith { m ->
        runCatchingCancellable {
            val raw = GooseMetricSeriesLoader.loadRawHistory(context, viewModel, m, anchor, coreRevision, zone)
            trendsRowSummary(raw, anchor, GooseMetricSeriesLoader.sevenDayBaselineFor(m, raw, anchor))
        }.getOrDefault(EMPTY_TRENDS_ROW)
    }
    val journal = runCatchingCancellable {
        CoreJournal.day(anchor.minusDays(29).toString(), anchor.toString()).orEmpty().map { it.day }.distinct().size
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
    val key = trendsRowsSnapshotKey(inputs, anchor, com.noop.ui.logicalDayNow(zone))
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
    val stats = series.windowStats ?: chartWindowStats(series.points) ?: return emptyList()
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

/** Week chart: weekday names under the bars; thins to every other day at large font scale while keeping Wed visible. */
internal fun withWeekdayTicks(
    series: GooseChartSeries,
    range: GooseChartRange,
    compactForLargeFont: Boolean = false,
): GooseChartSeries {
    if (range != GooseChartRange.D7 || series.points.size > 7) return series
    val style = if (compactForLargeFont) TextStyle.NARROW else TextStyle.SHORT
    val ticks = series.points.mapNotNull { p ->
        p.day?.let { d -> PositionedXTick(p.xFraction, d.dayOfWeek.getDisplayName(style, Locale.getDefault())) }
    }
    if (ticks.isEmpty()) return series
    return series.copy(
        xTicks = ticks,
        showBarValues = false,
    )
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

internal fun usualRangeText(metric: GooseMetricKey, series: GooseChartSeries, system: UnitSystem, temp: TemperatureUnit): String? =
    usualBandText(metric, series, system, temp)?.let { "${usualBandName(metric)} $it" }

/**
 * A row's reading. Sleep debt is the Sleep tab's balance in words; skin temperature is a deviation and says so
 * ("−0.9 °F vs usual"), so it never reads as a body temperature; the rest add their distance from the 7-day baseline.
 */
internal fun trendsRowValueText(m: GooseMetricKey, s: TrendsRowSummary?, debtBalance: String?, system: UnitSystem, temp: TemperatureUnit): String {
    if (m == GooseMetricKey.SleepDebt && debtBalance != null) return debtBalance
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
    return if (delta == null || delta == value) value else "$value  $delta ${GooseBaselines.SEVEN_DAY_LABEL}"
}

/** Under the chart at rest, one plain-words line ("Recovery %, with HRV line · 14d avg 80 ms"). A one-series chart is not labelled. */
internal fun trendsLegendText(metric: GooseMetricKey, series: GooseChartSeries, range: GooseChartRange? = null): String? {
    val second = series.secondaryLabel ?: return null
    val avg = series.restLegendText?.takeIf { it.startsWith("$second ") && it.endsWith(" avg") }
        ?.removePrefix("$second ")?.removeSuffix(" avg")?.takeIf { it.isNotBlank() }
    val primary = if (metric == GooseMetricKey.Charge) "${GooseGlossary.RECOVERY} %" else metric.shortLabel
    val base = "$primary, with $second line"
    return if (avg != null && range != null) "$base · ${range.label.lowercase(Locale.US)} avg $avg" else if (avg != null) "$base · avg $avg" else base
}

/** Attaches dose marks with a clean mark-lane label and keeps [baseLegend] single-line. */
internal fun withCleanDoseMarks(series: GooseChartSeries, doseMarks: DoseMarks?, baseLegend: String?): GooseChartSeries {
    val attached = attachDoseMarks(series, doseMarks)
    val markers = if (attached.entryMarks.isNotEmpty() && attached.markers.isEmpty()) {
        listOf(ChartMarker(fraction = attached.entryMarks.first().fraction, instantS = 0L, label = GooseGlossary.DOSES))
    } else {
        attached.markers
    }
    return attached.copy(markers = markers, restLegendText = baseLegend)
}

/** "26 Nov – 2 Dec": the window the chart covers, used under a one-series chart. */
internal fun trendsSpanText(series: GooseChartSeries, dates: GooseDateFormats = GooseMetricSeriesLoader.tickDates): String? {
    val w = series.canonicalDaily?.window?.takeIf { it.isValid } ?: return null
    return dates.dateRange(w.start, w.endExclusive.minusDays(1))
}

/** "Nov '25": a month across a year boundary. */
private fun shortMonthYear(d: LocalDate): String =
    "${d.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())} '${"%02d".format(d.year % 100)}"

/**
 * The date span beside the headline: the exact calendar bounds when zoomed into an older bucket
 * ("18 NOV – 24 NOV"), or the day count on the long "All" window ("900D WINDOW"). Null on an ordinary window.
 */
internal fun formatTrendsWindowCaption(
    range: GooseChartRange,
    anchorDate: LocalDate,
    window: DayWindow?,
    isZoomed: Boolean,
    dates: GooseDateFormats = GooseMetricSeriesLoader.tickDates,
): String? {
    val start: LocalDate
    val end: LocalDate
    if (window != null && window.isValid) {
        start = window.start
        end = window.endExclusive.minusDays(1)
    } else if (range == GooseChartRange.ALL) {
        return null
    } else {
        start = anchorDate.minusDays((range.days - 1L).coerceAtLeast(0L))
        end = anchorDate
    }

    val spanDays = window?.dayCount ?: (java.time.temporal.ChronoUnit.DAYS.between(start, end).toInt() + 1)
    if (range == GooseChartRange.ALL && !isZoomed && spanDays >= 180) {
        return "${spanDays}D WINDOW"
    }
    if (!isZoomed && range != GooseChartRange.ALL) {
        return null
    }
    val label = if (start.year == end.year) { d: LocalDate -> dates.dayMonth(d) } else { d: LocalDate -> shortMonthYear(d) }
    return "${label(start).uppercase(Locale.getDefault())} – ${label(end).uppercase(Locale.getDefault())}"
}

/** Distinct `(displayName, color)` legend entries for dose marks drawn on a wearable time chart. */
internal fun extractCompoundLegendEntries(
    doseMarks: DoseMarks?,
    tokens: com.noop.ui.designsystem.GooseTokens,
): List<Pair<String, Color>> {
    if (doseMarks == null || doseMarks.isEmpty) return emptyList()
    val seen = LinkedHashSet<String>()
    return doseMarks.dosesByDay.values.asSequence().flatten().mapNotNull { dose ->
        val canonical = GooseGlossary.resolveCanonicalCompoundId(dose.compoundId) ?: dose.compoundId
        if (seen.add(canonical)) {
            GooseGlossary.formatCompoundName(dose.compoundId, dose.compoundName) to
                GooseCompoundColors.forCompound(canonical, tokens)
        } else null
    }.toList()
}

/** Compact inline colour + compound-name legend shown below Trends and Metric History charts whenever dose dots appear. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompoundDoseLegend(
    doseMarks: DoseMarks?,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val entries = remember(doseMarks, tokens) { extractCompoundLegendEntries(doseMarks, tokens) }
    if (entries.isEmpty()) return
    FlowRow(
        modifier = modifier.fillMaxWidth().padding(top = GooseSpacing.S4),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        entries.forEach { (name, color) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                Box(Modifier.size(GooseSpacing.S8).background(color, GooseShapes.Subtle))
                Text(name, style = GooseType.Caption.copy(color = tokens.contentSecondary))
            }
        }
    }
}
