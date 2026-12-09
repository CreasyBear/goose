package com.noop.ui.strain

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import com.noop.data.WorkoutRow
import com.noop.ui.WorkoutEditing
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseLogic
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.StrainTargetBand
import com.noop.ui.goose.TimedDatum
import com.noop.ui.goose.YAxisDomain
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val BORG_MAX = 21.0

internal data class StrainChronographPoint(
    val ts: Long,
    val xFraction: Float,
    val strain21: Double,
    /** The last heart rate at or before [ts] (the day's first before any). */
    val bpm: Double,
)

internal data class StrainWorkoutBand(
    val startFrac: Float,
    val endFrac: Float,
    val label: String,
)

internal data class StrainChronographModel(
    val points: List<StrainChronographPoint>,
    val workoutBands: List<StrainWorkoutBand>,
    val targetMin: Double,
    val targetMax: Double,
    val finalStrain21: Double?,
)

/**
 * The day's cumulative Strain from the core's own curve ([curve], `read.dayEffort`: the day's score over each
 * five-minute prefix, by the rules the day's Strain is scored with). Never falls, never passes the day's Strain
 * ([authoritativeDayStrain0To21], the stored row when there is one) and ends on it exactly, so the chart and the
 * number agree. A day with fewer than two heart rates draws no curve.
 */
internal fun computeCumulativeStrainChronograph(
    curve: List<Pair<Long, Double>>,
    hrPoints: List<TimedDatum>,
    dayWindow: EpochWindow,
    workouts: List<WorkoutRow>,
    target: StrainTargetBand,
    authoritativeDayStrain0To21: Double?,
): StrainChronographModel {
    val safeStart = dayWindow.startS
    val durS = dayWindow.durationS.coerceAtLeast(1L).toDouble()
    val workoutBands = workouts.mapNotNull { w ->
        val lo = max(w.startTs, dayWindow.startS)
        val hi = min(w.endTs, dayWindow.endS)
        if (hi <= lo) null else StrainWorkoutBand(
            startFrac = ((lo - safeStart).toDouble() / durS).toFloat().coerceIn(0f, 1f),
            endFrac = ((hi - safeStart).toDouble() / durS).toFloat().coerceIn(0f, 1f),
            label = w.sport,
        )
    }
    val hr = hrPoints.filter { it.ts in dayWindow.startS until dayWindow.endS && it.value?.isFinite() == true }.sortedBy { it.ts }
    val authStrain = authoritativeDayStrain0To21?.takeIf { it.isFinite() && it >= 0.0 }?.coerceIn(0.0, BORG_MAX)
    val final = authStrain ?: GooseLogic.effortToWhoopStrain(curve.lastOrNull()?.second)
    var maxSeen = 0.0
    var h = 0
    val points = if (hr.size < 2 || final == null) emptyList() else curve.mapIndexed { i, (ts, effort) ->
        while (h + 1 < hr.size && hr[h + 1].ts <= ts) h++
        maxSeen = max(maxSeen, GooseLogic.effortToWhoopStrain(effort) ?: 0.0)
        StrainChronographPoint(
            ts = ts,
            xFraction = ((ts - safeStart).toDouble() / durS).toFloat().coerceIn(0f, 1f),
            strain21 = if (i == curve.lastIndex) final else min(maxSeen, final),
            bpm = hr[h].value!!,
        )
    }
    return StrainChronographModel(
        points = points,
        workoutBands = workoutBands,
        targetMin = target.min.coerceIn(0.0, BORG_MAX),
        targetMax = target.max.coerceIn(0.0, BORG_MAX),
        finalStrain21 = final,
    )
}

internal fun resolveStrainChronographScrubIndex(
    xFraction: Float,
    points: List<StrainChronographPoint>,
): Int? {
    if (points.isEmpty() || !xFraction.isFinite()) return null
    val target = xFraction.coerceIn(0f, 1f)
    var bestIdx = 0
    var bestDist = abs(points[0].xFraction - target)
    for (i in 1 until points.size) {
        val dist = abs(points[i].xFraction - target)
        if (dist < bestDist) {
            bestDist = dist
            bestIdx = i
        }
    }
    return bestIdx
}

/**
 * The day's cumulative Strain as one shared chart series on the civil day's clock: the rising curve, the target as
 * the shaded band, each workout as a marker. Every point carries its heart rate, so the scrub reads both.
 * Axis ticks and the scrub print the time through [dates], one clock format on the whole chart.
 */
internal fun strainDaySeries(
    model: StrainChronographModel,
    key: DatasetKey,
    date: LocalDate,
    zone: ZoneId,
    dates: GooseDateFormats,
    workouts: List<WorkoutRow>,
): GooseChartSeries {
    val start = date.atStartOfDay(zone).toEpochSecond()
    val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
    val span = (end - start).coerceAtLeast(1L).toDouble()
    fun frac(sec: Long) = ((sec - start) / span).coerceIn(0.0, 1.0)
    val points = model.points.map {
        ChartPoint(xKey = it.ts.toString(), xFraction = it.xFraction.toDouble(), day = date, epochS = it.ts, value = it.strain21, secondaryValue = it.bpm)
    }
    val top = ceil(max(model.targetMax, model.finalStrain21 ?: 0.0) + 1.0).coerceIn(4.0, BORG_MAX)
    return GooseChartSeries(
        datasetKey = key,
        kicker = "",
        title = "",
        unit = "",
        markStyle = ChartMarkStyle.AREA,
        colorRole = GooseChartColorRole.STRAIN,
        points = points,
        baselineBand = ChartBand(low = model.targetMin, high = model.targetMax, label = "Target"),
        markers = workouts.filter { it.startTs in start until end }.map {
            ChartMarker(fraction = frac(it.startTs), instantS = it.startTs, label = WorkoutEditing.displaySport(it.sport))
        },
        xTicks = listOf(0, 6, 12, 18).map { h ->
            val at = date.atTime(h, 0).atZone(zone).toEpochSecond()
            PositionedXTick(frac(at), dates.hourLabel(h), at)
        },
        explicitYDomain = YAxisDomain(0.0, top),
        yFormatter = { String.format(Locale.US, "%.0f", it) },
        valueFormatter = { GooseLogic.formatStrain(it) },
        restSummaryValue = "",
        restSummaryTag = "",
        restLegendText = "Cumulative ${GooseGlossary.STRAIN} · target band",
        supportsDayJump = false,
        plainMarkerLabels = true,
    )
}

/** The scrubbed instant: its time, the Strain reached by then, and the heart rate at that moment. */
internal fun strainDayReadout(point: ChartPoint, dates: GooseDateFormats, zone: ZoneId): ScrubReadout = ScrubReadout(
    primaryLabel = dates.time(point.epochS ?: 0L, zone),
    contextLabel = point.secondaryValue?.let { "HR ${it.roundToInt()} bpm" } ?: "No heart rate",
    valueText = point.value?.let { "${GooseGlossary.STRAIN} ${GooseLogic.formatStrain(it)}" } ?: "—",
    valueColorRole = GooseChartColorRole.STRAIN,
)
