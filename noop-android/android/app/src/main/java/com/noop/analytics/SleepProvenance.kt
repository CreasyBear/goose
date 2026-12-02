package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.HrSample
import com.noop.data.RrInterval
import org.json.JSONArray
import org.json.JSONObject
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

data class SleepEpochConfidence(
    val kinds: List<SleepEpochKind>,
    val confidence: List<Double?>,
    val binaryAsleepProb: List<Double?> = List(kinds.size) { null },
    val excludedOffWrist: Int = 0,
    val excludedOnWrist: Int = 0,
    val excludedHrFlag: Int = 0,
    val excludedRrOvercount: Int = 0,
    val excludedRrCount: Int = 0,
) {
    data class PosteriorResult(
        val conf: Double?,
        val margin: Double?,
        val binaryAsleepProb: Double?,
        val gamma: Map<String, Double>?,
    )

    val total: Int get() = kinds.size
    val scored: Int get() = kinds.count { it == SleepEpochKind.SCORED || it == SleepEpochKind.UNSURE }
    val unsure: Int get() = kinds.count { it == SleepEpochKind.UNSURE }
    val unscored: Int get() = kinds.count { it == SleepEpochKind.UNSCORED }
    val excludedUnion: Int get() = kinds.count { it.isExcluded }
    val unsureFraction: Double? get() = if (scored > 0) unsure.toDouble() / scored.toDouble() else null
    val unscoredFraction: Double? get() = if (total > 0) (unscored + excludedUnion).toDouble() / total.toDouble() else null

    val meanConfidenceQ: Int?
        get() {
            var sum = 0.0
            var cnt = 0
            for (i in kinds.indices) {
                if (kinds[i] == SleepEpochKind.SCORED || kinds[i] == SleepEpochKind.UNSURE) {
                    val c = confidence[i]
                    if (c != null && c.isFinite()) {
                        sum += c
                        cnt += 1
                    }
                }
            }
            return if (cnt > 0) SleepProvenanceMath.roundHalfAway((sum / cnt) * 1000.0) else null
        }

    companion object {
        val STAGE_ORDER = listOf("awake", "light", "deep", "rem")

        internal fun abstainInHoles(
            stages: List<StageSegment>, start: Long, end: Long, hr: List<HrSample>, gravity: List<GravitySample>,
        ): List<StageSegment> {
            if (end <= start) return emptyList()
            val seen = BooleanArray(((end - start + 29L) / 30L).toInt())
            for (h in hr) if (h.ts >= start && h.ts < end && h.bpm in 25..240) {
                seen[((h.ts - start) / 30L).toInt()] = true
            }
            for (g in gravity) if (g.ts >= start && g.ts < end && g.x.isFinite() && g.y.isFinite() && g.z.isFinite() &&
                (g.x != 0.0 || g.y != 0.0 || g.z != 0.0)
            ) {
                seen[((g.ts - start) / 30L).toInt()] = true
            }
            for (i in seen.indices) seen[i] = !seen[i]
            return masking(stages, start, end, seen, SleepProvenanceConstants.UNSCORED_MIN_EPOCHS)
        }

        internal fun excludingR18Cells(
            session: DetectedSleep, excluded: BooleanArray,
        ): DetectedSleep {
            val stages = masking(session.stages, session.start, session.end, excluded, 1)
            return if (stages === session.stages) session
            else session.copy(stages = stages, efficiency = SleepStager.efficiency(session.start, session.end, stages))
        }

        private fun masking(
            stages: List<StageSegment>, start: Long, end: Long, excluded: BooleanArray, minEpochs: Int,
        ): List<StageSegment> {
            var out: MutableList<StageSegment>? = null
            var stageIdx = 0
            var cursor = start
            var i = 0
            while (i < excluded.size) {
                if (!excluded[i]) { i++; continue }
                val first = i
                while (i < excluded.size && excluded[i]) i++
                if (i - first < minEpochs && i - first != excluded.size) continue
                val target = out ?: ArrayList<StageSegment>().also { out = it }
                val lo = start + first * 30L
                val hi = min(end, start + i * 30L)
                while (stageIdx < stages.size && stages[stageIdx].start < lo) {
                    val stage = stages[stageIdx]
                    val s = max(stage.start, cursor)
                    val e = min(stage.end, lo)
                    if (e > s) target.add(StageSegment(s, e, stage.stage))
                    if (stage.end > lo) break
                    stageIdx++
                }
                target.add(StageSegment(lo, hi, "unscored"))
                cursor = hi
            }
            val target = out ?: return stages
            for (j in stageIdx until stages.size) {
                val stage = stages[j]
                if (stage.end > cursor) target.add(StageSegment(max(stage.start, cursor), stage.end, stage.stage))
            }
            return target
        }

        fun posterior(
            emissions: List<Map<String, Double>>,
            transition: Map<String, Map<String, Double>>,
            logPrior: Map<String, Double>,
            labels: List<String>,
            validMask: List<Boolean>? = null,
            floorZeroTransitions: Boolean = false,
        ): List<PosteriorResult> {
            val n = emissions.size
            if (n == 0) return emptyList()
            val mask = validMask ?: List(n) { true }
            val kCount = STAGE_ORDER.size
            val logA = Array(kCount) { DoubleArray(kCount) { Double.NEGATIVE_INFINITY } }
            for (r in 0 until kCount) {
                val row = transition[STAGE_ORDER[r]] ?: emptyMap()
                for (c in 0 until kCount) {
                    val p = row[STAGE_ORDER[c]] ?: 0.0
                    logA[r][c] = if (floorZeroTransitions) ln(max(p, 1e-9)) else if (p > 0.0) ln(p) else Double.NEGATIVE_INFINITY
                }
            }
            val pi = DoubleArray(kCount) { logPrior[STAGE_ORDER[it]] ?: 0.0 }
            val results = MutableList(n) { PosteriorResult(null, null, null, null) }

            var idx = 0
            while (idx < n) {
                if (!mask[idx]) {
                    idx += 1
                    continue
                }
                var endIdx = idx
                while (endIdx < n && mask[endIdx]) endIdx += 1
                val len = endIdx - idx

                val alpha = Array(len) { DoubleArray(kCount) { Double.NEGATIVE_INFINITY } }
                for (s in 0 until kCount) {
                    val em = emissions[idx][STAGE_ORDER[s]] ?: Double.NEGATIVE_INFINITY
                    alpha[0][s] = pi[s] + em
                }
                for (t in 1 until len) {
                    val eMap = emissions[idx + t]
                    val terms = DoubleArray(kCount)
                    for (s in 0 until kCount) {
                        val em = eMap[STAGE_ORDER[s]] ?: Double.NEGATIVE_INFINITY
                        for (r in 0 until kCount) terms[r] = alpha[t - 1][r] + logA[r][s]
                        alpha[t][s] = em + SleepProvenanceMath.logSumExp(terms)
                    }
                }

                val beta = Array(len) { DoubleArray(kCount) { 0.0 } }
                for (t in (len - 2) downTo 0) {
                    val eNext = emissions[idx + t + 1]
                    val terms = DoubleArray(kCount)
                    for (r in 0 until kCount) {
                        for (s in 0 until kCount) {
                            val em = eNext[STAGE_ORDER[s]] ?: Double.NEGATIVE_INFINITY
                            terms[s] = logA[r][s] + em + beta[t + 1][s]
                        }
                        beta[t][r] = SleepProvenanceMath.logSumExp(terms)
                    }
                }

                for (t in 0 until len) {
                    val logPost = DoubleArray(kCount) { alpha[t][it] + beta[t][it] }
                    val denom = SleepProvenanceMath.logSumExp(logPost)
                    val probs = DoubleArray(kCount)
                    if (denom.isFinite()) {
                        for (s in 0 until kCount) {
                            probs[s] = min(max(exp(logPost[s] - denom), 0.0), 1.0)
                        }
                    }
                    val gammaMap = LinkedHashMap<String, Double>(kCount)
                    for (s in 0 until kCount) gammaMap[STAGE_ORDER[s]] = probs[s]
                    val rawLabel = if (idx + t < labels.size) labels[idx + t].lowercase() else "light"
                    val canonical = if (rawLabel == "wake") "awake" else rawLabel
                    val conf = gammaMap[canonical] ?: probs.maxOrNull() ?: 0.0
                    val sortedP = probs.sortedDescending()
                    val margin = if (sortedP.size >= 2) max(0.0, sortedP[0] - sortedP[1]) else 1.0
                    val asleepProb = min(max((gammaMap["light"] ?: 0.0) + (gammaMap["deep"] ?: 0.0) + (gammaMap["rem"] ?: 0.0), 0.0), 1.0)
                    results[idx + t] = PosteriorResult(conf, margin, asleepProb, gammaMap)
                }
                idx = endIdx
            }
            return results
        }

        fun classify(
            posterior: List<Double?>?,
            binaryAsleepProb: List<Double?>? = null,
            hrPresent: List<Boolean>,
            gravityPresent: List<Boolean>,
            offWrist: List<Boolean>,
            onWristBad: List<Boolean>? = null,
            hrFlagBad: List<Boolean>? = null,
            rrCountBad: List<Boolean>? = null,
            rrBeatTimeMs: List<Int>? = null,
            epochDurationS: List<Int>? = null,
            explicitUnscored: List<Boolean>? = null,
            rrOvercountNight: Boolean = false,
            auxExpired: Boolean = false,
            unscoredMinEpochs: Int = SleepProvenanceConstants.UNSCORED_MIN_EPOCHS,
        ): SleepEpochConfidence {
            val n = max(hrPresent.size, gravityPresent.size)
            if (n == 0) return SleepEpochConfidence(emptyList(), emptyList())
            fun at(arr: List<Boolean>?, i: Int): Boolean = arr != null && i < arr.size && arr[i]

            val kinds = MutableList(n) { SleepEpochKind.SCORED }
            var cOff = 0
            var cOn = 0
            var cHr = 0
            var cRrOver = 0
            var cRrCnt = 0

            for (i in 0 until n) {
                val isOff = at(offWrist, i)
                val isOnBad = at(onWristBad, i)
                val isHrBad = at(hrFlagBad, i)
                val isCntBad = at(rrCountBad, i)
                val d = if (epochDurationS != null && i < epochDurationS.size) epochDurationS[i] else 30
                val beatMs = if (rrBeatTimeMs != null && i < rrBeatTimeMs.size) rrBeatTimeMs[i] else 0
                val isRrOver = beatMs > 1100 * d

                if (isOff) cOff += 1
                if (isOnBad) cOn += 1
                if (isHrBad) cHr += 1
                if (isCntBad) cRrCnt += 1
                if (isRrOver) cRrOver += 1

                when {
                    isOff -> kinds[i] = SleepEpochKind.EXCLUDED_OFF_WRIST
                    isOnBad -> kinds[i] = SleepEpochKind.EXCLUDED_ON_WRIST
                    isHrBad || isCntBad -> kinds[i] = SleepEpochKind.EXCLUDED_HR_FLAG
                    isRrOver -> kinds[i] = SleepEpochKind.EXCLUDED_RR_OVERCOUNT
                }
            }

            if (explicitUnscored != null) {
                for (i in 0 until min(n, explicitUnscored.size)) {
                    if (explicitUnscored[i] && !kinds[i].isExcluded) kinds[i] = SleepEpochKind.UNSCORED
                }
            }

            var i = 0
            while (i < n) {
                val empty = !kinds[i].isExcluded && !at(hrPresent, i) && !at(gravityPresent, i)
                if (!empty) {
                    i += 1
                    continue
                }
                var j = i
                while (j < n && !kinds[j].isExcluded && !at(hrPresent, j) && !at(gravityPresent, j)) j += 1
                if (j - i >= unscoredMinEpochs || j - i == n) {
                    for (k in i until j) kinds[k] = SleepEpochKind.UNSCORED
                }
                i = j
            }

            val confOut = MutableList<Double?>(n) { null }
            val binOut = MutableList<Double?>(n) { null }
            for (idx in 0 until n) {
                if (kinds[idx] != SleepEpochKind.SCORED) continue
                if (binaryAsleepProb != null && idx < binaryAsleepProb.size) binOut[idx] = binaryAsleepProb[idx]
                val c = if (posterior != null && idx < posterior.size) posterior[idx] else null
                if (c != null && c.isFinite()) {
                    val clamped = min(max(c, 0.0), 1.0)
                    confOut[idx] = clamped
                    if (clamped + SleepProvenanceConstants.UNSURE_EPSILON < SleepProvenanceConstants.UNSURE_THRESHOLD) {
                        kinds[idx] = SleepEpochKind.UNSURE
                    }
                }
            }

            return SleepEpochConfidence(
                kinds = kinds,
                confidence = confOut,
                binaryAsleepProb = binOut,
                excludedOffWrist = cOff,
                excludedOnWrist = cOn,
                excludedHrFlag = cHr,
                excludedRrOvercount = cRrOver,
                excludedRrCount = cRrCnt,
            )
        }
    }
}

data class SleepEpochSidecar(
    val v: Int,
    val s: Long,
    val e: Long,
    val g: Int,
    val m: Int,
    val eng: Int,
    val sig: String,
    val n: Int,
    val r: List<List<Int>>,
) {
    fun expand(hasConfidenceBasis: Boolean = true): Pair<List<SleepEpochKind>, List<Int>> {
        val kinds = ArrayList<SleepEpochKind>(n)
        val confQ = ArrayList<Int>(n)
        for (run in r) {
            val code = run[0]
            val len = run[1]
            val kind = SleepEpochKind.fromCode(if (code >= 100) code - 100 else code / 10)
            val decile = code % 10
            val q = if (code < 100 && hasConfidenceBasis && (kind == SleepEpochKind.SCORED || kind == SleepEpochKind.UNSURE)) {
                decile * 100 + 50
            } else -1
            repeat(len) {
                kinds.add(kind)
                confQ.add(q)
            }
        }
        return kinds to confQ
    }

    companion object {
        fun signature(stagesJson: String): ULong = SleepProvenanceMath.fnv1a64(stagesJson)

        fun encode(
            start: Long,
            end: Long,
            method: Int,
            engine: Int,
            stagesJson: String,
            epochs: SleepEpochConfidence,
            gridSeconds: Int = 30,
        ): String {
            val runs = ArrayList<IntArray>()
            for (i in epochs.kinds.indices) {
                val k = epochs.kinds[i]
                val c = epochs.confidence[i]
                val code = if (k == SleepEpochKind.SCORED || k == SleepEpochKind.UNSURE) {
                    if (c != null && c.isFinite()) k.code * 10 + min(9, max(0, floor(c * 10.0).toInt()))
                    else 100 + k.code
                } else k.code * 10
                if (runs.isNotEmpty() && runs.last()[0] == code) {
                    runs.last()[1] += 1
                } else {
                    runs.add(intArrayOf(code, 1))
                }
            }
            val sigHex = SleepProvenanceMath.hex64(signature(stagesJson))
            // Deterministic sorted keys matching Swift JSONEncoder(.sortedKeys): e, eng, g, m, n, r, s, sig, v
            val runsStr = runs.joinToString(",") { "[${it[0]},${it[1]}]" }
            return "{\"e\":$end,\"eng\":$engine,\"g\":$gridSeconds,\"m\":$method,\"n\":${epochs.kinds.size},\"r\":[$runsStr],\"s\":$start,\"sig\":\"$sigHex\",\"v\":1}"
        }

        fun decode(text: String, expectingStagesJson: String): SleepEpochSidecar? = runCatching {
            val o = JSONObject(text)
            val v = o.getInt("v")
            val n = o.getInt("n")
            if (v != 1 || n < 0) return null
            val sig = o.getString("sig")
            if (sig != SleepProvenanceMath.hex64(signature(expectingStagesJson))) return null
            val rArr = o.getJSONArray("r")
            val runs = ArrayList<List<Int>>(rArr.length())
            var total = 0
            for (i in 0 until rArr.length()) {
                val pair = rArr.getJSONArray(i)
                if (pair.length() != 2) return null
                val code = pair.getInt(0)
                val len = pair.getInt(1)
                if (len <= 0 || len > n - total) return null
                if (code !in 0..19 && code !in listOf(50, 60, 70, 80, 90, 100, 101)) return null
                total += len
                runs.add(listOf(code, len))
            }
            if (total != n) return null
            SleepEpochSidecar(
                v = v,
                s = o.getLong("s"),
                e = o.getLong("e"),
                g = o.getInt("g"),
                m = o.getInt("m"),
                eng = o.getInt("eng"),
                sig = sig,
                n = n,
                r = runs,
            )
        }.getOrNull()
    }
}

object SleepClock {
    data class Anchor(val strapUnix: Long, val wallUnix: Long)
    data class Transition(val utcEpoch: Long, val offsetSec: Int)
    data class ZoneRule(val defaultOffsetSec: Int = 0, val transitions: List<Transition> = emptyList()) {
        private val sorted = transitions.sortedBy { it.utcEpoch }
        fun offsetSec(atUtcEpoch: Long): Int {
            var off = defaultOffsetSec
            for (tr in sorted) {
                if (atUtcEpoch >= tr.utcEpoch) off = tr.offsetSec else break
            }
            return off
        }
    }

    data class Result(
        val startTs: Long?,
        val endTs: Long?,
        val durationS: Long,
        val fullEpochs30: Int,
        val appliedOffsetS: Int,
        val clockSource: SleepClockSource,
        val wakeDay: String?,
        val badClock: Boolean,
        val rejectedCount: Int,
    )

    const val MAX_ANCHOR_JITTER_S: Long = 2L
    const val MIN_PLAUSIBLE_UNIX: Long = 1_577_836_800L

    fun assign(
        rawStart: Long,
        rawEnd: Long,
        anchors: List<Anchor>,
        zone: ZoneRule,
        alreadyCorrected: Boolean = false,
    ): Result {
        if (rawEnd <= rawStart) {
            return Result(null, null, 0L, 0, 0, SleepClockSource.BAD_CLOCK, null, true, 1)
        }
        if (alreadyCorrected) {
            val dur = rawEnd - rawStart
            val day = SleepProvenanceMath.civilDay(rawEnd, zone.offsetSec(rawEnd))
            return Result(rawStart, rawEnd, dur, (dur / 30L).toInt(), 0, SleepClockSource.STRAP_CLOCK_CORRECTED, day, false, 0)
        }
        if (anchors.size < 2) {
            if (rawStart < MIN_PLAUSIBLE_UNIX || rawEnd < MIN_PLAUSIBLE_UNIX) {
                return Result(null, null, 0L, 0, 0, SleepClockSource.BAD_CLOCK, null, true, 1)
            }
            val dur = rawEnd - rawStart
            val day = SleepProvenanceMath.civilDay(rawEnd, zone.offsetSec(rawEnd))
            return Result(rawStart, rawEnd, dur, (dur / 30L).toInt(), 0, SleepClockSource.UNVERIFIED, day, false, 0)
        }
        for (i in 1 until anchors.size) {
            if (anchors[i].strapUnix < anchors[i - 1].strapUnix || anchors[i].wallUnix < anchors[i - 1].wallUnix) {
                return Result(null, null, 0L, 0, 0, SleepClockSource.BAD_CLOCK, null, true, 1)
            }
        }
        val diffs = anchors.map { it.wallUnix - it.strapUnix }.sorted()
        val mid = diffs.size / 2
        val offsetDouble = if (diffs.size % 2 == 1) diffs[mid].toDouble() else (diffs[mid - 1] + diffs[mid]) / 2.0
        val o = SleepProvenanceMath.roundHalfAway(offsetDouble)
        for (d in diffs) {
            if (abs(d - o.toLong()) > MAX_ANCHOR_JITTER_S) {
                return Result(null, null, 0L, 0, 0, SleepClockSource.BAD_CLOCK, null, true, 1)
            }
        }
        val start = rawStart + o.toLong()
        val end = rawEnd + o.toLong()
        if (start < MIN_PLAUSIBLE_UNIX || end <= start) {
            return Result(null, null, 0L, 0, 0, SleepClockSource.BAD_CLOCK, null, true, 1)
        }
        val dur = end - start
        val src = if (o != 0) SleepClockSource.STRAP_CLOCK_CORRECTED else SleepClockSource.STRAP_CLOCK_RAW
        val day = SleepProvenanceMath.civilDay(end, zone.offsetSec(end))
        return Result(start, end, dur, (dur / 30L).toInt(), o, src, day, false, 0)
    }
}

data class SleepNapCandidate(
    val id: String,
    val start: Long,
    val end: Long,
    val meanHr: Int?,
    val order: Double,
    val state: State,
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

object SleepNapStaging {
    const val STILL_DELTA_MAX_G: Double = 0.01
    const val HR_DIP_MULT: Double = 0.90
    const val EPOCH_S: Long = 30L
    const val MIN_ADJACENT_GRAV_PAIRS: Int = 15
    const val MIN_HR_SECONDS_PER_CELL: Int = 15

    data class Result(
        val segments: List<StageSegment>,
        val asleepSeconds: Int,
        val wakeSeconds: Int,
        val unscoredSeconds: Int,
        val anchorBpm: Double?,
        val qualifiedSuggestion: Boolean,
    )

    fun twoClass(
        start: Long,
        end: Long,
        gravity: List<GravitySample>,
        hr: List<HrSample>,
        awakeAnchorBpm: Double? = null,
        allowNoRawFallback: Boolean = true,
    ): Result {
        if (end <= start) return Result(emptyList(), 0, 0, 0, awakeAnchorBpm, false)
        val inGrav = gravity.filter { it.ts in start until end && it.x.isFinite() && it.y.isFinite() && it.z.isFinite()
            && (it.x != 0.0 || it.y != 0.0 || it.z != 0.0) }
        val inHr = hr.filter { it.ts in start until end && it.bpm in 25..240 }
        if (inGrav.isEmpty() && inHr.isEmpty()) {
            return if (allowNoRawFallback) {
                Result(listOf(StageSegment(start, end, "asleep")), (end - start).toInt(), 0, 0, awakeAnchorBpm, false)
            } else {
                Result(listOf(StageSegment(start, end, "unscored")), 0, 0, (end - start).toInt(), awakeAnchorBpm, false)
            }
        }
        val anchor: Double? = awakeAnchorBpm ?: run {
            val preHr = hr.filter { it.ts in (start - 14_400L) until start && it.bpm in 25..240 }
            val bySec = preHr.groupBy { it.ts }.mapValues { (_, list) -> list.map { it.bpm.toDouble() }.average() }
            if (bySec.size < 1800) null else {
                val vals = bySec.values.sorted()
                val m = vals.size / 2
                if (vals.size % 2 == 1) vals[m] else 0.5 * (vals[m - 1] + vals[m])
            }
        }
        val gravBySec = HashMap<Long, Triple<Double, Double, Double>>()
        for (g in inGrav) gravBySec[g.ts] = Triple(g.x, g.y, g.z)
        val hrBySec = inHr.groupBy { it.ts }.mapValues { (_, list) -> list.map { it.bpm.toDouble() }.average() }

        val segments = ArrayList<StageSegment>()
        var asleepS = 0
        var wakeS = 0
        var unscoredS = 0
        var maxContigAsleepS = 0
        var curAsleepS = 0

        var t = start
        while (t < end) {
            val cellEnd = min(end, t + EPOCH_S)
            val dur = (cellEnd - t).toInt()
            var adjPairs = 0
            var maxDelta = 0.0
            var sec = t
            while (sec < cellEnd - 1L) {
                val a = gravBySec[sec]
                val b = gravBySec[sec + 1L]
                if (a != null && b != null) {
                    val dx = a.first - b.first
                    val dy = a.second - b.second
                    val dz = a.third - b.third
                    val d = sqrt(dx * dx + dy * dy + dz * dz)
                    adjPairs += 1
                    if (d > maxDelta) maxDelta = d
                }
                sec += 1L
            }
            val hrVals = ArrayList<Double>()
            sec = t
            while (sec < cellEnd) {
                hrBySec[sec]?.let { hrVals.add(it) }
                sec += 1L
            }
            hrVals.sort()

            val stage = if (anchor != null) {
                val minHrNeed = min(MIN_HR_SECONDS_PER_CELL, max(1, (dur + 1) / 2))
                val minGravNeed = min(MIN_ADJACENT_GRAV_PAIRS, max(1, (dur - 1) / 2))
                if (hrVals.size < minHrNeed || (!allowNoRawFallback && adjPairs < minGravNeed)) {
                    "unscored"
                } else {
                    val m = hrVals.size / 2
                    val medHr = if (hrVals.size % 2 == 1) hrVals[m] else 0.5 * (hrVals[m - 1] + hrVals[m])
                    val gravStill = adjPairs < minGravNeed || maxDelta <= STILL_DELTA_MAX_G
                    if (gravStill && medHr <= anchor * HR_DIP_MULT) "asleep" else "wake"
                }
            } else {
                if (!allowNoRawFallback) "unscored"
                else if (adjPairs == 0 || maxDelta <= STILL_DELTA_MAX_G) "asleep" else "wake"
            }

            when (stage) {
                "asleep" -> {
                    asleepS += dur
                    curAsleepS += dur
                    if (curAsleepS > maxContigAsleepS) maxContigAsleepS = curAsleepS
                }
                "wake" -> {
                    wakeS += dur
                    curAsleepS = 0
                }
                else -> {
                    unscoredS += dur
                    curAsleepS = 0
                }
            }

            if (segments.isNotEmpty() && segments.last().stage == stage) {
                segments.last().end = cellEnd
            } else {
                segments.add(StageSegment(t, cellEnd, stage))
            }
            t = cellEnd
        }

        val span = (end - start).toDouble()
        val qualified = anchor != null && maxContigAsleepS >= 20 * 60 && asleepS >= 0.8 * span
        return Result(segments, asleepS, wakeS, unscoredS, anchor, qualified)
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

object SleepProvenanceKeys {
    val ALL: List<String> = listOf(
        "slp_schema", "slp_state", "slp_method", "slp_engine",
        "slp_start_ts", "slp_end_ts", "slp_fragments", "slp_sig_hi", "slp_sig_lo",
        "slp_cov_exp_s", "slp_cov_hr_s", "slp_cov_grav_s", "slp_cov_rr_s", "slp_cov_skin_s", "slp_cov_band_s",
        "slp_flags",
        "slp_excl_offwrist", "slp_excl_hrflag", "slp_excl_rrover", "slp_excl_onwrist",
        "slp_excl_rrcount", "slp_excl_union",
        "slp_ep_unscored", "slp_ep_scored", "slp_ep_unsure",
        "slp_conf_mean_q", "slp_conf_basis",
        "slp_clock", "slp_clock_off_s", "slp_band_veto",
        "slp_det_start_ts", "slp_det_end_ts",
        "slp_sri_q", "slp_sri_days", "slp_sri_pairs", "slp_mid_min", "slp_mid_mean_min", "slp_mid_sd_min",
        "slp_ch_id", "slp_ch_tst", "slp_ch_deep", "slp_ch_rem", "slp_ch_light", "slp_ch_wake",
    )

    fun methodCode(method: String?): Int = when (method) {
        "v1" -> 1
        "v2" -> 2
        "v3" -> 3
        "adaptive-zangle-v1" -> 10
        "nap2" -> 20
        else -> 0
    }

    fun methodName(code: Int): String? = when (code) {
        1 -> "v1"
        2 -> "v2"
        3 -> "v3"
        10 -> "adaptive-zangle-v1"
        20 -> "nap2"
        else -> null
    }

    fun encode(p: SleepProvenance, signature: ULong): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        fun add(k: String, v: Double) { if (v.isFinite()) out[k] = v }
        add("slp_schema", SleepProvenanceConstants.SCHEMA_VERSION.toDouble())
        add("slp_state", p.originCode.toDouble())
        add("slp_method", methodCode(p.method).toDouble())
        p.engine?.let { add("slp_engine", it.toDouble()) }
        p.startTs?.let { add("slp_start_ts", it.toDouble()) }
        p.endTs?.let { add("slp_end_ts", it.toDouble()) }
        add("slp_fragments", p.fragments.toDouble())
        add("slp_sig_hi", (signature shr 32).toDouble())
        add("slp_sig_lo", (signature and 0xffff_ffffuL).toDouble())
        p.coverage?.let { cov ->
            add("slp_cov_exp_s", cov.expectedSeconds.toDouble())
            add("slp_cov_hr_s", cov.hrSeconds.toDouble())
            add("slp_cov_grav_s", cov.gravitySeconds.toDouble())
            add("slp_cov_rr_s", cov.rrSeconds.toDouble())
            add("slp_cov_skin_s", cov.skinTempSeconds.toDouble())
            add("slp_cov_band_s", cov.bandSeconds.toDouble())
        }
        add("slp_flags", p.flagsMask.toDouble())
        add("slp_excl_offwrist", p.excludedOffWrist.toDouble())
        add("slp_excl_hrflag", p.excludedHrFlag.toDouble())
        add("slp_excl_rrover", p.excludedRrOvercount.toDouble())
        add("slp_excl_onwrist", p.excludedOnWrist.toDouble())
        p.excludedRrCount?.let { add("slp_excl_rrcount", it.toDouble()) }
        p.excludedEpochUnion?.let { add("slp_excl_union", it.toDouble()) }
        add("slp_ep_unscored", p.epochsUnscored.toDouble())
        add("slp_ep_scored", p.epochsScored.toDouble())
        add("slp_ep_unsure", p.epochsUnsure.toDouble())
        p.meanConfidenceQ?.let { add("slp_conf_mean_q", it.toDouble()) }
        add("slp_conf_basis", p.confidenceBasis.toDouble())
        add("slp_clock", p.clock.code.toDouble())
        add("slp_clock_off_s", p.clockOffsetS.toDouble())
        add("slp_band_veto", p.bandVeto.code.toDouble())
        p.detectorStartTs?.let { add("slp_det_start_ts", it.toDouble()) }
        p.detectorEndTs?.let { add("slp_det_end_ts", it.toDouble()) }
        p.regularity?.let { reg ->
            reg.sri?.let { add("slp_sri_q", SleepProvenanceMath.roundHalfAway(it * 10.0).toDouble()) }
            add("slp_sri_days", reg.dayPairs.toDouble())
            add("slp_sri_pairs", reg.matchedPairs.toDouble())
            reg.midsleepMin?.let { add("slp_mid_min", it.toDouble()) }
            reg.midsleepMeanMin?.let { add("slp_mid_mean_min", it.toDouble()) }
            reg.midsleepSdMin?.let { add("slp_mid_sd_min", SleepProvenanceMath.roundHalfAway(it).toDouble()) }
        }
        p.challenger?.let { ch ->
            add("slp_ch_id", methodCode(ch.method).toDouble())
            add("slp_ch_tst", SleepProvenanceMath.roundHalfAway(ch.tstMin).toDouble())
            add("slp_ch_deep", SleepProvenanceMath.roundHalfAway(ch.deepMin).toDouble())
            add("slp_ch_rem", SleepProvenanceMath.roundHalfAway(ch.remMin).toDouble())
            add("slp_ch_light", SleepProvenanceMath.roundHalfAway(ch.lightMin).toDouble())
            add("slp_ch_wake", SleepProvenanceMath.roundHalfAway(ch.wakeMin).toDouble())
        }
        return out
    }

    fun decode(day: String, valuesByKey: Map<String, Double>): Pair<SleepProvenance, ULong>? {
        val schema = valuesByKey["slp_schema"] ?: return null
        if (schema.toInt() != SleepProvenanceConstants.SCHEMA_VERSION) return null
        fun intVal(k: String): Int? = valuesByKey[k]?.let { SleepProvenanceMath.roundHalfAway(it) }
        fun longVal(k: String): Long? = valuesByKey[k]?.let { kotlin.math.round(it).toLong() }
        val originCode = intVal("slp_state") ?: 1
        val state = when (originCode) {
            2, 3 -> SleepProvenanceState.EDITED
            4 -> SleepProvenanceState.MANUAL
            else -> SleepProvenanceState.STORED
        }
        val sigHi = max(0L, longVal("slp_sig_hi") ?: 0L).toULong()
        val sigLo = max(0L, longVal("slp_sig_lo") ?: 0L).toULong()
        val sig = (sigHi shl 32) or (sigLo and 0xffff_ffffuL)

        val cov = intVal("slp_cov_exp_s")?.let { expS ->
            SleepStreamCoverage(
                expectedSeconds = expS,
                hrSeconds = intVal("slp_cov_hr_s") ?: 0,
                gravitySeconds = intVal("slp_cov_grav_s") ?: 0,
                rrSeconds = intVal("slp_cov_rr_s") ?: 0,
                skinTempSeconds = intVal("slp_cov_skin_s") ?: 0,
                bandSeconds = intVal("slp_cov_band_s") ?: 0,
            )
        }
        val reg = if (valuesByKey.containsKey("slp_sri_q") || valuesByKey.containsKey("slp_sri_days") ||
            valuesByKey.containsKey("slp_mid_min") || valuesByKey.containsKey("slp_mid_mean_min")
        ) {
            SleepRegularity(
                sri = valuesByKey["slp_sri_q"]?.let { it / 10.0 },
                matchedPairs = intVal("slp_sri_pairs") ?: 0,
                dayPairs = intVal("slp_sri_days") ?: 0,
                midsleepMin = intVal("slp_mid_min"),
                midsleepMeanMin = intVal("slp_mid_mean_min"),
                midsleepSdMin = valuesByKey["slp_mid_sd_min"],
            )
        } else null

        val ch = intVal("slp_ch_id")?.let { cid ->
            methodName(cid)?.let { name ->
                SleepAbComparison.Arm(
                    method = name,
                    tstMin = (intVal("slp_ch_tst") ?: 0).toDouble(),
                    deepMin = (intVal("slp_ch_deep") ?: 0).toDouble(),
                    remMin = (intVal("slp_ch_rem") ?: 0).toDouble(),
                    lightMin = (intVal("slp_ch_light") ?: 0).toDouble(),
                    wakeMin = (intVal("slp_ch_wake") ?: 0).toDouble(),
                )
            }
        }

        val prov = SleepProvenance(
            day = day,
            state = state,
            originCode = originCode,
            method = methodName(intVal("slp_method") ?: 0),
            engine = intVal("slp_engine"),
            startTs = longVal("slp_start_ts"),
            endTs = longVal("slp_end_ts"),
            fragments = intVal("slp_fragments") ?: 0,
            coverage = cov,
            flagsMask = intVal("slp_flags") ?: 0,
            excludedOffWrist = intVal("slp_excl_offwrist") ?: 0,
            excludedHrFlag = intVal("slp_excl_hrflag") ?: 0,
            excludedRrOvercount = intVal("slp_excl_rrover") ?: 0,
            excludedOnWrist = intVal("slp_excl_onwrist") ?: 0,
            excludedRrCount = intVal("slp_excl_rrcount"),
            excludedEpochUnion = intVal("slp_excl_union"),
            epochsScored = intVal("slp_ep_scored") ?: 0,
            epochsUnscored = intVal("slp_ep_unscored") ?: 0,
            epochsUnsure = intVal("slp_ep_unsure") ?: 0,
            confidenceBasis = intVal("slp_conf_basis") ?: 0,
            meanConfidenceQ = intVal("slp_conf_mean_q"),
            clock = SleepClockSource.fromCode(intVal("slp_clock") ?: 0),
            clockOffsetS = intVal("slp_clock_off_s") ?: 0,
            bandVeto = SleepBandVeto.fromCode(intVal("slp_band_veto") ?: 0),
            detectorStartTs = longVal("slp_det_start_ts"),
            detectorEndTs = longVal("slp_det_end_ts"),
            regularity = reg,
            challenger = ch,
        )
        return prov to sig
    }
}

object SleepProvenanceBuilder {
    data class SessionInput(
        val detectedStartTs: Long,
        val effectiveStartTs: Long,
        val endTs: Long,
        val stagesJson: String,
        val epochs: SleepEpochConfidence,
    )

    data class Context(
        val day: String,
        val originCode: Int = 1,
        val method: String? = SleepProvenanceConstants.ACTIVE_METHOD,
        val engine: Int = SleepProvenanceConstants.ACTIVE_ENGINE,
        val sessions: List<SessionInput>,
        val coverage: SleepStreamCoverage?,
        val hrOnly: Boolean = false,
        val legacyDetectionSparse: Boolean = false,
        val rrOvercountNight: Boolean = false,
        val auxExpired: Boolean = false,
        val holedTimeline: Boolean = false,
        val napAccepted: Boolean = false,
        val clock: SleepClockSource = SleepClockSource.STRAP_CLOCK_RAW,
        val clockOffsetS: Int = 0,
        val clockBad: Boolean = false,
        val bandVeto: SleepBandVeto = SleepBandVeto.OFF,
        val confidenceBasis: Int = 1,
        val detectorStartTs: Long? = null,
        val detectorEndTs: Long? = null,
        val regularity: SleepRegularity? = null,
        val challenger: SleepAbComparison.Arm? = null,
    )

    data class Built(
        val provenance: SleepProvenance,
        val signature: ULong,
        val points: Map<String, Double>,
        val sidecars: List<Pair<Long, String>>,
    )

    fun groupSignature(stagesJsons: List<String>): ULong =
        SleepProvenanceMath.fnv1a64(stagesJsons.joinToString("\n"))

    fun build(ctx: Context): Built {
        val ordered = ctx.sessions.sortedBy { it.detectedStartTs }
        val startTs = ordered.minOfOrNull { it.effectiveStartTs }
        val endTs = ordered.maxOfOrNull { it.endTs }
        val sig = groupSignature(ordered.map { it.stagesJson })

        var exOff = 0
        var exOn = 0
        var exHr = 0
        var exRr = 0
        var exRrCount = 0
        var exUnion = 0
        var epScored = 0
        var epUnscored = 0
        var epUnsure = 0
        var confSum = 0.0
        var confCnt = 0
        val sidecars = ArrayList<Pair<Long, String>>()
        val mCode = SleepProvenanceKeys.methodCode(ctx.method)

        for (s in ordered) {
            exOff += s.epochs.excludedOffWrist
            exOn += s.epochs.excludedOnWrist
            exHr += s.epochs.excludedHrFlag
            exRrCount += s.epochs.excludedRrCount
            exUnion += s.epochs.excludedUnion
            exRr += s.epochs.excludedRrOvercount
            epScored += s.epochs.scored
            epUnscored += s.epochs.unscored
            epUnsure += s.epochs.unsure
            for (i in s.epochs.kinds.indices) {
                val k = s.epochs.kinds[i]
                if (k == SleepEpochKind.SCORED || k == SleepEpochKind.UNSURE) {
                    val c = s.epochs.confidence[i]
                    if (c != null && c.isFinite()) {
                        confSum += c
                        confCnt += 1
                    }
                }
            }
            val sc = SleepEpochSidecar.encode(
                start = s.effectiveStartTs,
                end = s.endTs,
                method = mCode,
                engine = ctx.engine,
                stagesJson = s.stagesJson,
                epochs = s.epochs,
            )
            sidecars.add(s.detectedStartTs to sc)
        }

        val meanConfQ = if (ctx.confidenceBasis > 0 && confCnt > 0) {
            SleepProvenanceMath.roundHalfAway((confSum / confCnt) * 1000.0)
        } else null

        var flags = 0
        if (ctx.coverage?.isGravitySparse == true) flags = flags or SleepProvenanceFlags.GRAVITY_SPARSE
        if (ctx.hrOnly) flags = flags or SleepProvenanceFlags.HR_ONLY
        if (ctx.clockBad || ctx.clock == SleepClockSource.BAD_CLOCK || ctx.clock == SleepClockSource.MIXED || ctx.clock == SleepClockSource.UNVERIFIED) {
            flags = flags or SleepProvenanceFlags.CLOCK_BAD
        }
        if (epUnscored > 0) flags = flags or SleepProvenanceFlags.HAS_UNSCORED
        if (ctx.rrOvercountNight) flags = flags or SleepProvenanceFlags.RR_OVERCOUNT
        if (ctx.auxExpired) flags = flags or SleepProvenanceFlags.AUX_EXPIRED
        if (ctx.holedTimeline) flags = flags or SleepProvenanceFlags.HOLED_TIMELINE
        if (ctx.napAccepted) flags = flags or SleepProvenanceFlags.NAP_ACCEPTED
        if (ctx.legacyDetectionSparse) flags = flags or SleepProvenanceFlags.LEGACY_DETECTION_SPARSE

        val state = when (ctx.originCode) {
            2, 3 -> SleepProvenanceState.EDITED
            4 -> SleepProvenanceState.MANUAL
            else -> SleepProvenanceState.STORED
        }

        val prov = SleepProvenance(
            day = ctx.day,
            state = state,
            originCode = ctx.originCode,
            method = ctx.method,
            engine = ctx.engine,
            startTs = startTs,
            endTs = endTs,
            fragments = ordered.size,
            coverage = ctx.coverage,
            flagsMask = flags,
            excludedOffWrist = exOff,
            excludedHrFlag = exHr,
            excludedRrOvercount = exRr,
            excludedOnWrist = exOn,
            excludedRrCount = exRrCount,
            excludedEpochUnion = exUnion,
            epochsScored = epScored,
            epochsUnscored = epUnscored,
            epochsUnsure = epUnsure,
            confidenceBasis = ctx.confidenceBasis,
            meanConfidenceQ = meanConfQ,
            clock = ctx.clock,
            clockOffsetS = ctx.clockOffsetS,
            bandVeto = ctx.bandVeto,
            detectorStartTs = ctx.detectorStartTs,
            detectorEndTs = ctx.detectorEndTs,
            regularity = ctx.regularity,
            challenger = ctx.challenger,
        )
        val pts = SleepProvenanceKeys.encode(prov, sig)
        return Built(prov, sig, pts, sidecars)
    }
}
