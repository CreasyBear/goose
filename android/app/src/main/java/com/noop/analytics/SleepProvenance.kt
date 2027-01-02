package com.noop.analytics

import com.noop.data.RrInterval
import org.json.JSONArray
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// SleepProvenance.kt — Pure Kotlin twin of `StrandAnalytics/SleepProvenance.swift` (W5.3, #67).
// Clean-room implementations from published papers:
//   - Rabiner (1989) log-sum-exp forward-backward HMM posteriors
//   - Phillips et al. (2017) Sleep Regularity Index (SRI)
//   - Circular statistics for midsleep

object SleepProvenanceConstants {
    const val SCHEMA_VERSION: Int = 1
    const val ACTIVE_ENGINE: Int = 5300
    const val ACTIVE_METHOD: String = "v3"
    const val SIDECAR_MAX_COUNT: Int = 120
    const val RANGE_CAP_DAYS: Int = 400
    const val UNSURE_THRESHOLD: Double = 0.60
    const val UNSURE_EPSILON: Double = 1e-12
    const val UNSCORED_MIN_EPOCHS: Int = 20
    const val SRI_MIN_PAIRS: Int = 240
    const val MIDSLEEP_MIN_NIGHTS: Int = 2
    const val MIDSLEEP_MIN_R: Double = 1e-9
}

enum class SleepProvenanceState(val wire: String) {
    STORED("stored"),
    EDITED("edited"),
    MANUAL("manual"),
    STALE("stale"),
    LEGACY("legacy"),
    IMPORTED("imported"),
    NONE("none");

    companion object {
        fun fromWire(wire: String?): SleepProvenanceState =
            entries.firstOrNull { it.wire == wire } ?: NONE
    }
}

enum class SleepClockSource(val code: Int, val wire: String) {
    UNKNOWN_LEGACY(0, "unknown-legacy"),
    PHONE_RECEIPT(1, "phone-receipt"),
    STRAP_CLOCK_CORRECTED(2, "strap-clock-corrected"),
    STRAP_CLOCK_RAW(3, "strap-clock-raw"),
    IMPORTED(4, "imported"),
    MIXED(5, "mixed"),
    UNVERIFIED(6, "unverified"),
    BAD_CLOCK(7, "bad-clock");

    companion object {
        fun fromCode(code: Int): SleepClockSource =
            entries.firstOrNull { it.code == code } ?: UNKNOWN_LEGACY

        fun fromWire(wire: String?): SleepClockSource =
            entries.firstOrNull { it.wire == wire } ?: UNKNOWN_LEGACY
    }
}

enum class SleepBandVeto(val code: Int, val wire: String) {
    OFF(0, "off"),
    SHADOW(1, "shadow"),
    APPLIED(2, "applied");

    companion object {
        fun fromCode(code: Int): SleepBandVeto =
            entries.firstOrNull { it.code == code } ?: OFF
    }
}

enum class SleepEpochKind(val code: Int, val wire: String) {
    SCORED(0, "scored"),
    UNSURE(1, "unsure"),
    EXCLUDED_OFF_WRIST(5, "excluded_off_wrist"),
    EXCLUDED_HR_FLAG(6, "excluded_hr_flag"),
    EXCLUDED_RR_OVERCOUNT(7, "excluded_rr_overcount"),
    EXCLUDED_ON_WRIST(8, "excluded_on_wrist"),
    UNSCORED(9, "unscored");

    val isExcluded: Boolean get() = code in 5..8

    companion object {
        fun fromCode(code: Int): SleepEpochKind =
            entries.firstOrNull { it.code == code } ?: SCORED
    }
}

object SleepProvenanceFlags {
    const val GRAVITY_SPARSE: Int = 1 shl 0
    const val HR_ONLY: Int = 1 shl 1
    const val CLOCK_BAD: Int = 1 shl 2
    const val HAS_UNSCORED: Int = 1 shl 3
    const val RR_OVERCOUNT: Int = 1 shl 4
    const val AUX_EXPIRED: Int = 1 shl 5
    const val HOLED_TIMELINE: Int = 1 shl 6
    const val NAP_ACCEPTED: Int = 1 shl 7
    const val LEGACY_DETECTION_SPARSE: Int = 1 shl 8
}

object SleepProvenanceMath {
    fun roundHalfAway(value: Double): Int {
        if (!value.isFinite()) return 0
        return if (value >= 0.0) floor(value + 0.5).toInt() else -floor(-value + 0.5).toInt()
    }

    fun fnv1a64(text: String): ULong {
        var h = 0xcbf29ce484222325uL
        val prime = 0x100000001b3uL
        for (b in text.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toUByte().toULong())
            h *= prime
        }
        return h
    }

    fun hex64(v: ULong): String = v.toString(16).padStart(16, '0')

    fun logSumExp(xs: DoubleArray): Double {
        var m = Double.NEGATIVE_INFINITY
        for (x in xs) if (x > m) m = x
        if (!m.isFinite()) return Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (x in xs) if (x.isFinite()) sum += exp(x - m)
        return m + ln(sum)
    }

    fun floorMod(x: Double, modulus: Double): Double {
        val r = x % modulus
        return if (r < 0.0) r + modulus else r
    }

    fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        val r = a % b
        return if (r < 0L) q - 1L else q
    }

    fun civilDay(utcEpoch: Long, offsetSec: Int): String {
        val local = utcEpoch + offsetSec.toLong()
        val z = floorDiv(local, 86_400L) + 719_468L
        val era = floorDiv(z, 146_097L)
        val doe = z - era * 146_097L
        val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L
        val y = yoe + era * 400L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
        val m = (mp + if (mp < 10L) 3L else -9L).toInt()
        val year = (y + if (m <= 2) 1L else 0L).toInt()
        val ys = year.toString().padStart(4, '0')
        val ms = m.toString().padStart(2, '0')
        val ds = d.toString().padStart(2, '0')
        return "$ys-$ms-$ds"
    }
}

data class SleepStreamCoverage(
    val expectedSeconds: Int,
    val hrSeconds: Int,
    val gravitySeconds: Int,
    val rrSeconds: Int,
    val skinTempSeconds: Int,
    val bandSeconds: Int = 0,
) {
    val isGravitySparse: Boolean
        get() = expectedSeconds > 0 && (4 * gravitySeconds <= expectedSeconds)

    fun percent(coveredSeconds: Int): Int? {
        if (expectedSeconds <= 0) return null
        return SleepProvenanceMath.roundHalfAway(100.0 * coveredSeconds / expectedSeconds)
    }

    fun percentTenth(coveredSeconds: Int): Double? {
        if (expectedSeconds <= 0) return null
        return SleepProvenanceMath.roundHalfAway(1000.0 * coveredSeconds / expectedSeconds) / 10.0
    }

    fun percentText(coveredSeconds: Int): String? {
        if (expectedSeconds <= 0) return null
        val tenths = SleepProvenanceMath.roundHalfAway(1000.0 * coveredSeconds / expectedSeconds)
        return "${tenths / 10}.${abs(tenths % 10)}%"
    }

    companion object {
        fun compute(
            start: Long,
            end: Long,
            hr: List<Pair<Long, Int>>,
            gravity: List<Triple<Long, DoubleArray, Boolean>>,
            rr: List<Pair<Long, Int>>,
            skinTemp: List<Pair<Long, Double>>,
            bandTs: List<Long> = emptyList(),
        ): SleepStreamCoverage {
            val d = max(0L, end - start).toInt()
            if (d <= 0) return SleepStreamCoverage(0, 0, 0, 0, 0, 0)
            val hrSet = HashSet<Long>()
            for ((ts, bpm) in hr) if (ts in start until end && bpm in 25..240) hrSet.add(ts)
            val gravSet = HashSet<Long>()
            for ((ts, xyz, _) in gravity) {
                if (ts in start until end && xyz.size >= 3 &&
                    xyz[0].isFinite() && xyz[1].isFinite() && xyz[2].isFinite() &&
                    (xyz[0] * xyz[0] + xyz[1] * xyz[1] + xyz[2] * xyz[2]) > 0.0
                ) {
                    gravSet.add(ts)
                }
            }
            val rrSet = HashSet<Long>()
            for ((ts, rrMs) in rr) if (ts in start until end && rrMs in 300..2000) rrSet.add(ts)
            val skinSet = HashSet<Long>()
            for ((ts, c) in skinTemp) if (ts in start until end && c.isFinite() && c in 5.0..45.0) skinSet.add(ts)
            val bandSet = HashSet<Long>()
            for (ts in bandTs) if (ts in start until end) bandSet.add(ts)
            return SleepStreamCoverage(d, hrSet.size, gravSet.size, rrSet.size, skinSet.size, bandSet.size)
        }
    }
}

data class SleepNapCandidate(
    val id: String,
    val start: Long,
    val end: Long,
    val meanHr: Int?,
    val order: Double,
    val state: State,
    /** The share of its minutes with a reading, and why [meanHr] is missing: "too_little_of_the_session" or "no_readings". */
    val heartRatePercent: Int? = null,
    val meanHrMissing: String? = null,
) {
    enum class State(val wire: String) {
        PENDING("pending"),
        ACCEPTED("accepted"),
        DISMISSED("dismissed");

        companion object {
            fun fromWire(wire: String?): State = entries.firstOrNull { it.wire == wire } ?: PENDING
        }
    }

    companion object {
        fun idFor(start: Long, end: Long): String = "$start|$end"

        fun overlapsHalf(a: Pair<Long, Long>, b: Pair<Long, Long>): Boolean {
            val ov = min(a.second, b.second) - max(a.first, b.first)
            if (ov <= 0L) return false
            val shorter = min(max(1L, a.second - a.first), max(1L, b.second - b.first))
            return 2L * ov >= shorter
        }

        fun resolve(
            start: Long,
            end: Long,
            meanHr: Int?,
            order: Double,
            acceptedWindows: List<Pair<Long, Long>>,
            dismissedIds: Set<String>,
            dismissedWindows: List<Pair<Long, Long>> = emptyList(),
        ): SleepNapCandidate {
            val cid = idFor(start, end)
            val span = start to end
            val st = when {
                acceptedWindows.any { overlapsHalf(span, it) } -> State.ACCEPTED
                cid in dismissedIds || dismissedWindows.any { overlapsHalf(span, it) } -> State.DISMISSED
                else -> State.PENDING
            }
            return SleepNapCandidate(cid, start, end, meanHr, order, st)
        }
    }
}

data class SleepRegularity(
    val sri: Double?,
    val matchedPairs: Int,
    val dayPairs: Int,
    val midsleepMin: Int?,
    val midsleepMeanMin: Int?,
    val midsleepSdMin: Double?,
    val nightsUsed: Int = 0,
) {
    data class SriEpoch(val ts: Long, val asleep: Boolean)
    data class SriResult(val sri: Double?, val matchedPairs: Int, val agreedPairs: Int)
    data class NightSpan(val day: String, val asleepStartTs: Long, val asleepEndTs: Long)
    data class MidsleepResult(
        val meanSec: Int?,
        val meanMin: Int?,
        val sdMin: Double?,
        val nightsUsed: Int,
        val resultantLength: Double?,
    )

    companion object {
        fun sri(
            epochs: List<SriEpoch>,
            minPairs: Int = SleepProvenanceConstants.SRI_MIN_PAIRS,
        ): SriResult {
            val stateByTs = HashMap<Long, Boolean>()
            val conflicted = HashSet<Long>()
            for (ep in epochs) {
                if (ep.ts in conflicted) continue
                val existing = stateByTs[ep.ts]
                if (existing != null) {
                    if (existing != ep.asleep) {
                        stateByTs.remove(ep.ts)
                        conflicted.add(ep.ts)
                    }
                } else {
                    stateByTs[ep.ts] = ep.asleep
                }
            }
            var matched = 0
            var agreed = 0
            for ((ts, st) in stateByTs) {
                val nextSt = stateByTs[ts + 86_400L]
                if (nextSt != null) {
                    matched += 1
                    if (st == nextSt) agreed += 1
                }
            }
            if (matched < minPairs) return SriResult(null, matched, agreed)
            return SriResult(200.0 * agreed / matched - 100.0, matched, agreed)
        }

        fun midsleep(
            nights: List<NightSpan>,
            offsetSecFor: (Long) -> Int,
        ): MidsleepResult {
            val valid = nights.filter { it.asleepEndTs > it.asleepStartTs }.sortedBy { it.day }
            if (valid.size < SleepProvenanceConstants.MIDSLEEP_MIN_NIGHTS) {
                return MidsleepResult(null, null, null, valid.size, null)
            }
            var sumC = 0.0
            var sumS = 0.0
            for (n in valid) {
                val midUtc = n.asleepStartTs.toDouble() + (n.asleepEndTs - n.asleepStartTs).toDouble() / 2.0
                val off = offsetSecFor(floor(midUtc).toLong())
                val u = SleepProvenanceMath.floorMod(midUtc + off.toDouble(), 86_400.0)
                val theta = 2.0 * PI * u / 86_400.0
                sumC += cos(theta)
                sumS += sin(theta)
            }
            val c = sumC / valid.size
            val s = sumS / valid.size
            val r = hypot(c, s)
            if (r < SleepProvenanceConstants.MIDSLEEP_MIN_R) {
                return MidsleepResult(null, null, null, valid.size, r)
            }
            val frac = SleepProvenanceMath.floorMod(atan2(s, c) / (2.0 * PI), 1.0)
            val meanSec = SleepProvenanceMath.roundHalfAway(86_400.0 * frac) % 86_400
            val meanMin = SleepProvenanceMath.roundHalfAway(meanSec / 60.0) % 1440
            val clampedR = min(max(r, 1e-12), 1.0)
            val sdMin = sqrt(max(0.0, -2.0 * ln(clampedR))) * 1440.0 / (2.0 * PI)
            return MidsleepResult(meanSec, meanMin, sdMin, valid.size, r)
        }
    }
}

data class SleepAbComparison(
    val day: String,
    val state: String,
    val reference: Arm?,
    val arms: List<Arm>,
    val deltas: List<Delta>,
) {
    data class Arm(
        val method: String,
        val tstMin: Double,
        val deepMin: Double,
        val remMin: Double,
        val lightMin: Double,
        val wakeMin: Double,
        val unscoredMin: Double = 0.0,
        val onsetTs: Long? = null,
        val finalWakeTs: Long? = null,
    )

    data class Delta(
        val method: String,
        val tstMin: Double,
        val deepMin: Double,
        val remMin: Double,
        val lightMin: Double,
        val wakeMin: Double,
        val unscoredMin: Double,
        val onsetMin: Double?,
        val finalWakeMin: Double?,
    )

    companion object {
        fun arm(method: String, stages: List<StageSegment>): Arm {
            var wakeS = 0L
            var lightS = 0L
            var deepS = 0L
            var remS = 0L
            var asleepOnlyS = 0L
            var unscoredS = 0L
            var onset: Long? = null
            var finalWake: Long? = null
            for (seg in stages) {
                if (seg.end <= seg.start) continue
                val dur = seg.end - seg.start
                when (seg.stage.trim().lowercase()) {
                    "wake", "awake" -> wakeS += dur
                    "light" -> {
                        lightS += dur
                        if (onset == null || seg.start < onset) onset = seg.start
                        if (finalWake == null || seg.end > finalWake) finalWake = seg.end
                    }
                    "deep" -> {
                        deepS += dur
                        if (onset == null || seg.start < onset) onset = seg.start
                        if (finalWake == null || seg.end > finalWake) finalWake = seg.end
                    }
                    "rem" -> {
                        remS += dur
                        if (onset == null || seg.start < onset) onset = seg.start
                        if (finalWake == null || seg.end > finalWake) finalWake = seg.end
                    }
                    "asleep" -> {
                        asleepOnlyS += dur
                        if (onset == null || seg.start < onset) onset = seg.start
                        if (finalWake == null || seg.end > finalWake) finalWake = seg.end
                    }
                    else -> unscoredS += dur
                }
            }
            val tstS = lightS + deepS + remS + asleepOnlyS
            return Arm(
                method = method,
                tstMin = tstS / 60.0,
                deepMin = deepS / 60.0,
                remMin = remS / 60.0,
                lightMin = lightS / 60.0,
                wakeMin = wakeS / 60.0,
                unscoredMin = unscoredS / 60.0,
                onsetTs = onset,
                finalWakeTs = finalWake,
            )
        }

        fun diff(reference: Arm, arms: List<Arm>): List<Delta> = arms.map { a ->
            Delta(
                method = a.method,
                tstMin = a.tstMin - reference.tstMin,
                deepMin = a.deepMin - reference.deepMin,
                remMin = a.remMin - reference.remMin,
                lightMin = a.lightMin - reference.lightMin,
                wakeMin = a.wakeMin - reference.wakeMin,
                unscoredMin = a.unscoredMin - reference.unscoredMin,
                onsetMin = if (a.onsetTs != null && reference.onsetTs != null) (a.onsetTs - reference.onsetTs) / 60.0 else null,
                finalWakeMin = if (a.finalWakeTs != null && reference.finalWakeTs != null) (a.finalWakeTs - reference.finalWakeTs) / 60.0 else null,
            )
        }
    }
}

data class SleepProvenance(
    val day: String,
    val state: SleepProvenanceState,
    val originCode: Int = 1,
    val method: String? = null,
    val engine: Int? = null,
    val startTs: Long? = null,
    val endTs: Long? = null,
    val fragments: Int = 0,
    val coverage: SleepStreamCoverage? = null,
    val flagsMask: Int = 0,
    val excludedOffWrist: Int = 0,
    val excludedHrFlag: Int = 0,
    val excludedRrOvercount: Int = 0,
    val excludedOnWrist: Int = 0,
    val excludedRrCount: Int? = null,
    val excludedEpochUnion: Int? = null,
    val epochsScored: Int = 0,
    val epochsUnscored: Int = 0,
    val epochsUnsure: Int = 0,
    val confidenceBasis: Int = 0,
    val meanConfidenceQ: Int? = null,
    val clock: SleepClockSource = SleepClockSource.UNKNOWN_LEGACY,
    val clockOffsetS: Int = 0,
    val bandVeto: SleepBandVeto = SleepBandVeto.OFF,
    val detectorStartTs: Long? = null,
    val detectorEndTs: Long? = null,
    val regularity: SleepRegularity? = null,
    val challenger: SleepAbComparison.Arm? = null,
) {
    val excludedEpochs: Int get() = excludedEpochUnion
        ?: (excludedOffWrist + excludedHrFlag + excludedRrOvercount + excludedOnWrist + (excludedRrCount ?: 0))
    val isGravitySparse: Boolean get() = (flagsMask and SleepProvenanceFlags.GRAVITY_SPARSE) != 0
    val unsurePercent: Int?
        get() = if (confidenceBasis > 0 && epochsScored > 0) {
            SleepProvenanceMath.roundHalfAway(100.0 * epochsUnsure / epochsScored)
        } else null
    val unsureFraction: Double?
        get() = if (confidenceBasis > 0 && epochsScored > 0) epochsUnsure.toDouble() / epochsScored.toDouble() else null
}
