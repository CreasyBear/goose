package com.noop.ui.trends

import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepProvenance
import com.noop.core.CoreStress
import com.noop.data.DailyMetric
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartPoint
import com.noop.ui.GooseLogic
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.designsystem.chartNiceTicks
import com.noop.ui.designsystem.chartYDomain
import com.noop.ui.trends.GooseMetricSeriesLoader.DailyCacheKey
import com.noop.ui.trends.GooseMetricSeriesLoader.perDayMissCache
import com.noop.ui.trends.GooseMetricSeriesLoader.perDayValueCache
import com.noop.ui.trends.GooseMetricSeriesLoader.stressCacheKey
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal fun loadRawPoints(
    metric: GooseMetricKey,
    range: GooseChartRange,
    anchorDate: LocalDate,
    fromIso: String,
    toIso: String,
    recentDays: List<DailyMetric>,
    revision: Long,
    zone: ZoneId,
    personalStressBaseline: Boolean,
): List<CoreRead.Point> {
    val coreMetric = metric.coreReadMetric
    if (coreMetric != null) {
        val raw = CoreRead.series(coreMetric, fromIso, toIso)
        return if (metric == GooseMetricKey.Strain) {
            raw.mapNotNull { pt ->
                GooseLogic.effortToWhoopStrain(pt.value)?.let { CoreRead.Point(pt.day, it) }
            }
        } else {
            raw
        }
    }

    return when (metric) {
        GooseMetricKey.SleepEfficiency -> recentDays.mapNotNull { d ->
            val eff = d.efficiency?.takeIf { it.isFinite() } ?: return@mapNotNull null
            val pct = if (eff <= 1.0) eff * 100.0 else eff
            CoreRead.Point(d.day, pct.coerceIn(0.0, 100.0))
        }
        GooseMetricKey.DeepMinutes -> recentDays.mapNotNull { d ->
            d.deepMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreRead.Point(d.day, it) }
        }
        GooseMetricKey.RemMinutes -> recentDays.mapNotNull { d ->
            d.remMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreRead.Point(d.day, it) }
        }
        GooseMetricKey.LightMinutes -> recentDays.mapNotNull { d ->
            d.lightMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreRead.Point(d.day, it) }
        }
        GooseMetricKey.SleepDebt -> emptyList()
        GooseMetricKey.Midsleep -> {
            val fromSec = LocalDate.parse(fromIso).minusDays(1).atStartOfDay(zone).toEpochSecond()
            val toSec = anchorDate.plusDays(1).atStartOfDay(zone).toEpochSecond()
            val nights = CoreRead.nights(fromSec, toSec)
            val byDay = LinkedHashMap<LocalDate, CoreRead.Night>()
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
                CoreRead.Point(day.toString(), mins.toDouble())
            }
        }
        GooseMetricKey.Sri -> {
            val span = minOf(range.days, 30L).toInt()
            (0 until span).mapNotNull { back ->
                val d = anchorDate.minusDays((span - 1 - back).toLong())
                val iso = d.toString()
                val cacheKey = DailyCacheKey(GooseMetricKey.Sri, iso, revision)
                val cached = perDayValueCache[cacheKey]
                val v = when {
                    cached != null -> cached
                    perDayMissCache.containsKey(cacheKey) -> null
                    else -> {
                        val fetched = runCatching {
                            CoreSleepProvenance.regularityForDay(iso, windowDays = 7)?.sri
                        }.getOrNull()?.takeIf { it.isFinite() }
                        if (fetched != null) perDayValueCache[cacheKey] = fetched
                        else perDayMissCache[cacheKey] = true
                        fetched
                    }
                }
                v?.let { CoreRead.Point(iso, it) }
            }
        }
        GooseMetricKey.Stress -> {
            val span = minOf(range.days, 30L).toInt()
            (0 until span).mapNotNull { back ->
                val d = anchorDate.minusDays((span - 1 - back).toLong())
                val iso = d.toString()
                val cacheKey = stressCacheKey(iso, revision, personalStressBaseline)
                val cached = perDayValueCache[cacheKey]
                val v = when {
                    cached != null -> cached
                    perDayMissCache.containsKey(cacheKey) -> null
                    else -> {
                        val fetched = if (CoreReaderState.coreAvailable) {
                            runCatching {
                                CoreStress.day(iso, personalBaseline = personalStressBaseline)?.result?.dayMean
                            }.getOrNull()?.takeIf { it.isFinite() }
                        } else null
                        if (fetched != null) perDayValueCache[cacheKey] = fetched
                        else perDayMissCache[cacheKey] = true
                        fetched
                    }
                }
                v?.let { CoreRead.Point(iso, it) }
            }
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
        val domain = chartYDomain(allY, metric.domainPolicy())
        domain to domain?.let { chartNiceTicks(it, maxTicks = 4) }
    }
}

/** SpO2 day tags for readings that did not come from the strap's own calibrated sensor. */
internal val SPO2_OUTSIDE_SOURCE_TAGS = setOf("IMPORTED", "HEALTH CONNECT")
