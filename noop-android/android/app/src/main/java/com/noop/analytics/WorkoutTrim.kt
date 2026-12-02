package com.noop.analytics

import com.noop.data.HrSample
import kotlin.math.min

/**
 * Pure analytics-only workout onset/end trim (W5.5).
 *
 * Fail-closed Kotlin twin of `StrandAnalytics/WorkoutTrim.swift`. Never mutates persisted
 * workout rows or the HRR cessation anchor.
 */
object WorkoutTrim {

    data class Result(
        val start: Long,
        val end: Long,
        val trimmed: Boolean,
    )

    const val ELEVATED_ABOVE_RESTING_BPM: Double = 30.0
    const val MAX_GAP_SECONDS: Long = 10L
    const val MIN_QUALIFIED_RUN_SECONDS: Long = 30L

    private data class Obs(val ts: Long, val bpm: Int, val valid: Boolean)

    fun trim(
        hr: List<HrSample>,
        windowStart: Long,
        windowEnd: Long,
        restingHR: Double,
        validityEvidence: Map<Long, EffortScore.HrValidityEvidence>? = null,
    ): Result {
        val untrimmed = Result(start = windowStart, end = windowEnd, trimmed = false)
        if (windowStart >= windowEnd || !restingHR.isFinite() || restingHR <= 0.0) {
            return untrimmed
        }

        val threshold = restingHR + ELEVATED_ABOVE_RESTING_BPM
        val inWindow = hr
            .filter { it.ts >= windowStart && it.ts < windowEnd }
            .sortedWith(compareBy<HrSample> { it.ts }.thenBy { it.bpm })
        if (inWindow.isEmpty()) return untrimmed

        val obs = ArrayList<Obs>(inWindow.size)
        var i = 0
        while (i < inWindow.size) {
            val ts = inWindow[i].ts
            val bpm = inWindow[i].bpm
            var j = i + 1
            var conflict = false
            while (j < inWindow.size && inWindow[j].ts == ts) {
                if (inWindow[j].bpm != bpm) conflict = true
                j++
            }
            val v = EffortScore.evaluateSampleValidity(bpm, validityEvidence?.get(ts), conflict)
            obs.add(Obs(ts, bpm, !v.knownReject && !v.isUnknown))
            i = j
        }

        var firstQualifiedStartIdx: Int? = null
        var lastQualifiedEndIdx: Int? = null
        var runStartIdx: Int? = null
        var runEndIdx: Int? = null

        fun closeRun() {
            val s = runStartIdx
            val e = runEndIdx
            if (s != null && e != null) {
                if (obs[e].ts - obs[s].ts >= MIN_QUALIFIED_RUN_SECONDS) {
                    if (firstQualifiedStartIdx == null) firstQualifiedStartIdx = s
                    lastQualifiedEndIdx = e
                }
            }
            runStartIdx = null
            runEndIdx = null
        }

        for (k in obs.indices) {
            val o = obs[k]
            val elevated = o.valid && o.bpm.toDouble() >= threshold
            if (!elevated) {
                closeRun()
                continue
            }
            val prevIdx = runEndIdx
            if (prevIdx != null) {
                if (o.ts - obs[prevIdx].ts <= MAX_GAP_SECONDS) {
                    runEndIdx = k
                } else {
                    closeRun()
                    runStartIdx = k
                    runEndIdx = k
                }
            } else {
                runStartIdx = k
                runEndIdx = k
            }
        }
        closeRun()

        val startIdx = firstQualifiedStartIdx ?: return untrimmed
        val endIdx = lastQualifiedEndIdx ?: return untrimmed

        val candStart = obs[startIdx].ts
        val candEnd = min(windowEnd, obs[endIdx].ts + 1L)
        if (candStart < windowStart || candEnd > windowEnd || candStart >= candEnd) return untrimmed
        if (candStart == windowStart && candEnd == windowEnd) return untrimmed

        if (candStart > windowStart) {
            if (startIdx <= 0) return untrimmed
            val prev = obs[startIdx - 1]
            if (!prev.valid || prev.bpm.toDouble() >= threshold || candStart - prev.ts > MAX_GAP_SECONDS) {
                return untrimmed
            }
            if (obs[0].ts - windowStart > MAX_GAP_SECONDS) return untrimmed
            for (k in 0 until startIdx) {
                if (!obs[k].valid) return untrimmed
                if (obs[k + 1].ts - obs[k].ts > MAX_GAP_SECONDS) return untrimmed
            }
        }

        if (candEnd < windowEnd) {
            if (endIdx + 1 >= obs.size) return untrimmed
            val next = obs[endIdx + 1]
            if (!next.valid || next.bpm.toDouble() >= threshold || next.ts - obs[endIdx].ts > MAX_GAP_SECONDS) {
                return untrimmed
            }
            if (windowEnd - obs[obs.lastIndex].ts > MAX_GAP_SECONDS) return untrimmed
            for (k in (endIdx + 1) until obs.size) {
                if (!obs[k].valid) return untrimmed
                if (obs[k].ts - obs[k - 1].ts > MAX_GAP_SECONDS) return untrimmed
            }
        }

        return Result(start = candStart, end = candEnd, trimmed = true)
    }
}
