package com.noop.ui.goose

import com.noop.analytics.DaytimeStress
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure, Compose-free math for the unified 24h Stress + Daytime HR dual-layer chart (`F01`, `F02`, `C07`, `C08`, `C09`).
 *
 * Guarantees:
 * - Cadence-aware stress interval construction: `30s_banked` uses exact 30-second intervals `[t, t+30)`,
 *   while sliding/hourly stress preserves its explicit cadence stride without applying 30-minute mask widths to 30s bins.
 * - HR uses timestamp-space gap segmentation (`dt > maxJoinGapS`, strict `>`); gaps NEVER return a daily mean.
 * - Sleep, Nap, and Workout window hit-testing + summary formatting for tap-to-pin window inspection.
 * - DST-safe local-day bounds and instant-positioned clock ticks via [GooseChartTimeMath].
 */
object GooseDayChartMath {

    const val DEFAULT_HR_GAP_SEC: Long = 900L
    const val STRESS_BANKED_BIN_SEC: Long = 30L
    const val STRESS_HOURLY_BIN_SEC: Long = 3_600L

    data class StressCadence(
        val binDurationS: Long,
        val maxJoinGapS: Long,
        val label: String,
    )

    data class PreparedDayChart(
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
        val hrStats: GooseChartMath.RangeStats?,
        val stressRmssdByStartS: Map<Long, Double> = emptyMap(),
    )

    data class DayScrubReadout(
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

    /** Resolves exact interval width from producer grain metadata (`F01`/`C07`). */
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
                return StressCadence(
                    binDurationS = STRESS_BANKED_BIN_SEC,
                    maxJoinGapS = STRESS_BANKED_BIN_SEC,
                    label = "30S BINS",
                )
            }
            if (minPositiveDt < STRESS_HOURLY_BIN_SEC) {
                return StressCadence(
                    binDurationS = minPositiveDt,
                    maxJoinGapS = minPositiveDt,
                    label = "${(minPositiveDt / 60L).coerceAtLeast(1L)}M STRIDE",
                )
            }
        }
        return if (densityMode == "30s_banked" && points.size <= 1) {
            StressCadence(
                binDurationS = STRESS_BANKED_BIN_SEC,
                maxJoinGapS = STRESS_BANKED_BIN_SEC,
                label = "30S BINS",
            )
        } else {
            StressCadence(
                binDurationS = STRESS_HOURLY_BIN_SEC,
                maxJoinGapS = STRESS_HOURLY_BIN_SEC,
                label = "HOURLY",
            )
        }
    }

    fun exclusionForMaskReason(maskReason: String?): ExclusionReason = when (maskReason?.trim()?.lowercase(Locale.US)) {
        "post_workout", "post_workout_shadow" -> ExclusionReason.POST_WORKOUT_MASK
        "motion" -> ExclusionReason.MOTION_MASK
        else -> ExclusionReason.ACTIVITY_MASK
    }

    /**
     * Builds cadence-aware stress intervals `[startTs, endTs)` where `endTs = min(startTs + binDurationS, nextStartTs, window.endS)`.
     * Never stretches a 30-second bin or mask into an 1800-second block (`C07`).
     */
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
            val boundedEnd = min(
                window.endS,
                if (nextStart != null && nextStart > start) min(rawEnd, nextStart) else rawEnd,
            )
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

        // Contiguous scored segments only — never draw across masks, unscored, invalid, or missing holes (`C07`).
        val segs = ArrayList<MutableList<PreparedInterval>>()
        var cur: MutableList<PreparedInterval>? = null
        for (iv in series.intervals) {
            if (!iv.state.isScorable) {
                cur?.let { segs.add(it); cur = null }
                continue
            }
            val c = cur
            if (c == null) {
                cur = mutableListOf(iv)
            } else {
                val prev = c.last()
                val gap = iv.startS - prev.endS
                if (gap > 0L) {
                    segs.add(c)
                    cur = mutableListOf(iv)
                } else {
                    c.add(iv)
                }
            }
        }
        cur?.let { segs.add(it) }
        return series to segs
    }

    fun prepareDayChart(
        date: LocalDate,
        zone: ZoneId,
        hrSamples: List<TimedDatum>,
        hrGrainTag: String = "5 MIN MEAN",
        stressPoints: List<DaytimeStress.HourPoint> = emptyList(),
        stressDensityMode: String = "hourly",
        stressWindow: EpochWindow? = null,
        dayMeanStress: Double? = null,
        mainNight: CoreRead.Night? = null,
        naps: List<CoreRead.Nap> = emptyList(),
        workouts: List<WorkoutRow> = emptyList(),
        maxHrGapS: Long = DEFAULT_HR_GAP_SEC,
        hrSnapToleranceS: Long = DEFAULT_HR_GAP_SEC,
    ): PreparedDayChart {
        val dayWin = GooseChartTimeMath.localDayWindow(date, zone)
        val hrSeries = PreparedTimedSeries.prepare(
            window = dayWin,
            rawSamples = hrSamples,
            gapPolicy = GapPolicy(maxJoinGapS = maxHrGapS, snapToleranceS = hrSnapToleranceS),
            domainPolicy = DomainPolicy(minPadding = 6.0, paddingFraction = 0.08, legalBounds = 25.0 to 230.0),
        )
        val cadence = if (stressPoints.isNotEmpty()) resolveStressCadence(stressPoints, stressDensityMode) else null
        val effectiveStressWin = stressWindow ?: dayWin
        val (stressSeries, stressSegs) = if (cadence != null && stressPoints.isNotEmpty()) {
            prepareStressIntervals(effectiveStressWin, stressPoints, cadence)
        } else {
            null to emptyList()
        }

        val dur = dayWin.durationS.toDouble()
        val chartWindows = buildList {
            mainNight?.let { n ->
                val s = max(n.startTs, dayWin.startS)
                val e = min(n.endTs, dayWin.endS)
                if (e > s) {
                    val durMin = ((n.endTs - n.startTs).coerceAtLeast(0L)) / 60.0
                    val rhrText = n.restingHr?.let { " · RHR $it" }.orEmpty()
                    val tStart = GooseChartTimeMath.formatClockTime(n.startTs, zone)
                    val tEnd = GooseChartTimeMath.formatClockTime(n.endTs, zone)
                    add(
                        ChartWindow(
                            id = "sleep:${n.startTs}",
                            startFraction = (s - dayWin.startS).toDouble() / dur,
                            endFraction = (e - dayWin.startS).toDouble() / dur,
                            startS = n.startTs,
                            endS = n.endTs,
                            kind = ChartWindowKind.SLEEP,
                            title = "SLEEP",
                            summary = "SLEEP · $tStart–$tEnd · ${GooseLogic.formatDurationMinutes(durMin)}$rhrText",
                            actionLabel = "OPEN ›",
                        ),
                    )
                }
            }
            naps.forEachIndexed { idx, nap ->
                val s = max(nap.startTs, dayWin.startS)
                val e = min(nap.endTs, dayWin.endS)
                if (e > s) {
                    val tStart = GooseChartTimeMath.formatClockTime(nap.startTs, zone)
                    val tEnd = GooseChartTimeMath.formatClockTime(nap.endTs, zone)
                    add(
                        ChartWindow(
                            id = "nap:$idx:${nap.startTs}",
                            startFraction = (s - dayWin.startS).toDouble() / dur,
                            endFraction = (e - dayWin.startS).toDouble() / dur,
                            startS = nap.startTs,
                            endS = nap.endTs,
                            kind = ChartWindowKind.NAP,
                            title = "NAP",
                            summary = "NAP · $tStart–$tEnd · ${GooseLogic.formatDurationMinutes(nap.asleepMinutes)}",
                            actionLabel = "OPEN ›",
                        ),
                    )
                }
            }
            workouts.forEach { w ->
                val s = max(w.startTs, dayWin.startS)
                val e = min(w.endTs, dayWin.endS)
                if (e > s) {
                    val durMin = (w.durationS ?: (w.endTs - w.startTs).toDouble()) / 60.0
                    val sport = w.sport.uppercase(Locale.US)
                    val tStart = GooseChartTimeMath.formatClockTime(w.startTs, zone)
                    val tEnd = GooseChartTimeMath.formatClockTime(w.endTs, zone)
                    val hrPart = buildString {
                        w.avgHr?.let { append(" · AVG $it") }
                        w.maxHr?.let { append(" · MAX $it") }
                    }
                    add(
                        ChartWindow(
                            id = "workout:${w.deviceId}:${w.startTs}:${w.sport}",
                            startFraction = (s - dayWin.startS).toDouble() / dur,
                            endFraction = (e - dayWin.startS).toDouble() / dur,
                            startS = w.startTs,
                            endS = w.endTs,
                            kind = ChartWindowKind.WORKOUT,
                            title = sport,
                            summary = "$sport · $tStart–$tEnd · ${GooseLogic.formatDurationMinutes(durMin)}$hrPart",
                            actionLabel = "OPEN ›",
                        ),
                    )
                }
            }
        }

        val hrStats = GooseChartMath.rangeStats(hrSeries.validSamples.map { it.state.numericValue })
        val stressRmssdByStartS = buildMap<Long, Double>(stressPoints.size) {
            for (pt in stressPoints) {
                val r = pt.rmssd
                if (!pt.maskedForActivity && r != null && r.isFinite() && r > 0.0) {
                    put(pt.startTs, r)
                }
            }
        }
        return PreparedDayChart(
            date = date,
            zone = zone,
            dayWindow = dayWin,
            hrSeries = hrSeries,
            hrGrainTag = hrGrainTag,
            stressIntervals = stressSeries,
            stressSegments = stressSegs,
            stressWindow = stressWindow,
            stressCadence = cadence,
            windows = chartWindows,
            ticks = GooseChartTimeMath.sparseLocalDayTicks(date, zone),
            dayMeanStress = dayMeanStress,
            hrStats = hrStats,
            stressRmssdByStartS = stressRmssdByStartS,
        )
    }

    /** Finds a sleep/nap/workout window containing [timestampS], prioritizing workouts over sleep. */
    fun windowAtTimestamp(windows: List<ChartWindow>, timestampS: Long): ChartWindow? =
        windows.firstOrNull { it.kind == ChartWindowKind.WORKOUT && timestampS in it.startS until it.endS }
            ?: windows.firstOrNull { timestampS in it.startS until it.endS }

    /**
     * Resolves an honest dual-layer scrub readout at [offsetS] within [prepared.dayWindow].
     * NEVER substitutes `dayMeanStress` or `hrStats.avg` when landing inside a gap (`F02`, `C07`).
     */
    fun readoutAtOffset(
        prepared: PreparedDayChart,
        offsetS: Double,
        maxHr: Int = 190,
    ): DayScrubReadout {
        val ts = prepared.dayWindow.startS + kotlin.math.round(offsetS).toLong()
        val timeText = GooseChartTimeMath.formatClockTime(ts, prepared.zone)
        val hrHit = prepared.hrSeries.hitAtOffset(offsetS)
        val hrBpm = (hrHit as? ChartHit.TimeSample)?.state?.numericValue
        val isHrGap = hrBpm == null

        val stressHit = prepared.stressIntervals?.let { si ->
            val sOff = (ts - si.window.startS).toDouble()
            si.hitAtOffset(sOff)
        }
        val stressCell = stressHit as? ChartHit.IntervalCell
        val stressState = stressCell?.state
        val stressVal = stressState?.numericValue
        val maskReason = (stressState as? ValueState.Excluded)?.reason
        val rmssdMs = if (maskReason == null && stressCell != null) {
            prepared.stressRmssdByStartS[stressCell.startS]
        } else null
        val isStressGap = stressVal == null && maskReason == null

        val win = windowAtTimestamp(prepared.windows, ts)

        if (isHrGap && isStressGap && maskReason == null) {
            return DayScrubReadout(
                timestampS = ts,
                timeText = timeText,
                hrBpm = null,
                stressLevel = null,
                stressMaskReason = null,
                isHrGap = true,
                isStressGap = true,
                activeWindow = win,
                hudLine1 = timeText,
                hudLine2 = "NO DATA",
                isGapOnly = true,
                rmssdMs = null,
            )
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
        if (rmssdMs != null) {
            parts.add("RMSSD ${rmssdMs.roundToInt()} ms")
        }
        return DayScrubReadout(
            timestampS = ts,
            timeText = timeText,
            hrBpm = hrBpm,
            stressLevel = stressVal,
            stressMaskReason = maskReason,
            isHrGap = isHrGap,
            isStressGap = isStressGap,
            activeWindow = win,
            hudLine1 = timeText,
            hudLine2 = parts.joinToString(" · ").ifEmpty { "NO DATA" },
            isGapOnly = false,
            rmssdMs = rmssdMs,
        )
    }
}
