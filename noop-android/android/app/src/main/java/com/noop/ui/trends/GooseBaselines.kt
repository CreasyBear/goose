package com.noop.ui.trends

import com.noop.analytics.SkinTempDisplay
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.ui.GooseLogic
import com.noop.ui.StrainTargetBand
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import kotlin.math.roundToInt

/** Shared definitions for "vs 7d" baselines and the strain target band. */
object GooseBaselines {
    /** Suffix shown after a delta against the 7-day baseline, e.g. "+4 vs prior 7d". */
    const val SEVEN_DAY_LABEL: String = com.noop.ui.glossary.GooseGlossary.SEVEN_DAY_LABEL

    /**
     * Mean of [metric] over the 7 days before [shownDate] (shownDate excluded), in the units the catalog formatter
     * takes: strain 0–21 (Effort is converted here, like `GooseMetricSeriesLoader` converts its points), %, ms, bpm,
     * minutes, kg and °C; null when there is no data. Subtract it from a value in the same units and print the result
     * only through `GooseMetricKey.formatValue`/`formatDelta` with `system` and `temp`; never convert it again, and never
     * attach a unit string to it by hand. Skin temperature averages only readings of the newest reading's kind
     * (absolute or deviation), never both.
     */
    suspend fun sevenDayBaseline(
        metric: CoreRead.Metric,
        shownDate: LocalDate,
        workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): Double? = withContext(workerDispatcher) {
        runCatchingCancellable {
            CoreRead.series(metric, shownDate.minusDays(7).toString(), shownDate.minusDays(1).toString())
        }.getOrNull()?.let { baselineFromPoints(metric, it) }
    }

    /** [sevenDayBaseline] for a catalog metric; null when the core has no series for it (use the values overload). */
    suspend fun sevenDayBaseline(
        metric: GooseMetricKey,
        shownDate: LocalDate,
        workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): Double? = metric.coreReadMetric?.let { sevenDayBaseline(it, shownDate, workerDispatcher) }

    /** The same definition over [values] already in catalog units (workouts, burn, anything built outside the core). */
    fun sevenDayBaseline(values: List<Pair<LocalDate, Double>>, shownDate: LocalDate): Double? =
        values.filter { it.second.isFinite() && !it.first.isBefore(shownDate.minusDays(7)) && it.first.isBefore(shownDate) }
            .map { it.second }.takeIf { it.isNotEmpty() }?.average()

    internal fun baselineFromPoints(metric: CoreRead.Metric, points: List<CoreRead.Point>): Double? =
        points.sortedBy { it.day }.let { sorted ->
            val kind = if (metric == CoreRead.Metric.SkinTemp) SkinTempDisplay.dominantKind(sorted.map { it.value }) else null
            sorted.filter { kind == null || SkinTempDisplay.kind(it.value) == kind }
        }.mapNotNull { p ->
            if (metric == CoreRead.Metric.Effort) GooseLogic.effortToWhoopStrain(p.value) else p.value
        }.takeIf { it.isNotEmpty() }?.average()

    /** Charge-tier strain target (the band Today uses); [charge] is the day's Charge, null when unknown. */
    fun strainTarget(charge: Double?): StrainTargetBand = GooseLogic.strainTargetBand(charge)

    /** Chart label for a strain band, e.g. "10–14 OPTIMAL". */
    fun strainTargetLabel(band: StrainTargetBand): String =
        "${band.min.roundToInt()}–${band.max.roundToInt()} OPTIMAL"
}
