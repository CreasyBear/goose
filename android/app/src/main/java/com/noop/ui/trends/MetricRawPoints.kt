package com.noop.ui.trends

import com.noop.domain.ChartBand
import com.noop.domain.ChartPoint
import com.noop.domain.GooseChartMath
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseSessionClocks
import com.noop.corebridge.MetricHistoryAdapter
import com.noop.domain.YAxisDomain

import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.CoreReadNight
import com.noop.data.CoreReadPoint
import com.noop.data.DailyMetric
import com.noop.ui.GooseTelemetryMath
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal suspend fun loadRawPoints(
    metric: GooseMetricKey,
    range: GooseChartRange,
    anchorDate: LocalDate,
    fromIso: String,
    toIso: String,
    recentDays: List<DailyMetric>,
    zone: ZoneId,
    personalStressBaseline: Boolean,
): List<CoreReadPoint> {
    val coreMetric = metric.coreReadMetric
    if (coreMetric != null) {
        return TrendsAndPhysiologyStore.measurementSeries(coreMetric, fromIso, toIso)
    }

    return when (metric) {
        GooseMetricKey.SleepEfficiency -> recentDays.mapNotNull { d ->
            val eff = d.efficiency?.takeIf { it.isFinite() } ?: return@mapNotNull null
            val pct = if (eff <= 1.0) eff * 100.0 else eff
            CoreReadPoint(d.day, pct.coerceIn(0.0, 100.0))
        }
        GooseMetricKey.DeepMinutes -> recentDays.mapNotNull { d ->
            d.deepMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreReadPoint(d.day, it) }
        }
        GooseMetricKey.RemMinutes -> recentDays.mapNotNull { d ->
            d.remMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreReadPoint(d.day, it) }
        }
        GooseMetricKey.LightMinutes -> recentDays.mapNotNull { d ->
            d.lightMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreReadPoint(d.day, it) }
        }
        GooseMetricKey.Midsleep -> {
            val fromSec = LocalDate.parse(fromIso).minusDays(1).atStartOfDay(zone).toEpochSecond()
            val toSec = anchorDate.plusDays(1).atStartOfDay(zone).toEpochSecond()
            val nights = TrendsAndPhysiologyStore.readNightsDirect(fromSec, toSec)
            val byDay = LinkedHashMap<LocalDate, CoreReadNight>()
            for (n in nights) {
                val wakeDay = Instant.ofEpochSecond(n.endTs).atZone(zone).toLocalDate()
                val existing = byDay[wakeDay]
                if (existing == null || (n.endTs - n.startTs) > (existing.endTs - existing.startTs)) {
                    byDay[wakeDay] = n
                }
            }
            byDay.entries.sortedBy { it.key }.map { (day, n) ->
                val midTs = (n.startTs + n.endTs) / 2L
                val zdt = Instant.ofEpochSecond(midTs).atZone(zone)
                var mins = zdt.hour * 60 + zdt.minute
                // Unwrap pre-midnight midpoints around 00:00 so 23:30 sits adjacent to 00:30.
                if (mins >= 18 * 60) mins -= 24 * 60
                CoreReadPoint(day.toString(), mins.toDouble())
            }
        }
        GooseMetricKey.Sri -> {
            val span = minOf(range.days, 30L).toInt()
            (0 until span).mapNotNull { back ->
                val d = anchorDate.minusDays((span - 1 - back).toLong())
                val iso = d.toString()
                val v = TrendsAndPhysiologyStore.readSleepRegularity(iso, windowDays = 7)?.sri
                    ?.takeIf { it.isFinite() }
                v?.let { CoreReadPoint(iso, it) }
            }
        }
        GooseMetricKey.Stress -> {
            // The same process-admitted stress.day read serves sample and live.
            // Never memoize a missing day across a source change or an HR write.
            val today = GooseSessionClocks.current().capture(zone).logicalDay
            MetricHistoryAdapter.stressSeries(LocalDate.parse(fromIso), LocalDate.parse(toIso), today) { date ->
                val day = TrendsAndPhysiologyStore.readStressDay(date.toString(), personalStressBaseline)
                checkNotNull(day) { "Stress read unavailable" }.result.dayMean
            }.map { CoreReadPoint(it.day.toString(), it.value, isOpen = it.open, source = it.source) }
        }
        else -> emptyList()
    }
}

/** The y domain and ticks a metric's chart draws on: fixed for scores and sleep, fitted to the data and bands otherwise. */
internal fun metricYAxis(
    metric: GooseMetricKey,
    chartPoints: List<ChartPoint>,
    secondaryPoints: List<ChartPoint>,
    staticBand: ChartBand?,
    fallbackDashedBand: ChartBand?,
    perPointBands: List<Pair<Double, Double>?>,
    statsMax: Double?,
): Pair<YAxisDomain?, List<Double>?> = when (metric) {
    GooseMetricKey.Charge -> YAxisDomain(0.0, 100.0) to listOf(0.0, 50.0, 100.0)
    GooseMetricKey.Strain -> YAxisDomain(0.0, 21.0) to listOf(0.0, 10.0, 21.0)
    GooseMetricKey.SleepMinutes -> {
        val (ceilMin, ticks) = GooseTelemetryMath.computeSleepChartCeilingMinutes(statsMax, 480.0)
        YAxisDomain(0.0, ceilMin) to ticks.sorted()
    }
    GooseMetricKey.Stress -> YAxisDomain(0.0, 3.0) to listOf(0.0, 1.0, 2.0, 3.0)
    else -> {
        val allY = buildList {
            chartPoints.forEach { cp ->
                cp.value?.takeIf { it.isFinite() }?.let { add(it) }
                cp.min?.takeIf { it.isFinite() }?.let { add(it) }
                cp.max?.takeIf { it.isFinite() }?.let { add(it) }
            }
            if (metric == GooseMetricKey.CaloriesBurned) {
                add(0.0)
                secondaryPoints.mapNotNullTo(this) { it.value }
            }
            staticBand?.let { add(it.low); add(it.high) }
            fallbackDashedBand?.let { add(it.low); add(it.high) }
            perPointBands.forEach { b -> if (b != null) { add(b.first); add(b.second) } }
        }
        val domain = GooseChartMath.yDomain(allY, metric.domainPolicy())
        domain to domain?.let { GooseChartMath.niceTicks(it, maxTicks = 4) }
    }
}

/** SpO2 day tags for readings that did not come from the strap's own calibrated sensor. */
internal val SPO2_OUTSIDE_SOURCE_TAGS = setOf("IMPORTED", "HEALTH CONNECT")
