package com.noop.ui.today

import com.noop.analytics.DaytimeStress
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.ChartHit
import com.noop.ui.goose.ChartWindow
import com.noop.ui.goose.ChartWindowKind
import com.noop.ui.goose.DomainPolicy
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.ExclusionReason
import com.noop.ui.goose.GapPolicy
import com.noop.ui.GooseLogic
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.ui.goose.PreparedInterval
import com.noop.ui.goose.PreparedIntervalSeries
import com.noop.ui.goose.PreparedTimedSeries
import com.noop.ui.goose.TimeTick
import com.noop.ui.goose.TimedDatum
import com.noop.ui.goose.ValueState
import com.noop.ui.strain.sessionMinutes
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt

data class DayRangeStats(
    val min: Double,
    val avg: Double,
    val max: Double,
    val count: Int,
)

data class StressCadence(
    val binDurationS: Long,
    val maxJoinGapS: Long,
    val label: String,
)

open class PreparedDayData(
    val date: LocalDate,
    val zone: ZoneId,
    val dayWindow: EpochWindow,
    val hrSeries: PreparedTimedSeries,
    val hrGrainTag: String,
    val stressIntervals: PreparedIntervalSeries?,
    val stressSegments: List<List<PreparedInterval>>,
    val stressWindow: EpochWindow?,
    val stressCadence: StressCadence?,
    val windows: List<ChartWindow>,
    val ticks: List<TimeTick>,
    val dayMeanStress: Double?,
    val hrStats: DayRangeStats?,
    val stressRmssdByStartS: Map<Long, Double> = emptyMap(),
)

open class DayScrubReadout(
    val timestampS: Long,
    val timeText: String,
    val hrBpm: Double?,
    val stressLevel: Double?,
    val stressMaskReason: ExclusionReason?,
    val isHrGap: Boolean,
    val isStressGap: Boolean,
    val activeWindow: ChartWindow?,
    val hudLine1: String,
    val hudLine2: String,
    val isGapOnly: Boolean,
    val rmssdMs: Double? = null,
)

internal fun localDayEpochWindow(date: LocalDate, zone: ZoneId): EpochWindow {
    val start = date.atStartOfDay(zone).toEpochSecond()
    val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
    return EpochWindow(start, max(start + 1L, end))
}

internal fun computeDayRangeStats(values: List<Double?>): DayRangeStats? {
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    var sum = 0.0
    var count = 0
    for (v in values) {
        if (v == null || !v.isFinite()) continue
        if (v < lo) lo = v
        if (v > hi) hi = v
        sum += v
        count++
    }
    return if (count == 0) null else DayRangeStats(min = lo, avg = sum / count.toDouble(), max = hi, count = count)
}

internal fun sparseDayTicks(
    window: EpochWindow,
    zone: ZoneId,
    dates: GooseDateFormats,
): List<TimeTick> {
    if (!window.isValid) return emptyList()
    val dur = window.durationS.toDouble()
    val targetHours = setOf(0, 6, 12, 18)
    val out = ArrayList<TimeTick>(5)
    var ts = window.startS
    while (ts < window.endS) {
        val zdt = Instant.ofEpochSecond(ts).atZone(zone)
        if (zdt.hour in targetHours && zdt.minute == 0) {
            out.add(TimeTick(instantS = ts, fraction = ((ts - window.startS) / dur).coerceIn(0.0, 1.0), label = dates.time(ts, zone)))
        }
        ts += 3_600L
    }
    out.add(TimeTick(instantS = window.endS, fraction = 1.0, label = dates.time(window.endS, zone)))
    return out
}

object GooseDayChartMath {

    const val DEFAULT_HR_GAP_SEC: Long = 900L
    const val STRESS_BANKED_BIN_SEC: Long = 30L
    const val STRESS_HOURLY_BIN_SEC: Long = 3_600L

    fun resolveStressCadence(
        points: List<DaytimeStress.HourPoint>,
        densityMode: String,
    ): StressCadence {
        if (points.size >= 2) {
            val sorted = points.sortedBy { it.startTs }
            var minPositiveDt = Long.MAX_VALUE
            for (i in 1 until sorted.size) {
                val dt = sorted[i].startTs - sorted[i - 1].startTs
                if (dt in 1L until minPositiveDt) minPositiveDt = dt
            }
            if (minPositiveDt <= STRESS_BANKED_BIN_SEC) {
                return StressCadence(STRESS_BANKED_BIN_SEC, STRESS_BANKED_BIN_SEC, "30S BINS")
            }
            if (minPositiveDt < STRESS_HOURLY_BIN_SEC) {
                val mins = (minPositiveDt / 60L).coerceAtLeast(1L)
                return StressCadence(minPositiveDt, minPositiveDt, "${mins}M STRIDE")
            }
        }
        return if (densityMode == "30s_banked" && points.size <= 1) {
            StressCadence(STRESS_BANKED_BIN_SEC, STRESS_BANKED_BIN_SEC, "30S BINS")
        } else {
            StressCadence(STRESS_HOURLY_BIN_SEC, STRESS_HOURLY_BIN_SEC, "HOURLY")
        }
    }

    fun exclusionForMaskReason(maskReason: String?): ExclusionReason = when (maskReason?.trim()?.lowercase(Locale.US)) {
        "post_workout", "post_workout_shadow" -> ExclusionReason.POST_WORKOUT_MASK
        "motion" -> ExclusionReason.MOTION_MASK
        else -> ExclusionReason.ACTIVITY_MASK
    }

    fun prepareStressIntervals(
        window: EpochWindow,
        points: List<DaytimeStress.HourPoint>,
        cadence: StressCadence,
    ): Pair<PreparedIntervalSeries, List<List<PreparedInterval>>> {
        val sorted = points.sortedBy { it.startTs }
        val intervals = ArrayList<PreparedInterval>(sorted.size)
        for (i in sorted.indices) {
            val pt = sorted[i]
            val start = pt.startTs
            val nextStart = sorted.getOrNull(i + 1)?.startTs
            val rawEnd = start + cadence.binDurationS
            val boundedEnd = min(window.endS, if (nextStart != null && nextStart > start) min(rawEnd, nextStart) else rawEnd)
            if (boundedEnd <= start) continue
            val state: ValueState = when {
                pt.maskedForActivity -> ValueState.Excluded(exclusionForMaskReason(pt.maskReason))
                pt.level == null -> ValueState.Unscored
                !pt.level.isFinite() -> ValueState.Invalid
                else -> ValueState.Measured(pt.level.coerceIn(0.0, 3.0), "stress")
            }
            val tag = when (state) {
                is ValueState.Excluded -> state.reason.label
                ValueState.Unscored -> "UNSCORED"
                else -> null
            }
            intervals.add(PreparedInterval(i, start, boundedEnd, state, tag))
        }
        val series = PreparedIntervalSeries(window, intervals)

        val segs = ArrayList<MutableList<PreparedInterval>>()
        var cur: MutableList<PreparedInterval>? = null
        for (iv in series.intervals) {
            if (!iv.state.isScorable) {
                cur?.let { segs.add(it); cur = null }
                continue
            }
            val c = cur
            if (c == null) cur = mutableListOf(iv)
            else if (iv.startS - c.last().endS > 0L) { segs.add(c); cur = mutableListOf(iv) }
            else c.add(iv)
        }
        cur?.let { segs.add(it) }
        return series to segs
    }

    fun prepareDayChart(
        date: LocalDate,
        zone: ZoneId,
        hrSamples: List<TimedDatum>,
        hrGrainTag: String = "5 min mean",
        stressPoints: List<DaytimeStress.HourPoint> = emptyList(),
        stressDensityMode: String = "hourly",
        stressWindow: EpochWindow? = null,
        dayMeanStress: Double? = null,
        mainNight: CoreRead.Night? = null,
        naps: List<CoreRead.Nap> = emptyList(),
        workouts: List<WorkoutRow> = emptyList(),
        maxHrGapS: Long = DEFAULT_HR_GAP_SEC,
        hrSnapToleranceS: Long = DEFAULT_HR_GAP_SEC,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
    ): PreparedDayData {
        val dayWin = localDayEpochWindow(date, zone)
        val hrSeries = PreparedTimedSeries.prepare(
            window = dayWin, rawSamples = hrSamples,
            gapPolicy = GapPolicy(maxJoinGapS = maxHrGapS, snapToleranceS = hrSnapToleranceS),
            domainPolicy = DomainPolicy(minPadding = 6.0, paddingFraction = 0.08, legalBounds = 25.0 to 230.0),
        )
        val cadence = if (stressPoints.isNotEmpty()) resolveStressCadence(stressPoints, stressDensityMode) else null
        val (stressSeries, stressSegs) = if (cadence != null && stressPoints.isNotEmpty()) {
            prepareStressIntervals(stressWindow ?: dayWin, stressPoints, cadence)
        } else null to emptyList()

        val dur = dayWin.durationS.toDouble()
        val chartWindows = buildList {
            mainNight?.let { n ->
                val s = max(n.startTs, dayWin.startS); val e = min(n.endTs, dayWin.endS)
                if (e > s) {
                    val durMin = ((n.endTs - n.startTs).coerceAtLeast(0L)) / 60.0
                    val rhrText = n.restingHr?.let { " · RHR $it" }.orEmpty()
                    add(ChartWindow("sleep:${n.startTs}", (s - dayWin.startS) / dur, (e - dayWin.startS) / dur, n.startTs, n.endTs, ChartWindowKind.SLEEP, "Sleep", "Sleep · ${dates.time(n.startTs, zone)}–${dates.time(n.endTs, zone)} · ${GooseLogic.formatDurationMinutes(durMin)}$rhrText", "Open"))
                }
            }
            naps.forEachIndexed { idx, nap ->
                val s = max(nap.startTs, dayWin.startS); val e = min(nap.endTs, dayWin.endS)
                if (e > s) {
                    add(ChartWindow("nap:$idx:${nap.startTs}", (s - dayWin.startS) / dur, (e - dayWin.startS) / dur, nap.startTs, nap.endTs, ChartWindowKind.NAP, "Nap", "Nap · ${dates.time(nap.startTs, zone)}–${dates.time(nap.endTs, zone)} · ${GooseLogic.formatDurationMinutes(nap.asleepMinutes)}", "Open"))
                }
            }
            workouts.forEach { w ->
                val s = max(w.startTs, dayWin.startS); val e = min(w.endTs, dayWin.endS)
                if (e > s) {
                    val hrPart = buildString { w.avgHr?.let { append(" · Avg $it") }; w.maxHr?.let { append(" · Max $it") } }
                    add(ChartWindow("workout:${w.deviceId}:${w.startTs}:${w.sport}", (s - dayWin.startS) / dur, (e - dayWin.startS) / dur, w.startTs, w.endTs, ChartWindowKind.WORKOUT, w.sport, "${w.sport} · ${dates.time(w.startTs, zone)}–${dates.time(w.endTs, zone)} · ${GooseLogic.formatDurationMinutes(w.sessionMinutes())}$hrPart", "Open"))
                }
            }
        }
        val hrStats = computeDayRangeStats(hrSeries.validSamples.map { it.state.numericValue })
        val stressRmssd = buildMap<Long, Double>(stressPoints.size) {
            for (pt in stressPoints) {
                val r = pt.rmssd
                if (!pt.maskedForActivity && r != null && r.isFinite() && r > 0.0) put(pt.startTs, r)
            }
        }
        return PreparedDayData(
            date = date, zone = zone, dayWindow = dayWin, hrSeries = hrSeries, hrGrainTag = hrGrainTag,
            stressIntervals = stressSeries, stressSegments = stressSegs, stressWindow = stressWindow,
            stressCadence = cadence, windows = chartWindows, ticks = sparseDayTicks(dayWin, zone, dates),
            dayMeanStress = dayMeanStress, hrStats = hrStats, stressRmssdByStartS = stressRmssd,
        )
    }

    fun windowAtTimestamp(windows: List<ChartWindow>, timestampS: Long): ChartWindow? =
        windows.firstOrNull { it.kind == ChartWindowKind.WORKOUT && timestampS in it.startS until it.endS }
            ?: windows.firstOrNull { timestampS in it.startS until it.endS }

    fun readoutAtOffset(
        prepared: PreparedDayData,
        offsetS: Double,
        maxHr: Int = 190,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
    ): DayScrubReadout {
        val ts = prepared.dayWindow.startS + round(offsetS).toLong()
        val timeText = dates.time(ts, prepared.zone)
        val hrBpm = (prepared.hrSeries.hitAtOffset(offsetS) as? ChartHit.TimeSample)?.state?.numericValue
        val isHrGap = hrBpm == null
        val stressCell = prepared.stressIntervals?.let { it.hitAtOffset((ts - it.window.startS).toDouble()) } as? ChartHit.IntervalCell
        val stressVal = stressCell?.state?.numericValue
        val maskReason = (stressCell?.state as? ValueState.Excluded)?.reason
        val rmssdMs = if (maskReason == null && stressCell != null) prepared.stressRmssdByStartS[stressCell.startS] else null
        val isStressGap = stressVal == null && maskReason == null
        val win = windowAtTimestamp(prepared.windows, ts)

        if (isHrGap && isStressGap && maskReason == null) {
            return DayScrubReadout(ts, timeText, null, null, null, true, true, win, timeText, "No data", true, null)
        }
        val parts = ArrayList<String>(5)
        if (hrBpm != null) parts.add("HR ${hrBpm.roundToInt()} bpm")
        if (win != null && win.kind == ChartWindowKind.WORKOUT && hrBpm != null) {
            val z = GooseWorkoutHrMath.zoneForBpm(hrBpm, maxHr)
            parts.add(if (z != null) "${win.title} · Z$z" else win.title)
        }
        when {
            maskReason != null -> parts.add(maskReason.label)
            stressVal != null -> parts.add(String.format(Locale.US, "STRESS %.1f / 3.0", stressVal))
        }
        if (rmssdMs != null) parts.add("RMSSD ${rmssdMs.roundToInt()} ms")
        return DayScrubReadout(ts, timeText, hrBpm, stressVal, maskReason, isHrGap, isStressGap, win, timeText, parts.joinToString(" · ").ifEmpty { "No data" }, false, rmssdMs)
    }
}
