package com.noop.ui.trends

import android.content.Context
import com.noop.analytics.ChargeChallengerSummary
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.RestTraitLookup
import com.noop.core.CoreMetricDetail
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreStoredInputs
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DayWindow
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.recovery.VitalRangeMath
import com.noop.ui.goose.PositionedXTick
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * IO-layer loader for multi-horizon metrics, personal ranges, W5.2 shadow diagnostics,
 * W5.4 Charge provenance, dated Sleep Balance/Debt, and `CoreMetricDetail.insights`.
 * Blocking core calls run strictly on `Dispatchers.IO` from callers.
 */
object GooseMetricSeriesLoader {

    internal val tickDates = GooseDateFormats(is24Hour = true)

    internal data class DailyCacheKey(
        val metric: GooseMetricKey,
        val day: String,
        val revision: Long,
        val personalStressBaseline: Boolean = false,
    )

    internal fun stressCacheKey(day: String, revision: Long, personalStressBaseline: Boolean): DailyCacheKey =
        DailyCacheKey(GooseMetricKey.Stress, day, revision, personalStressBaseline = personalStressBaseline)

    // Bounded in-memory cache for expensive per-day RPCs (Stress & SRI over 7D/14D/30D).
    internal val perDayValueCache = ConcurrentHashMap<DailyCacheKey, Double>()
    internal val perDayMissCache = ConcurrentHashMap<DailyCacheKey, Boolean>()

    internal fun formatSleepDebtSigned(minutes: Double): String {
        if (!minutes.isFinite() || abs(minutes) < 1.0) return "0m"
        return "${if (minutes >= 0.0) "+" else "−"}${formatSleepDebtDuration(abs(minutes))}"
    }

    internal fun formatSleepDebtDuration(minutes: Double): String {
        if (!minutes.isFinite()) return "—"
        val m = minutes.roundToInt().coerceAtLeast(0)
        return if (m < 60) "${m}m" else "${m / 60}h ${m % 60}m"
    }

    /** The unit preferences baked into a built series, for the snapshot key: a unit change must not reuse a cached chart. */
    fun displayUnitsKey(context: Context): String =
        "${UnitPrefs.temperature(context)}/${UnitPrefs.system(context)}/${UnitPrefs.distanceSystem(context)}"

    /** The unit system a metric is printed in, so the chart, the headline and the rows read the same figure. */
    fun unitSystemFor(context: Context, metric: GooseMetricKey): UnitSystem = when (metric) {
        GooseMetricKey.Distance -> UnitPrefs.distanceSystem(context)
        GooseMetricKey.Weight -> UnitPrefs.system(context)
        else -> UnitSystem.METRIC
    }

    /** The core's sleep-debt ledger as of [date], the one the Sleep tab, Trends and the history page all quote. */
    suspend fun loadSleepDebtLedger(date: LocalDate): CoreSleepDebt.Ledger? = withContext(ioDispatcher) {
        runCatchingCancellable { CoreSleepDebt.read(from = date) }.getOrNull()?.asOf(date)
    }

    /** The Sleep debt series: the core ledger's running balance at the end of each day up to [anchor]. */
    internal fun sleepDebtPoints(ledger: CoreSleepDebt.Ledger?, anchor: LocalDate): List<CoreRead.Point> =
        ledger?.asOf(anchor)?.balanceByDay.orEmpty().map { CoreRead.Point(it.day, it.balanceMin) }

    internal suspend fun loadSleepNeedMap(
        viewModel: AppViewModel,
        fromIso: String,
        toIso: String,
    ): Map<String, Double> {
        val strap = viewModel.activeStrapId
        val rows = runCatchingCancellable {
            viewModel.repo.metricSeriesComputedUnion(strap, RestTraitLookup.NEED_KEY, fromIso, toIso)
        }.getOrNull().orEmpty().ifEmpty {
            val computedId = if (strap.endsWith("-noop")) strap else "$strap-noop"
            runCatchingCancellable { CoreStoredInputs.metricSeries(computedId, RestTraitLookup.NEED_KEY, fromIso, toIso) }.getOrNull().orEmpty()
        }
        return rows.mapNotNull { r ->
            if (!r.value.isFinite() || r.value <= 0.0) null else r.day to r.value
        }.toMap()
    }

    data class SleepStageDayStack(
        val day: LocalDate,
        val deepMin: Double,
        val remMin: Double,
        val lightMin: Double,
        val deepKnown: Boolean = true,
        val remKnown: Boolean = true,
        val lightKnown: Boolean = true,
    )

    data class ShadowDiagnostics(
        val hrvLtRmssd: List<Pair<LocalDate, Double>> = emptyList(),
        val rhrLow5: List<Pair<LocalDate, Double>> = emptyList(),
        val rhrLow30: List<Pair<LocalDate, Double>> = emptyList(),
        val latestArtefactFrac: Double? = null,
        val latestEctopicCount: Int? = null,
        val latestMissedCount: Int? = null,
        val latestExtraCount: Int? = null,
        val latestMaskCoverage: Double? = null,
        val lnRmssd7v60ByDay: Map<LocalDate, ChargeChallengerSummary.LnRmssd7v60> = emptyMap(),
    )

    data class LoadedMetricDetail(
        val metric: GooseMetricKey,
        val range: GooseChartRange,
        val anchorDate: LocalDate,
        val series: GooseChartSeries,
        val rawHistory: List<Pair<LocalDate, Double>>,
        val provenanceByDay: Map<LocalDate, ChargeProvenance>,
        val vitalRange: VitalRangeMath.VitalRangeSummary?,
        val insights: CoreMetricDetail.Insights?,
        val shadow: ShadowDiagnostics,
        val sleepDebtLedger: CoreSleepDebt.Ledger?,
        val sleepStageStacks: List<SleepStageDayStack>,
        val spo2TagByDay: Map<LocalDate, String>,
        val includesShadow: Boolean = false,
        val personalStressBaseline: Boolean = false,
        /** `GooseBaselines.SEVEN_DAY_LABEL` baseline for the latest day of [rawHistory]; null when unknown. */
        val sevenDayBaseline: Double? = null,
    )

    /**
     * The 7-day baseline for the latest day of [raw] at [anchor], in the units [raw] is in. A metric the core reads
     * asks `GooseBaselines` for that series; SpO2 (merged with Health Connect) and metrics built elsewhere
     * (workouts, burn, sleep debt) use the same definition over [raw].
     */
    suspend fun sevenDayBaselineFor(metric: GooseMetricKey, raw: List<Pair<LocalDate, Double>>, anchor: LocalDate): Double? {
        val latestDay = raw.filter { !it.first.isAfter(anchor) && it.second.isFinite() }.maxOfOrNull { it.first } ?: return null
        return if (metric.coreReadMetric != null && metric != GooseMetricKey.SpO2) {
            GooseBaselines.sevenDayBaseline(metric, latestDay)
        } else {
            GooseBaselines.sevenDayBaseline(raw, latestDay)
        }
    }

    /**
     * Raw daily values only (no chart series, bands, provenance or stage stacks): what a list row needs.
     * Hops to IO itself; the headline and the rows read the same points, so their numbers agree.
     */
    suspend fun loadRawHistory(
        context: Context,
        viewModel: AppViewModel,
        metric: GooseMetricKey,
        anchorDate: LocalDate,
        revision: Long,
        zone: ZoneId,
        days: Long = 30L,
    ): List<Pair<LocalDate, Double>> = withContext(ioDispatcher) {
        CoreRead.open(context)
        val from = anchorDate.minusDays(days)
        val fromIso = from.toString()
        val toIso = anchorDate.toString()
        val recentDays = viewModel.recentDays.value
        val points: List<CoreRead.Point> = if (metric == GooseMetricKey.SleepDebt) {
            sleepDebtPoints(runCatchingCancellable { CoreSleepDebt.read(from = from) }.getOrNull(), anchorDate)
        } else {
            val base = loadRawPoints(
                metric, GooseChartRange.D30, anchorDate, fromIso, toIso, recentDays, revision, zone,
                NoopPrefs.stressPersonalBaseline(context),
            )
            if (metric == GooseMetricKey.SpO2) {
                mergeHealthConnectSpo2Points(base, GooseSpo2Data.loadHealthConnectSpo2ByDay(viewModel, fromIso, toIso), recentDays)
            } else base
        }
        points.mapNotNull { pt ->
            if (!pt.value.isFinite()) return@mapNotNull null
            runCatchingCancellable { LocalDate.parse(pt.day) }.getOrNull()?.let { d ->
                if (!d.isAfter(anchorDate)) d to pt.value else null
            }
        }.sortedBy { it.first }
    }


    suspend fun loadMetricDetail(
        context: Context,
        viewModel: AppViewModel,
        metric: GooseMetricKey,
        range: GooseChartRange,
        anchorDate: LocalDate,
        revision: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        includeOverlayHrvForCharge: Boolean = false,
        includeInsights: Boolean = true,
        includeShadow: Boolean = false,
        dates: GooseDateFormats = tickDates,
    ): LoadedMetricDetail = withContext(ioDispatcher) {
        loadMetricDetailOnIo(context, viewModel, metric, range, anchorDate, revision, zone, includeOverlayHrvForCharge, includeInsights, includeShadow, dates)
    }

    fun buildChartSeries(
        metric: GooseMetricKey,
        range: GooseChartRange,
        anchorDate: LocalDate,
        zone: ZoneId,
        revision: Long,
        rawPoints: List<CoreRead.Point>,
        rawHistory: List<Pair<LocalDate, Double>>,
        secondaryRawPoints: List<CoreRead.Point> = emptyList(),
        provByDay: Map<LocalDate, ChargeProvenance> = emptyMap(),
        vitalRange: VitalRangeMath.VitalRangeSummary? = null,
        spo2TagByDay: Map<LocalDate, String> = emptyMap(),
        sourceIdentity: String = "core",
        personalStressBaseline: Boolean = false,
        system: UnitSystem = UnitSystem.METRIC,
        strainTargetCharge: Double? = null,
        temp: TemperatureUnit = TemperatureUnit.CELSIUS,
        dates: GooseDateFormats = tickDates,
    ): GooseChartSeries = buildMetricChartSeries(
        metric, range, anchorDate, zone, revision, rawPoints, rawHistory, secondaryRawPoints, provByDay, vitalRange,
        spo2TagByDay, sourceIdentity, personalStressBaseline, system, strainTargetCharge, temp, dates,
    )

    internal fun computeDisplayWindow(
        range: GooseChartRange,
        anchorDate: LocalDate,
        rawHistory: List<Pair<LocalDate, Double>>,
    ): DayWindow {
        val endExcl = anchorDate.plusDays(1)
        val start = when (range) {
            GooseChartRange.D7 -> anchorDate.minusDays(6)
            GooseChartRange.D14 -> anchorDate.minusDays(13)
            GooseChartRange.D30 -> anchorDate.minusDays(29)
            GooseChartRange.D90 -> anchorDate.minusDays(89)
            GooseChartRange.Y1 -> endExcl.minusYears(1)
            GooseChartRange.ALL -> rawHistory.firstOrNull()?.first ?: anchorDate.minusDays(29)
        }
        return DayWindow(start, endExcl)
    }

    internal fun buildXTicks(
        points: List<ChartPoint>,
        range: GooseChartRange,
        dates: GooseDateFormats = tickDates,
    ): List<PositionedXTick> {
        if (points.isEmpty()) return emptyList()
        if (range == GooseChartRange.D7 && points.size <= 7) {
            return points.map { PositionedXTick(it.xFraction, it.xKey) }
        }
        val count = minOf(5, points.size)
        if (count == 1) {
            val p = points.first()
            return listOf(PositionedXTick(p.xFraction, p.day?.let { dates.dayMonth(it) } ?: p.xKey))
        }
        val indices = (0 until count).map { i ->
            ((i.toDouble() / (count - 1).toDouble()) * points.lastIndex).roundToInt().coerceIn(0, points.lastIndex)
        }.distinct()
        return indices.map { idx ->
            val p = points[idx]
            // A single day is labelled in the phone's date order, like the page header; a bucket keeps its own label.
            val day = p.day?.takeIf { p.endDay == null || p.endDay == it }
            PositionedXTick(p.xFraction, day?.let { dates.dayMonth(it) } ?: p.xKey)
        }
    }

    internal fun mergeHealthConnectSpo2Points(
        basePoints: List<CoreRead.Point>,
        hcSpo2ByDay: Map<String, Double>,
        recentDays: List<DailyMetric> = emptyList(),
    ): List<CoreRead.Point> {
        if (hcSpo2ByDay.isEmpty()) return basePoints
        val calibratedStrapDays = recentDays
            .asSequence()
            .filter { it.deviceId.endsWith("-noop") && it.spo2Pct != null && it.spo2Pct.isFinite() && it.spo2Pct in 50.0..100.0 }
            .mapTo(HashSet()) { it.day }
        val byDay = LinkedHashMap<String, Double>(basePoints.size + hcSpo2ByDay.size)
        for (pt in basePoints) {
            if (pt.value.isFinite()) {
                byDay[pt.day] = pt.value
            }
        }
        for ((dayIso, hcVal) in hcSpo2ByDay) {
            if (hcVal.isFinite() && hcVal in 50.0..100.0 && dayIso !in calibratedStrapDays) {
                byDay[dayIso] = hcVal
            }
        }
        return byDay.entries
            .sortedBy { it.key }
            .map { (dayIso, value) -> CoreRead.Point(dayIso, value) }
    }

    internal fun resolveSpo2TagsByDay(
        recentDays: List<DailyMetric>,
        hcSpo2ByDay: Map<String, Double>,
    ): Map<LocalDate, String> {
        val dmByDay = recentDays.associateBy { it.day }
        val candidateDays = LinkedHashSet<String>(recentDays.size + hcSpo2ByDay.size)
        for (dm in recentDays) candidateDays.add(dm.day)
        for (dayIso in hcSpo2ByDay.keys) candidateDays.add(dayIso)
        val out = LinkedHashMap<LocalDate, String>()
        for (dayIso in candidateDays) {
            val d = runCatchingCancellable { LocalDate.parse(dayIso) }.getOrNull() ?: continue
            // An archive day prints the glossary's source word, never the storage name.
            val resolved = GooseSpo2Data.resolveDaySpo2(dayIso, dmByDay[dayIso], hcSpo2ByDay)
            val tag = if (resolved is GooseSpo2Data.ResolvedDaySpo2.WhoopCsv) "IMPORTED" else resolved.metricDrilldownTag ?: continue
            out[d] = tag
        }
        return out
    }
}

/** The worker dispatcher for this package's blocking core reads, named once. */
internal val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO
