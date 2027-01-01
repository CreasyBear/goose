package com.noop.biohack.pk

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

data class PeltSegment(
    val start: Int,
    val end: Int,
    val mean: Double,
    val stdDev: Double,
) {
    val count: Int get() = end - start
}

data class PeltResult(
    val changepointIndices: List<Int>,
    val segments: List<PeltSegment>,
    val penalty: Double,
    val prunedCount: Int,
)

/**
 * Killick, Fearnhead & Eckley (JASA 2012) exact penalized segmentation (PELT) for a Gaussian mean shift with common
 * variance, ported 1:1 from `StrandAnalytics.PeltDetector`.
 *
 * It lived in `ui/trends/TrendsRegimeShifts.kt`: a 150-line change-point solver inside the Trends presentation layer,
 * which is the engine maths in the UI that the oracle fails a slice for (Gate 1 P0-1). Trends asks for the segments and
 * draws them.
 */
object PeltChangePoints {
    fun detect(
        series: List<Double>,
        penalty: Double? = null,
        minSegmentLength: Int = 5,
    ): PeltResult {
        val empty = PeltResult(emptyList(), emptyList(), 0.0, 0)
        val n = series.size
        val minimum = max(5, minSegmentLength)
        if (minimum > n / 2) return empty
        if (penalty != null && (!penalty.isFinite() || penalty < 0.0)) return empty

        var low = series[0]
        var high = low
        for (sample in series) {
            if (!sample.isFinite()) return empty
            low = min(low, sample)
            high = max(high, sample)
        }
        if (!(low < high)) return empty

        val center = low * 0.5 + high * 0.5
        val scale = max(center - low, high - center)
        val sum = DoubleArray(n + 1)
        val sumSq = DoubleArray(n + 1)
        val differences = if (penalty == null && n > 1) DoubleArray(n - 1) else DoubleArray(0)
        var total = 0.0
        var totalSq = 0.0
        var last = 0.0
        var sumError = 0.0
        var squareError = 0.0

        for (index in 0 until n) {
            val x = (series[index] - center) / scale
            val c1 = x - sumError
            val next1 = total + c1
            sumError = (next1 - total) - c1
            total = next1
            sum[index + 1] = next1

            val x2 = x * x
            val c2 = x2 - squareError
            val next2 = totalSq + c2
            squareError = (next2 - totalSq) - c2
            totalSq = next2
            sumSq[index + 1] = next2

            if (penalty == null && index > 0) {
                differences[index - 1] = abs(x - last)
            }
            last = x
        }

        val doubleUlpOne = Math.ulp(1.0)
        val beta: Double
        val reportedPenalty: Double
        if (penalty != null) {
            beta = min(penalty / scale / scale, n.toDouble())
            reportedPenalty = penalty
        } else {
            // The PELT penalty's scale estimate, named in the engine layer rather than spelled out here.
            val spread = GooseSeriesStats.peltNoiseScale(medianPositive(differences))
            beta = ln(n.toDouble()) * max(spread * spread, doubleUlpOne)
            reportedPenalty = beta * scale * scale
            if (!reportedPenalty.isFinite()) return empty
        }

        val optimum = DoubleArray(n + 1)
        val previous = IntArray(n + 1)
        val candStart = IntArray(n + 1)
        val candBound = DoubleArray(n + 1)
        val candRetireAt = IntArray(n + 1)
        candStart[0] = 0
        candBound[0] = 0.0
        candRetireAt[0] = Int.MAX_VALUE
        var candCount = 1
        var pruned = 0

        for (end in minimum..n) {
            val newStart = end - minimum
            if (newStart >= minimum) {
                candStart[candCount] = newStart
                candBound[candCount] = 0.0
                candRetireAt[candCount] = Int.MAX_VALUE
                candCount += 1
            }

            var best = Double.POSITIVE_INFINITY
            for (i in 0 until candCount) {
                if (candRetireAt[i] <= end) continue
                val start = candStart[i]
                val cost = segmentCost(sum, sumSq, start, end)
                val bound = if (start == 0) cost - beta else optimum[start] + cost
                candBound[i] = bound
                val objective = if (start == 0) cost else bound + beta
                if (objective < best) {
                    best = objective
                    previous[end] = start
                }
            }
            optimum[end] = best

            var kept = 0
            val rounding = 8.0 * doubleUlpOne * sumSq[end]
            for (i in 0 until candCount) {
                var retireAt = candRetireAt[i]
                if (retireAt <= end) continue
                val bound = candBound[i]
                if (retireAt == Int.MAX_VALUE && end <= n - minimum && bound > best + rounding) {
                    retireAt = end + minimum
                }
                candStart[kept] = candStart[i]
                candBound[kept] = bound
                candRetireAt[kept] = retireAt
                kept += 1
            }
            pruned += (candCount - kept)
            candCount = kept
        }

        val changes = ArrayList<Int>()
        val segments = ArrayList<PeltSegment>()
        var end = n
        while (end > 0) {
            val start = previous[end]
            val count = (end - start).toDouble()
            val mean = center + scale * ((sum[end] - sum[start]) / count)
            val segmentSpread = GooseSeriesStats.rootOrZero(segmentCost(sum, sumSq, start, end) / count)
            segments.add(
                PeltSegment(
                    start = start,
                    end = end,
                    mean = min(high, max(low, mean)),
                    stdDev = scale * min(1.0, segmentSpread),
                ),
            )
            if (start > 0) changes.add(start)
            end = start
        }
        changes.reverse()
        segments.reverse()
        return PeltResult(
            changepointIndices = changes,
            segments = segments,
            penalty = reportedPenalty,
            prunedCount = pruned,
        )
    }

    private fun segmentCost(sum: DoubleArray, sumSq: DoubleArray, start: Int, end: Int): Double {
        val d = sum[end] - sum[start]
        val raw = (sumSq[end] - sumSq[start]) - d * (d / (end - start).toDouble())
        return max(0.0, raw)
    }

    /**
     * Linear O(n) radix quickselect on non-negative IEEE-754 Double bit patterns (ported 1:1 from
     * `StrandAnalytics.PeltDetector.medianMagnitude`) so default penalty estimation avoids O(n log n) sorting.
     */
    private fun medianPositive(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        val middle = values.size / 2
        var low = 0
        var high = values.size
        while (high - low > 1) {
            var minBits = ULong.MAX_VALUE
            var maxBits = 0uL
            for (i in low until high) {
                val bits = java.lang.Double.doubleToRawLongBits(values[i]).toULong()
                if (bits < minBits) minBits = bits
                if (bits > maxBits) maxBits = bits
            }
            val varying = minBits xor maxBits
            if (varying == 0uL) break
            val mask = 1uL shl (63 - varying.countLeadingZeroBits())
            var boundary = low
            for (i in low until high) {
                val bits = java.lang.Double.doubleToRawLongBits(values[i]).toULong()
                if ((bits and mask) == 0uL) {
                    if (i != boundary) {
                        val tmp = values[i]
                        values[i] = values[boundary]
                        values[boundary] = tmp
                    }
                    boundary += 1
                }
            }
            if (middle < boundary) high = boundary else low = boundary
        }
        val upper = values[middle]
        if (values.size % 2 != 0) return upper
        var lowerMax = values[0]
        for (i in 1 until middle) {
            if (values[i] > lowerMax) lowerMax = values[i]
        }
        return (lowerMax + upper) * 0.5
    }
}

/**
 * One significant step between two adjacent PELT segments: how far the level moved, the pooled spread of the two
 * segments, and the signal-to-noise ratio of the step.
 */
data class PeltShift(
    val previous: PeltSegment,
    val next: PeltSegment,
    val delta: Double,
    val pooledSd: Double,
    val snr: Double,
)

/**
 * Which segment boundaries are real shifts. A boundary counts when the jump exceeds twice the pooled spread of the two
 * segments (and a numerically non-zero floor); the SNR is `jump / pooledSd`, unbounded where the segments do not move.
 *
 * The pooled spread, the SNR and the `2σ` test sat in `ui/trends/TrendsRegimeShifts.kt` behind a renamed root
 * (Gate 1 R3 P0-1). Trends now only formats what this returns.
 */
object PeltShiftSignificance {
    const val SIGNIFICANCE_SIGMAS: Double = 2.0
    const val MINIMUM_JUMP: Double = 1e-6

    fun shifts(segments: List<PeltSegment>): List<PeltShift> {
        if (segments.size < 2) return emptyList()
        val out = ArrayList<PeltShift>(segments.size - 1)
        for (i in 0 until segments.lastIndex) {
            val previous = segments[i]
            val next = segments[i + 1]
            val delta = next.mean - previous.mean
            val jump = abs(delta)
            val pooledSd = GooseSeriesStats.rootOrZero(
                GooseSeriesStats.pooledSegmentVariance(previous.stdDev, next.stdDev),
            )
            if (!(jump > max(SIGNIFICANCE_SIGMAS * pooledSd, MINIMUM_JUMP))) continue
            val snr = if (pooledSd > MINIMUM_JUMP) jump / pooledSd else Double.MAX_VALUE
            out.add(PeltShift(previous, next, delta, pooledSd, snr))
        }
        return out
    }
}
