package com.noop.ui.strain

import com.noop.biohack.pk.GooseSeriesStats
import com.noop.domain.TimedDatum

import com.noop.analytics.RouteMath
import com.noop.location.RoutePoint
import com.noop.prefs.UnitSystem
import com.noop.ui.strain.GooseWorkoutHrMath.ZoneModel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Per-kilometre or per-mile splits of a GPS session, from the measured fixes (OpenTracks / FitoTrack behaviour):
 * the time each boundary was crossed is interpolated between the two fixes either side of it, and a paused
 * stretch ([RoutePoint.resumed]) counts toward neither distance nor time. Heart rate per split is the
 * sample-and-hold trace inside the split's active time only.
 *
 * Honest floor: no timed fixes, no splits. Never a distance from a polyline's spread-out times or from steps.
 */
internal object WorkoutSplitMath {

    const val METERS_PER_KM = 1000.0
    const val METERS_PER_MILE = 1609.344

    /** Heart-rate samples further apart than this are a gap, not a held value (as [WorkoutZoneMath]). */
    private const val MAX_HR_JOIN_GAP_S = 300.0

    /** A split shows an average heart rate only when readings cover at least half of its active time. */
    private const val MIN_SPLIT_HR_COVERAGE = 0.5

    /** Aerobic decoupling needs a long enough, steady enough, well covered effort to mean anything. */
    private const val MIN_DECOUPLING_ACTIVE_S = 20 * 60.0
    private const val MIN_DECOUPLING_HR_COVERAGE = 0.8
    private const val MAX_STEADY_PACE_CV = 0.15

    data class Split(
        /** 1-based: split 1 is the first kilometre or mile. */
        val index: Int,
        val distanceM: Double,
        val durationS: Double,
        /** False only for the closing remainder shorter than a full unit. */
        val full: Boolean,
        val avgHr: Double?,
        /** Seconds in zones 1 to 5 within the split's active time. */
        val zoneSeconds: List<Double>,
    ) {
        val paceSecPerKm: Double? get() = RouteMath.paceSecPerKm(distanceM, durationS)
    }

    /**
     * Friel's Pa:HR: speed per beat in the first half of active time against the second, as a percent drop. Null when
     * the first half has no speed per beat to compare against (B7: its own guard, not the caller's).
     */
    data class Decoupling(val firstHalfSpeedPerBeat: Double, val secondHalfSpeedPerBeat: Double) {
        val percent: Double?
            get() = if (firstHalfSpeedPerBeat > 0.0 && firstHalfSpeedPerBeat.isFinite()) {
                (firstHalfSpeedPerBeat - secondHalfSpeedPerBeat) / firstHalfSpeedPerBeat * 100.0
            } else null
    }

    data class Result(
        val splits: List<Split>,
        val totalDistanceM: Double,
        val activeSeconds: Double,
        val decoupling: Decoupling?,
    )

    fun unitMeters(system: UnitSystem): Double = if (system == UnitSystem.IMPERIAL) METERS_PER_MILE else METERS_PER_KM

    /** One active stretch between two fixes, placed on both the distance axis and the active-time axis. */
    private class Segment(val wallStartS: Double, val durS: Double, val distStart: Double, val distM: Double, val timeStart: Double)

    /** A wall-clock interval of active time. */
    private class Span(val startS: Double, val endS: Double)

    private class Piece(val distanceM: Double, val durationS: Double, val spans: List<Span>)

    /** Back-to-back stretches join into one span, so a split's heart rate is read over a few spans, not hundreds. */
    private fun MutableList<Span>.addJoined(startS: Double, endS: Double) {
        val prev = lastOrNull()
        if (prev != null && abs(prev.endS - startS) < 1e-6) set(lastIndex, Span(prev.startS, endS)) else add(Span(startS, endS))
    }

    /**
     * Splits of [points] in units of [unitM] metres. Null when there are no two timed fixes with active time
     * between them. [hr] is the session's heart-rate trace (epoch seconds); [zoneModel] sorts it into zones.
     */
    fun compute(points: List<RoutePoint>?, unitM: Double, hr: List<TimedDatum>, zoneModel: ZoneModel?): Result? {
        if (points == null || points.size < 2 || unitM <= 0.0) return null
        val sorted = points.sortedBy { it.tMs }
        val segments = ArrayList<Segment>(sorted.size)
        var dist = 0.0
        var time = 0.0
        for (i in 1 until sorted.size) {
            val a = sorted[i - 1]
            val b = sorted[i]
            val durS = (b.tMs - a.tMs) / 1000.0
            if (b.resumed || durS <= 0.0) continue
            val d = RouteMath.haversineMeters(RouteMath.LatLng(a.lat, a.lon), RouteMath.LatLng(b.lat, b.lon))
            segments.add(Segment(a.tMs / 1000.0, durS, dist, d, time))
            dist += d
            time += durS
        }
        if (segments.isEmpty() || dist <= 0.0) return null

        val intervals = hrIntervals(hr)
        val splits = ArrayList<Split>()
        var k = 0
        while (k * unitM < dist) {
            val lo = k * unitM
            val hi = min((k + 1) * unitM, dist)
            val piece = byDistance(segments, lo, hi, last = hi >= dist)
            val (avg, zones) = hrOver(piece.spans, intervals, zoneModel, piece.durationS)
            // Compared against the total, not as hi - lo: 7 * 1609.344 - 6 * 1609.344 falls just short of a mile.
            splits.add(Split(k + 1, piece.distanceM, piece.durationS, (k + 1) * unitM <= dist, avg, zones))
            k++
        }
        return Result(splits, dist, time, decoupling(segments, time, intervals, splits))
    }

    /** The share of [lo]..[hi] metres; a standing-still stretch belongs to the split it stands in. */
    private fun byDistance(segments: List<Segment>, lo: Double, hi: Double, last: Boolean): Piece {
        var d = 0.0
        var t = 0.0
        val spans = ArrayList<Span>()
        for (s in segments) {
            if (s.distM <= 0.0) {
                if (s.distStart >= lo && (s.distStart < hi || (last && s.distStart <= hi))) {
                    t += s.durS
                    spans.addJoined(s.wallStartS, s.wallStartS + s.durS)
                }
                continue
            }
            val a = max(lo, s.distStart)
            val b = min(hi, s.distStart + s.distM)
            if (b <= a) continue
            val fa = (a - s.distStart) / s.distM
            val fb = (b - s.distStart) / s.distM
            d += b - a
            t += (fb - fa) * s.durS
            spans.addJoined(s.wallStartS + fa * s.durS, s.wallStartS + fb * s.durS)
        }
        return Piece(d, t, spans)
    }

    /** The share of [lo]..[hi] seconds of active time. */
    private fun byTime(segments: List<Segment>, lo: Double, hi: Double): Piece {
        var d = 0.0
        var t = 0.0
        val spans = ArrayList<Span>()
        for (s in segments) {
            val a = max(lo, s.timeStart)
            val b = min(hi, s.timeStart + s.durS)
            if (b <= a) continue
            val fa = (a - s.timeStart) / s.durS
            val fb = (b - s.timeStart) / s.durS
            d += (fb - fa) * s.distM
            t += b - a
            spans.addJoined(s.wallStartS + fa * s.durS, s.wallStartS + fb * s.durS)
        }
        return Piece(d, t, spans)
    }

    private class HrInterval(val startS: Double, val endS: Double, val bpm: Double)

    private fun hrIntervals(hr: List<TimedDatum>): List<HrInterval> {
        val valid = hr.filter { it.value != null && it.value.isFinite() && it.value > 0.0 }.sortedBy { it.ts }
        val out = ArrayList<HrInterval>(valid.size)
        for (i in 0 until valid.lastIndex) {
            val dt = (valid[i + 1].ts - valid[i].ts).toDouble()
            if (dt > 0.0 && dt <= MAX_HR_JOIN_GAP_S) out.add(HrInterval(valid[i].ts.toDouble(), valid[i + 1].ts.toDouble(), valid[i].value!!))
        }
        return out
    }

    /** Covered seconds and beat-seconds of [spans]; the zone seconds when [zoneModel] is known. */
    private fun cover(spans: List<Span>, intervals: List<HrInterval>, zoneModel: ZoneModel?): Triple<Double, Double, DoubleArray> {
        var covered = 0.0
        var beats = 0.0
        val zones = DoubleArray(5)
        for (span in spans) for (iv in intervals) {
            val o = min(span.endS, iv.endS) - max(span.startS, iv.startS)
            if (o <= 0.0) continue
            covered += o
            beats += o * iv.bpm
            zoneModel?.let { m -> GooseWorkoutHrMath.zoneForBpm(iv.bpm, m)?.let { z -> zones[z - 1] += o } }
        }
        return Triple(covered, beats, zones)
    }

    private fun hrOver(spans: List<Span>, intervals: List<HrInterval>, zoneModel: ZoneModel?, activeS: Double): Pair<Double?, List<Double>> {
        val (covered, beats, zones) = cover(spans, intervals, zoneModel)
        val avg = if (activeS > 0.0 && covered >= MIN_SPLIT_HR_COVERAGE * activeS) beats / covered else null
        return avg to zones.toList()
    }

    private fun decoupling(segments: List<Segment>, activeS: Double, intervals: List<HrInterval>, splits: List<Split>): Decoupling? {
        if (activeS < MIN_DECOUPLING_ACTIVE_S) return null
        val fullPaces = splits.filter { it.full }.mapNotNull { it.paceSecPerKm }
        if (fullPaces.size < 2) return null
        // How steady the pace was, as the engine measures spread relative to level.
        val cv = GooseSeriesStats.coefficientOfVariation(fullPaces) ?: return null
        if (cv > MAX_STEADY_PACE_CV) return null
        fun ratio(p: Piece): Double? {
            val (covered, beats, _) = cover(p.spans, intervals, null)
            if (p.durationS <= 0.0 || covered < MIN_DECOUPLING_HR_COVERAGE * p.durationS || beats <= 0.0) return null
            return (p.distanceM / p.durationS) / (beats / covered)
        }
        val firstHalf = byTime(segments, 0.0, activeS / 2)
        if (firstHalf.distanceM <= 0.0) return null // standing still: no speed per beat to compare against
        val first = ratio(firstHalf) ?: return null
        val second = ratio(byTime(segments, activeS / 2, activeS)) ?: return null
        return Decoupling(first, second)
    }

    /**
     * "5 · 4:44 /km · 154 bpm": the newest complete split, for the live screen. Null before the first. The BPM is
     * [splitBpm], the same rounding as the detail table, so the two never differ by one.
     */
    fun lastSplitLine(result: Result?, system: UnitSystem): String? {
        val split = result?.splits?.lastOrNull { it.full } ?: return null
        return listOfNotNull(
            "${split.index}",
            com.noop.domain.UnitFormatter.paceFromSecPerKm(split.paceSecPerKm, system),
            splitBpm(split)?.let { "$it bpm" },
        ).joinToString(" · ")
    }

    /** A split's heart rate as shown everywhere: the mean over its active time, rounded half up. */
    fun splitBpm(split: Split): Int? = split.avgHr?.roundToInt()

    /** "+3.2 %" style; a drift under 5 % is the conventional sign of a well-paced aerobic effort. Null when unguarded. */
    fun decouplingText(d: Decoupling): String? {
        val p = d.percent ?: return null
        return (if (p >= 0) "+" else "−") + String.format(java.util.Locale.US, "%.1f", abs(p)) + " %"
    }
}
