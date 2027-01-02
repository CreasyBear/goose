package com.noop.biohack

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

// R6-01b-6: the pure statistics behind the app's `CausalInterferometer` composable, moved down unchanged from
// `ui/designsystem/field/CausalInterferometer.kt` so Swift (`GooseBiohack/Stats`) ports one JVM source of truth.

enum class MetricPolarity {
    HIGHER_IS_FAVORABLE,
    LOWER_IS_FAVORABLE,
}

enum class EffectSignalTone {
    NEUTRAL_SILVER,
    FAVORABLE_EMERALD,
    UNFAVORABLE_AMBER,
}

data class WelchEffectSummary(
    val meanWith: Float,
    val meanWithout: Float,
    val meanDiff: Float,
    val ciLow: Float,
    val ciHigh: Float,
    val nWith: Int,
    val nWithout: Int,
    val tone: EffectSignalTone,
)

data class InterferometerTabSeries(
    val metricKey: String,
    val withSamples: FloatArray,
    val withoutSamples: FloatArray,
    val polarity: MetricPolarity,
    val chronologicalSeries: List<Pair<Long, Float>> = emptyList(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is InterferometerTabSeries &&
                metricKey == other.metricKey &&
                withSamples.contentEquals(other.withSamples) &&
                withoutSamples.contentEquals(other.withoutSamples) &&
                polarity == other.polarity &&
                chronologicalSeries == other.chronologicalSeries
            )

    override fun hashCode(): Int {
        var result = metricKey.hashCode()
        result = 31 * result + withSamples.contentHashCode()
        result = 31 * result + withoutSamples.contentHashCode()
        result = 31 * result + polarity.hashCode()
        result = 31 * result + chronologicalSeries.hashCode()
        return result
    }
}

data class AdjustedInterferometerEffect(
    val welch: WelchEffectSummary,
    val lag1Rho: Float,
    val ar1Vif: Float,
    val adjustedCiLow: Float,
    val adjustedCiHigh: Float,
    val rawTwoSidedP: Double,
    val holmAdjustedP: Double,
    val isPowered: Boolean,
    val tone: EffectSignalTone,
)

object CausalInterferometerMath {
    const val MIN_NIGHTS = 14
    private const val BANDWIDTH_MIN_FLOOR = 1e-4f
    private const val Z_975 = 1.959963984540054
    private const val MAX_LAG1_RHO = 0.85f

    /**
     * Silverman's rule of thumb bandwidth `0.9 * min(sd, iqr / 1.34) * n^(-1/5)` with safe fallback
     * when IQR collapses on heavy ties and positive floor `[BANDWIDTH_MIN_FLOOR]` for constant or
     * undersized samples. Pure JVM math.
     */
    fun silvermanBandwidth(samples: FloatArray): Float {
        val finite = samples.asSequence().filter { it.isFinite() }.map { it.toDouble() }.sorted().toList()
        val n = finite.size
        if (n < 2) return BANDWIDTH_MIN_FLOOR

        val mean = finite.sum() / n
        var sumSq = 0.0
        for (v in finite) {
            val d = v - mean
            sumSq += d * d
        }
        val sd = sqrt(sumSq / (n - 1))
        val q1 = quantileSorted(finite, 0.25)
        val q3 = quantileSorted(finite, 0.75)
        val iqr = (q3 - q1).coerceAtLeast(0.0)
        val iqrScaled = iqr / 1.34

        val spread = when {
            sd > 0.0 && iqrScaled > 0.0 -> min(sd, iqrScaled)
            sd > 0.0 -> sd
            iqrScaled > 0.0 -> iqrScaled
            else -> 0.0
        }
        if (spread <= 0.0) return BANDWIDTH_MIN_FLOOR

        val h = 0.9 * spread * n.toDouble().pow(-0.2)
        return if (h.isFinite()) h.toFloat().coerceAtLeast(BANDWIDTH_MIN_FLOOR) else BANDWIDTH_MIN_FLOOR
    }

    /**
     * Evaluates a Gaussian kernel density estimate for [samples] at every point in [grid] using
     * [silvermanBandwidth]. Returns a `FloatArray(grid.size)` of finite values `>= 0f`. Pure JVM math.
     */
    fun evaluateSilvermanKde(samples: FloatArray, grid: FloatArray): FloatArray {
        if (grid.isEmpty()) return FloatArray(0)
        val finiteSamples = samples.asSequence().filter { it.isFinite() }.map { it.toDouble() }.toList()
        if (finiteSamples.isEmpty()) return FloatArray(grid.size)

        val rawBandwidth = silvermanBandwidth(samples).toDouble()
        val isDegenerate = finiteSamples.size < 2 || finiteSamples.all { it == finiteSamples.first() }
        val gridStep = estimatePositiveGridStep(grid)
        val bandwidth = if (isDegenerate && gridStep > 0.0) {
            max(rawBandwidth, gridStep * 0.75)
        } else {
            rawBandwidth
        }

        val norm = 1.0 / (finiteSamples.size * bandwidth * sqrt(2.0 * PI))
        val out = FloatArray(grid.size)
        for (j in grid.indices) {
            val x = grid[j].toDouble()
            if (!x.isFinite()) continue
            var acc = 0.0
            for (s in finiteSamples) {
                val z = (x - s) / bandwidth
                acc += exp(-0.5 * z * z)
            }
            val density = (norm * acc).toFloat()
            out[j] = if (density.isFinite() && density >= 0f) density else 0f
        }
        return out
    }

    /**
     * Welch's unequal-variance t-interval (`95% CI`) for `meanWith - meanWithout` using
     * Welch–Satterthwaite degrees of freedom and exact Student-t critical values.
     *
     * Honest-science invariant: returns [EffectSignalTone.NEUTRAL_SILVER] strictly whenever
     * `ciLow <= 0f && ciHigh >= 0f` (including exact zero boundaries and `n < 2` degenerate pairs).
     * Pure JVM math.
     */
    fun computeWelchEffect(
        withDose: FloatArray,
        withoutDose: FloatArray,
        polarity: MetricPolarity,
    ): WelchEffectSummary {
        val w = withDose.asSequence().filter { it.isFinite() }.map { it.toDouble() }.toList()
        val wo = withoutDose.asSequence().filter { it.isFinite() }.map { it.toDouble() }.toList()
        val n1 = w.size
        val n2 = wo.size

        if (n1 < 2 || n2 < 2) {
            val mean1 = if (n1 > 0) w.average().toFloat() else 0f
            val mean2 = if (n2 > 0) wo.average().toFloat() else 0f
            val diff = if (n1 > 0 && n2 > 0) (w.average() - wo.average()).toFloat() else 0f
            val bound = abs(diff)
            return WelchEffectSummary(
                meanWith = mean1,
                meanWithout = mean2,
                meanDiff = diff,
                ciLow = -bound,
                ciHigh = bound,
                nWith = n1,
                nWithout = n2,
                tone = EffectSignalTone.NEUTRAL_SILVER,
            )
        }

        val mean1 = w.average()
        val mean2 = wo.average()
        val diff = mean1 - mean2
        val var1 = sampleVariance(w, mean1)
        val var2 = sampleVariance(wo, mean2)
        val se1Sq = var1 / n1
        val se2Sq = var2 / n2
        val seSq = se1Sq + se2Sq

        val (ciLow, ciHigh) = if (seSq <= 1e-18) {
            diff.toFloat() to diff.toFloat()
        } else {
            val se = sqrt(seSq)
            val dfNum = seSq * seSq
            val dfDen = (se1Sq * se1Sq) / (n1 - 1) + (se2Sq * se2Sq) / (n2 - 1)
            val df = if (dfDen > 0.0) max(1.0, dfNum / dfDen) else (n1 + n2 - 2).toDouble()
            val tCrit = studentTCritical975(df)
            val halfWidth = tCrit * se
            (diff - halfWidth).toFloat() to (diff + halfWidth).toFloat()
        }

        return WelchEffectSummary(
            meanWith = mean1.toFloat(),
            meanWithout = mean2.toFloat(),
            meanDiff = diff.toFloat(),
            ciLow = ciLow,
            ciHigh = ciHigh,
            nWith = n1,
            nWithout = n2,
            tone = classifyEffectTone(ciLow, ciHigh, polarity),
        )
    }

    /**
     * Multi-tab interferometer inference adjusted for AR(1) lag-1 day-to-day autocorrelation
     * (`VIF = (1 + rho) / (1 - rho)`, `rho` clamped to `[0, 0.85]`), Holm–Bonferroni step-down across
     * all [tabs] (for both p-values and simultaneous confidence intervals), and the [minWithNights]
     * minimum sample power gate. Pure JVM math.
     *
     * The app draws the core's answer and never this one. It stays as the Kotlin side of the parity traces, which gate at two nights
     * without. How many nights a comparison needs is the core's rule, and `biohack.doseDetail` says it as `nightsNeeded`.
     */
    fun computeAdjustedInterferometerEffects(
        tabs: List<InterferometerTabSeries>,
        minWithNights: Int = MIN_NIGHTS,
        alpha: Double = 0.05,
    ): Map<String, AdjustedInterferometerEffect> {
        if (tabs.isEmpty()) return emptyMap()
        val safeAlpha = alpha.takeIf { it.isFinite() && it > 0.0 && it < 1.0 } ?: 0.05
        val m = tabs.size

        val welchList = ArrayList<WelchEffectSummary>(m)
        val rhoList = FloatArray(m)
        val vifList = FloatArray(m)
        val diffs = DoubleArray(m)
        val seSqList = DoubleArray(m)
        val seAdjList = DoubleArray(m)
        val dfList = DoubleArray(m)
        val rawPList = DoubleArray(m)
        val validSampleFlags = BooleanArray(m)

        for (i in tabs.indices) {
            val tab = tabs[i]
            val welch = computeWelchEffect(tab.withSamples, tab.withoutSamples, tab.polarity)
            welchList.add(welch)
            val rho = estimateLag1Autocorrelation(tab.chronologicalSeries, tab.withoutSamples)
            val vif = (1f + rho) / (1f - rho)
            rhoList[i] = rho
            vifList[i] = vif

            val w = tab.withSamples.asSequence().filter { it.isFinite() }.map { it.toDouble() }.toList()
            val wo = tab.withoutSamples.asSequence().filter { it.isFinite() }.map { it.toDouble() }.toList()
            val n1 = w.size
            val n2 = wo.size

            if (n1 >= 2 && n2 >= 2) {
                validSampleFlags[i] = true
                val mean1 = w.average()
                val mean2 = wo.average()
                val diff = mean1 - mean2
                val var1 = sampleVariance(w, mean1)
                val var2 = sampleVariance(wo, mean2)
                val se1Sq = var1 / n1
                val se2Sq = var2 / n2
                val seSq = se1Sq + se2Sq
                val dfNum = seSq * seSq
                val dfDen = (se1Sq * se1Sq) / (n1 - 1) + (se2Sq * se2Sq) / (n2 - 1)
                val df = if (seSq > 1e-18 && dfDen > 0.0) max(1.0, dfNum / dfDen) else (n1 + n2 - 2).toDouble()
                val seAdj = if (seSq > 1e-18) sqrt(seSq) * sqrt(vif.toDouble()) else 0.0
                val absT = when {
                    seAdj > 1e-18 -> abs(diff) / seAdj
                    abs(diff) <= 1e-12 -> 0.0
                    else -> Double.POSITIVE_INFINITY
                }
                val rawP = if (absT.isInfinite()) 0.0 else studentTTwoSidedP(absT, df)

                diffs[i] = diff
                seSqList[i] = seSq
                seAdjList[i] = seAdj
                dfList[i] = df
                rawPList[i] = rawP
            } else {
                validSampleFlags[i] = false
                diffs[i] = welch.meanDiff.toDouble()
                seSqList[i] = 0.0
                seAdjList[i] = 0.0
                dfList[i] = 1.0
                rawPList[i] = 1.0
            }
        }

        val order = holmOrder(rawPList)
        val holmPList = DoubleArray(m)
        val adjCiLowList = FloatArray(m)
        val adjCiHighList = FloatArray(m)

        var prevHolmP = 0.0
        var stopRank = -1
        for (rank in order.indices) {
            val idx = order[rank]
            val rankMultiplier = m - rank
            val stepP = min(1.0, rawPList[idx] * rankMultiplier)
            val holmP = max(prevHolmP, stepP)
            prevHolmP = holmP
            holmPList[idx] = holmP

            if (stopRank < 0 && holmP >= safeAlpha) {
                stopRank = rank
            }
            val effectiveMultiplier = if (stopRank < 0) rankMultiplier else (m - stopRank)
            val ciAlpha = (safeAlpha / effectiveMultiplier).coerceIn(1e-9, 1.0)

            if (!validSampleFlags[idx]) {
                adjCiLowList[idx] = welchList[idx].ciLow
                adjCiHighList[idx] = welchList[idx].ciHigh
            } else if (seSqList[idx] <= 1e-18) {
                val d = diffs[idx].toFloat()
                adjCiLowList[idx] = d
                adjCiHighList[idx] = d
            } else {
                val tCrit = studentTCritical(ciAlpha, dfList[idx])
                val halfWidth = tCrit * seAdjList[idx]
                adjCiLowList[idx] = (diffs[idx] - halfWidth).toFloat()
                adjCiHighList[idx] = (diffs[idx] + halfWidth).toFloat()
            }
        }

        val result = LinkedHashMap<String, AdjustedInterferometerEffect>(m)
        for (i in tabs.indices) {
            val tab = tabs[i]
            val welch = welchList[i]
            val isPowered = welch.nWith >= minWithNights && welch.nWith >= 2 && welch.nWithout >= 2
            val ciLow = adjCiLowList[i]
            val ciHigh = adjCiHighList[i]
            val holmP = holmPList[i]
            val tone = if (!isPowered || holmP >= safeAlpha) {
                EffectSignalTone.NEUTRAL_SILVER
            } else {
                classifyEffectTone(ciLow, ciHigh, tab.polarity)
            }
            result[tab.metricKey] = AdjustedInterferometerEffect(
                welch = welch,
                lag1Rho = rhoList[i],
                ar1Vif = vifList[i],
                adjustedCiLow = ciLow,
                adjustedCiHigh = ciHigh,
                rawTwoSidedP = rawPList[i],
                holmAdjustedP = holmP,
                isPowered = isPowered,
                tone = tone,
            )
        }
        return result
    }

    /** Holm step-down order: ascending raw p by `Double.compareTo` (`-0.0 < 0.0`, NaN last), ties by tab index. */
    internal fun holmOrder(rawP: DoubleArray): List<Int> = rawP.indices.sortedWith(compareBy<Int> { rawP[it] }.thenBy { it })

    internal fun estimateLag1Autocorrelation(
        chronologicalSeries: List<Pair<Long, Float>>,
        withoutSamples: FloatArray,
    ): Float {
        val chronoPairs = buildConsecutiveChronoPairs(chronologicalSeries)
        val pairs = if (chronoPairs.size >= 3) {
            chronoPairs
        } else {
            val wo = withoutSamples.asSequence().filter { it.isFinite() }.map { it.toDouble() }.toList()
            if (wo.size >= 4) {
                (1 until wo.size).map { idx -> wo[idx - 1] to wo[idx] }
            } else {
                emptyList()
            }
        }
        if (pairs.size < 3) return 0f

        var sumA = 0.0
        var sumB = 0.0
        for ((a, b) in pairs) {
            sumA += a
            sumB += b
        }
        val meanA = sumA / pairs.size
        val meanB = sumB / pairs.size

        var cov = 0.0
        var varA = 0.0
        var varB = 0.0
        for ((a, b) in pairs) {
            val da = a - meanA
            val db = b - meanB
            cov += da * db
            varA += da * da
            varB += db * db
        }
        val denom = sqrt(varA * varB)
        if (!denom.isFinite() || denom <= 1e-12) return 0f
        val rho = cov / denom
        return if (rho.isFinite()) rho.toFloat().coerceIn(0f, MAX_LAG1_RHO) else 0f
    }

    private fun buildConsecutiveChronoPairs(
        chronologicalSeries: List<Pair<Long, Float>>,
    ): List<Pair<Double, Double>> {
        val clean = chronologicalSeries.asSequence()
            .filter { it.second.isFinite() }
            .sortedBy { it.first }
            .distinctBy { it.first }
            .toList()
        if (clean.size < 4) return emptyList()

        val unitDayDiffs = (1 until clean.size).any { clean[it].first - clean[it - 1].first == 1L }
        val out = ArrayList<Pair<Double, Double>>(clean.size - 1)
        for (i in 1 until clean.size) {
            val diff = clean[i].first - clean[i - 1].first
            val isConsecutive = if (unitDayDiffs) {
                diff == 1L
            } else {
                diff in 82_800L..90_000L
            }
            if (isConsecutive) {
                out.add(clean[i - 1].second.toDouble() to clean[i].second.toDouble())
            }
        }
        return out
    }

    private fun classifyEffectTone(
        ciLow: Float,
        ciHigh: Float,
        polarity: MetricPolarity,
    ): EffectSignalTone = when {
        !ciLow.isFinite() || !ciHigh.isFinite() -> EffectSignalTone.NEUTRAL_SILVER
        ciLow <= 0f && ciHigh >= 0f -> EffectSignalTone.NEUTRAL_SILVER
        polarity == MetricPolarity.HIGHER_IS_FAVORABLE ->
            if (ciLow > 0f) EffectSignalTone.FAVORABLE_EMERALD else EffectSignalTone.UNFAVORABLE_AMBER
        else ->
            if (ciHigh < 0f) EffectSignalTone.FAVORABLE_EMERALD else EffectSignalTone.UNFAVORABLE_AMBER
    }

    private fun quantileSorted(sorted: List<Double>, p: Double): Double {
        val n = sorted.size
        if (n == 0) return 0.0
        if (n == 1) return sorted[0]
        val pos = p * (n - 1)
        val lo = pos.toInt().coerceIn(0, n - 1)
        val hi = (lo + 1).coerceIn(0, n - 1)
        val frac = pos - lo
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }

    private fun estimatePositiveGridStep(grid: FloatArray): Double {
        val finite = grid.asSequence().filter { it.isFinite() }.map { it.toDouble() }.sorted().distinct().toList()
        if (finite.size < 2) return 0.0
        return (finite.last() - finite.first()) / (finite.size - 1)
    }

    private fun sampleVariance(values: List<Double>, mean: Double): Double {
        var sumSq = 0.0
        for (v in values) {
            val d = v - mean
            sumSq += d * d
        }
        return sumSq / (values.size - 1)
    }

    private fun studentTCritical975(df: Double): Double {
        if (!df.isFinite() || df >= 1000.0) {
            return Z_975 + (Z_975 * Z_975 * Z_975 + Z_975) / (4.0 * df.coerceAtLeast(1000.0))
        }
        return studentTCritical(0.05, df)
    }

    internal fun studentTCritical(twoSidedAlpha: Double, df: Double): Double {
        val safeAlpha = twoSidedAlpha.coerceIn(1e-9, 0.999999)
        val safeDf = if (df.isFinite() && df > 0.0) df else 1000.0
        var lo = 0.0
        var hi = 10.0
        while (studentTTwoSidedP(hi, safeDf) > safeAlpha && hi < 1_000_000.0) {
            hi *= 2.0
        }
        repeat(60) {
            val mid = 0.5 * (lo + hi)
            if (studentTTwoSidedP(mid, safeDf) > safeAlpha) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return 0.5 * (lo + hi)
    }

    // The interferometer's former private copy was the same incomplete-beta / Lanczos code, operation for operation.
    internal fun studentTTwoSidedP(absT: Double, df: Double): Double = JournalImpactEngine.studentTTwoSidedP(absT, df)
}
