package com.noop.analytics

import com.noop.data.HrSample
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Heart-rate recovery after a sufficiently intense workout (#516). Kotlin twin of
 * `StrandAnalytics/HeartRateRecovery.swift`.
 *
 * Missing post-workout coverage stays null: the engine never interpolates across a disconnect or turns
 * a missing reading into zero.
 */
object HeartRateRecovery {
    data class Result(
        val endHr: Int,
        val after1Minute: Int?,
        val after2Minutes: Int?,
        val after5Minutes: Int?,
    ) {
        val hasMeasurement: Boolean
            get() = after1Minute != null || after2Minutes != null || after5Minutes != null
    }

    const val eligibilityFractionOfMaxHr = 0.70
    const val minimumHighIntensitySeconds = 120L
    const val eligibilityLookbackSeconds = 300L
    const val cessationWindowSeconds = 30L
    const val measurementToleranceSeconds = 15L
    const val minimumSamplesPerReading = 3
    const val maximumContinuousGapSeconds = 10L

    fun calculate(samples: List<HrSample>, workoutStart: Long, workoutEnd: Long, maxHr: Double): Result? {
        if (workoutStart <= 0L || workoutEnd <= workoutStart || maxHr <= 0.0) return null
        val lowerBound = maxOf(workoutStart, workoutEnd - eligibilityLookbackSeconds)
        val upperBound = workoutEnd + 5 * 60 + measurementToleranceSeconds
        val sorted = samples
            .filter { it.ts in lowerBound..upperBound && it.bpm in 30..250 }
            .sortedWith(compareBy<HrSample> { it.ts }.thenBy { it.bpm })
        if (sorted.size < minimumSamplesPerReading) return null

        val beforeEnd = sorted.filter { it.ts <= workoutEnd }
        val threshold = maxHr * eligibilityFractionOfMaxHr
        if (sustainedSeconds(threshold, beforeEnd) < minimumHighIntensitySeconds) return null

        val cessation = beforeEnd
            .filter { it.ts >= workoutEnd - cessationWindowSeconds }
            .map { it.bpm }
        if (cessation.size < minimumSamplesPerReading) return null
        val endHr = cessation.maxOrNull() ?: return null

        fun recovery(minutes: Int): Int? {
            val target = workoutEnd + minutes * 60L
            val values = sorted.filter { abs(it.ts - target) <= measurementToleranceSeconds }.map { it.bpm }
            if (values.size < minimumSamplesPerReading) return null
            val sortedVals = values.sorted()
            val mid = sortedVals.size / 2
            val med = if (sortedVals.size % 2 == 0) {
                ((sortedVals[mid - 1].toDouble() + sortedVals[mid].toDouble()) / 2.0).roundToInt()
            } else {
                sortedVals[mid]
            }
            return endHr - med
        }

        return Result(
            endHr = endHr,
            after1Minute = recovery(1),
            after2Minutes = recovery(2),
            after5Minutes = recovery(5),
        ).takeIf { it.hasMeasurement }
    }

    private fun sustainedSeconds(threshold: Double, samples: List<HrSample>): Long {
        if (samples.size < 2) return 0L
        var currentSeconds = 0L
        var longestSeconds = 0L
        for (i in 0 until samples.lastIndex) {
            val gap = samples[i + 1].ts - samples[i].ts
            if (gap <= 0L) continue
            if (gap > maximumContinuousGapSeconds) {
                currentSeconds = 0L
                continue
            }
            if (samples[i].bpm.toDouble() < threshold) {
                currentSeconds = 0L
                continue
            }
            currentSeconds += gap
            longestSeconds = maxOf(longestSeconds, currentSeconds)
        }
        return longestSeconds
    }

    // ---- Strict Post-Workout HRR-60s (W5.5) ----

    sealed interface Strict60Outcome

    enum class Strict60Refusal(val raw: String) : Strict60Outcome {
        NON_AUTHORITATIVE_CESSATION("nonAuthoritativeCessation"),
        UNVERIFIED_CONTACT("unverifiedContact"),
        INVALID_INPUTS("invalidInputs"),
        RESUMED_ACTIVITY("resumedActivity"),
        INSUFFICIENT_EFFORT("insufficientEffort"),
        NO_HELD_PEAK("noHeldPeak"),
        DISCONTINUOUS_TRACE("discontinuousTrace"),
        INSUFFICIENT_MEDIAN_SUPPORT("insufficientMedianSupport"),
    }

    data class Strict60Result(
        val endHr: Double,
        val post60MedianHr: Double,
        val hrr60Bpm: Double,
        val supportCount: Int,
    ) : Strict60Outcome

    const val strict60TargetSeconds = 60L
    const val strict60ToleranceSeconds = 5L
    const val strict60ChainMaxEndpointSeconds = 70L

    private data class StrictObs(val ts: Long, val bpm: Int, val valid: Boolean)

    /**
     * Strict post-workout HRR-60s. Kotlin twin of `HeartRateRecovery.calculateStrict60`.
     */
    fun calculateStrict60(
        samples: List<HrSample>,
        workoutStart: Long,
        cessationTs: Long,
        maxHr: Double,
        isAuthoritativeCessation: Boolean = false,
        resumedAtTs: Long? = null,
        hasContinuousContact: Boolean = false,
        validityEvidence: Map<Long, EffortScore.HrValidityEvidence>? = null,
    ): Strict60Result? = assessStrict60(samples, workoutStart, cessationTs, maxHr,
        isAuthoritativeCessation, resumedAtTs, hasContinuousContact, validityEvidence) as? Strict60Result

    fun assessStrict60(
        samples: List<HrSample>, workoutStart: Long, cessationTs: Long, maxHr: Double,
        isAuthoritativeCessation: Boolean, resumedAtTs: Long? = null, hasContinuousContact: Boolean,
        validityEvidence: Map<Long, EffortScore.HrValidityEvidence>? = null,
    ): Strict60Outcome {
        if (!isAuthoritativeCessation) return Strict60Refusal.NON_AUTHORITATIVE_CESSATION
        if (!hasContinuousContact) return Strict60Refusal.UNVERIFIED_CONTACT
        if (workoutStart <= 0L || cessationTs <= workoutStart ||
            cessationTs > Long.MAX_VALUE - strict60ChainMaxEndpointSeconds || !maxHr.isFinite() || maxHr <= 0.0
        ) return Strict60Refusal.INVALID_INPUTS

        val windowEnd = cessationTs + strict60TargetSeconds + strict60ToleranceSeconds
        if (resumedAtTs != null && resumedAtTs in cessationTs..windowEnd) {
            return Strict60Refusal.RESUMED_ACTIVITY
        }

        val lowerBound = maxOf(workoutStart, cessationTs - eligibilityLookbackSeconds)
        val upperBound = cessationTs + strict60ChainMaxEndpointSeconds
        val inRange = samples
            .filter { it.ts in lowerBound..upperBound }
            .sortedWith(compareBy<HrSample> { it.ts }.thenBy { it.bpm })
        if (inRange.isEmpty()) return Strict60Refusal.INSUFFICIENT_EFFORT
        val deviceId = inRange.first().deviceId
        if (inRange.any { it.deviceId != deviceId }) return Strict60Refusal.DISCONTINUOUS_TRACE

        val obs = ArrayList<StrictObs>(inRange.size)
        var i = 0
        while (i < inRange.size) {
            val ts = inRange[i].ts
            val bpm = inRange[i].bpm
            var j = i + 1
            var conflict = false
            while (j < inRange.size && inRange[j].ts == ts) {
                if (inRange[j].bpm != bpm) conflict = true
                j++
            }
            val v = EffortScore.evaluateSampleValidity(bpm, validityEvidence?.get(ts), conflict)
            obs.add(StrictObs(ts, bpm, !v.knownReject && !v.isUnknown))
            i = j
        }

        // 1. Pre-end effort: contiguous >= 120 s run of valid >= 0.70 * maxHr in [lowerBound, T),
        //    adjacent gaps <= 10 s, ending >= T - 10.
        val threshold = maxHr * eligibilityFractionOfMaxHr
        var qualifiedPreEnd = false
        var runStartTs: Long? = null
        var runLastTs: Long? = null
        for (o in obs) {
            if (o.ts < lowerBound || o.ts >= cessationTs) continue
            if (!o.valid || o.bpm.toDouble() < threshold) {
                runStartTs = null
                runLastTs = null
                continue
            }
            val prev = runLastTs
            val start = runStartTs
            if (prev != null && start != null && o.ts - prev <= maximumContinuousGapSeconds) {
                runLastTs = o.ts
                if (o.ts - start >= minimumHighIntensitySeconds && o.ts >= cessationTs - maximumContinuousGapSeconds) {
                    qualifiedPreEnd = true
                }
            } else {
                runStartTs = o.ts
                runLastTs = o.ts
            }
        }
        if (!qualifiedPreEnd) return Strict60Refusal.INSUFFICIENT_EFFORT

        // 2. Spike-suppressed endHR inside [max(workoutStart, T - 30), T).
        val cessationLower = maxOf(workoutStart, cessationTs - cessationWindowSeconds)
        val cessationRaw = samples.filter { it.ts >= cessationLower && it.ts < cessationTs }
        val endHr = StrainScorer.sustainedPeakDetail(
            cessationRaw,
            validityEvidence = validityEvidence,
        )?.bpm ?: return Strict60Refusal.NO_HELD_PEAK

        // 3. Continuous accepted chain from anchor in [T - 10, T) through >= T + 65 (up to T + 70).
        val anchorMin = cessationTs - maximumContinuousGapSeconds
        val anchorIdx = obs.indexOfFirst { it.ts >= anchorMin && it.ts < cessationTs && it.valid }
        if (anchorIdx < 0) return Strict60Refusal.DISCONTINUOUS_TRACE
        var prevTs = obs[anchorIdx].ts
        var reachedEnd = false
        var cursor = anchorIdx + 1
        while (cursor < obs.size) {
            val cur = obs[cursor]
            if (!cur.valid || cur.ts - prevTs > maximumContinuousGapSeconds) return Strict60Refusal.DISCONTINUOUS_TRACE
            prevTs = cur.ts
            if (cur.ts >= windowEnd) {
                reachedEnd = true
                break
            }
            cursor++
        }
        if (!reachedEnd) return Strict60Refusal.DISCONTINUOUS_TRACE

        // 4. Closed measurement window [T + 55, T + 65]: >= 3 distinct accepted seconds straddling T + 60.
        val target = cessationTs + strict60TargetSeconds
        val winLo = target - strict60ToleranceSeconds
        val winHi = target + strict60ToleranceSeconds
        val windowObs = obs.filter { it.valid && it.ts in winLo..winHi }
        if (windowObs.size < minimumSamplesPerReading ||
            windowObs.none { it.ts <= target } ||
            windowObs.none { it.ts >= target }
        ) {
            return Strict60Refusal.INSUFFICIENT_MEDIAN_SUPPORT
        }

        val bpms = windowObs.map { it.bpm }.sorted()
        val mid = bpms.size / 2
        val postMedian = if (bpms.size % 2 == 0) {
            (bpms[mid - 1] + bpms[mid]) / 2.0
        } else {
            bpms[mid].toDouble()
        }

        return Strict60Result(
            endHr = endHr,
            post60MedianHr = postMedian,
            hrr60Bpm = endHr - postMedian,
            supportCount = windowObs.size,
        )
    }
}
