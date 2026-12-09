package com.noop.ui.strain

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import com.noop.ui.designsystem.GooseChartBand
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartOverlaySeries
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseLogic
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.goose.TimedDatum
import com.noop.ui.goose.YAxisDomain
import java.time.ZoneId
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal fun doseTicksInWindow(ticks: List<Long>, window: EpochWindow): List<Long> = ticks.filter { it in window.startS..window.endS }

/** Points the plot keeps; a long session is thinned evenly so the trace keeps its shape. */
private const val MAX_TRACE_POINTS = 360

/** Points the drawn trace holds after smoothing: the kept samples plus the curve between them. */
private const val MAX_DRAWN_POINTS = 720

/** Readings further apart than this are a gap: the curve is not drawn through it. */
private const val MAX_SMOOTH_GAP_S = 120L

/**
 * The trace the plot draws: [samples] (sorted, finite) thinned to [MAX_TRACE_POINTS] while always keeping the
 * highest reading, then a monotone cubic (Fritsch–Butland, the monotone Catmull-Rom) through them, sampled between
 * readings no further apart than [MAX_SMOOTH_GAP_S]. Monotone, so the curve never overshoots a reading: its highest
 * point is a real one. Each point is (epoch seconds as a double, bpm).
 */
internal fun smoothHrTrace(samples: List<TimedDatum>): List<Pair<Double, Double>> {
    val valid = samples.filter { it.value?.isFinite() == true }.sortedBy { it.ts }.distinctBy { it.ts }
    if (valid.isEmpty()) return emptyList()
    val stride = (valid.size / MAX_TRACE_POINTS).coerceAtLeast(1)
    val peak = valid.indices.maxByOrNull { valid[it].value!! }!!
    val kept = valid.filterIndexed { i, _ -> i % stride == 0 || i == valid.lastIndex || i == peak }
    val t = kept.map { it.ts.toDouble() }
    val y = kept.map { it.value!! }
    val n = kept.size
    if (n < 3) return t.zip(y)
    val h = DoubleArray(n - 1) { t[it + 1] - t[it] }
    val d = DoubleArray(n - 1) { (y[it + 1] - y[it]) / h[it] }
    val m = DoubleArray(n) { i ->
        when (i) {
            0 -> d[0]
            n - 1 -> d[n - 2]
            else -> if (d[i - 1] * d[i] <= 0.0) 0.0 else {
                val w1 = 2 * h[i] + h[i - 1]
                val w2 = h[i] + 2 * h[i - 1]
                (w1 + w2) / (w1 / d[i - 1] + w2 / d[i])
            }
        }
    }
    // An end slope steeper than three secants could overshoot; clamp it like PCHIP does.
    if (abs(m[0]) > 3 * abs(d[0])) m[0] = 3 * d[0]
    if (abs(m[n - 1]) > 3 * abs(d[n - 2])) m[n - 1] = 3 * d[n - 2]
    val sub = (MAX_DRAWN_POINTS / n).coerceIn(1, 4)
    val out = ArrayList<Pair<Double, Double>>(n * sub)
    for (i in 0 until n - 1) {
        out += t[i] to y[i]
        if (h[i] > MAX_SMOOTH_GAP_S) continue
        for (j in 1 until sub) {
            val u = j.toDouble() / sub
            val h00 = (1 + 2 * u) * (1 - u) * (1 - u)
            val h10 = u * (1 - u) * (1 - u)
            val h01 = u * u * (3 - 2 * u)
            val h11 = u * u * (u - 1)
            out += (t[i] + u * h[i]) to (h00 * y[i] + h10 * h[i] * m[i] + h01 * y[i + 1] + h11 * h[i] * m[i + 1])
        }
    }
    out += t[n - 1] to y[n - 1]
    return out
}

/** The index of the highest point of [points] (the first, on a tie): the peak is read off the drawn series. */
internal fun peakIndex(points: List<ChartPoint>): Int? =
    points.indices.filter { points[it].value != null }.maxByOrNull { points[it].value!! }

/** The zone tints behind a heart-rate trace (DESIGN-SPEC-R5 §6.2a): one band per zone of [zoneModel]. */
internal fun hrZoneBands(zoneModel: GooseWorkoutHrMath.ZoneModel): List<GooseChartBand> =
    GooseWorkoutHrMath.zoneBands(zoneModel).map { GooseChartBand(it.lowBpm, it.highBpm, it.zone) }

/** The live trace's y range: the readings shown, 6 bpm clear of each end and rounded out to 10, at least 20 bpm tall. */
internal fun liveHrRange(bpm: List<Float>): ClosedFloatingPointRange<Float>? {
    val shown = bpm.filter { it.isFinite() && it > 0f }.ifEmpty { return null }
    val low = floor((shown.min() - 6.0) / 10.0) * 10.0
    val high = ceil((shown.max() + 6.0) / 10.0) * 10.0
    return low.toFloat()..maxOf(low + 20.0, high).toFloat()
}

/**
 * A session's heart rate as one shared chart series over [viewport] (the session plus its recovery minute). The
 * heart-rate zones are tinted behind the trace and ticked on the y axis at each zone's lower edge, labelled outside
 * the plot. The start, the stop and each dose are markers, with their times printed through [dates] like the scrub
 * readout.
 */
internal fun workoutHrSeries(
    key: DatasetKey,
    samples: List<TimedDatum>,
    viewport: EpochWindow,
    workoutEndTs: Long,
    zoneModel: GooseWorkoutHrMath.ZoneModel,
    recovery: GooseWorkoutHrMath.HrrMarker?,
    doseEpochs: List<Long>,
    zone: ZoneId,
    dates: GooseDateFormats,
): GooseChartSeries {
    val span = viewport.durationS.coerceAtLeast(1L).toDouble()
    fun frac(sec: Long) = ((sec - viewport.startS) / span).coerceIn(0.0, 1.0)
    val trace = smoothHrTrace(samples.filter { it.ts in viewport.startS..viewport.endS })
    val points = trace.mapIndexed { i, (ts, bpm) ->
        ChartPoint(xKey = "$i", xFraction = ((ts - viewport.startS) / span).coerceIn(0.0, 1.0), epochS = ts.roundToLong(), value = bpm)
    }
    val peak = peakIndex(points)?.let { points[it] }
    val bands = GooseWorkoutHrMath.zoneBands(zoneModel)
    val low = floor(((points.minOfOrNull { it.value ?: Double.MAX_VALUE } ?: bands.first().lowBpm) - 6.0) / 10.0) * 10.0
    val high = ceil(((points.maxOfOrNull { it.value ?: 0.0 } ?: bands.last().highBpm) + 6.0) / 10.0) * 10.0
    val domain = YAxisDomain(low, maxOf(low + 20.0, high))
    val markers = buildList {
        doseTicksInWindow(doseEpochs, viewport).forEach { add(ChartMarker(frac(it), it, "Dose ${dates.time(it, zone)}")) }
        if (workoutEndTs in viewport.startS..viewport.endS && viewport.endS > workoutEndTs) {
            // Keep the vertical stop rule aligned on the plot while the aligned x-axis end tick carries "Stop <time>" once.
            add(ChartMarker(frac(workoutEndTs), workoutEndTs, ""))
        }
        peak?.let { add(ChartMarker(it.xFraction, it.epochS ?: viewport.startS, "Peak", it.value)) }
        recovery?.takeIf { it.isMeasured }?.let { r ->
            add(ChartMarker(r.post60Fraction, r.post60Ts, r.measuredDropBpm?.let { GooseLogic.formatHrr60(-it) } ?: "60 s", r.post60HrBpm))
        }
    }
    val stopTs = workoutEndTs.coerceIn(viewport.startS, viewport.endS)
    val midTs = viewport.startS + (stopTs - viewport.startS) / 2L
    val xTicks = buildList {
        add(PositionedXTick(frac(viewport.startS), dates.time(viewport.startS, zone), viewport.startS))
        if (midTs > viewport.startS && midTs < stopTs) {
            add(PositionedXTick(frac(midTs), dates.time(midTs, zone), midTs))
        }
        if (stopTs > viewport.startS) {
            add(PositionedXTick(frac(stopTs), "Stop ${dates.time(stopTs, zone)}", stopTs))
        }
    }
    return GooseChartSeries(
        datasetKey = key,
        kicker = "",
        title = "",
        unit = "bpm",
        markStyle = ChartMarkStyle.LINE,
        colorRole = GooseChartColorRole.STRAIN,
        points = points,
        markers = markers,
        xTicks = xTicks,
        zoneBands = hrZoneBands(zoneModel),
        explicitYDomain = domain,
        explicitYTicks = bands.map { it.lowBpm }.filter { it > domain.low && it < domain.high }.ifEmpty { listOf(domain.low, domain.high) },
        yFormatter = { String.format(Locale.US, "%.0f", it) },
        valueFormatter = { "${it.roundToInt()} bpm" },
        restSummaryValue = peak?.value?.let { "Peak ${it.roundToInt()} bpm" }.orEmpty(),
        restSummaryTag = peak?.epochS?.let { "at ${GooseWorkoutHrMath.formatElapsed(it - viewport.startS)}" }.orEmpty(),
        restLegendText = "Heart rate · zone edges",
        supportsDayJump = false,
        plainMarkerLabels = true,
    )
}

/** The scrubbed instant: elapsed time and clock time, the heart rate, and the zone it falls in. */
internal fun workoutHrReadout(
    point: ChartPoint,
    workoutStartTs: Long,
    workoutEndTs: Long,
    zoneModel: GooseWorkoutHrMath.ZoneModel,
    zone: ZoneId,
    dates: GooseDateFormats,
): ScrubReadout {
    val at = point.epochS ?: workoutStartTs
    val bpm = point.value
    val zoneNumber = bpm?.let { GooseWorkoutHrMath.zoneForBpm(it, zoneModel) }
    return ScrubReadout(
        primaryLabel = "${GooseWorkoutHrMath.formatElapsed(at - workoutStartTs)} · ${dates.time(at, zone)}",
        contextLabel = when {
            bpm == null -> "No heart rate"
            at > workoutEndTs -> "After stop"
            zoneNumber != null -> "Zone $zoneNumber"
            else -> "Below zone 1"
        },
        valueText = bpm?.let { "${it.roundToInt()} bpm" } ?: "—",
        isGapOrMissing = bpm == null,
        valueColorRole = GooseChartColorRole.STRAIN,
    )
}

/**
 * Pace by split (06i): one point per split row the table shows, at the split's middle on the distance axis, with a
 * dashed session average. The same splits as the table, so the two can never disagree. Null without a split.
 */
internal fun workoutPaceSeries(key: DatasetKey, result: WorkoutSplitMath.Result, system: com.noop.prefs.UnitSystem): GooseChartSeries? {
    val rows = shownSplits(result)
    if (rows.isEmpty() || result.totalDistanceM <= 0.0) return null
    val unitM = WorkoutSplitMath.unitMeters(system)
    val unit = com.noop.ui.UnitFormatter.distanceUnit(system)
    var startM = 0.0
    val points = rows.map { s ->
        val mid = (startM + s.distanceM / 2) / result.totalDistanceM
        startM += s.distanceM
        ChartPoint(xKey = "${s.index}", xFraction = mid.coerceIn(0.0, 1.0), value = s.paceSecPerKm?.let { it * unitM / 1000.0 })
    }
    val avg = result.activeSeconds / result.totalDistanceM * unitM
    val fastest = rows.filter { it.full }.ifEmpty { rows }.minByOrNull { it.paceSecPerKm ?: Double.MAX_VALUE }
    fun mmss(sec: Double): String = sec.roundToInt().let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }
    return GooseChartSeries(
        datasetKey = key.copy(metricKey = key.metricKey + ":pace:${system.raw}"),
        kicker = "",
        title = "",
        unit = "/$unit",
        markStyle = ChartMarkStyle.LINE_WITH_DOTS,
        colorRole = GooseChartColorRole.NEUTRAL,
        points = points,
        overlaySeries = listOf(
            ChartOverlaySeries(
                id = "pace_avg", label = "Average", colorRole = GooseChartColorRole.NEUTRAL, dashed = true,
                points = listOf(ChartPoint("avg0", 0.0, value = avg), ChartPoint("avg1", 1.0, value = avg)),
            ),
        ),
        xTicks = listOf(PositionedXTick(0.0, "0"), PositionedXTick(1.0, com.noop.ui.UnitFormatter.distanceFromMeters(result.totalDistanceM, system))),
        yFormatter = ::mmss,
        valueFormatter = { "${mmss(it)} /$unit" },
        restSummaryValue = fastest?.let { "Fastest $unit ${it.index}" }.orEmpty(),
        restSummaryTag = fastest?.paceSecPerKm?.let { "${mmss(it * unitM / 1000.0)} /$unit" }.orEmpty(),
        restLegendText = "Pace by $unit · dashed average",
        supportsDayJump = false,
        plainMarkerLabels = true,
    )
}

/** The scrubbed split on the pace plot: "Km 3" and its pace. */
internal fun workoutPaceReadout(point: ChartPoint, system: com.noop.prefs.UnitSystem): ScrubReadout {
    val unit = com.noop.ui.UnitFormatter.distanceUnit(system)
    return ScrubReadout(
        primaryLabel = "${unit.replaceFirstChar { it.uppercase() }} ${point.xKey}",
        contextLabel = "Pace",
        valueText = point.value?.roundToInt()?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')} /$unit" } ?: "—",
        isGapOrMissing = point.value == null,
    )
}
