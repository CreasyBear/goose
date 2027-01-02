package com.noop.ui.trends

import com.noop.ui.trends.GooseBaselines
import com.noop.domain.ChartPoint
import com.noop.domain.DayWindow
import com.noop.domain.PositionedXTick

import android.content.Context
import com.noop.analytics.ChargeChallengerSummary
import com.noop.core.runCatchingCancellable
import com.noop.data.CoreChargeProvenanceRecord
import com.noop.data.CoreMetricInsights
import com.noop.data.CoreReadPoint
import com.noop.data.CoreSleepDebtLedger
import com.noop.data.DailyMetric
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.recovery.VitalBandsBridge
import java.time.LocalDate
import java.time.ZoneId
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

    internal val tickDates = GooseDateFormats()

    internal data class DailyCacheKey(
        val metric: GooseMetricKey,
        val day: String,
        val revision: Long,
        val personalStressBaseline: Boolean = false,
    )

    internal fun stressCacheKey(day: String, revision: Long, personalStressBaseline: Boolean): DailyCacheKey =
        DailyCacheKey(GooseMetricKey.Stress, day, revision, personalStressBaseline = personalStressBaseline)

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
    suspend fun loadSleepDebtLedger(date: LocalDate): CoreSleepDebtLedger? =
        TrendsAndPhysiologyStore.readSleepDebtLedger(date)?.asOf(date)

    /** The Sleep debt series: the core ledger's running balance at the end of each day up to [anchor]. */
    internal fun sleepDebtPoints(ledger: CoreSleepDebtLedger?, anchor: LocalDate): List<CoreReadPoint> =
        ledger?.asOf(anchor)?.balanceByDay.orEmpty().map { CoreReadPoint(it.day, it.balanceMin) }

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
        val provenanceByDay: Map<LocalDate, CoreChargeProvenanceRecord>,
        val vitalRange: VitalBandsBridge.VitalRangeSummary?,
        val insights: CoreMetricInsights?,
        val shadow: ShadowDiagnostics,
        val sleepDebtLedger: CoreSleepDebtLedger?,
        val sleepStageStacks: List<SleepStageDayStack>,
        /** The window's mean minutes of Deep, REM and Light, which are the core's. */
        val stageAverages: Triple<Double?, Double?, Double?> = Triple(null, null, null),
        /** The core's rolling week by day, for the last 90 days of a metric it draws one for. */
        val coreRolling7: Map<LocalDate, Double> = emptyMap(),
        val spo2TagByDay: Map<LocalDate, String>,
        val includesShadow: Boolean = false,
        val personalStressBaseline: Boolean = false,
        /** `GooseBaselines.SEVEN_DAY_LABEL` baseline for the latest day of [rawHistory]; null when unknown. */
        val sevenDayBaseline: Double? = null,
        /** The days [sevenDayBaseline] leaves out could not be read, so there is none. */
        val comparisonNotLoaded: Boolean = false,
        /** The days of [rawHistory] that are not over: left out of every average. */
        val openDays: Set<LocalDate> = emptySet(),
        /** [GooseMetricKey.dayNote] by day. */
        val noteByDay: Map<LocalDate, String> = emptyMap(),
    )

    /**
     * The 7-day baseline for the latest day of [raw] at [anchor], in the units [raw] is in: the core's mean of the seven
     * days before it.
     */
    suspend fun sevenDayBaselineFor(
        metric: GooseMetricKey,
        raw: List<Pair<LocalDate, Double>>,
        anchor: LocalDate,
    ): GooseBaselines.CoreMean {
        val latestDay = raw.filter { !it.first.isAfter(anchor) && it.second.isFinite() }.maxOfOrNull { it.first }
            ?: return GooseBaselines.CoreMean(null)
        return GooseBaselines.weekMean(metric, raw, latestDay)
    }

    /**
     * Raw daily values only (no chart series, bands, provenance or stage stacks): what a list row needs.
     * Hops to IO itself; the headline and the rows read the same points, so their numbers agree.
     */
    internal fun sampleMetricPoints(
        fixture: com.noop.ui.today.SampleDayFixture,
        metric: GooseMetricKey,
        from: LocalDate,
        to: LocalDate,
    ): List<CoreReadPoint> = fixture.days
        .asSequence()
        .filter { !it.date.isBefore(from) && !it.date.isAfter(to) }
        .mapNotNull { rec ->
            val value: Double? = when (metric) {
                GooseMetricKey.Charge -> rec.charge
                GooseMetricKey.Hrv -> rec.hrv
                GooseMetricKey.RestingHr -> rec.restingHr.toDouble()
                GooseMetricKey.SleepMinutes -> rec.sleepMinutes
                GooseMetricKey.SleepEfficiency -> rec.efficiency
                GooseMetricKey.DeepMinutes -> rec.deepMinutes
                GooseMetricKey.RemMinutes -> rec.remMinutes
                GooseMetricKey.LightMinutes -> rec.lightMinutes
                GooseMetricKey.SleepDebt, GooseMetricKey.Sri, GooseMetricKey.Weight -> null
                GooseMetricKey.Midsleep -> null
                GooseMetricKey.Strain -> rec.effort
                GooseMetricKey.Steps -> rec.steps.toDouble()
                GooseMetricKey.CaloriesBurned -> rec.effort * 58.0 + 1650.0
                GooseMetricKey.ActiveMinutes -> rec.workouts.sumOf { ((it.endTs - it.startTs) / 60.0) }
                GooseMetricKey.Distance -> com.noop.ui.strain.workoutDistanceKm(rec.workouts)
                GooseMetricKey.WorkoutMinutes -> rec.workouts.sumOf { ((it.endTs - it.startTs) / 60.0) }
                GooseMetricKey.PeakStrain -> com.noop.domain.GooseLogic.effortToWhoopStrain(com.noop.ui.strain.peakWorkoutEffort(rec.workouts))
                GooseMetricKey.Stress -> com.noop.corebridge.MetricHistoryAdapter.daytimeStress(rec.daytimeStressMean)
                GooseMetricKey.SkinTemp -> rec.skinTempDev
                GooseMetricKey.RespRate -> rec.respRate
                GooseMetricKey.SpO2 -> rec.spo2
            }
            value?.takeIf { it.isFinite() }?.let { CoreReadPoint(rec.dayIso, it, source = "sample") }
        }
        .toList()

    /** [loadDayPoints] of the finished days: what an average or a comparison of periods is taken over. */
    suspend fun loadRawHistory(
        context: Context,
        viewModel: AppViewModel,
        metric: GooseMetricKey,
        anchorDate: LocalDate,
        revision: Long,
        zone: ZoneId,
        days: Long = 30L,
    ): List<Pair<LocalDate, Double>> =
        loadDayPoints(context, viewModel, metric, anchorDate, revision, zone, days)
            .filterNot { it.isOpen }
            .map { LocalDate.parse(it.day) to it.value }

    /** One point a day up to [anchorDate], oldest first, with the core's open flag and source. */
    suspend fun loadDayPoints(
        context: Context,
        viewModel: AppViewModel,
        metric: GooseMetricKey,
        anchorDate: LocalDate,
        revision: Long,
        zone: ZoneId,
        days: Long = 30L,
    ): List<CoreReadPoint> = withContext(ioDispatcher) {
        require(days in 1L..3650L)
        val first = anchorDate.minusDays(days - 1)
        readDailySeries(context, viewModel, metric, GooseChartRange.D30, first, anchorDate,
            zone, NoopPrefs.stressPersonalBaseline(context)).points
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
        rawPoints: List<CoreReadPoint>,
        rawHistory: List<Pair<LocalDate, Double>>,
        secondaryRawPoints: List<CoreReadPoint> = emptyList(),
        provByDay: Map<LocalDate, CoreChargeProvenanceRecord> = emptyMap(),
        vitalRange: VitalBandsBridge.VitalRangeSummary? = null,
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
            GooseChartRange.D14, GooseChartRange.D21 -> anchorDate.minusDays(range.days - 1)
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
        basePoints: List<CoreReadPoint>,
        hcSpo2ByDay: Map<String, Double>,
        recentDays: List<DailyMetric> = emptyList(),
    ): List<CoreReadPoint> {
        if (hcSpo2ByDay.isEmpty()) return basePoints
        val rowsByDay = recentDays.associateBy { it.day }
        val byDay = basePoints.associateByTo(LinkedHashMap()) { it.day }
        for (dayIso in hcSpo2ByDay.keys) {
            // A point already chosen by the core may be a canonical import or Apple Health.
            if (dayIso in byDay) continue
            val resolved = GooseSpo2Data.resolveDaySpo2(dayIso, rowsByDay[dayIso], hcSpo2ByDay)
            val pct = resolved.spo2Pct ?: continue
            byDay[dayIso] = CoreReadPoint(dayIso, pct, source = resolved.metricDrilldownTag)
        }
        return byDay.values.sortedBy { it.day }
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
