package com.noop.ui.trends

import com.noop.core.CoreMetricDetail
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.MetricBaseline
import com.noop.core.MetricSeries
import com.noop.core.Result
import com.noop.core.StorePort
import com.noop.core.WeekBaselinesRequest
import com.noop.data.CoreReadMetric
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.readmodel.FailureReason
import com.noop.readmodel.LoadState
import com.noop.readmodel.MetricId
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Immutable route-level state for 7-day baseline reads (`DC-COREDB-3049..3509`).
 * Surfaces typed [LoadState] and [FailureReason] without exposing `:app` host stores or JNI wires.
 */
data class TrendsGoosebaselinesState(
    val baselines: LoadState<Map<MetricId, MetricBaseline>> = LoadState.Loading,
)

/** Route-level intents for 7-day baseline loading and retry (`DC-COREDB-3051`). */
sealed interface TrendsGoosebaselinesIntent {
    data object Retry : TrendsGoosebaselinesIntent
}

/**
 * Internal `:app` host handler isolating `CoreReadMetric`, `TrendsAndPhysiologyStore`,
 * `CoreMetricDetail`, `CoreReaderState`, and cancellation-safe error classification (`DC-COREDB-3049..3509`).
 */
internal object GooseBaselinesHost {
    private inline fun <T> guarded(
        onFailure: (FailureReason) -> T,
        block: () -> T,
    ): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalArgumentException) {
        onFailure(FailureReason.Invalid)
    } catch (_: IllegalStateException) {
        onFailure(FailureReason.Refused)
    } catch (_: UnsatisfiedLinkError) {
        onFailure(FailureReason.Unavailable)
    } catch (_: Throwable) {
        onFailure(FailureReason.Storage)
    }

    suspend fun loadState(
        request: WeekBaselinesRequest,
        port: StorePort = StorePort,
    ): TrendsGoosebaselinesState = when (val outcome = port.weekBaselines(request)) {
        is Result.Ok -> TrendsGoosebaselinesState(
            baselines = LoadState.Loaded(outcome.value.baselines.associateBy { it.id }),
        )
        is Result.Err -> TrendsGoosebaselinesState(
            baselines = LoadState.Unavailable(outcome.error.toFailureReason()),
        )
    }

    fun meanWindow(
        key: String,
        values: List<Pair<LocalDate, Double>>,
        from: LocalDate,
        to: LocalDate,
    ): GooseBaselines.CoreMean {
        val window = values
            .filter { it.first >= from && it.first <= to && it.second.isFinite() }
            .sortedBy { it.first }
            .map { it.first.toString() to it.second }
        if (window.isEmpty()) return GooseBaselines.CoreMean(null)
        return guarded(onFailure = { GooseBaselines.CoreMean(null, notLoaded = true) }) {
            val answer = CoreMetricDetail.insights(
                key,
                "",
                window,
                window,
                isAll = false,
                revision = CoreReaderState.dataRevision.value.toInt(),
                windowDays = (to.toEpochDay() - from.toEpochDay() + 1).toInt(),
            ) ?: return@guarded GooseBaselines.CoreMean(null, notLoaded = true)
            GooseBaselines.CoreMean(answer.mean, answer.notLoaded, answer.needed)
        }
    }

    suspend fun readClosedMetricSeries(
        metric: CoreReadMetric,
        from: LocalDate,
        to: LocalDate,
    ): List<Pair<LocalDate, Double>> =
        guarded(onFailure = { emptyList() }) {
            TrendsAndPhysiologyStore.measurementSeries(metric, from.toString(), to.toString())
        }.filterNot { it.isOpen }.map { LocalDate.parse(it.day) to it.value }
}

/** Shared `:app` adapter for "vs 7d" baselines and the strain target band (`DC-COREDB-2113`, `DC-COREDB-3621`). */
object GooseBaselines {
    /** Suffix shown after a delta against the 7-day baseline, e.g. "+4 vs prior 7d". */
    const val SEVEN_DAY_LABEL: String = com.noop.ui.glossary.GooseGlossary.SEVEN_DAY_LABEL

    /**
     * A mean as the core takes it. [mean] is null on too few days (`MeanStretch`), and when [notLoaded]: the rest and sick
     * days it leaves out could not be read.
     */
    data class CoreMean(val mean: Double?, val notLoaded: Boolean = false, val needed: Int = 0)

    /** The seven days before a shown date, for several of the core's series. */
    data class WeekBefore(val means: Map<CoreReadMetric, Double>, val notLoaded: Boolean)

    /**
     * The mean of [values] (one a day, in the units they are printed in) over [from]..[to], which is the core's
     * (`metric.detailInsights`): a length of window asks `MeanStretch` for its days, and no rest or sick day is in it.
     * Blocking; call off the main thread.
     */
    fun mean(key: String, values: List<Pair<LocalDate, Double>>, from: LocalDate, to: LocalDate): CoreMean =
        GooseBaselinesHost.meanWindow(key = key, values = values, from = from, to = to)

    /** The fewest days a week's mean rests on, in the core's number, for a mean the core sends without it. Blocking. */
    fun weekNeeded(day: LocalDate): Int? =
        mean("week_needed", listOf(day to 0.0), day.minusDays(6), day).needed.takeIf { it > 0 }

    /**
     * The mean of each of [series] over the seven days before [shownDate], answered in one typed
     * [StorePort.weekBaselines] call.
     */
    suspend fun weekMeans(
        series: Map<GooseMetricKey, List<Pair<LocalDate, Double>>>,
        shownDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        port: StorePort = StorePort,
    ): Map<GooseMetricKey, CoreMean> = withContext(Dispatchers.IO) {
        if (series.isEmpty()) return@withContext emptyMap()
        val from = shownDate.minusDays(7)
        val to = shownDate.minusDays(1)
        val hasWindowPoints = series.mapValues { (_, values) ->
            values.any { (day, v) -> !day.isBefore(from) && !day.isAfter(to) && v.isFinite() }
        }
        if (hasWindowPoints.values.none { it }) {
            return@withContext series.mapValues { CoreMean(null) }
        }

        val request = WeekBaselinesRequest(
            shownDay = shownDate,
            zone = zone,
            series = series.map { (metric, pairs) -> MetricSeries.fromPairs(metric.id, pairs) },
        )
        when (val outcome = port.weekBaselines(request)) {
            is Result.Ok -> {
                val reply = outcome.value
                series.mapValues { (metric, _) ->
                    if (hasWindowPoints[metric] != true) {
                        CoreMean(mean = null, notLoaded = false, needed = reply.baseline(metric.id)?.needed ?: 0)
                    } else {
                        val baseline = reply.baseline(metric.id)
                        if (baseline == null) {
                            CoreMean(mean = null, notLoaded = true, needed = reply.weekNeeded)
                        } else {
                            CoreMean(
                                mean = baseline.mean,
                                notLoaded = baseline.notLoaded,
                                needed = baseline.needed,
                            )
                        }
                    }
                }
            }
            is Result.Err -> series.mapValues { (metric, _) ->
                if (hasWindowPoints[metric] == true) {
                    CoreMean(mean = null, notLoaded = true)
                } else {
                    CoreMean(mean = null)
                }
            }
        }
    }

    suspend fun weekMean(
        metric: GooseMetricKey,
        values: List<Pair<LocalDate, Double>>,
        shownDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        port: StorePort = StorePort,
    ): CoreMean = weekMeans(mapOf(metric to values), shownDate, zone = zone, port = port).getValue(metric)

    /**
     * The "vs 7d" figures of [metrics] for [shownDate], from the core's series, in the units the catalog formatter takes:
     * strain 0–21 (converted once by the shared series reader). No open day is sent.
     */
    suspend fun weekBefore(
        metrics: List<CoreReadMetric>,
        shownDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        port: StorePort = StorePort,
    ): WeekBefore = withContext(Dispatchers.IO) {
        val from = shownDate.minusDays(7)
        val to = shownDate.minusDays(1)
        val series = metrics.associateWith { metric ->
            GooseBaselinesHost.readClosedMetricSeries(metric = metric, from = from, to = to)
        }
        // The sleep score has no row in the catalog, so it is asked by itself.
        val keyed = series.keys.associateWith { metric ->
            GooseMetricKey.entries.firstOrNull { it.coreReadMetric == metric }
        }
        val together = weekMeans(
            series = keyed.entries.mapNotNull { (metric, key) -> key?.let { it to series.getValue(metric) } }.toMap(),
            shownDate = shownDate,
            zone = zone,
            port = port,
        )
        val means = keyed.mapValues { (metric, key) ->
            key?.let(together::get) ?: mean(metric.key, series.getValue(metric), from, to)
        }
        WeekBefore(
            means = means.mapNotNull { (metric, found) -> found.mean?.let { metric to it } }.toMap(),
            notLoaded = means.values.any { it.notLoaded },
        )
    }

    /** Charge-tier strain target (`CoreRead.StrainTarget`); [charge] is the day's settled Charge, null when unscored. */
    fun strainTarget(charge: Double?): CoreRead.StrainTarget? = CoreRead.StrainTarget.ofRecovery(charge)

    /** Chart label for a strain band, e.g. "10–14 OPTIMAL". */
    fun strainTargetLabel(band: CoreRead.StrainTarget): String =
        "${band.low.roundToInt()}–${band.high.roundToInt()} OPTIMAL"
}
