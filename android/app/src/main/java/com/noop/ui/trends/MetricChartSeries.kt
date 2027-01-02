package com.noop.ui.trends

import com.noop.domain.BaselineResult
import com.noop.domain.ChartBand
import com.noop.domain.ChartPoint
import com.noop.domain.DatasetKey
import com.noop.domain.DailyCell
import com.noop.domain.DayWindow
import com.noop.domain.GooseBaselineMath
import com.noop.domain.GooseChartMath
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseChartSeries
import com.noop.domain.GooseLogic
import com.noop.domain.PointQuality
import com.noop.domain.PreparedDailySeries
import com.noop.domain.ValueState

import com.noop.analytics.ChargeProvenance
import com.noop.analytics.VitalBands
import com.noop.data.CoreReadPoint
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.recovery.GooseChargeProvenanceText
import com.noop.ui.recovery.VitalBandsBridge
import com.noop.ui.trends.GooseMetricSeriesLoader.buildXTicks
import com.noop.ui.trends.GooseMetricSeriesLoader.computeDisplayWindow
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

internal fun buildMetricChartSeries(
    metric: GooseMetricKey,
    range: GooseChartRange,
    anchorDate: LocalDate,
    zone: ZoneId,
    revision: Long,
    rawPoints: List<CoreReadPoint>,
    rawHistory: List<Pair<LocalDate, Double>>,
    secondaryRawPoints: List<CoreReadPoint>,
    provByDay: Map<LocalDate, ChargeProvenance>,
    vitalRange: VitalBandsBridge.VitalRangeSummary?,
    spo2TagByDay: Map<LocalDate, String>,
    sourceIdentity: String,
    personalStressBaseline: Boolean,
    system: UnitSystem,
    strainTargetCharge: Double?,
    temp: TemperatureUnit,
    dates: GooseDateFormats = GooseMetricSeriesLoader.tickDates,
): GooseChartSeries {
    val isBucketed = range == GooseChartRange.Y1 || range == GooseChartRange.ALL
    val coverageUnit = if (metric.group == GooseMetricGroup.LOAD || metric == GooseMetricKey.Weight) "DAYS" else "NIGHTS"
    // A day that is not over is drawn on its own day, marked, and left out of every average, band and range.
    val openDays = rawPoints.filter { it.isOpen }.mapNotNull { runCatching { LocalDate.parse(it.day) }.getOrNull() }.toSet()
    val finished = rawHistory.filterNot { it.first in openDays }
    val buckets = GooseTrendsAggregator.aggregate(if (isBucketed) rawPoints.filterNot { it.isOpen } else rawPoints, range, anchorDate)
    val overlayBuckets = if (secondaryRawPoints.isNotEmpty()) {
        GooseTrendsAggregator.aggregate(if (isBucketed) secondaryRawPoints.filterNot { it.isOpen } else secondaryRawPoints, range, anchorDate)
    } else emptyList()
    val overlayByStart = overlayBuckets.associateBy { it.startDay }

    val vitalEvalByDay = vitalRange?.evaluations?.associateBy { it.day }.orEmpty()
    val isPersonalVital = vitalRange != null && metric != GooseMetricKey.SpO2

    fun isTrustedPersonalEval(ev: VitalBandsBridge.VitalDayEvaluation?): Boolean =
        ev != null && ev.basis == VitalBands.Basis.PERSONAL && !ev.isWarmingUp &&
            ev.lowerEdge != null && ev.upperEdge != null

    fun bucketAllDaysTrusted(startD: LocalDate?, endD: LocalDate?): Boolean {
        if (startD == null || endD == null || endD.isBefore(startD)) return false
        var d: LocalDate = startD
        while (!d.isAfter(endD)) {
            if (!isTrustedPersonalEval(vitalEvalByDay[d])) return false
            d = d.plusDays(1)
        }
        return true
    }

    fun bucketWarmupEval(startD: LocalDate?, endD: LocalDate?): VitalBandsBridge.VitalDayEvaluation? {
        if (startD == null || endD == null || endD.isBefore(startD)) return null
        var lastWarmup: VitalBandsBridge.VitalDayEvaluation? = null
        var d: LocalDate = startD
        while (!d.isAfter(endD)) {
            val ev = vitalEvalByDay[d]
            if (ev != null && ev.isWarmingUp) {
                lastWarmup = ev
            }
            d = d.plusDays(1)
        }
        return lastWarmup
    }

    // Rolling leak-free baseline per daily point
    val displayDays = buckets.mapNotNull { runCatching { LocalDate.parse(it.endDay) }.getOrNull() }
    val rollingBaselines = if (!isBucketed && displayDays.isNotEmpty()) {
        GooseBaselineMath.rollingPriorBands(finished, displayDays, windowDays = 30, minN = 7)
    } else emptyList()

    // Canonical daily calendar window spanning the displayed buckets (`C10`)
    val firstBucketStart = buckets.firstOrNull()?.let { runCatching { LocalDate.parse(it.startDay) }.getOrNull() }
    val lastBucketEnd = buckets.lastOrNull()?.let { runCatching { LocalDate.parse(it.endDay) }.getOrNull() }
    val displayWindow = if (firstBucketStart != null && lastBucketEnd != null && !lastBucketEnd.isBefore(firstBucketStart)) {
        DayWindow(firstBucketStart, lastBucketEnd.plusDays(1))
    } else {
        computeDisplayWindow(range, anchorDate, rawHistory)
    }
    val canonicalDaily = PreparedDailySeries.prepare(
        window = displayWindow,
        records = rawHistory.map { (d, v) -> DailyCell(d, if (d in openDays) ValueState.Unsure(v, metric.openWord) else ValueState.Measured(v)) },
        domainPolicy = metric.domainPolicy(),
    )
    val totalSpanDays = displayWindow.dayCount.coerceAtLeast(1).toDouble()

    val n = buckets.size.coerceAtLeast(1)
    val chartPoints = buckets.mapIndexed { idx, b ->
        val startD = runCatching { LocalDate.parse(b.startDay) }.getOrNull()
        val endD = runCatching { LocalDate.parse(b.endDay) }.getOrNull()
        val minD = b.minDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val maxD = b.maxDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val startFrac: Double
        val endFrac: Double
        val xFrac: Double
        if (isBucketed && startD != null && endD != null && displayWindow.isValid) {
            val sOff = ChronoUnit.DAYS.between(displayWindow.start, startD).toDouble().coerceIn(0.0, totalSpanDays)
            val eOff = (ChronoUnit.DAYS.between(displayWindow.start, endD) + 1L).toDouble().coerceIn(sOff, totalSpanDays)
            startFrac = sOff / totalSpanDays
            endFrac = eOff / totalSpanDays
            xFrac = ((startFrac + endFrac) * 0.5).coerceIn(0.0, 1.0)
        } else {
            startFrac = idx.toDouble() / n.toDouble()
            endFrac = (idx + 1).toDouble() / n.toDouble()
            xFrac = if (n == 1) 0.5 else (idx.toDouble() + 0.5) / n.toDouble()
        }
        val prov = endD?.let { provByDay[it] }
        val bucketFullyTrusted = !isPersonalVital || bucketAllDaysTrusted(startD, endD ?: startD)
        val vEval = when {
            isPersonalVital && isBucketed && !bucketFullyTrusted -> bucketWarmupEval(startD, endD ?: startD)
            else -> endD?.let { vitalEvalByDay[it] }
        }
        val rollingBase = rollingBaselines.getOrNull(idx)

        val quality: PointQuality
        val qualityTag: String?
        var isOutOfRange = false

        val isOpen = !isBucketed && !b.isGap && endD in openDays
        when {
            isOpen -> {
                quality = PointQuality.UNSURE
                qualityTag = metric.openWord
            }
            b.isGap -> {
                quality = if (metric == GooseMetricKey.Charge && prov != null) {
                    PointQuality.UNSCORED
                } else {
                    PointQuality.GAP
                }
                qualityTag = if (metric == GooseMetricKey.Charge && prov != null) {
                    GooseChargeProvenanceText.missingChargeRow(prov)?.let { "${it.first} · ${it.second}" } ?: "No wear"
                } else {
                    "No wear"
                }
            }
            vEval != null && vEval.isOutOfRange -> {
                quality = PointQuality.OUT_OF_RANGE
                qualityTag = vEval.deviationText ?: "Outside range"
                isOutOfRange = true
            }
            vEval != null && vEval.isWarmingUp -> {
                quality = PointQuality.WARMING_UP
                qualityTag = vEval.deviationText
            }
            metric == GooseMetricKey.Charge && prov?.confidence == "low" -> {
                quality = PointQuality.LOW_CONFIDENCE
                val firstCause = GooseChargeProvenanceText.lowConfidenceCauseLines(prov).firstOrNull()
                qualityTag = if (firstCause != null) "Low confidence · $firstCause" else "Low confidence"
            }
            metric == GooseMetricKey.SpO2 && endD != null && spo2TagByDay[endD] in SPO2_OUTSIDE_SOURCE_TAGS -> {
                quality = PointQuality.IMPORTED
                qualityTag = spo2TagByDay[endD]
            }
            b.isPartialCoverage -> {
                quality = PointQuality.SCORED
                qualityTag = "${b.sampleCount} of ${b.expectedDays} ${coverageUnit.lowercase(Locale.US)}"
            }
            else -> {
                quality = PointQuality.SCORED
                qualityTag = if (vEval != null) vEval.deviationText else null
            }
        }

        val deltaText: String? = when {
            b.isGap || isOpen -> null
            vEval != null && !vEval.isWarmingUp && vEval.center != null -> {
                val dStr = metric.formatDelta(b.value!! - vEval.center, system, temp)
                if (vEval.isOutOfRange) vEval.deviationText else dStr?.let { "$it vs baseline" }
            }
            rollingBase is BaselineResult.Available && b.value != null -> {
                val readout = GooseBaselineMath.evaluateDelta(
                    selectedState = ValueState.Measured(b.value),
                    baseline = rollingBase,
                    unit = metric.unit,
                    isPercentagePoints = metric.isPercentagePoints,
                )
                metric.formatDelta(readout.absoluteDelta, system, temp)?.let { "$it vs 30d" }
            }
            else -> null
        }

        val secVal = overlayByStart[b.startDay]?.value?.takeIf { it.isFinite() }

        ChartPoint(
            xKey = b.label,
            xFraction = xFrac,
            day = startD,
            endDay = endD,
            value = b.value,
            min = b.minValue,
            max = b.maxValue,
            minDay = minD,
            maxDay = maxD,
            observedDays = b.sampleCount,
            expectedDays = b.expectedDays,
            missingRuns = b.missingRuns,
            startFraction = startFrac,
            endFraction = endFrac,
            quality = quality,
            qualityTag = qualityTag,
            deltaText = deltaText,
            secondaryValue = secVal,
            provenanceTag = if (endD != null) spo2TagByDay[endD] else null,
            isOutOfRange = isOutOfRange,
        )
    }

    val secondaryPoints = if (secondaryRawPoints.isNotEmpty()) {
        chartPoints.map { cp ->
            cp.copy(
                value = cp.secondaryValue,
                min = cp.secondaryValue,
                max = cp.secondaryValue,
                quality = if (cp.secondaryValue != null) PointQuality.SCORED else PointQuality.GAP,
            )
        }
    } else emptyList()

    // Prior-only per-day/per-bucket bands (`P1 #4`): NEVER paint a personal band backwards across warm-up days.
    // On bucketed horizons (Y1/ALL), withhold the bucket band whenever ANY covered calendar day is still warming up.
    val perPointBands: List<Pair<Double, Double>?> = when {
        isPersonalVital -> chartPoints.map { cp ->
            val startD = cp.day
            val endD = cp.endDay ?: startD
            if (bucketAllDaysTrusted(startD, endD)) {
                val ev = vitalEvalByDay[endD!!]!!
                ev.lowerEdge!! to ev.upperEdge!!
            } else null
        }
        rollingBaselines.isNotEmpty() -> rollingBaselines.map { br ->
            (br as? BaselineResult.Available)?.let { it.low to it.high }
        }
        else -> emptyList()
    }

    val hasAnyWarmupDay = isPersonalVital && perPointBands.any { it == null }
    val fallbackDashedBand: ChartBand? = if (hasAnyWarmupDay && vitalRange?.populationRange != null) {
        ChartBand(
            low = vitalRange.populationRange.start,
            high = vitalRange.populationRange.endInclusive,
            label = "Baseline ${vitalRange.warmupNights}/14 · typical range",
            isPersonalRange = false,
            isDashedOutline = true,
        )
    } else null

    val staticBand: ChartBand? = when {
        metric == GooseMetricKey.SpO2 && vitalRange?.populationRange != null -> ChartBand(
            low = vitalRange.populationRange.start,
            high = vitalRange.populationRange.endInclusive,
            label = "95–100% range",
            isPersonalRange = true,
        )
        metric == GooseMetricKey.Strain -> GooseBaselines.strainTarget(strainTargetCharge)?.let {
            ChartBand(it.low, it.high, "${GooseLogic.formatStrain(it.low)}–${GooseLogic.formatStrain(it.high)} target")
        }
        else -> null
    }

    // Compute window MIN/AVG/MAX from underlying finite raw days (or count-weighted bucket stats, `P2 #6`).
    val windowRawValues = if (firstBucketStart != null && lastBucketEnd != null && finished.isNotEmpty()) {
        finished
            .filter { !it.first.isBefore(firstBucketStart) && !it.first.isAfter(lastBucketEnd) }
            .map { it.second }
    } else emptyList()
    val stats = GooseChartMath.rangeStats(windowRawValues)
        ?: GooseChartMath.windowStatsFromPoints(chartPoints.filter { it.quality != PointQuality.UNSURE })

    val windowOverlayValues = if (firstBucketStart != null && lastBucketEnd != null && secondaryRawPoints.isNotEmpty()) {
        secondaryRawPoints.mapNotNull { pt ->
            if (pt.isOpen || !pt.value.isFinite()) return@mapNotNull null
            val d = runCatching { LocalDate.parse(pt.day) }.getOrNull() ?: return@mapNotNull null
            if (!d.isBefore(firstBucketStart) && !d.isAfter(lastBucketEnd)) pt.value else null
        }
    } else emptyList()
    val secondaryStats = if (secondaryPoints.isNotEmpty()) {
        GooseChartMath.rangeStats(windowOverlayValues) ?: GooseChartMath.windowStatsFromPoints(secondaryPoints)
    } else null

    val (explicitDomain, explicitTicks) = metricYAxis(metric, chartPoints, secondaryPoints, staticBand, fallbackDashedBand, perPointBands, stats?.max)

    val xTicks = buildXTicks(chartPoints, range, dates)
    val targetVal = if (metric == GooseMetricKey.SleepMinutes) 480.0 else if (metric == GooseMetricKey.SleepDebt || metric == GooseMetricKey.SkinTemp) 0.0 else null
    val targetLbl = if (metric == GooseMetricKey.SleepMinutes) "8h target" else null

    val legend = when {
        secondaryStats != null && metric == GooseMetricKey.CaloriesBurned ->
            "Active ${metric.formatValue(secondaryStats.avg, system = system, temp = temp)} avg"
        secondaryStats != null -> "HRV ${GooseLogic.formatHrvMs(secondaryStats.avg)} avg"
        staticBand != null -> staticBand.label
        vitalRange?.latestPersonalBand != null -> "Personal range"
        fallbackDashedBand != null -> fallbackDashedBand.label
        targetLbl != null -> targetLbl
        else -> null
    }

    val rangeStripOverride = if (vitalRange != null) {
        when {
            vitalRange.isWarmingUp -> "Baseline ${vitalRange.warmupNights}/14 · typical range"
            vitalRange.latestPersonalBand != null -> {
                val loStr = metric.formatValue(vitalRange.latestPersonalBand.first, system = system, temp = temp)
                val hiStr = metric.formatValue(vitalRange.latestPersonalBand.second, system = system, temp = temp)
                "Range $loStr–$hiStr · ${vitalRange.daysOutsideCount} days outside · ${range.label}"
            }
            else -> null
        }
    } else null

    val datasetMetricKey = if (metric == GooseMetricKey.Stress) {
        "${metric.wireKey}:${if (personalStressBaseline) "personal" else "today"}"
    } else {
        metric.wireKey
    }

    return GooseChartSeries(
        datasetKey = DatasetKey(
            sourceIdentity = sourceIdentity,
            metricKey = datasetMetricKey,
            windowKey = "${range.name}:$anchorDate",
            zoneId = zone.id,
            revision = revision,
        ),
        coverageUnit = coverageUnit,
        kicker = metric.kicker,
        title = metric.title,
        unit = metric.displayUnit(system, temp),
        markStyle = metric.markStyleFor(range),
        colorRole = metric.colorRole,
        points = chartPoints,
        secondaryPoints = secondaryPoints,
        secondaryLabel = secondaryStats?.let { if (metric == GooseMetricKey.CaloriesBurned) "Active" else "HRV" },
        secondaryUnit = secondaryStats?.let { if (metric == GooseMetricKey.CaloriesBurned) "kcal" else "ms" },
        baselineBand = staticBand,
        perPointBands = perPointBands,
        perPointBandsArePersonal = isPersonalVital,
        fallbackDashedBand = fallbackDashedBand,
        targetLineValue = targetVal,
        targetLineLabel = targetLbl,
        xTicks = xTicks,
        domainPolicy = metric.domainPolicy(),
        explicitYDomain = explicitDomain,
        explicitYTicks = explicitTicks,
        windowStats = stats,
        canonicalDaily = canonicalDaily,
        yFormatter = { metric.formatAxisTick(it, system, temp) },
        valueFormatter = { metric.formatValue(it, system = system, temp = temp) },
        restSummaryValue = metric.formatValue(stats?.avg, system = system, temp = temp),
        restSummaryTag = "AVG",
        restLegendText = legend,
        rangeStripLabel = rangeStripOverride,
        supportsDayJump = true,
        supportsNudge = !isBucketed && chartPoints.size >= 14,
        isBucketedAggregate = isBucketed,
    )
}
