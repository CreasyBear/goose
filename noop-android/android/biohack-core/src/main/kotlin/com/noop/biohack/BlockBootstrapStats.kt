package com.noop.biohack

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.random.Random

/**
 * Primary physiological endpoints tracked by Goose N-of-1 trials, paired with practical
 * minimum effect thresholds so statistically tiny shifts are never overstated.
 */
enum class PrimaryMetric(
    val displayName: String,
    val unit: String,
    val practicalThreshold: Double,
    val higherIsUsuallyBetter: Boolean,
) {
    HRV_MS("HRV (RMSSD)", "ms", practicalThreshold = 3.0, higherIsUsuallyBetter = true),
    RHR_BPM("Resting HR", "bpm", practicalThreshold = 1.5, higherIsUsuallyBetter = false),
    DEEP_SLEEP_MIN("Deep Sleep", "min", practicalThreshold = 10.0, higherIsUsuallyBetter = true),
    RECOVERY_PCT("Recovery", "%", practicalThreshold = 5.0, higherIsUsuallyBetter = true),
}

enum class EffectDirection {
    INCREASE,
    DECREASE,
}

data class DatedMetric(
    val date: String,
    val value: Double,
)

internal data class DetrendedPoint(
    val date: String,
    val rawValue: Double,
    val causalBaseline: Double,
    val residual: Double,
    val abstained: Boolean = false,
    val priorCount: Int = 0,
    val usedFallbackWindow: Boolean = false,
)

data class BlockBootstrapResult(
    val metric: PrimaryMetric,
    val pointEstimate: Double,
    val ciLower95: Double,
    val ciUpper95: Double,
    val baselineMeanResidual: Double,
    val activeMeanResidual: Double,
    val baselineCount: Int,
    val activeCount: Int,
    val blockLengthDays: Int,
    val bootstrapIterations: Int,
    val practicalThreshold: Double,
) {
    internal val ciExcludesZero: Boolean
        get() = ciLower95 > 0.0 || ciUpper95 < 0.0

    internal val meetsPracticalThreshold: Boolean
        get() = abs(pointEstimate) >= practicalThreshold

    internal fun isConfirmedFor(direction: EffectDirection): Boolean = when (direction) {
        EffectDirection.INCREASE -> ciLower95 > 0.0 && pointEstimate >= practicalThreshold
        EffectDirection.DECREASE -> ciUpper95 < 0.0 && pointEstimate <= -practicalThreshold
    }

    /**
     * True when the 95% CI rules out a practically meaningful benefit in the expected direction
     * (either an effect in the opposite direction or tight equivalence below threshold).
     */
    internal fun isNegativeFor(direction: EffectDirection): Boolean = when (direction) {
        EffectDirection.INCREASE -> ciUpper95 < practicalThreshold && (ciUpper95 < 0.0 || pointEstimate <= 0.0 || ciUpper95 < practicalThreshold * 0.5)
        EffectDirection.DECREASE -> ciLower95 > -practicalThreshold && (ciLower95 > 0.0 || pointEstimate >= 0.0 || ciLower95 > -practicalThreshold * 0.5)
    }
}

/**
 * Strictly causal calendar-day detrending (`cal_day_ex_active`) and moving-block bootstrap
 * inference for longitudinal N-of-1 wearable series.
 *
 * 1. [detrendCausalTrailingMedian] subtracts the calendar-day trailing 30-day median
 *    (`[d - 30d, d - 1d]`) over strictly non-active, non-fever prior days. Requires `>= 7` valid
 *    prior baseline days in the 30-day window; falls back to 60 calendar days when sparse without
 *    bridging across a `> 30`-day wear gap; honestly abstains if still `< 7`.
 * 2. [movingBlockBootstrap] resamples contiguous 3-day overlapping blocks with replacement to preserve
 *    short-range physiological autocorrelation when constructing 95% confidence intervals.
 */
internal object BlockBootstrapStats {

    const val DEFAULT_TRAILING_WINDOW_DAYS: Int = 30
    const val DEFAULT_FALLBACK_WINDOW_DAYS: Int = 60
    const val DEFAULT_MIN_PRIOR_DAYS: Int = 7
    const val DEFAULT_BLOCK_LENGTH_DAYS: Int = 3
    const val DEFAULT_ITERATIONS: Int = 2000

    /**
     * Computes strictly causal calendar-day trailing rolling-median residuals (`cal_day_ex_active`).
     *
     * For each date `d`, collects finite prior observations in `[d - windowDays, d - 1]` whose date
     * is not in [excludedBaselineDates] (active intervention days and fever days). If fewer than
     * [minPriorDays] exist in `windowDays`, expands to [fallbackWindowDays] without crossing any
     * wear gap exceeding [maxGapDays]. If still `< minPriorDays`, marks [DetrendedPoint.abstained]
     * `= true` so downstream estimators drop the point rather than leaking stale pre-gap baselines.
     */
    fun detrendCausalTrailingMedian(
        series: List<DatedMetric>,
        windowDays: Int = DEFAULT_TRAILING_WINDOW_DAYS,
        excludedBaselineDates: Set<String> = emptySet(),
        fallbackWindowDays: Int = DEFAULT_FALLBACK_WINDOW_DAYS,
        minPriorDays: Int = DEFAULT_MIN_PRIOR_DAYS,
        maxGapDays: Int = windowDays,
    ): List<DetrendedPoint> {
        require(windowDays >= 1) { "windowDays must be >= 1, got $windowDays" }
        require(fallbackWindowDays >= windowDays) {
            "fallbackWindowDays ($fallbackWindowDays) must be >= windowDays ($windowDays)"
        }
        require(minPriorDays >= 1) { "minPriorDays must be >= 1, got $minPriorDays" }
        if (series.isEmpty()) return emptyList()

        data class ParsedPoint(val metric: DatedMetric, val localDate: LocalDate?)

        val sorted = series.sortedBy { it.date }.map { dm ->
            ParsedPoint(dm, runCatching { LocalDate.parse(dm.date) }.getOrNull())
        }
        val result = ArrayList<DetrendedPoint>(sorted.size)
        val primaryBuf = ArrayList<Double>(windowDays)
        val fallbackBuf = ArrayList<Double>(fallbackWindowDays)

        for (i in sorted.indices) {
            val cur = sorted[i]
            val curDate = cur.localDate
            primaryBuf.clear()
            fallbackBuf.clear()

            if (curDate != null) {
                var prevObservedDate = curDate
                for (j in i - 1 downTo 0) {
                    val prev = sorted[j]
                    val prevDate = prev.localDate ?: continue
                    val stepGap = ChronoUnit.DAYS.between(prevDate, prevObservedDate)
                    if (stepGap > maxGapDays.toLong()) break
                    val ageDays = ChronoUnit.DAYS.between(prevDate, curDate)
                    if (ageDays <= 0L) continue
                    if (ageDays > fallbackWindowDays.toLong()) break
                    prevObservedDate = prevDate
                    if (prev.metric.date in excludedBaselineDates || !prev.metric.value.isFinite()) continue
                    fallbackBuf.add(prev.metric.value)
                    if (ageDays <= windowDays.toLong()) {
                        primaryBuf.add(prev.metric.value)
                    }
                }
            } else {
                for (j in i - 1 downTo 0) {
                    val dist = i - j
                    if (dist > fallbackWindowDays) break
                    val prev = sorted[j].metric
                    if (prev.date in excludedBaselineDates || !prev.value.isFinite()) continue
                    fallbackBuf.add(prev.value)
                    if (dist <= windowDays) {
                        primaryBuf.add(prev.value)
                    }
                }
            }

            when {
                primaryBuf.size >= minPriorDays -> {
                    val baseline = median(primaryBuf.toDoubleArray())
                    result.add(
                        DetrendedPoint(
                            date = cur.metric.date,
                            rawValue = cur.metric.value,
                            causalBaseline = baseline,
                            residual = cur.metric.value - baseline,
                            abstained = false,
                            priorCount = primaryBuf.size,
                            usedFallbackWindow = false,
                        ),
                    )
                }
                fallbackBuf.size >= minPriorDays -> {
                    val baseline = median(fallbackBuf.toDoubleArray())
                    result.add(
                        DetrendedPoint(
                            date = cur.metric.date,
                            rawValue = cur.metric.value,
                            causalBaseline = baseline,
                            residual = cur.metric.value - baseline,
                            abstained = false,
                            priorCount = fallbackBuf.size,
                            usedFallbackWindow = true,
                        ),
                    )
                }
                else -> {
                    result.add(
                        DetrendedPoint(
                            date = cur.metric.date,
                            rawValue = cur.metric.value,
                            causalBaseline = cur.metric.value,
                            residual = 0.0,
                            abstained = true,
                            priorCount = fallbackBuf.size,
                            usedFallbackWindow = false,
                        ),
                    )
                }
            }
        }
        return result
    }

    /**
     * Runs a 3-day moving-block bootstrap comparing [activeResiduals] against [baselineResiduals].
     * Provide an explicit [seed] for deterministic test reproducibility.
     */
    fun movingBlockBootstrap(
        baselineResiduals: List<Double>,
        activeResiduals: List<Double>,
        metric: PrimaryMetric,
        blockLengthDays: Int = DEFAULT_BLOCK_LENGTH_DAYS,
        iterations: Int = DEFAULT_ITERATIONS,
        seed: Long = 42L,
    ): BlockBootstrapResult {
        require(baselineResiduals.isNotEmpty()) { "baselineResiduals must not be empty" }
        require(activeResiduals.isNotEmpty()) { "activeResiduals must not be empty" }
        require(blockLengthDays >= 1) { "blockLengthDays must be >= 1" }
        require(iterations >= 100) { "iterations must be >= 100 for stable 95% CI" }

        val baseArr = baselineResiduals.toDoubleArray()
        val actArr = activeResiduals.toDoubleArray()
        val baseMean = baseArr.average()
        val actMean = actArr.average()
        val pointEstimate = actMean - baseMean

        val rng = Random(seed)
        val deltas = DoubleArray(iterations)
        for (iter in 0 until iterations) {
            val bSampleMean = sampleMovingBlockMean(baseArr, blockLengthDays, rng)
            val aSampleMean = sampleMovingBlockMean(actArr, blockLengthDays, rng)
            deltas[iter] = aSampleMean - bSampleMean
        }
        deltas.sort()

        val lower = percentileSorted(deltas, 0.025)
        val upper = percentileSorted(deltas, 0.975)

        return BlockBootstrapResult(
            metric = metric,
            pointEstimate = pointEstimate,
            ciLower95 = lower,
            ciUpper95 = upper,
            baselineMeanResidual = baseMean,
            activeMeanResidual = actMean,
            baselineCount = baseArr.size,
            activeCount = actArr.size,
            blockLengthDays = blockLengthDays,
            bootstrapIterations = iterations,
            practicalThreshold = metric.practicalThreshold,
        )
    }

    /**
     * Convenience end-to-end pipeline: causally detrends [fullSeries] via `cal_day_ex_active`
     * (excluding [activeDates] and [feverDates] from the trailing baseline), drops abstained days,
     * slices the residuals for [baselineDates] and [activeDates], and runs 3-day MBB 95% CI.
     */
    fun estimateDetrendedEffect(
        fullSeries: List<DatedMetric>,
        baselineDates: Set<String>,
        activeDates: Set<String>,
        metric: PrimaryMetric,
        windowDays: Int = DEFAULT_TRAILING_WINDOW_DAYS,
        blockLengthDays: Int = DEFAULT_BLOCK_LENGTH_DAYS,
        iterations: Int = DEFAULT_ITERATIONS,
        seed: Long = 42L,
        feverDates: Set<String> = emptySet(),
    ): BlockBootstrapResult {
        val detrended = detrendCausalTrailingMedian(
            series = fullSeries,
            windowDays = windowDays,
            excludedBaselineDates = activeDates + feverDates,
        )
        val baseRes = detrended.filter { !it.abstained && it.date in baselineDates && it.date !in feverDates }.map { it.residual }
        val actRes = detrended.filter { !it.abstained && it.date in activeDates && it.date !in feverDates }.map { it.residual }
        return movingBlockBootstrap(
            baselineResiduals = baseRes,
            activeResiduals = actRes,
            metric = metric,
            blockLengthDays = blockLengthDays,
            iterations = iterations,
            seed = seed,
        )
    }

    internal fun median(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "median requires non-empty input" }
        val copy = values.copyOf()
        copy.sort()
        val mid = copy.size / 2
        return if (copy.size % 2 == 1) copy[mid] else (copy[mid - 1] + copy[mid]) / 2.0
    }

    internal fun percentileSorted(sorted: DoubleArray, p: Double): Double {
        require(sorted.isNotEmpty())
        val clamped = p.coerceIn(0.0, 1.0)
        val idx = clamped * (sorted.size - 1)
        val lo = floor(idx).toInt()
        val hi = ceil(idx).toInt()
        if (lo == hi) return sorted[lo]
        val frac = idx - lo
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }

    internal fun sampleMovingBlockMean(
        values: DoubleArray,
        blockLength: Int,
        rng: Random,
    ): Double {
        val n = values.size
        val effLen = blockLength.coerceAtMost(n)
        val maxStart = n - effLen
        var sum = 0.0
        var count = 0
        while (count < n) {
            val start = if (maxStart == 0) 0 else rng.nextInt(maxStart + 1)
            val take = (n - count).coerceAtMost(effLen)
            for (k in 0 until take) {
                sum += values[start + k]
            }
            count += take
        }
        return sum / n.toDouble()
    }
}
