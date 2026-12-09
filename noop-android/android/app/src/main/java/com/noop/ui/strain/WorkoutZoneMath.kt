package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import com.noop.ui.strain.GooseWorkoutHrMath.zoneModelFor
import com.noop.ui.strain.GooseWorkoutHrMath.zoneBands
import com.noop.ui.strain.GooseWorkoutHrMath.zoneForBpm
import com.noop.ui.strain.GooseWorkoutHrMath.effortRefusalTag
import com.noop.ui.strain.GooseWorkoutHrMath.refusalTag
import com.noop.ui.goose.EpochWindow
import com.noop.ui.HrZoneSlice
import com.noop.ui.goose.TimedDatum
import com.noop.ui.designsystem.*
import com.noop.analytics.EffortScore
import kotlin.math.max
import kotlin.math.min
import com.noop.ui.strain.GooseWorkoutHrMath.ZoneModel
import com.noop.ui.strain.GooseWorkoutHrMath.ResolvedZoneBreakdown
import com.noop.ui.strain.GooseWorkoutHrMath.SupportedHrInterval

internal object WorkoutZoneMath {
    fun zonesFromTraceOr(fallback: List<HrZoneSlice>, model: ZoneModel, samples: List<TimedDatum>, window: EpochWindow): List<HrZoneSlice> {
        val hasSamples = samples.any { it.ts in window.startS..window.endS && it.value != null }
        return if (hasSamples) computeActiveZoneSlicesFromSamples(samples, window, model) else fallback
    }

    /**
     * The zone rows of a session; every bar is minutes ÷ session duration, so the rows add up to the duration.
     * [noReadingMin] is session time with no heart-rate samples (its own "No heart rate" row); the rest of the
     * time outside the zones, including a trimmed warm-up or cool-down that has readings, is "Below zone 1".
     * Without [noReadingMin] (stored zones carry no sample gaps) the whole remainder is below zone 1.
     */
    fun sessionZoneRows(slices: List<HrZoneSlice>, durationMin: Double, noReadingMin: Double? = null): List<HrZoneSlice> {
        val zoned = slices.sumOf { it.minutes }
        val total = maxOf(durationMin, zoned)
        if (total <= 0.0) return slices
        fun frac(m: Double) = (m / total).toFloat().coerceIn(0f, 1f)
        val gap = (noReadingMin ?: 0.0).coerceIn(0.0, total - zoned)
        val below = total - zoned - gap
        val rows = slices.map { it.copy(fraction = frac(it.minutes)) }
        return listOf(HrZoneSlice(0, "Below zone 1", "", below, frac(below))) + rows +
            (if (gap > 1.0) listOf(HrZoneSlice(0, "No heart rate", "", gap, frac(gap))) else emptyList())
    }

    /** Minutes of [startTs]..[endTs] covered by no sample: time not inside a gap of at most [maxJoinGapS] between samples, less [pausedS]. */
    fun noReadingMinutes(samples: List<TimedDatum>, startTs: Long, endTs: Long, pausedS: Long = 0L, maxJoinGapS: Long = 300L): Double {
        val valid = samples.filter { it.value != null && it.value.isFinite() }.map { it.ts }.sorted()
        var covered = 0L
        for (i in 0 until valid.lastIndex) {
            val dt = valid[i + 1] - valid[i]
            if (dt in 1..maxJoinGapS) covered += (min(valid[i + 1], endTs) - max(valid[i], startTs)).coerceAtLeast(0L)
        }
        return ((endTs - startTs - pausedS - covered).coerceAtLeast(0L)) / 60.0
    }

    fun slicesFromAuthoritativeMinutes(
        zoneMinutes: List<Double>,
        zoneModel: ZoneModel? = null,
    ): List<HrZoneSlice> {
        val bands = zoneBands(zoneModel ?: ZoneModel(190.0))
        val offset = if (zoneMinutes.size >= 6) 1 else 0
        val clean = DoubleArray(5) { idx ->
            zoneMinutes.getOrNull(idx + offset)?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        }
        val total = clean.sum()
        return bands.mapIndexed { idx, band ->
            HrZoneSlice(
                zone = band.zone,
                name = band.name,
                rangeLabel = band.rangeLabel,
                minutes = clean[idx],
                fraction = if (total > 0.0) (clean[idx] / total).toFloat().coerceIn(0f, 1f) else 0f,
            )
        }
    }

    /**
     * Resolves workout zone slices & active [ZoneModel] preferring authoritative W5.5 `EffortResult`.
     * Accepts the 6-entry (Z0..Z5) contract, preserves authoritative refusal/coverage without
     * substituting chart estimates, and falls back to active-window bounded sample exposure only
     * when authoritative W5.5 effort is unavailable (`effort == null`).
     */
    fun resolveZoneBreakdown(
        effort: EffortScore.EffortResult?,
        fallbackSamples: List<TimedDatum>,
        activeWindow: EpochWindow,
        fallbackMaxHr: Int,
        fallbackRestingHr: Double? = null,
    ): ResolvedZoneBreakdown {
        val model = zoneModelFor(effort, fallbackMaxHr, fallbackRestingHr)
        if (effort != null) {
            val auth = effort.zoneMinutes
            val refusalTag = effort.refusal?.let(::effortRefusalTag)
            if (auth != null && (auth.size >= 6 || auth.size == 5)) {
                val z0 = if (auth.size >= 6) auth[0].takeIf { it.isFinite() && it >= 0.0 } ?: 0.0 else null
                if (effort.refusal != null && auth.all { !it.isFinite() || it <= 0.0 }) {
                    return ResolvedZoneBreakdown(
                        slices = emptyList(),
                        zoneModel = model,
                        isAuthoritative = true,
                        z0Minutes = z0,
                        refusalTag = refusalTag,
                        coverage = effort.coverage,
                        lowCoverage = effort.lowCoverage,
                    )
                }
                return ResolvedZoneBreakdown(
                    slices = slicesFromAuthoritativeMinutes(auth, model),
                    zoneModel = model,
                    isAuthoritative = true,
                    z0Minutes = z0,
                    refusalTag = refusalTag,
                    coverage = effort.coverage,
                    lowCoverage = effort.lowCoverage,
                )
            }
            return ResolvedZoneBreakdown(
                slices = emptyList(),
                zoneModel = model,
                isAuthoritative = true,
                refusalTag = refusalTag ?: "Unavailable",
                coverage = effort.coverage,
                lowCoverage = effort.lowCoverage,
            )
        }
        return ResolvedZoneBreakdown(
            slices = computeActiveZoneSlicesFromSamples(fallbackSamples, activeWindow, model),
            zoneModel = model,
            isAuthoritative = false,
        )
    }

    /**
     * Active-window bounded zone exposure from supported HR intervals (`C13`, fixes `F04`).
     * Intersects each interval strictly with [activeWindow] so total exposure never exceeds
     * active duration, never invents a 5-minute tail, and never counts post-cessation recovery.
     */
    fun computeActiveZoneExposureSeconds(
        intervals: List<SupportedHrInterval>,
        activeWindow: EpochWindow,
        zoneModel: ZoneModel,
    ): LongArray {
        val secs = LongArray(5)
        if (!activeWindow.isValid) return secs
        for (iv in intervals) {
            if (!iv.bpm.isFinite() || iv.endS <= iv.startS) continue
            val lo = max(iv.startS, activeWindow.startS)
            val hi = min(iv.endS, activeWindow.endS)
            if (hi <= lo) continue
            val zone = zoneForBpm(iv.bpm, zoneModel) ?: continue
            secs[zone - 1] += (hi - lo)
        }
        return secs
    }

    fun computeActiveZoneExposureSeconds(
        intervals: List<SupportedHrInterval>,
        activeWindow: EpochWindow,
        maxHr: Int,
    ): LongArray = computeActiveZoneExposureSeconds(
        intervals = intervals,
        activeWindow = activeWindow,
        zoneModel = ZoneModel(maxHr = maxHr.coerceIn(130, 220).toDouble()),
    )

    /**
     * Active-window bounded fallback zone slices from point samples (`TimedDatum`) when W5.5
     * `effort.zoneMinutes` is unavailable (`F04`, `C13`).
     * Uses only supported consecutive intervals with `dt <= maxJoinGapS`, strictly clipped to
     * [activeWindow], with ZERO invented final tail.
     */
    fun computeActiveZoneSlicesFromSamples(
        samples: List<TimedDatum>,
        activeWindow: EpochWindow,
        zoneModel: ZoneModel,
        maxJoinGapS: Long = 300L,
    ): List<HrZoneSlice> {
        val valid = samples
            .filter { it.value != null && it.value.isFinite() }
            .sortedBy { it.ts }
        val intervals = ArrayList<SupportedHrInterval>(valid.size)
        for (i in 0 until valid.lastIndex) {
            val cur = valid[i]
            val next = valid[i + 1]
            val dt = next.ts - cur.ts
            if (dt > 0L && dt <= maxJoinGapS) {
                intervals.add(SupportedHrInterval(cur.ts, next.ts, cur.value!!))
            }
        }
        val secs = computeActiveZoneExposureSeconds(intervals, activeWindow, zoneModel)
        return slicesFromAuthoritativeMinutes(secs.map { it / 60.0 }, zoneModel)
    }

    fun computeActiveZoneSlicesFromSamples(
        samples: List<TimedDatum>,
        activeWindow: EpochWindow,
        maxHr: Int,
        maxJoinGapS: Long = 300L,
    ): List<HrZoneSlice> = computeActiveZoneSlicesFromSamples(
        samples = samples,
        activeWindow = activeWindow,
        zoneModel = ZoneModel(maxHr = maxHr.coerceIn(130, 220).toDouble()),
        maxJoinGapS = maxJoinGapS,
    )
}
