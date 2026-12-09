package com.noop.ui.strain

import org.json.JSONObject
import androidx.compose.foundation.layout.size
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseLogic
import com.noop.ui.HrZoneSlice
import com.noop.ui.goose.TimedDatum
import com.noop.ui.designsystem.*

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
/** Lowest, mean and highest heart rate over a window, with how many readings it holds. */
data class HrWindowStats(val min: Double, val avg: Double, val max: Double, val count: Int)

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
        /** Session minutes with no heart-rate samples (set only when a trace decides the zones). */
        val noReadingMin: Double? = null,
        val refusalTag: String? = null,
        val coverage: Double? = null,
        val lowCoverage: Boolean = false,
    )

    data class SupportedHrInterval(
        val startS: Long,
        val endS: Long,
        val bpm: Double,
    )

    data class HrrMarker(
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
            val isExplicitOverride = effort.hrMaxSource.equals("override", ignoreCase = true) ||
                effort.hrMaxSource.equals("manual", ignoreCase = true) ||
                effort.hrMaxSource.equals("caller", ignoreCase = true)
            val hrMax = if (isExplicitOverride) {
                effort.hrMax.takeIf { it.isFinite() && it > 0.0 } ?: safeFallbackMax
            } else {
                safeFallbackMax
            }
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

    /** Panel header for a zone model: the HRR span when zones are reserve-based, else the max. */
    fun zoneHeaderMeta(zoneModel: ZoneModel): String =
        if (zoneModel.isHrr) "HRR ${zoneModel.restingHr!!.roundToInt()}–${zoneModel.maxHr.roundToInt()} BPM"
        else "MAX ${zoneModel.maxHr.roundToInt()} BPM"

    /** The zone basis in plain words for the line under the zone list ("Zones use resting 59 to max 186 bpm"). */
    fun zoneBasisLine(zoneModel: ZoneModel): String =
        if (zoneModel.isHrr) "Zones use resting ${zoneModel.restingHr!!.roundToInt()} to max ${zoneModel.maxHr.roundToInt()} bpm"
        else "Zones use max ${zoneModel.maxHr.roundToInt()} bpm"

    /** A zone's range for the row that opens it: the stored label with "HRR" said as what it is. */
    fun plainRangeLabel(rangeLabel: String): String = rangeLabel.replace("% HRR", "% of reserve")

    /** Decision 15: a session with no heart rate at all is not counted in strain and says so. */
    fun hasHeartRate(avgHr: Int?, maxHr: Int?): Boolean = avgHr != null || maxHr != null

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
        EffortScore.Refusal.NO_HEART_RATE -> "No heart rate"
        EffortScore.Refusal.TOO_FEW_READINGS -> "Too few readings"
        EffortScore.Refusal.INVALID_RESERVE -> "Heart rate range not set"
        EffortScore.Refusal.NO_CREDITED_TIME -> "No time above resting"
    }

    /**
     * Authoritative W5.5 `effort.zoneMinutes` mapped directly to Z1..Z5 [HrZoneSlice]s.
     *
     * W5.5 emits 6 entries (Z0, Z1, Z2, Z3, Z4, Z5): indices `1..5` map explicitly to Z1..Z5.
     * A 5-entry legacy list is handled defensively as indices `0..4`.
     */
    /** A stored row's zones (`z1`..`z5`, or `zone1`..`zone5`) hold PERCENT of the session (WHOOP export); minutes are pct/100 x [durationMin]. The five may sum under 100 (time below zone 1), so they are never normalised; only a sum over 100 (rounding) is scaled down. Null when none are stored. */
    fun storedZoneMinutes(zonesJSON: String?, durationMin: Double): List<Double>? {
        if (zonesJSON.isNullOrBlank() || !durationMin.isFinite() || durationMin <= 0.0) return null
        val o = runCatching { org.json.JSONObject(zonesJSON.trim()) }.getOrNull() ?: return null
        val shares = (1..5).map { i -> listOf("z$i", "zone$i").firstNotNullOfOrNull { k -> o.optDouble(k).takeIf { it.isFinite() && it >= 0.0 } } ?: 0.0 }
        val total = shares.sum()
        return if (total > 0.0) shares.map { it / maxOf(total, 100.0) * durationMin } else null
    }

    /** Header and readout avg/max: stored first for strap and imported rows; derived for a manual row with samples, or when a value is missing. */
    fun headerAvgMax(storedAvg: Int?, storedMax: Int?, manual: Boolean, stats: HrWindowStats?): Pair<Int?, Int?> {
        val avg = stats?.avg?.roundToInt()
        val max = stats?.max?.roundToInt()
        return if (manual) (avg ?: storedAvg) to (max ?: storedMax) else (storedAvg ?: avg) to (storedMax ?: max)
    }

    /** Avg and max of the samples inside the workout window: the one source for the header and the trace readout. */
    fun windowStats(samples: List<TimedDatum>, startTs: Long, endTs: Long): HrWindowStats? {
        val values = samples.filter { it.ts in startTs..endTs }.mapNotNull { it.value?.takeIf(Double::isFinite) }
        if (values.isEmpty()) return null
        return HrWindowStats(values.min(), values.average(), values.max(), values.size)
    }

    /** Samples in the window decide the zones (the trace's own samples, the chart's own zone floors), even when every one sits below zone 1; [fallback] (stored or core zones) stands only without samples. */
    /** Maps every one of the 8 `HeartRateRecovery.Strict60Refusal` cases to a concise factual tag (`C13`). */
    fun refusalTag(refusal: HeartRateRecovery.Strict60Refusal): String = when (refusal) {
        HeartRateRecovery.Strict60Refusal.NON_AUTHORITATIVE_CESSATION -> "No stop recorded"
        HeartRateRecovery.Strict60Refusal.UNVERIFIED_CONTACT -> "Contact not verified"
        HeartRateRecovery.Strict60Refusal.INVALID_INPUTS -> "Invalid window"
        HeartRateRecovery.Strict60Refusal.RESUMED_ACTIVITY -> "Activity resumed"
        HeartRateRecovery.Strict60Refusal.INSUFFICIENT_EFFORT -> "Too easy to measure"
        HeartRateRecovery.Strict60Refusal.NO_HELD_PEAK -> "No held peak"
        HeartRateRecovery.Strict60Refusal.DISCONTINUOUS_TRACE -> "Gap in the trace"
        HeartRateRecovery.Strict60Refusal.INSUFFICIENT_MEDIAN_SUPPORT -> "Too few readings after the stop"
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
    ): HrrMarker {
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
                "Recovery · ${endHr.roundToInt()} → ${postHr.roundToInt()} · $dropStr"
            } else {
                "Recovery · $dropStr"
            }
            return HrrMarker(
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
        val tag = effectiveRefusal?.let(::refusalTag) ?: "Unavailable"
        return HrrMarker(
            viewport = viewport,
            cessationTs = cessationTs,
            post60Ts = post60Ts,
            cessationFraction = endFrac,
            post60Fraction = p60Frac,
            measuredDropBpm = null,
            endHrBpm = hrrEndHr?.takeIf { it.isFinite() },
            post60HrBpm = null,
            refusalTag = tag,
            statusLabel = "Recovery not measured · $tag",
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
