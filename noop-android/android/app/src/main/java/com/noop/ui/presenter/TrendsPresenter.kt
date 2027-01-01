package com.noop.ui.presenter

import com.noop.domain.GooseLogic
import com.noop.data.CoreReadPoint
import com.noop.data.CoreReadMetric
import android.content.Context
import androidx.compose.ui.unit.dp
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreGooseSpacetime
import com.noop.core.CoreGooseWire
import com.noop.core.Float32Base64
import com.noop.data.BiomarkerIntervalDto
import com.noop.data.ProgramPhaseBandDto
import com.noop.data.SimilarDayMatchDto
import com.noop.data.TrendMetric
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.TrendsDto
import com.noop.domain.GooseSessionClocks
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PhaseLockNight
import com.noop.ui.designsystem.PhaseLockResult
import com.noop.ui.designsystem.PhaseLockTrigger
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.glossary.GooseGlossary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

data class TrendLaneBaselineIqr(
    val q25: Double,
    val q75: Double,
    val supportDays: Int,
)

data class TrendPeltMarker(
    val laneId: String,
    val dayIndex: Int,
    val deltaLabel: String,
)

data class TrendsSummaryRowData(
    val latest: Double?,
    val latestDay: LocalDate?,
    val delta: Double?,
    val spark: List<Double?>,
    /** The days left out of the two weeks could not be read, so there is no [delta]. */
    val comparisonNotLoaded: Boolean = false,
)

/**
 * Presenter & Core-14 view-model builder for M4 `TrendsExplorer`, `AlignedNightsDetail`, and `MetricHistory`.
 *
 * Lives in `com.noop.ui.presenter` without Material, Graphics/Shapes, or `com.noop.ui.goose` widget imports; all
 * Core/DB reads delegate off-main through [TrendsAndPhysiologyStore].
 */
object TrendsPresenter {

    const val HOURS_BEFORE_TRIGGER_MS: Long = -3L * 3_600_000L
    const val HOURS_AFTER_TRIGGER_MS: Long = 8L * 3_600_000L

    fun dayEpochMs(day: LocalDate, zone: ZoneId): Long =
        day.atTime(12, 0).atZone(zone).toEpochSecond() * 1000L

    fun dayDomainMs(days: List<LocalDate>, zone: ZoneId, nowEpochSec: Long? = null): LongRange {
        if (days.isEmpty()) {
            val nowMs = (nowEpochSec ?: GooseSessionClocks.current().nowSec()) * 1_000L
            return (nowMs - 86_400_000L)..nowMs
        }
        val first = dayEpochMs(days.first(), zone)
        val last = dayEpochMs(days.last(), zone).coerceAtLeast(first + 86_400_000L)
        return first..last
    }

    fun buildTrendsInputs(
        rawByMetricId: Map<String, List<Pair<LocalDate, Double>>>,
        anchor: LocalDate,
        zone: ZoneId,
        nowEpochSec: Long = anchor.atTime(12, 0).atZone(zone).toEpochSecond(),
        doses: List<CoreGooseWire.DoseRecord> = emptyList(),
        mealEpochsSec: List<Long> = emptyList(),
        customCompounds: List<PkCompoundSpec> = emptyList(),
        compoundOverrides: List<CoreGooseWire.CompoundOverride> = emptyList(),
        biomarkerDeltas: List<BiomarkerIntervalDto> = emptyList(),
        similarDayMatches: List<SimilarDayMatchDto> = emptyList(),
        programPhaseBandsByCompound: Map<String, List<ProgramPhaseBandDto>> = emptyMap(),
        /** `read.series` for the same days, by metric: which days are not over and whose each score is. */
        coreSeries: Map<CoreReadMetric, Map<String, CoreReadPoint>> = emptyMap(),
    ): CoreGooseWire.TrendsInputs {
        val allDates = rawByMetricId.values.flatten().map { it.first }.distinct().sorted()
        val seriesByDay = rawByMetricId.mapValues { (_, list) -> list.toMap() }
        val days = allDates.map { date ->
            fun point(metric: CoreReadMetric) = coreSeries[metric]?.get(date.toString())
            val nightIsOpen = NIGHT_SERIES.any { point(it)?.isOpen == true }
            CoreGooseWire.TrendsInputs.Day(
                dayIso = date.toString(),
                hrvMs = seriesByDay["Hrv"]?.get(date),
                restingHrBpm = seriesByDay["RestingHr"]?.get(date),
                sleepMinutes = seriesByDay["SleepMinutes"]?.get(date),
                // A score is the core's point, number and source together; sample data has no series and keeps its own.
                recoveryPct = if (CoreReadMetric.Charge in coreSeries) {
                    point(CoreReadMetric.Charge)?.value
                } else seriesByDay["Charge"]?.get(date),
                dayStrain = if (CoreReadMetric.Effort in coreSeries) {
                    GooseLogic.effortToWhoopStrain(point(CoreReadMetric.Effort)?.value)
                } else seriesByDay["Strain"]?.get(date),
                spo2Pct = seriesByDay["SpO2"]?.get(date),
                sleepEfficiencyPct = seriesByDay["SleepEfficiency"]?.get(date),
                deepMinutes = seriesByDay["DeepMinutes"]?.get(date),
                remMinutes = seriesByDay["RemMinutes"]?.get(date),
                skinTempC = seriesByDay["SkinTemp"]?.get(date),
                respRateBpm = seriesByDay["RespRate"]?.get(date),
                strainIsOpen = point(CoreReadMetric.Effort)?.isOpen == true,
                nightIsOpen = nightIsOpen,
                recoverySource = point(CoreReadMetric.Charge)?.source,
                strainSource = point(CoreReadMetric.Effort)?.source,
            )
        }
        return CoreGooseWire.TrendsInputs(
            zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec)),
            endDayIso = anchor.toString(),
            days = days,
            doses = doses,
            mealEpochsSec = mealEpochsSec,
            customCompounds = customCompounds,
            compoundOverrides = compoundOverrides,
            biomarkerDeltas = biomarkerDeltas,
            similarDayMatches = similarDayMatches,
            programPhaseBandsByCompound = programPhaseBandsByCompound,
        )
    }

    /** The night's measurements: one of them open means the night is. */
    private val NIGHT_SERIES = listOf(CoreReadMetric.Hrv, CoreReadMetric.RestingHr, CoreReadMetric.SleepMinutes)

    private suspend fun coreSeries(context: Context, days: List<LocalDate>): Map<CoreReadMetric, Map<String, CoreReadPoint>> {
        if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) return emptyMap()
        TrendsAndPhysiologyStore.openCoreRead(context)
        val from = days.minOrNull()?.toString() ?: return emptyMap()
        val to = days.max().toString()
        return (NIGHT_SERIES + CoreReadMetric.Charge + CoreReadMetric.Effort).associateWith { metric ->
            TrendsAndPhysiologyStore.readSeries(metric, from, to).associateBy { it.day }
        }
    }

    data class Window(
        val snapshot: TrendsDto,
        val days: List<CoreGooseWire.TrendsInputs.Day>,
        val openNights: Set<LocalDate>,
        val openStrain: Set<LocalDate>,
    )

    suspend fun loadTrendsSnapshot(
        context: Context,
        rawByMetricId: Map<String, List<Pair<LocalDate, Double>>>,
        anchor: LocalDate,
        zone: ZoneId,
        nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
    ): TrendsDto? = loadWindow(context, rawByMetricId, anchor, zone, nowEpochSec)?.snapshot

    suspend fun loadWindow(
        context: Context,
        rawByMetricId: Map<String, List<Pair<LocalDate, Double>>>,
        anchor: LocalDate,
        zone: ZoneId,
        nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
    ): Window? {
        val extras = TrendsAndPhysiologyStore.loadTrendsBundleInputs(context, anchor, zone, nowEpochSec)
        val inputs = buildTrendsInputs(
            rawByMetricId = rawByMetricId,
            anchor = anchor,
            zone = zone,
            nowEpochSec = nowEpochSec,
            doses = extras.doses,
            mealEpochsSec = extras.mealEpochsSec,
            customCompounds = extras.customCompounds,
            compoundOverrides = extras.compoundOverrides,
            biomarkerDeltas = extras.biomarkerDeltas,
            programPhaseBandsByCompound = extras.programPhaseBandsByCompound,
            coreSeries = coreSeries(context, rawByMetricId.values.flatten().map { it.first }),
        )
        val snapshot = TrendsAndPhysiologyStore.loadTrendsSnapshot(context, inputs) ?: return null
        return Window(snapshot, inputs.days,
            inputs.days.filter { it.nightIsOpen }.map { LocalDate.parse(it.dayIso) }.toSet(),
            inputs.days.filter { it.strainIsOpen }.map { LocalDate.parse(it.dayIso) }.toSet())

    }

    /**
     * The rows `goose.trends` answers. Sleep debt, sleep consistency and daytime stress are not among them: no day of them is
     * stored, so there is no change to show.
     */
    fun coversMetric(metricId: String): Boolean = metricId == "SpO2" || wireMetric(metricId) != null || wireMeasure(metricId) != null

    private fun wireMeasure(metricId: String): String? = when (metricId) {
        "SleepEfficiency" -> "SLEEP_EFFICIENCY"
        "DeepMinutes" -> "DEEP_SLEEP"
        "RemMinutes" -> "REM_SLEEP"
        "SkinTemp" -> "SKIN_TEMP"
        "RespRate" -> "RESP_RATE"
        else -> null
    }

    private fun wireMetric(metricId: String): TrendMetric? = when (metricId) {
        "Charge" -> TrendMetric.RECOVERY
        "SleepMinutes" -> TrendMetric.SLEEP
        "Hrv" -> TrendMetric.HRV
        "RestingHr" -> TrendMetric.RESTING_HR
        "Strain" -> TrendMetric.STRAIN
        else -> null
    }

    /** The core's mean of the seven days that end on the day it was asked for. */
    fun weekMean(core: TrendsDto, metricId: String): Double? {
        if (metricId == "SpO2") return core.spo2Summary?.last7Mean
        wireMeasure(metricId)?.let { measure -> return core.measures.firstOrNull { it.metric == measure }?.last7Mean }
        return core.summaries.firstOrNull { it.metric == wireMetric(metricId) }?.last7Mean
    }

    /** The core's rolling week of a metric by day, for the 90 days it sends: a line on its chart. */
    fun rollingWeek(core: TrendsDto, metricId: String): Map<LocalDate, Double> {
        fun days(startDayIso: String, rolling7: String) = LocalDate.parse(startDayIso).let { start ->
            Float32Base64.decode(rolling7).toList().mapIndexedNotNull { i, v ->
                v.takeIf { it.isFinite() }?.let { start.plusDays(i.toLong()) to it.toDouble() }
            }.toMap()
        }
        if (metricId == "SpO2") {
            return core.spo2Lanes?.maxByOrNull { it.days }?.let { days(it.startDayIso, it.rolling7) }.orEmpty()
        }
        wireMeasure(metricId)?.let { measure ->
            return core.measures.firstOrNull { it.metric == measure }?.series?.maxByOrNull { it.days }
                ?.let { days(it.startDayIso, it.rolling7) }.orEmpty()
        }
        return core.series.filter { it.metric == wireMetric(metricId) }.maxByOrNull { it.days }
            ?.let { days(it.startDayIso, it.rolling7) }.orEmpty()
    }

    fun rowSummary(
        core: TrendsDto?,
        metricId: String,
    ): TrendsSummaryRowData? {
        if (core == null) return null
        if (metricId == "SpO2") {
            val summary = core.spo2Summary ?: return null
            val ser = core.spo2Lanes?.firstOrNull()
            val spark = ser?.values?.let { Float32Base64.decode(it) }
                ?.map { if (it.isFinite()) it.toDouble() else null }.orEmpty()
            val startDay = ser?.startDayIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val lastIdx = spark.indexOfLast { it != null }
            val latest = if (lastIdx >= 0) spark[lastIdx] else null
            val latestDay = if (lastIdx >= 0 && startDay != null) startDay.plusDays(lastIdx.toLong()) else null
            return TrendsSummaryRowData(
                latest = latest,
                latestDay = latestDay,
                delta = summary.delta,
            comparisonNotLoaded = core.daysLeftOut == null,
                spark = spark.takeLast(14),
            )
        }
        val notLoaded = core.daysLeftOut == null
        wireMeasure(metricId)?.let { measure ->
            val row = core.measures.firstOrNull { it.metric == measure } ?: return null
            val window = row.series.firstOrNull()
            return weekRow(window?.values, window?.startDayIso, row.delta, notLoaded)
        }
        val wireMetric = wireMetric(metricId) ?: return null
        val summary = core.summaries.firstOrNull { it.metric == wireMetric } ?: return null
        val ser = core.series.firstOrNull { it.metric == wireMetric }
        return weekRow(ser?.values, ser?.startDayIso, summary.delta, notLoaded)
    }

    /** A row from the core's daily values and its change over the week. */
    private fun weekRow(values: String?, startDayIso: String?, delta: Double?, notLoaded: Boolean): TrendsSummaryRowData {
        val spark = values?.let { Float32Base64.decode(it) }?.map { if (it.isFinite()) it.toDouble() else null }.orEmpty()
        val startDay = startDayIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val lastIdx = spark.indexOfLast { it != null }
        val latest = if (lastIdx >= 0) spark[lastIdx] else null
        val latestDay = if (lastIdx >= 0 && startDay != null) startDay.plusDays(lastIdx.toLong()) else null
        return TrendsSummaryRowData(
            latest = latest, latestDay = latestDay, delta = delta, spark = spark.takeLast(14), comparisonNotLoaded = notLoaded,
        )
    }

    suspend fun alignPhaseLock(
        context: Context,
        nights: List<PhaseLockNight>,
        trigger: PhaseLockTrigger,
    ): PhaseLockResult? {
        if (nights.isEmpty() || !CoreGooseSpacetime.available) return null
        val wireTrigger = when (trigger) {
            PhaseLockTrigger.Chrono -> CoreGooseSpacetime.PhaseLockTriggerWire.CHRONO
            PhaseLockTrigger.SleepOnset -> CoreGooseSpacetime.PhaseLockTriggerWire.SLEEP_ONSET
            PhaseLockTrigger.Dinner -> CoreGooseSpacetime.PhaseLockTriggerWire.DINNER
            PhaseLockTrigger.LastCaffeine -> CoreGooseSpacetime.PhaseLockTriggerWire.LAST_CAFFEINE
            PhaseLockTrigger.HrNadir -> CoreGooseSpacetime.PhaseLockTriggerWire.HR_NADIR
        }
        val wireNights = nights.map { n ->
            val triggers = buildMap {
                n.triggerEpochs.forEach { (k, v) ->
                    val wk = when (k) {
                        PhaseLockTrigger.Chrono -> CoreGooseSpacetime.PhaseLockTriggerWire.CHRONO
                        PhaseLockTrigger.SleepOnset -> CoreGooseSpacetime.PhaseLockTriggerWire.SLEEP_ONSET
                        PhaseLockTrigger.Dinner -> CoreGooseSpacetime.PhaseLockTriggerWire.DINNER
                        PhaseLockTrigger.LastCaffeine -> CoreGooseSpacetime.PhaseLockTriggerWire.LAST_CAFFEINE
                        PhaseLockTrigger.HrNadir -> CoreGooseSpacetime.PhaseLockTriggerWire.HR_NADIR
                    }
                    put(wk, v)
                }
            }
            CoreGooseSpacetime.PhaseLockNightArg(
                dayIso = n.dayIso,
                triggerEpochs = triggers,
                restingHrBpm = n.restingHrBpm,
                hrvMs = n.hrvMs,
                sleepMinutes = n.sleepMinutes,
                nadirEpochSec = n.nadirEpochSec,
                hrEpochs = n.hrSamples.map { it.first },
                hrBpms = n.hrSamples.map { it.second },
            )
        }
        val wire = TrendsAndPhysiologyStore.alignPhaseLock(
            context = context,
            args = CoreGooseSpacetime.PhaseLockArgs(
                trigger = wireTrigger,
                nights = wireNights,
                isSummaryAnchor = false,
            ),
        ) ?: return null
        return PhaseLockResult(
            trigger = trigger,
            historicalCurves = wire.historicalCurves,
            latestCurve = wire.latestCurve,
            latestNadirRelMin = wire.latestNadirRelMin,
            medianNadirRelMin = wire.medianNadirRelMin,
            nadirDeltaMin = wire.nadirDeltaMin,
            latestNadirBpm = wire.latestNadirBpm,
            validNightCount = wire.validNightCount,
            totalNightCount = wire.totalNightCount,
            isSummaryAnchor = wire.isSummaryAnchor,
        )
    }

    fun buildTrendLanePlotSpec(
        laneId: String,
        title: String,
        signal: Signal,
        days: List<LocalDate>,
        values: List<Double?>,
        baselineIqr: TrendLaneBaselineIqr?,
        peltMarkers: List<TrendPeltMarker>,
        zone: ZoneId,
        cursorEpochMs: Long? = null,
        showDayAxis: Boolean = false,
    ): PlotSpec {
        val domain = dayDomainMs(days, zone)
        val samples = days.indices.map { idx ->
            PlotSpec.Sample(dayEpochMs(days[idx], zone), values.getOrNull(idx)?.takeIf { it.isFinite() })
        }
        val finite = samples.mapNotNull { it.value }
        val lo = (listOfNotNull(finite.minOrNull(), baselineIqr?.q25).minOrNull() ?: 0.0)
        val hi = (listOfNotNull(finite.maxOrNull(), baselineIqr?.q75).maxOrNull() ?: 100.0)
        val pad = ((hi - lo) * 0.14).coerceAtLeast(2.0)
        val bands = if (baselineIqr != null && days.size >= 2) {
            listOf(
                PlotSpec.EnvelopeBand(
                    points = listOf(
                        PlotSpec.BandPoint(domain.first, baselineIqr.q25, baselineIqr.q75),
                        PlotSpec.BandPoint(domain.last, baselineIqr.q25, baselineIqr.q75),
                    ),
                    signal = signal,
                    alpha = 0.14f,
                ),
            )
        } else {
            emptyList()
        }
        val isHrvLane = laneId.equals("Hrv", ignoreCase = true)
        val markers = peltMarkers.mapNotNull { m ->
            val day = days.getOrNull(m.dayIndex) ?: return@mapNotNull null
            val prefix = if (isHrvLane) "RMSSD " else ""
            PlotSpec.VerticalMarker(
                epochMs = dayEpochMs(day, zone),
                label = "$prefix${m.deltaLabel}",
                signal = Signal.Warning,
                dashed = true,
                pillAtTop = false,
            )
        }
        return PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = domain,
            lanes = listOf(PlotSpec.Lane(id = laneId, signal = signal, samples = samples, endpoint = true)),
            cursor = cursorEpochMs,
            spoken = "$title across ${days.size} days",
            id = "trend_plot_$laneId",
            values = (lo - pad)..(hi + pad),
            height = 72.dp,
            axisLabels = showDayAxis,
            markers = markers,
            bands = bands,
            axisFormat = PlotSpec.AxisFormat.CalendarDays,
            pinCursorOnRelease = true,
        )
    }

    fun buildAlignedNightsPlotSpec(
        trigger: PhaseLockTrigger,
        result: PhaseLockResult,
        cursorRelMs: Long? = null,
    ): PlotSpec {
        val domain = HOURS_BEFORE_TRIGGER_MS..HOURS_AFTER_TRIGGER_MS
        val stepMs = ((HOURS_AFTER_TRIGGER_MS - HOURS_BEFORE_TRIGGER_MS).toDouble() / (PhaseLockResult.BIN_COUNT - 1).coerceAtLeast(1))
        fun samplesOf(curve: FloatArray): List<PlotSpec.Sample> = curve.mapIndexed { bin, v ->
            val tMs = (HOURS_BEFORE_TRIGGER_MS + (bin * stepMs)).roundToLong()
            PlotSpec.Sample(tMs, if (v.isFinite()) v.toDouble() else null)
        }
        val historicalLanes = result.historicalCurves.mapIndexed { idx, curve ->
            PlotSpec.Lane(id = "hist_$idx", signal = Signal.Neutral, samples = samplesOf(curve))
        }
        val latestLane = PlotSpec.Lane(
            id = "latest",
            signal = Signal.Recovery,
            samples = samplesOf(result.latestCurve),
            endpoint = true,
        )
        val lo = result.minBpm.takeIf { it.isFinite() }?.toDouble() ?: 40.0
        val hi = result.maxBpm.takeIf { it.isFinite() }?.toDouble() ?: 90.0
        val pad = ((hi - lo) * 0.14).coerceAtLeast(4.0)
        val markers = buildList {
            add(PlotSpec.VerticalMarker(0L, "0h · ${trigger.wireLabel}", Signal.Warning, dashed = true, pillAtTop = true))
            result.latestNadirRelMin?.let { relMin ->
                val relMs = relMin.toLong() * 60_000L
                if (relMs in domain) {
                    add(PlotSpec.VerticalMarker(relMs, GooseGlossary.HR_NADIR, Signal.Recovery, dashed = true))
                }
            }
        }
        return PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = domain,
            lanes = historicalLanes + latestLane,
            cursor = cursorRelMs,
            spoken = if (result.validNightCount == 0) {
                "No ${trigger.label} logged in these nights"
            } else {
                "${result.validNightCount} nights aligned on ${trigger.label}, 3 hours before to 8 hours after"
            },
            id = "aligned_nights_plot",
            values = (lo - pad)..(hi + pad),
            height = 176.dp,
            markers = markers,
            axisFormat = PlotSpec.AxisFormat.RelativeHours(0L),
            pinCursorOnRelease = true,
        )
    }

    fun buildDistributionPlotSpec(
        values: List<Double>,
        signal: Signal,
        unit: String,
    ): PlotSpec? {
        val finite = values.filter { it.isFinite() }.sorted()
        if (finite.size < 3) return null
        val min = finite.first()
        val max = finite.last()
        val binCount = 8
        val span = (max - min).coerceAtLeast(1e-6)
        val counts = IntArray(binCount)
        for (v in finite) {
            val idx = (((v - min) / span) * (binCount - 1)).roundToInt().coerceIn(0, binCount - 1)
            counts[idx]++
        }
        val peakCount = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
        val samples = counts.indices.map { i ->
            PlotSpec.Sample(i.toLong(), counts[i].toDouble())
        }
        return PlotSpec(
            mode = PlotSpec.Mode.Distribution,
            domain = 0L..(binCount - 1).toLong(),
            lanes = listOf(PlotSpec.Lane("dist", signal, samples)),
            spoken = "Distribution across ${finite.size} readings in $unit",
            id = "metric_distribution",
            values = 0.0..(peakCount * 1.15),
            height = 112.dp,
            scrubEnabled = false,
            axisLabels = false,
        )
    }

    fun buildRankMeter(
        latestValue: Double?,
        allValues: List<Double>,
        lowerIsBetter: Boolean,
        signal: Signal,
        spokenLabel: String,
    ): MeterSpec? {
        val latest = latestValue?.takeIf { it.isFinite() } ?: return null
        val finite = allValues.filter { it.isFinite() }
        if (finite.size < 2) return null
        val favorable = finite.count { v -> if (lowerIsBetter) v >= latest else v <= latest }
        val pct = ((favorable.toDouble() / finite.size.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        return MeterSpec(
            mode = MeterSpec.Mode.Track,
            samples = listOf(pct.toDouble()),
            domain = 0.0..100.0,
            signal = signal,
            spoken = "$spokenLabel sits at percentile $pct",
        )
    }

    private fun Double.roundToLong(): Long = kotlin.math.round(this).toLong()

    private val PhaseLockTrigger.wireLabel: String
        get() = when (this) {
            PhaseLockTrigger.Chrono -> "00:00"
            PhaseLockTrigger.SleepOnset -> "Sleep onset"
            PhaseLockTrigger.Dinner -> "Last meal"
            PhaseLockTrigger.LastCaffeine -> "Last caf"
            PhaseLockTrigger.HrNadir -> "HR nadir"
        }

    fun signedDeltaLabel(delta: Double, decimals: Int = 0): String {
        val rounded = if (decimals == 0) delta.roundToInt().toDouble() else delta
        val sign = if (rounded > 0) "+" else if (rounded < 0) "−" else ""
        val mag = abs(rounded)
        return if (decimals == 0) "$sign${mag.roundToInt()}" else "$sign%.${decimals}f".format(java.util.Locale.US, mag)
    }
}
