package com.noop.ui.strain

import com.noop.core.CoreHeartZones
import com.noop.biohack.pk.GooseSeriesStats
import com.noop.domain.EpochWindow
import com.noop.domain.GooseLogic
import com.noop.domain.HrZoneSlice
import com.noop.domain.TimedDatum

import org.json.JSONObject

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
        /** The first and last whole beat of the zone, as the core gives them; the limits rounded without it. */
        val firstBpm: Int = lowBpm.roundToInt(),
        val lastBpm: Int = highBpm.roundToInt(),
    )

    /**
     * The core's zones (`read.heartRateZones`), or none: a maximum or a resting heart rate is missing. Nothing here works a
     * limit out. [asked] is false for sample data, which has no core.
     */
    data class ZoneModel(val core: CoreHeartZones.Zones? = null, val asked: Boolean = false) {
        val known: Boolean get() = core != null
        /** Null without zones. */
        val maxHr: Double? get() = core?.maxHr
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

    /** The model of the core's zones; null zones are "no zones", never a stand-in. */
    fun zoneModel(zones: CoreHeartZones.Zones?): ZoneModel = ZoneModel(zones, asked = true)

    /** The five zones' names, zone 1 first. */
    val ZONE_NAMES = listOf("Very Light", "Light", "Moderate", "Hard", "Max")

    fun zoneBands(zoneModel: ZoneModel): List<ZoneBand> {
        val set = zoneModel.core ?: return emptyList()
        return set.zones.map { z ->
            val share = "${(z.lowerShare * 100).roundToInt()}–${(z.upperShare * 100).roundToInt()}% HRR"
            // Zone 5 holds everything above the maximum, so it is drawn a little past it.
            val top = if (z.number == 5) z.upper + 0.15 * (set.maxHr - set.restingHr) else z.upper
            ZoneBand(z.number, ZONE_NAMES[z.number - 1], share, z.lower, top, z.firstBpm, z.lastBpm)
        }
    }

    /** Panel header for a zone model: the span its zones stand between. */
    fun zoneHeaderMeta(zoneModel: ZoneModel): String =
        zoneModel.core?.let { "HRR ${it.restingHr.roundToInt()}–${it.maxHr.roundToInt()} BPM" } ?: "NO HEART RATE ZONES"

    /** The zone basis in plain words for the line under the zone list ("Zones use resting 59 to max 186 bpm"). */
    fun zoneBasisLine(zoneModel: ZoneModel): String =
        zoneModel.core?.let { "Zones use resting ${it.restingHr.roundToInt()} to max ${it.maxHr.roundToInt()} bpm" }
            ?: if (zoneModel.asked) "No zones: they need a maximum and a resting heart rate" else "Sample data has no heart-rate zones"

    /** A zone's range for the row that opens it: the stored label with "HRR" said as what it is. */
    fun plainRangeLabel(rangeLabel: String): String = rangeLabel.replace("% HRR", "% of reserve")

    /** Decision 15: a session with no heart rate at all is not counted in strain and says so. */
    fun hasHeartRate(avgHr: Int?, maxHr: Int?): Boolean = avgHr != null || maxHr != null

    /** Formats the HUD's zone and share of reserve. Empty without zones. */
    fun intensityTag(bpm: Double, zoneModel: ZoneModel): String {
        val set = zoneModel.core ?: return ""
        val pct = (((bpm - set.restingHr) / (set.maxHr - set.restingHr)) * 100.0).roundToInt().coerceAtLeast(0)
        return "Z${set.zoneNumber(bpm) ?: 0} · $pct% HRR"
    }

    /** 1 to 5 as the core's zones have it; null below zone 1 and without zones. */
    fun zoneForBpm(bpm: Double, zoneModel: ZoneModel): Int? =
        if (bpm.isFinite()) zoneModel.core?.zoneNumber(bpm) else null


    /** Adaptive fine bucket width policy: 5s (<90m), 10s (<3h), 30s (>=3h). */
    fun bucketSecondsForDuration(durationS: Long): Long = when {
        durationS < 90L * 60L -> 5L
        durationS < 180L * 60L -> 10L
        else -> 30L
    }

    fun effortRefusalTag(refusal: EffortScore.Refusal): String = when (refusal) {
        EffortScore.Refusal.NO_HEART_RATE -> "No heart rate"
        EffortScore.Refusal.TOO_FEW_READINGS -> "Too few readings"
        EffortScore.Refusal.NO_MAXIMUM_HEART_RATE -> "No date of birth"
        EffortScore.Refusal.NO_RESTING_HEART_RATE -> "No resting heart rate"
        EffortScore.Refusal.INVALID_RESERVE -> "Heart rate range not set"
        EffortScore.Refusal.NO_CREDITED_TIME -> "No time above resting"
    }

    /** A stored row's zones (`z1`..`z5`, or `zone1`..`zone5`) hold PERCENT of the session (WHOOP export); minutes are pct/100 x [durationMin]. The five may sum under 100 (time below zone 1), so they are never normalised; only a sum over 100 (rounding) is scaled down. Null when none are stored. */
    fun storedZoneMinutes(zonesJSON: String?, durationMin: Double): List<Double>? =
        importedZones(zonesJSON, durationMin)?.minutes

    /** An omitted zone carries no observation. An explicit zero is a reported duration. */
    internal data class ImportedZones(val minutes: List<Double>, val unknown: Set<Int>)

    internal fun importedZones(zonesJSON: String?, durationMin: Double): ImportedZones? {
        if (zonesJSON.isNullOrBlank() || !durationMin.isFinite() || durationMin <= 0.0) return null
        val o = runCatching { JSONObject(zonesJSON.trim()) }.getOrNull() ?: return null
        val shares = (1..5).associateWith { i ->
            listOf("z$i", "zone$i").firstNotNullOfOrNull { key -> o.optDouble(key).takeIf { it.isFinite() && it >= 0.0 } }
        }
        val total = shares.values.filterNotNull().sum()
        if (total <= 0.0 || !total.isFinite()) return null
        val minutes = shares.values.map { (it ?: 0.0) / maxOf(total, 100.0) * durationMin }
        return ImportedZones(minutes, shares.filterValues { it == null }.keys)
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
        return HrWindowStats(values.min(), GooseSeriesStats.mean(values) ?: return null, values.max(), values.size)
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
