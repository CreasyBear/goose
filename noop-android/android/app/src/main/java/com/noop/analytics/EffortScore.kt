package com.noop.analytics

import com.noop.data.HrSample
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Canonical single-source-of-truth Effort scorer (#2438 curve) with evidence-backed R18 validity
 * reporting/enforcement, observed-envelope coverage, and optional %HRR zone schemes.
 *
 * Clean-room Kotlin twin of `StrandAnalytics/StrainScorer+Provenance.swift` and the `#2438`
 * Effort curve in `StrainScorer.swift`.
 */
object EffortScore {

    /** v2: v1's curve unchanged, plus day readings below 50 %HRR outside workouts at [effortOutsideWorkoutSubFloorWeight]. */
    const val EFFORT_RECIPE_ID: String = "effort.curve2438.v2"
    const val MAX_SAMPLE_GAP_SECONDS: Long = 120L

    // FTO invariants (engineering guardrails, not legal advice), as in StrainScorer.swift: Karvonen %HRR with static
    // weights and a static soft-capped log only, never re-tuned from the score's own path or learned online
    // (US 10,182,726 claim 1); no workout-routine change generated from Strain and Recovery (US 11,602,279); no
    // menstrual-cycle input to Strain (US 12,220,112).

    // Frozen #2438 Effort curve constants (must match StrainScorer.swift verbatim).
    const val effortCurveA: Double = 5.4591
    const val effortCurveK: Double = 12.2245
    const val effortWeightBeta: Double = 0.5646
    const val effortWeightReference: Double = 55.0
    const val effortFloor: Double = 20.0
    const val effortFloorWidth: Double = 3.0
    const val effortCapExponent: Double = 8.0
    const val effortOutsideWorkoutFloor: Double = 50.0
    /** A day reading below [effortOutsideWorkoutFloor] outside every workout weighs this share (`effort.curve2438.v2`). */
    const val effortOutsideWorkoutSubFloorWeight: Double = 0.30
    const val effortStrengthLoadPerRPEMinute: Double = 0.11

    sealed class LowIntensity {
        data object Counted : LowIntensity()
        /** Each span is half-open `[start, end)` like Swift's `Range<Int>`: build it with `start until end`. */
        data class CountedIn(val spans: List<LongRange>) : LowIntensity()
    }

    enum class Validity(val raw: String) {
        REPORT("report"),
        ENFORCE("enforce"),
    }

    enum class ZoneScheme(val raw: String, val thresholds: DoubleArray) {
        HRR50("hrr50", doubleArrayOf(0.50, 0.60, 0.70, 0.80, 0.90)),
        HRR40("hrr40", doubleArrayOf(0.40, 0.60, 0.70, 0.80, 0.90));

        fun bucket(bpm: Double, restingHR: Double, hrReserve: Double): Int {
            for (i in thresholds.lastIndex downTo 0) {
                if (bpm >= restingHR + thresholds[i] * hrReserve) return i + 1
            }
            return 0
        }
    }

    enum class Refusal(val raw: String) {
        NO_HEART_RATE("noHeartRate"),
        TOO_FEW_READINGS("tooFewReadings"),
        /** No setting, and no birth date to work one out from. */
        NO_MAXIMUM_HEART_RATE("noMaximumHeartRate"),
        NO_RESTING_HEART_RATE("noRestingHeartRate"),
        INVALID_RESERVE("invalidReserve"),
        NO_CREDITED_TIME("noCreditedTime"),
    }

    data class HrValidityEvidence(
        val hrQualityFlags: Int? = null,
        val opticalBaselineA: Int? = null,
        val opticalBaselineB: Int? = null,
        val sleepStateRawByte: Int? = null,
        val corruptOrAmbiguous: Boolean = false,
    ) {
        val isAllAbsent: Boolean
            get() = hrQualityFlags == null && opticalBaselineA == null && opticalBaselineB == null &&
                sleepStateRawByte == null && !corruptOrAmbiguous
    }

    data class SampleValidityEval(
        val knownReject: Boolean,
        val isUnknown: Boolean,
        val isUngated: Boolean,
        val nonPositive: Boolean,
        val outOfRange: Boolean,
        val qualityClear: Boolean,
        val opticalOff: Boolean,
        val unknownWristCode: Boolean,
        val corruptEvidence: Boolean,
    )

    data class EffortResult(
        val recipeId: String,
        val value: Double?,
        val refusal: Refusal?,
        val load: Double?,
        val hrMax: Double,
        val hrMaxSource: String,
        val restingHR: Double,
        val restingHRSource: String,
        val samplesTotal: Int,
        val samplesDistinct: Int,
        val samplesUsed: Int,
        val rejectedKnown: Int,
        val excludedUnknown: Int,
        val ungatedSamples: Int,
        val rejected: Map<String, Int>,
        val uncountedLowIntensity: Int,
        val creditedSeconds: Long,
        val coveredSeconds: Long,
        val windowSeconds: Long,
        val creditedMinutes: Double,
        val coveredMinutes: Double,
        val gapCount: Int,
        val uncreditedGapSeconds: Long,
        val uncreditedGapMinutes: Double,
        val coverage: Double?,
        val lowCoverage: Boolean,
        val zoneScheme: String,
        val zoneSeconds: List<Long>?,
        val zoneMinutes: List<Double>?,
    )

    /** Weight of one minute at intensity `pctHRR` (% HRR), faded out below 20 % HRR. */
    fun effortWeight(pctHRR: Double): Double {
        val z = max(-50.0, min(50.0, (pctHRR - effortFloor) / effortFloorWidth))
        return exp(effortWeightBeta * (pctHRR - effortWeightReference) / 10.0) / (1.0 + exp(-z))
    }

    /** Load mapped onto WHOOP's 0–21 axis, softly capped below 21. */
    fun effortScore21(load: Double): Double {
        val b = effortCurveA * ln1p(max(0.0, load) / effortCurveK)
        if (!(b > 0.0)) return 0.0
        val p = effortCapExponent
        val m = max(b, 21.0)
        val raw = 21.0 * b / (m * ((b / m).pow(p) + (21.0 / m).pow(p)).pow(1.0 / p))
        return min(raw, Math.nextDown(21.0))
    }

    /** Load mapped onto NOOP's 0–100 Effort axis, two decimals, never 100. */
    fun effortValue(load: Double): Double {
        val value = effortScore21(load) / StrainScorer.whoopMaxStrain * StrainScorer.maxStrain
        val rounded = floor(value * 100.0 + 0.5) / 100.0
        return min(rounded, StrainScorer.maxStrain - 0.01)
    }

    fun strengthLoad(rpe: Double, minutes: Double): Double {
        if (!rpe.isFinite() || !minutes.isFinite() || rpe <= 0.0 || minutes <= 0.0) return 0.0
        return effortStrengthLoadPerRPEMinute * min(rpe, 10.0) * minutes
    }

    /** Twin of Swift `StrengthModality.classify(sport:) == .strengthLifting`: the only sport a rated session adds load for. */
    fun isStrengthLifting(sport: String): Boolean {
        val key = sport.lowercase().filter { it.isLetterOrDigit() }
        if (listOf("isometric", "plank", "wall", "yoga", "pilates", "mobility", "stretch", "sail").any { it in key }) return false
        return listOf("strength", "weightlift", "powerlift", "bodybuild", "lifting", "kraft").any { it in key }
    }

    /**
     * A lifting session's Effort (0–100) with its explicit RPE's strength load added before the curve, or null when
     * the sport is not lifting or the wearer gave no RPE in 1..10 (never imputed). [cardioEffort] is its heart-rate Effort.
     */
    fun effortWithStrength(cardioEffort: Double, sport: String, rpe: Int?, minutes: Double): Double? {
        if (rpe == null || rpe !in 1..10 || !isStrengthLifting(sport)) return null
        val load = strengthLoad(rpe.toDouble(), minutes)
        return if (load > 0.0) effortValue(effortLoadForValue(cardioEffort) + load) else null
    }

    fun effortLoadForValue(value: Double): Double {
        val s = max(0.0, min(value, StrainScorer.maxStrain - 0.01)) / StrainScorer.maxStrain * StrainScorer.whoopMaxStrain
        if (!(s > 0.0)) return 0.0
        val p = effortCapExponent
        val b = s * 21.0 / (21.0.pow(p) - s.pow(p)).pow(1.0 / p)
        return effortCurveK * expm1(b / effortCurveA)
    }

    /** Bucket index (0..5) using unrounded `edge(p) = restingHR + p * hrReserve`, inclusive lower / exclusive upper. */
    fun zoneBucket(bpm: Double, restingHR: Double, hrReserve: Double, scheme: ZoneScheme = ZoneScheme.HRR50): Int =
        scheme.bucket(bpm, restingHR, hrReserve)

    internal fun evaluateSampleValidity(
        bpm: Int,
        evidence: HrValidityEvidence?,
        hasConflict: Boolean,
    ): SampleValidityEval {
        val nonPositive = bpm <= 0
        val outOfRange = !nonPositive && (bpm < 30 || bpm > 250)
        var knownReject = nonPositive || outOfRange
        var isUnknown = hasConflict
        var qualityClear = false
        var opticalOff = false
        var unknownWristCode = false
        var corruptEvidence = false
        val isUngated = evidence?.corruptOrAmbiguous != true &&
            (evidence?.hrQualityFlags == null || evidence.opticalBaselineA == null ||
                evidence.opticalBaselineB == null || evidence.sleepStateRawByte == null)

        if (evidence != null && !evidence.isAllAbsent) {
            if (evidence.hrQualityFlags != null && (evidence.hrQualityFlags and 0x80) == 0) {
                qualityClear = true
                knownReject = true
            }
            if (evidence.opticalBaselineA != null && evidence.opticalBaselineB != null &&
                evidence.opticalBaselineA == 0 && evidence.opticalBaselineB == 0
            ) {
                opticalOff = true
                knownReject = true
            }
            if (evidence.sleepStateRawByte != null && (evidence.sleepStateRawByte and 0x03) != 0) {
                unknownWristCode = true
                isUnknown = true
            }
            if (evidence.corruptOrAmbiguous) {
                corruptEvidence = true
                isUnknown = true
            }
        }
        return SampleValidityEval(
            knownReject = knownReject,
            isUnknown = isUnknown,
            isUngated = isUngated,
            nonPositive = nonPositive,
            outOfRange = outOfRange,
            qualityClear = qualityClear,
            opticalOff = opticalOff,
            unknownWristCode = unknownWristCode,
            corruptEvidence = corruptEvidence,
        )
    }

    private data class Candidate(val ts: Long, val bpm: Int, val passes: Boolean)

    /**
     * Canonical single-pass Effort scorer.
     *
     * @param windowStart inclusive lower bound (UTC epoch seconds), or null for unbounded.
     * @param windowEnd exclusive upper bound (UTC epoch seconds), or null for unbounded.
     */
    fun score(
        hr: List<HrSample>,
        windowStart: Long? = null,
        windowEnd: Long? = null,
        maxHR: Double? = null,
        maxHRSource: String = "missing",
        restingHR: Double? = null,
        restingHRSource: String = "missing",
        lowIntensity: LowIntensity = LowIntensity.CountedIn(emptyList()),
        strengthLoad: Double = 0.0,
        validity: Validity = Validity.REPORT,
        zoneScheme: ZoneScheme = ZoneScheme.HRR50,
        validityEvidence: Map<Long, HrValidityEvidence>? = null,
    ): EffortResult {
        val effMax = maxHR ?: 0.0
        val effResting = restingHR ?: 0.0
        val resolvedMaxSource = if (maxHR != null) maxHRSource else "missing"
        val validReserve = effMax.isFinite() && effResting.isFinite() && effMax > 0.0 && effResting > 0.0 && effMax > effResting
        val safeMax = if (effMax.isFinite()) effMax else 0.0
        val safeResting = if (effResting.isFinite()) effResting else 0.0

        val hasWindow = windowStart != null && windowEnd != null
        val windowSeconds = if (hasWindow) max(0L, windowEnd!! - windowStart!!) else 0L
        val clipped = if (hasWindow) {
            hr.filter { it.ts >= windowStart!! && it.ts < windowEnd!! }
        } else {
            hr
        }

        val sorted = clipped.sortedWith(compareBy<HrSample> { it.ts }.thenBy { it.bpm })
        val candidates = ArrayList<Candidate>(sorted.size)

        var nonPositiveCount = 0
        var outOfRangeCount = 0
        var duplicateTsCount = 0
        var qualityClearCount = 0
        var opticalOffCount = 0
        var unknownWristCodeCount = 0
        var corruptEvidenceCount = 0
        var rejectedKnown = 0
        var excludedUnknown = 0
        var ungatedSamples = 0

        var idx = 0
        while (idx < sorted.size) {
            val ts = sorted[idx].ts
            val firstBpm = sorted[idx].bpm
            var end = idx + 1
            var conflict = false
            while (end < sorted.size && sorted[end].ts == ts) {
                if (sorted[end].bpm != firstBpm) conflict = true
                end++
            }
            val groupSize = end - idx
            if (groupSize > 1) duplicateTsCount += (groupSize - 1)

            val v = evaluateSampleValidity(firstBpm, validityEvidence?.get(ts), conflict)
            if (v.nonPositive) nonPositiveCount++
            if (v.outOfRange) outOfRangeCount++
            if (v.qualityClear) qualityClearCount++
            if (v.opticalOff) opticalOffCount++
            if (v.unknownWristCode) unknownWristCodeCount++
            if (v.corruptEvidence) corruptEvidenceCount++
            if (v.isUngated) ungatedSamples++
            if (v.knownReject) {
                rejectedKnown++
            } else if (v.isUnknown) {
                excludedUnknown++
            }
            val passes = if (validity == Validity.REPORT) true else (!v.knownReject && !v.isUnknown)
            candidates.add(Candidate(ts, firstBpm, passes))
            idx = end
        }

        val rejectedMap = linkedMapOf(
            "corruptEvidence" to corruptEvidenceCount,
            "duplicateTs" to duplicateTsCount,
            "nonPositive" to nonPositiveCount,
            "opticalOff" to opticalOffCount,
            "outOfRange" to outOfRangeCount,
            "qualityClear" to qualityClearCount,
            "unknownWristCode" to unknownWristCodeCount,
        )

        val m = candidates.size
        val perSampleCreditedSec = LongArray(m)
        var gapCount = 0
        var uncreditedGapSeconds = 0L
        var coveredSeconds = 0L

        if (m >= 1) {
            if (m >= 2) {
                for (i in 0 until m - 1) {
                    val delta = candidates[i + 1].ts - candidates[i].ts
                    if (candidates[i].passes && candidates[i + 1].passes && delta > 0L && delta <= MAX_SAMPLE_GAP_SECONDS) {
                        perSampleCreditedSec[i] = delta
                    } else {
                        perSampleCreditedSec[i] = 0L
                        if (delta > MAX_SAMPLE_GAP_SECONDS) {
                            gapCount++
                            uncreditedGapSeconds += delta
                        }
                    }
                }
            }
            var nominalTail = 1L
            if (m >= 2 && candidates[m - 2].passes) {
                val prevGap = candidates[m - 1].ts - candidates[m - 2].ts
                if (prevGap > 0L && prevGap <= MAX_SAMPLE_GAP_SECONDS) {
                    nominalTail = prevGap
                }
            }
            val rawEnd = candidates[m - 1].ts + nominalTail
            val clippedEnd = if (hasWindow) min(windowEnd!!, rawEnd) else rawEnd
            val tailCredited = max(0L, clippedEnd - candidates[m - 1].ts)
            if (candidates[m - 1].passes) {
                perSampleCreditedSec[m - 1] = tailCredited
            }
            coveredSeconds = max(0L, clippedEnd - candidates[0].ts)
        }

        var creditedSeconds = 0L
        for (sec in perSampleCreditedSec) creditedSeconds += sec
        val coverage = if (coveredSeconds > 0L) creditedSeconds.toDouble() / coveredSeconds.toDouble() else null
        val lowCoverage = coveredSeconds > 0L && (2L * creditedSeconds < coveredSeconds)

        var samplesUsed = 0
        var firstValidTs: Long? = null
        var lastValidTs: Long? = null
        for (c in candidates) {
            if (c.passes) {
                samplesUsed++
                if (firstValidTs == null) firstValidTs = c.ts
                lastValidTs = c.ts
            }
        }
        val validSpan = if (firstValidTs != null && lastValidTs != null) lastValidTs - firstValidTs else 0L
        val enoughData = samplesUsed >= StrainScorer.minReadings ||
            (samplesUsed >= StrainScorer.minSparseReadings && validSpan >= StrainScorer.minSpanSeconds.toLong())

        if (!validReserve) {
            return EffortResult(
                recipeId = EFFORT_RECIPE_ID,
                value = null,
                // A day without a reading says that first, as the core does.
                refusal = when {
                    m == 0 && (effMax == 0.0 || effResting == 0.0) -> Refusal.NO_HEART_RATE
                    effMax == 0.0 -> Refusal.NO_MAXIMUM_HEART_RATE
                    effResting == 0.0 -> Refusal.NO_RESTING_HEART_RATE
                    else -> Refusal.INVALID_RESERVE
                },
                load = null,
                hrMax = safeMax,
                hrMaxSource = resolvedMaxSource,
                restingHR = safeResting,
                restingHRSource = restingHRSource,
                samplesTotal = clipped.size,
                samplesDistinct = m,
                samplesUsed = samplesUsed,
                rejectedKnown = rejectedKnown,
                excludedUnknown = excludedUnknown,
                ungatedSamples = ungatedSamples,
                rejected = rejectedMap,
                uncountedLowIntensity = 0,
                creditedSeconds = creditedSeconds,
                coveredSeconds = coveredSeconds,
                windowSeconds = windowSeconds,
                creditedMinutes = creditedSeconds.toDouble() / 60.0,
                coveredMinutes = coveredSeconds.toDouble() / 60.0,
                gapCount = gapCount,
                uncreditedGapSeconds = uncreditedGapSeconds,
                uncreditedGapMinutes = uncreditedGapSeconds.toDouble() / 60.0,
                coverage = coverage,
                lowCoverage = lowCoverage,
                zoneScheme = zoneScheme.raw,
                zoneSeconds = null,
                zoneMinutes = null,
            )
        }

        val hrReserve = effMax - effResting
        val zoneSec = LongArray(6)
        for (i in 0 until m) {
            if (candidates[i].passes) {
                val sec = perSampleCreditedSec[i]
                if (sec > 0L) {
                    val bucket = zoneBucket(candidates[i].bpm.toDouble(), effResting, hrReserve, zoneScheme)
                    zoneSec[bucket] += sec
                }
            }
        }
        val zoneSecList = zoneSec.toList()
        val zoneMinList = zoneSecList.map { it.toDouble() / 60.0 }

        val refusal = when {
            m == 0 -> Refusal.NO_HEART_RATE
            !enoughData -> Refusal.TOO_FEW_READINGS
            creditedSeconds <= 0L -> Refusal.NO_CREDITED_TIME
            else -> null
        }

        if (refusal != null) {
            return EffortResult(
                recipeId = EFFORT_RECIPE_ID,
                value = null,
                refusal = refusal,
                load = null,
                hrMax = safeMax,
                hrMaxSource = resolvedMaxSource,
                restingHR = safeResting,
                restingHRSource = restingHRSource,
                samplesTotal = clipped.size,
                samplesDistinct = m,
                samplesUsed = samplesUsed,
                rejectedKnown = rejectedKnown,
                excludedUnknown = excludedUnknown,
                ungatedSamples = ungatedSamples,
                rejected = rejectedMap,
                uncountedLowIntensity = 0,
                creditedSeconds = creditedSeconds,
                coveredSeconds = coveredSeconds,
                windowSeconds = windowSeconds,
                creditedMinutes = creditedSeconds.toDouble() / 60.0,
                coveredMinutes = coveredSeconds.toDouble() / 60.0,
                gapCount = gapCount,
                uncreditedGapSeconds = uncreditedGapSeconds,
                uncreditedGapMinutes = uncreditedGapSeconds.toDouble() / 60.0,
                coverage = coverage,
                lowCoverage = lowCoverage,
                zoneScheme = zoneScheme.raw,
                zoneSeconds = zoneSecList,
                zoneMinutes = zoneMinList,
            )
        }

        val activeSpans = when (lowIntensity) {
            is LowIntensity.Counted -> null
            is LowIntensity.CountedIn -> lowIntensity.spans
        }

        var load = 0.0
        // Readings below the floor outside every workout: since v2 they count at the sub-floor weight, not 0.
        var uncountedLowIntensity = 0
        for (i in 0 until m) {
            if (!candidates[i].passes) continue
            val x = StrainScorer.pctHRR(candidates[i].bpm.toDouble(), effResting, hrReserve)
            var weight = effortWeight(x)
            if (x < effortOutsideWorkoutFloor && activeSpans != null) {
                val ts = candidates[i].ts
                if (activeSpans.none { ts in it }) {
                    uncountedLowIntensity++
                    weight *= effortOutsideWorkoutSubFloorWeight
                }
            }
            val durMin = perSampleCreditedSec[i].toDouble() / 60.0
            if (durMin > 0.0) {
                load += weight * durMin
            }
        }
        val safeStrength = if (strengthLoad.isFinite()) max(0.0, strengthLoad) else 0.0
        val totalLoad = load + safeStrength
        val value = effortValue(totalLoad)

        return EffortResult(
            recipeId = EFFORT_RECIPE_ID,
            value = value,
            refusal = null,
            load = totalLoad,
            hrMax = safeMax,
            hrMaxSource = resolvedMaxSource,
            restingHR = safeResting,
            restingHRSource = restingHRSource,
            samplesTotal = clipped.size,
            samplesDistinct = m,
            samplesUsed = samplesUsed,
            rejectedKnown = rejectedKnown,
            excludedUnknown = excludedUnknown,
            ungatedSamples = ungatedSamples,
            rejected = rejectedMap,
            uncountedLowIntensity = uncountedLowIntensity,
            creditedSeconds = creditedSeconds,
            coveredSeconds = coveredSeconds,
            windowSeconds = windowSeconds,
            creditedMinutes = creditedSeconds.toDouble() / 60.0,
            coveredMinutes = coveredSeconds.toDouble() / 60.0,
            gapCount = gapCount,
            uncreditedGapSeconds = uncreditedGapSeconds,
            uncreditedGapMinutes = uncreditedGapSeconds.toDouble() / 60.0,
            coverage = coverage,
            lowCoverage = lowCoverage,
            zoneScheme = zoneScheme.raw,
            zoneSeconds = zoneSecList,
            zoneMinutes = zoneMinList,
        )
    }
}
