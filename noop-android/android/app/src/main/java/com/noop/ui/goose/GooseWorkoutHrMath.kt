package com.noop.ui.goose

import com.noop.analytics.EffortScore
import com.noop.analytics.HeartRateRecovery
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure, Compose-free workout HR geometry, active-window zone exposure, and HRR-60s marker math (`C13`).
 *
 * Fixes `F04` (eliminates invented 5-minute tail & out-of-window exposure) and `F11` (timestamp-space
 * gap splitting independent of workout duration).
 */
object GooseWorkoutHrMath {

    data class ZoneBand(
        val zone: Int,
        val name: String,
        val rangeLabel: String,
        val lowBpm: Double,
        val highBpm: Double,
    )

    data class ZoneModel(
        val maxHr: Double,
        val restingHr: Double? = null,
        val scheme: EffortScore.ZoneScheme? = null,
    ) {
        val isHrr: Boolean
            get() = scheme != null &&
                restingHr != null &&
                maxHr.isFinite() &&
                restingHr.isFinite() &&
                restingHr > 0.0 &&
                maxHr > restingHr
    }

    data class ResolvedZoneBreakdown(
        val slices: List<HrZoneSlice>,
        val zoneModel: ZoneModel,
        val isAuthoritative: Boolean,
        val z0Minutes: Double? = null,
        val refusalTag: String? = null,
        val coverage: Double? = null,
        val lowCoverage: Boolean = false,
    )

    data class SupportedHrInterval(
        val startS: Long,
        val endS: Long,
        val bpm: Double,
    )

    data class HrrMarkerGeometry(
        val viewport: EpochWindow,
        val cessationTs: Long,
        val post60Ts: Long,
        val cessationFraction: Double,
        val post60Fraction: Double,
        val measuredDropBpm: Double?,
        val endHrBpm: Double?,
        val post60HrBpm: Double?,
        val refusalTag: String?,
        val statusLabel: String,
        val isMeasured: Boolean,
    )

    fun zoneModelFor(
        effort: EffortScore.EffortResult?,
        fallbackMaxHr: Int,
        fallbackRestingHr: Double? = null,
    ): ZoneModel {
        val safeFallbackMax = fallbackMaxHr.coerceIn(130, 220).toDouble()
        if (effort != null) {
            val hrMax = effort.hrMax.takeIf { it.isFinite() && it > 0.0 } ?: safeFallbackMax
            val rhr = effort.restingHR.takeIf { it.isFinite() && it > 0.0 && it < hrMax }
            val scheme = EffortScore.ZoneScheme.entries.firstOrNull {
                it.raw.equals(effort.zoneScheme, ignoreCase = true)
            } ?: EffortScore.ZoneScheme.HRR50
            return ZoneModel(
                maxHr = hrMax,
                restingHr = rhr,
                scheme = if (rhr != null) scheme else null,
            )
        }
        val rhr = fallbackRestingHr?.takeIf { it.isFinite() && it > 0.0 && it < safeFallbackMax }
        return ZoneModel(
            maxHr = safeFallbackMax,
            restingHr = rhr,
            scheme = if (rhr != null) EffortScore.ZoneScheme.HRR50 else null,
        )
    }

    fun zoneBands(zoneModel: ZoneModel): List<ZoneBand> {
        if (zoneModel.isHrr) {
            val rhr = zoneModel.restingHr!!
            val reserve = zoneModel.maxHr - rhr
            val t = zoneModel.scheme!!.thresholds
            val p0 = (t[0] * 100.0).roundToInt()
            val p1 = (t[1] * 100.0).roundToInt()
            val p2 = (t[2] * 100.0).roundToInt()
            val p3 = (t[3] * 100.0).roundToInt()
            val p4 = (t[4] * 100.0).roundToInt()
            return listOf(
                ZoneBand(1, "Very Light", "$p0–$p1% HRR", rhr + t[0] * reserve, rhr + t[1] * reserve),
                ZoneBand(2, "Light", "$p1–$p2% HRR", rhr + t[1] * reserve, rhr + t[2] * reserve),
                ZoneBand(3, "Moderate", "$p2–$p3% HRR", rhr + t[2] * reserve, rhr + t[3] * reserve),
                ZoneBand(4, "Hard", "$p3–$p4% HRR", rhr + t[3] * reserve, rhr + t[4] * reserve),
                ZoneBand(5, "Max", "$p4–100% HRR", rhr + t[4] * reserve, zoneModel.maxHr + 0.15 * reserve),
            )
        }
        val m = zoneModel.maxHr.takeIf { it.isFinite() && it > 0.0 }?.coerceIn(130.0, 220.0) ?: 190.0
        return listOf(
            ZoneBand(1, "Very Light", "50–60%", m * 0.50, m * 0.60),
            ZoneBand(2, "Light", "60–70%", m * 0.60, m * 0.70),
            ZoneBand(3, "Moderate", "70–80%", m * 0.70, m * 0.80),
            ZoneBand(4, "Hard", "80–90%", m * 0.80, m * 0.90),
            ZoneBand(5, "Max", "90–100%", m * 0.90, m * 1.15),
        )
    }

    fun zoneBands(maxHr: Int): List<ZoneBand> =
        zoneBands(ZoneModel(maxHr = maxHr.coerceIn(130, 220).toDouble()))

    fun percentMaxHr(bpm: Double, maxHr: Int): Int {
        val m = maxHr.coerceIn(130, 220).toDouble()
        return ((bpm / m) * 100.0).roundToInt().coerceAtLeast(0)
    }

    /** Formats HUD zone & intensity percentage consistent with the active [ZoneModel] (`% HRR` or `% MAX`). */
    fun intensityTag(bpm: Double, zoneModel: ZoneModel): String {
        val zNum = zoneForBpm(bpm, zoneModel)
        return if (zoneModel.isHrr) {
            val rhr = zoneModel.restingHr!!
            val pct = (((bpm - rhr) / (zoneModel.maxHr - rhr)) * 100.0).roundToInt().coerceAtLeast(0)
            if (zNum != null) "Z$zNum · $pct% HRR" else "Z0 · $pct% HRR"
        } else {
            val pct = percentMaxHr(bpm, zoneModel.maxHr.roundToInt())
            if (zNum != null) "Z$zNum · $pct% MAX" else "$pct% MAX"
        }
    }

    /**
     * Returns 1..5 under the exact unrounded [zoneModel] edges (`rhr + frac * (hrMax - rhr)` for HRR,
     * matching W5.5 `StrainScorer.zoneBucket`), or null below Zone 1 (Z0).
     */
    fun zoneForBpm(bpm: Double, zoneModel: ZoneModel): Int? {
        if (!bpm.isFinite()) return null
        if (zoneModel.isHrr) {
            val rhr = zoneModel.restingHr!!
            val reserve = zoneModel.maxHr - rhr
            val thresholds = zoneModel.scheme!!.thresholds
            for (i in thresholds.lastIndex downTo 0) {
                val edge = rhr + thresholds[i] * reserve
                if (bpm >= edge) return i + 1
            }
            return null
        }
        val m = zoneModel.maxHr.takeIf { it.isFinite() && it > 0.0 }?.coerceIn(130.0, 220.0) ?: 190.0
        val pct = (bpm / m) * 100.0
        return when {
            pct < 50.0 -> null
            pct >= 90.0 -> 5
            pct >= 80.0 -> 4
            pct >= 70.0 -> 3
            pct >= 60.0 -> 2
            else -> 1
        }
    }

    /** Returns 1..5 for bpm >= 50% HRmax, or null below Zone 1. */
    fun zoneForBpm(bpm: Double, maxHr: Int): Int? =
        zoneForBpm(bpm, ZoneModel(maxHr = maxHr.coerceIn(130, 220).toDouble()))

    /** Adaptive fine bucket width policy: 5s (<90m), 10s (<3h), 30s (>=3h). */
    fun bucketSecondsForDuration(durationS: Long): Long = when {
        durationS < 90L * 60L -> 5L
        durationS < 180L * 60L -> 10L
        else -> 30L
    }

    fun effortRefusalTag(refusal: EffortScore.Refusal): String = when (refusal) {
        EffortScore.Refusal.NO_HEART_RATE -> "NO HR"
        EffortScore.Refusal.TOO_FEW_READINGS -> "TOO FEW SAMPLES"
        EffortScore.Refusal.INVALID_RESERVE -> "INVALID HR RESERVE"
        EffortScore.Refusal.NO_CREDITED_TIME -> "NO CREDITED TIME"
    }

    /**
     * Authoritative W5.5 `effort.zoneMinutes` mapped directly to Z1..Z5 [HrZoneSlice]s.
     *
     * W5.5 emits 6 entries (Z0, Z1, Z2, Z3, Z4, Z5): indices `1..5` map explicitly to Z1..Z5.
     * A 5-entry legacy list is handled defensively as indices `0..4`.
     */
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
                refusalTag = refusalTag ?: "UNAVAILABLE",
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

    /** Maps every one of the 8 `HeartRateRecovery.Strict60Refusal` cases to a concise factual tag (`C13`). */
    fun refusalTag(refusal: HeartRateRecovery.Strict60Refusal): String = when (refusal) {
        HeartRateRecovery.Strict60Refusal.NON_AUTHORITATIVE_CESSATION -> "NO TRACKED STOP"
        HeartRateRecovery.Strict60Refusal.UNVERIFIED_CONTACT -> "UNVERIFIED CONTACT"
        HeartRateRecovery.Strict60Refusal.INVALID_INPUTS -> "INVALID WINDOW"
        HeartRateRecovery.Strict60Refusal.RESUMED_ACTIVITY -> "RESUMED ACTIVITY"
        HeartRateRecovery.Strict60Refusal.INSUFFICIENT_EFFORT -> "LOW EFFORT"
        HeartRateRecovery.Strict60Refusal.NO_HELD_PEAK -> "NO HELD PEAK"
        HeartRateRecovery.Strict60Refusal.DISCONTINUOUS_TRACE -> "TRACE GAP"
        HeartRateRecovery.Strict60Refusal.INSUFFICIENT_MEDIAN_SUPPORT -> "LOW 60S SUPPORT"
    }

    /**
     * Computes authoritative HRR-60s marker geometry on `[activeStart, cessationTs + postTailS]` (`C13`).
     * Markers are placed strictly at `cessationTs` and `cessationTs + 60` on the shared timestamp axis.
     */
    fun buildHrrGeometry(
        activeStartTs: Long,
        cessationTs: Long,
        postTailS: Long = 60L,
        isAuthoritativeCessation: Boolean,
        hrr60Bpm: Double?,
        hrrEndHr: Double?,
        refusal: HeartRateRecovery.Strict60Refusal?,
    ): HrrMarkerGeometry {
        val post60Ts = cessationTs + 60L
        val viewportEnd = cessationTs + max(postTailS, 60L)
        val viewport = EpochWindow(activeStartTs, max(activeStartTs + 1L, viewportEnd))
        val dur = viewport.durationS.toDouble()
        val endFrac = ((cessationTs - viewport.startS).toDouble() / dur).coerceIn(0.0, 1.0)
        val p60Frac = ((post60Ts - viewport.startS).toDouble() / dur).coerceIn(0.0, 1.0)

        val measured = isAuthoritativeCessation &&
            hrr60Bpm != null &&
            hrr60Bpm.isFinite() &&
            refusal == null

        if (measured) {
            val endHr = hrrEndHr?.takeIf { it.isFinite() }
            val postHr = if (endHr != null) endHr - hrr60Bpm!! else null
            val dropStr = GooseLogic.formatHrr60(-hrr60Bpm!!) ?: "${hrr60Bpm.roundToInt()} bpm"
            val label = if (endHr != null && postHr != null) {
                "HRR 60 S · ${endHr.roundToInt()} → ${postHr.roundToInt()} · $dropStr"
            } else {
                "HRR 60 S · $dropStr"
            }
            return HrrMarkerGeometry(
                viewport = viewport,
                cessationTs = cessationTs,
                post60Ts = post60Ts,
                cessationFraction = endFrac,
                post60Fraction = p60Frac,
                measuredDropBpm = hrr60Bpm,
                endHrBpm = endHr,
                post60HrBpm = postHr,
                refusalTag = null,
                statusLabel = label,
                isMeasured = true,
            )
        }

        val effectiveRefusal = refusal ?: if (!isAuthoritativeCessation) {
            HeartRateRecovery.Strict60Refusal.NON_AUTHORITATIVE_CESSATION
        } else null
        val tag = effectiveRefusal?.let(::refusalTag) ?: "UNAVAILABLE"
        return HrrMarkerGeometry(
            viewport = viewport,
            cessationTs = cessationTs,
            post60Ts = post60Ts,
            cessationFraction = endFrac,
            post60Fraction = p60Frac,
            measuredDropBpm = null,
            endHrBpm = hrrEndHr?.takeIf { it.isFinite() },
            post60HrBpm = null,
            refusalTag = tag,
            statusLabel = "HRR · NOT MEASURED · $tag",
            isMeasured = false,
        )
    }

    /** Formats elapsed workout time `HH:mm:ss` from offset seconds. */
    fun formatElapsed(offsetS: Long): String {
        val s = offsetS.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, sec)
    }
}
