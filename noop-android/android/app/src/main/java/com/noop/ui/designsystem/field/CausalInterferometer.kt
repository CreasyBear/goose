package com.noop.ui.designsystem.field

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.LocalGooseReducedMotion
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val INTERFEROMETER_MIN_NIGHTS = 14
private const val INTERFEROMETER_MORPH_MS = 420
private const val KDE_GRID_SIZE = 64
private const val BANDWIDTH_MIN_FLOOR = 1e-4f
private const val Z_975 = 1.959963984540054
private const val MAX_LAG1_RHO = 0.85f

enum class MetricPolarity {
    HIGHER_IS_FAVORABLE,
    LOWER_IS_FAVORABLE,
}

enum class EffectSignalTone {
    NEUTRAL_SILVER,
    FAVORABLE_EMERALD,
    UNFAVORABLE_AMBER,
}

@Immutable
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

@Immutable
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

@Immutable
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

/**
 * Multi-tab interferometer inference adjusted for AR(1) lag-1 day-to-day autocorrelation
 * (`VIF = (1 + rho) / (1 - rho)`, `rho` clamped to `[0, 0.85]`), Holm–Bonferroni step-down across
 * all [tabs] (for both p-values and simultaneous confidence intervals), and the [minWithNights]
 * minimum sample power gate. Pure JVM math.
 */
fun computeAdjustedInterferometerEffects(
    tabs: List<InterferometerTabSeries>,
    minWithNights: Int = INTERFEROMETER_MIN_NIGHTS,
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

    val order = tabs.indices.sortedWith(compareBy<Int> { rawPList[it] }.thenBy { it })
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

private fun estimateLag1Autocorrelation(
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

fun resolveEffectToneColor(tone: EffectSignalTone, tokens: GooseTokens): Color = when (tone) {
    EffectSignalTone.NEUTRAL_SILVER -> tokens.signalNeutralSilver
    EffectSignalTone.FAVORABLE_EMERALD -> tokens.signalRecoveryHigh
    EffectSignalTone.UNFAVORABLE_AMBER -> tokens.signalAmber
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

private fun studentTCritical(twoSidedAlpha: Double, df: Double): Double {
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

private fun studentTTwoSidedP(absT: Double, df: Double): Double {
    if (!absT.isFinite() || !df.isFinite() || df <= 0.0) return 1.0
    if (absT == 0.0) return 1.0
    val x = df / (df + absT * absT)
    return regularizedIncompleteBeta(x, df * 0.5, 0.5).coerceIn(0.0, 1.0)
}

private fun regularizedIncompleteBeta(x: Double, a: Double, b: Double): Double {
    if (x <= 0.0) return 0.0
    if (x >= 1.0) return 1.0
    val bt = exp(logGamma(a + b) - logGamma(a) - logGamma(b) + a * ln(x) + b * ln(1.0 - x))
    return if (x < (a + 1.0) / (a + b + 2.0)) {
        bt * betaContinuedFraction(x, a, b) / a
    } else {
        1.0 - bt * betaContinuedFraction(1.0 - x, b, a) / b
    }
}

private fun betaContinuedFraction(x: Double, a: Double, b: Double): Double {
    val maxIter = 200
    val eps = 3.0e-12
    val fpMin = 1.0e-30
    val qab = a + b
    val qap = a + 1.0
    val qam = a - 1.0
    var c = 1.0
    var d = 1.0 - qab * x / qap
    if (abs(d) < fpMin) d = fpMin
    d = 1.0 / d
    var h = d
    for (m in 1..maxIter) {
        val m2 = 2 * m
        var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
        d = 1.0 + aa * d
        if (abs(d) < fpMin) d = fpMin
        c = 1.0 + aa / c
        if (abs(c) < fpMin) c = fpMin
        d = 1.0 / d
        h *= d * c
        aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
        d = 1.0 + aa * d
        if (abs(d) < fpMin) d = fpMin
        c = 1.0 + aa / c
        if (abs(c) < fpMin) c = fpMin
        d = 1.0 / d
        val del = d * c
        h *= del
        if (abs(del - 1.0) < eps) break
    }
    return h
}

private fun logGamma(z: Double): Double {
    val coeffs = doubleArrayOf(
        0.99999999999980993,
        676.5203681218851,
        -1259.1392167224028,
        771.32342877765313,
        -176.61502916214059,
        12.507343278686905,
        -0.13857109526572012,
        9.9843695780195716e-6,
        1.5056327351493116e-7,
    )
    val t = z - 1.0
    var x = coeffs[0]
    for (i in 1 until coeffs.size) {
        x += coeffs[i] / (t + i)
    }
    val w = t + 7.5
    return 0.5 * ln(2.0 * PI) + (t + 0.5) * ln(w) - w + ln(x)
}

private const val SNAP_WITH_NORM = 0
private const val SNAP_WITHOUT_NORM = 1
private const val SNAP_WITH_RUG = 2
private const val SNAP_WITHOUT_RUG = 3
private const val SNAP_FRACS = 4

private data class InterferometerSnapshot(
    val summary: WelchEffectSummary,
    val ciLow: Float,
    val ciHigh: Float,
    val effectAbsMax: Float,
    val isPowered: Boolean,
    val tone: EffectSignalTone,
    val arrays: Array<FloatArray>,
)

private fun blendInterferometerSnapshots(
    from: InterferometerSnapshot,
    to: InterferometerSnapshot,
    fraction: Float,
): InterferometerSnapshot {
    val f = fraction.coerceIn(0f, 1f)
    val a = from.arrays
    val b = to.arrays
    val blendedWith = FloatArray(a[SNAP_WITH_NORM].size) { i -> lerp(a[SNAP_WITH_NORM][i], b[SNAP_WITH_NORM][i], f) }
    val blendedWithout = FloatArray(a[SNAP_WITHOUT_NORM].size) { i -> lerp(a[SNAP_WITHOUT_NORM][i], b[SNAP_WITHOUT_NORM][i], f) }
    val blendedFracs = floatArrayOf(
        lerp(a[SNAP_FRACS][0], b[SNAP_FRACS][0], f),
        lerp(a[SNAP_FRACS][1], b[SNAP_FRACS][1], f),
        lerp(a[SNAP_FRACS][2], b[SNAP_FRACS][2], f),
    )
    return to.copy(
        arrays = arrayOf(
            blendedWith,
            blendedWithout,
            b[SNAP_WITH_RUG],
            b[SNAP_WITHOUT_RUG],
            blendedFracs,
        ),
    )
}

private fun buildInterferometerSnapshot(
    withSamples: FloatArray,
    withoutSamples: FloatArray,
    polarity: MetricPolarity,
    adjustedEffect: AdjustedInterferometerEffect?,
): InterferometerSnapshot {
    val summary = adjustedEffect?.welch ?: computeWelchEffect(withSamples, withoutSamples, polarity)
    val ciLow = adjustedEffect?.adjustedCiLow ?: summary.ciLow
    val ciHigh = adjustedEffect?.adjustedCiHigh ?: summary.ciHigh
    val isPowered = adjustedEffect?.isPowered ?: (summary.nWith >= INTERFEROMETER_MIN_NIGHTS && summary.nWith >= 2 && summary.nWithout >= 2)
    val tone = adjustedEffect?.tone ?: if (isPowered) summary.tone else EffectSignalTone.NEUTRAL_SILVER

    val finiteWith = withSamples.filter { it.isFinite() }
    val finiteWithout = withoutSamples.filter { it.isFinite() }
    val combined = finiteWith + finiteWithout

    val (domMin, domMax) = if (combined.isEmpty()) {
        0f to 1f
    } else {
        val lo = combined.min()
        val hi = combined.max()
        val span = (hi - lo).coerceAtLeast(0f)
        val bw = max(
            if (finiteWith.size >= 2) silvermanBandwidth(withSamples) else 0f,
            if (finiteWithout.size >= 2) silvermanBandwidth(withoutSamples) else 0f,
        )
        val pad = max(bw * 2.2f, max(span * 0.14f, 0.5f))
        (lo - pad) to (hi + pad)
    }

    val domSpan = (domMax - domMin).coerceAtLeast(1e-4f)
    val grid = FloatArray(KDE_GRID_SIZE) { idx ->
        domMin + domSpan * (idx.toFloat() / (KDE_GRID_SIZE - 1))
    }
    val rawWith = evaluateSilvermanKde(withSamples, grid)
    val rawWithout = evaluateSilvermanKde(withoutSamples, grid)
    val peak = max(rawWith.maxOrNull() ?: 0f, rawWithout.maxOrNull() ?: 0f).coerceAtLeast(1e-6f)

    val withNorm = FloatArray(KDE_GRID_SIZE) { i -> (rawWith[i] / peak).coerceIn(0f, 1f) }
    val withoutNorm = FloatArray(KDE_GRID_SIZE) { i -> (rawWithout[i] / peak).coerceIn(0f, 1f) }

    val withRugs = FloatArray(finiteWith.size) { i -> ((finiteWith[i] - domMin) / domSpan).coerceIn(0f, 1f) }
    val withoutRugs = FloatArray(finiteWithout.size) { i -> ((finiteWithout[i] - domMin) / domSpan).coerceIn(0f, 1f) }

    val effectAbsMax = max(
        abs(ciLow),
        max(abs(ciHigh), abs(summary.meanDiff)),
    ).coerceAtLeast(1f) * 1.2f

    fun effectToFraction(v: Float): Float = (0.5f + 0.5f * (v / effectAbsMax)).coerceIn(0f, 1f)

    return InterferometerSnapshot(
        summary = summary,
        ciLow = ciLow,
        ciHigh = ciHigh,
        effectAbsMax = effectAbsMax,
        isPowered = isPowered,
        tone = tone,
        arrays = arrayOf(
            withNorm,
            withoutNorm,
            withRugs,
            withoutRugs,
            floatArrayOf(effectToFraction(ciLow), effectToFraction(summary.meanDiff), effectToFraction(ciHigh)),
        ),
    )
}

private fun lerp(a: Float, b: Float, f: Float): Float = a + (b - a) * f

private fun populateWavePaths(
    strokePath: Path,
    fillPath: Path,
    curveA: FloatArray,
    curveB: FloatArray,
    blend: Float,
    leftX: Float,
    plotW: Float,
    baselineY: Float,
    plotH: Float,
) {
    strokePath.rewind()
    fillPath.rewind()
    val count = curveA.size
    if (count == 0) return

    var prevX = leftX
    var prevY = baselineY - lerp(curveA[0], curveB[0], blend) * plotH
    strokePath.moveTo(prevX, prevY)
    fillPath.moveTo(leftX, baselineY)
    fillPath.lineTo(prevX, prevY)

    for (i in 1 until count) {
        val x = leftX + (i.toFloat() / (count - 1)) * plotW
        val y = baselineY - lerp(curveA[i], curveB[i], blend) * plotH
        val midX = 0.5f * (prevX + x)
        val midY = 0.5f * (prevY + y)
        strokePath.quadraticBezierTo(prevX, prevY, midX, midY)
        fillPath.quadraticBezierTo(prevX, prevY, midX, midY)
        prevX = x
        prevY = y
    }
    strokePath.lineTo(prevX, prevY)
    fillPath.lineTo(prevX, prevY)
    fillPath.lineTo(leftX + plotW, baselineY)
    fillPath.close()
}

private fun DrawScope.drawRugTicks(
    fractions: FloatArray,
    padX: Float,
    plotW: Float,
    baselineY: Float,
    deltaY: Float,
    color: Color,
    strokeWidth: Float,
) {
    for (rx in fractions) {
        val x = padX + rx * plotW
        drawLine(
            color = color,
            start = Offset(x, baselineY),
            end = Offset(x, baselineY + deltaY),
            strokeWidth = strokeWidth,
        )
    }
}

private fun signedEffectText(value: Float): String {
    if (!value.isFinite()) return "0"
    val tenths = (value * 10f).roundToInt()
    if (tenths != 0) {
        val mag = abs(tenths)
        val digits = if (mag % 10 == 0) "${mag / 10}" else "${mag / 10}.${mag % 10}"
        return (if (tenths > 0) "+" else "−") + digits
    }
    val hundredths = (value * 100f).roundToInt()
    if (hundredths != 0) {
        val mag = abs(hundredths)
        val digits = "0.${mag.toString().padStart(2, '0')}"
        return (if (hundredths > 0) "+" else "−") + digits
    }
    return "0"
}

/**
 * Causal probability interferometer: dual Silverman KDE probability waves (`with` vs `without`)
 * with baseline hairtick rugs, paired above a zero-centered `95% likely range` effect axis colored
 * strictly by [resolveEffectToneColor] (neutral silver when underpowered or not significant).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CausalInterferometer(
    metricLabel: String,
    unit: String,
    withSamples: FloatArray,
    withoutSamples: FloatArray,
    compoundColor: Color,
    polarity: MetricPolarity = MetricPolarity.HIGHER_IS_FAVORABLE,
    modifier: Modifier = Modifier,
    adjustedEffect: AdjustedInterferometerEffect? = null,
) {
    val tokens = GooseTheme.tokens
    val reducedMotion = LocalGooseReducedMotion.current
    val highContrast = LocalGooseHighContrast.current

    val withKey = remember(withSamples) { withSamples.toList() }
    val withoutKey = remember(withoutSamples) { withoutSamples.toList() }
    val targetSnapshot = remember(withKey, withoutKey, polarity, adjustedEffect) {
        buildInterferometerSnapshot(withSamples, withoutSamples, polarity, adjustedEffect)
    }

    var previousSnapshot by remember { mutableStateOf(targetSnapshot) }
    var activeTarget by remember { mutableStateOf(targetSnapshot) }
    val morph = remember { Animatable(1f) }

    LaunchedEffect(targetSnapshot, reducedMotion) {
        if (targetSnapshot !== activeTarget) {
            previousSnapshot = blendInterferometerSnapshots(previousSnapshot, activeTarget, morph.value)
            activeTarget = targetSnapshot
            if (reducedMotion) {
                morph.snapTo(1f)
            } else {
                morph.snapTo(0f)
                morph.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = INTERFEROMETER_MORPH_MS, easing = FastOutSlowInEasing),
                )
            }
        } else if (reducedMotion && morph.value < 1f) {
            morph.snapTo(1f)
        }
    }

    val subdued = !targetSnapshot.isPowered || targetSnapshot.tone == EffectSignalTone.NEUTRAL_SILVER
    val targetEffectColor = resolveEffectToneColor(targetSnapshot.tone, tokens)
    val effectColorState = animateColorAsState(
        targetValue = targetEffectColor,
        animationSpec = if (reducedMotion) snap() else tween(INTERFEROMETER_MORPH_MS, easing = FastOutSlowInEasing),
        label = "interferometerEffectColor",
    )

    val summary = targetSnapshot.summary
    val signedLow = signedEffectText(targetSnapshot.ciLow)
    val signedHigh = signedEffectText(targetSnapshot.ciHigh)
    val trimmedUnit = unit.trim()
    val unitSuffix = when {
        trimmedUnit.isEmpty() -> ""
        trimmedUnit == "%" -> "%"
        else -> " $trimmedUnit"
    }
    val powerNote = if (!targetSnapshot.isPowered) {
        "Too few nights (${summary.nWith} of $INTERFEROMETER_MIN_NIGHTS needed) · "
    } else {
        ""
    }
    val caption = "$metricLabel · ${summary.nWith} vs ${summary.nWithout} nights · ${powerNote}Family-wise 95% likely range $signedLow to $signedHigh$unitSuffix"

    val kdeDraw = remember(previousSnapshot, activeTarget, compoundColor, subdued, highContrast, tokens) {
        Modifier.drawWithCache {
            val padX = 8.dp.toPx()
            val plotW = (size.width - padX * 2f).coerceAtLeast(1f)
            val baselineY = size.height - 8.dp.toPx()
            val plotH = (baselineY - 8.dp.toPx()).coerceAtLeast(1f)

            val withStrokePath = Path()
            val withFillPath = Path()
            val withoutStrokePath = Path()
            val withoutFillPath = Path()

            val hairlinePx = 0.5.dp.toPx()
            val rugStrokePx = 0.75.dp.toPx()
            val rugLenPx = 4.dp.toPx()
            val withoutStroke = Stroke(width = if (highContrast) 1.5.dp.toPx() else 1.1.dp.toPx(), cap = StrokeCap.Butt)
            val withCoreStroke = Stroke(width = if (highContrast) 1.8.dp.toPx() else 1.4.dp.toPx(), cap = StrokeCap.Butt)
            val withSubduedStroke = Stroke(width = if (highContrast) 1.5.dp.toPx() else 1.1.dp.toPx(), cap = StrokeCap.Butt)
            val withMidGlow = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Butt)
            val withOuterGlow = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Butt)

            val baselineColor = if (highContrast) tokens.borderGraticule else tokens.borderGraticuleFaint
            val withoutLineColor = tokens.contentTertiary.copy(alpha = if (highContrast) 0.95f else 0.80f)
            val withSubduedColor = tokens.signalNeutralSilver.copy(alpha = if (highContrast) 0.90f else 0.72f)
            val withoutFillBrush = Brush.verticalGradient(
                colors = listOf(tokens.contentTertiary.copy(alpha = 0.12f), Color.Transparent),
                startY = 8.dp.toPx(),
                endY = baselineY,
            )
            val withFillBrush = Brush.verticalGradient(
                colors = listOf(compoundColor.copy(alpha = 0.20f), Color.Transparent),
                startY = 8.dp.toPx(),
                endY = baselineY,
            )
            val withRugColor = if (subdued) tokens.signalNeutralSilver else compoundColor

            onDrawBehind {
                val p = morph.value.coerceIn(0f, 1f)

                drawLine(
                    color = baselineColor,
                    start = Offset(padX, baselineY),
                    end = Offset(padX + plotW, baselineY),
                    strokeWidth = hairlinePx,
                )

                populateWavePaths(
                    strokePath = withoutStrokePath,
                    fillPath = withoutFillPath,
                    curveA = previousSnapshot.arrays[SNAP_WITHOUT_NORM],
                    curveB = activeTarget.arrays[SNAP_WITHOUT_NORM],
                    blend = p,
                    leftX = padX,
                    plotW = plotW,
                    baselineY = baselineY,
                    plotH = plotH,
                )
                drawPath(path = withoutFillPath, brush = withoutFillBrush)
                drawPath(path = withoutStrokePath, color = withoutLineColor, style = withoutStroke)

                populateWavePaths(
                    strokePath = withStrokePath,
                    fillPath = withFillPath,
                    curveA = previousSnapshot.arrays[SNAP_WITH_NORM],
                    curveB = activeTarget.arrays[SNAP_WITH_NORM],
                    blend = p,
                    leftX = padX,
                    plotW = plotW,
                    baselineY = baselineY,
                    plotH = plotH,
                )
                if (subdued) {
                    drawPath(path = withStrokePath, color = withSubduedColor, style = withSubduedStroke)
                } else {
                    drawPath(path = withFillPath, brush = withFillBrush, blendMode = BlendMode.Plus)
                    drawPath(path = withStrokePath, color = compoundColor.copy(alpha = 0.16f), style = withOuterGlow, blendMode = BlendMode.Plus)
                    drawPath(path = withStrokePath, color = compoundColor.copy(alpha = 0.34f), style = withMidGlow, blendMode = BlendMode.Plus)
                    drawPath(path = withStrokePath, color = compoundColor, style = withCoreStroke)
                }

                // Hairtick rug points: `without` ticks point downward, `with` ticks point upward.
                val withRugAlpha = if (subdued) 0.55f else 0.85f
                if (p < 0.99f) {
                    val prevAlpha = 1f - p
                    drawRugTicks(previousSnapshot.arrays[SNAP_WITHOUT_RUG], padX, plotW, baselineY, rugLenPx, tokens.contentTertiary.copy(alpha = 0.65f * prevAlpha), rugStrokePx)
                    drawRugTicks(previousSnapshot.arrays[SNAP_WITH_RUG], padX, plotW, baselineY, -rugLenPx, withRugColor.copy(alpha = withRugAlpha * prevAlpha), rugStrokePx)
                }
                if (p > 0.01f) {
                    drawRugTicks(activeTarget.arrays[SNAP_WITHOUT_RUG], padX, plotW, baselineY, rugLenPx, tokens.contentTertiary.copy(alpha = 0.65f * p), rugStrokePx)
                    drawRugTicks(activeTarget.arrays[SNAP_WITH_RUG], padX, plotW, baselineY, -rugLenPx, withRugColor.copy(alpha = withRugAlpha * p), rugStrokePx)
                }
            }
        }
    }

    val axisDraw = remember(previousSnapshot, activeTarget, highContrast, tokens) {
        Modifier.drawWithCache {
            val padX = 8.dp.toPx()
            val trackW = (size.width - padX * 2f).coerceAtLeast(1f)
            val midY = size.height * 0.5f
            val midX = padX + trackW * 0.5f
            val hairlinePx = 0.5.dp.toPx()
            val crosshairStrokePx = 1.dp.toPx()
            val crosshairHalfH = 7.dp.toPx()
            val whiskerStrokePx = 1.5.dp.toPx()
            val dotRadiusPx = 2.dp.toPx()
            val axisColor = if (highContrast) tokens.borderGraticule else tokens.borderGraticuleFaint
            val crosshairColor = tokens.borderGraticule

            onDrawBehind {
                val p = morph.value.coerceIn(0f, 1f)
                val effectColor = effectColorState.value
                val ciLoX = padX + lerp(previousSnapshot.arrays[SNAP_FRACS][0], activeTarget.arrays[SNAP_FRACS][0], p) * trackW
                val ciHiX = padX + lerp(previousSnapshot.arrays[SNAP_FRACS][2], activeTarget.arrays[SNAP_FRACS][2], p) * trackW
                val meanX = padX + lerp(previousSnapshot.arrays[SNAP_FRACS][1], activeTarget.arrays[SNAP_FRACS][1], p) * trackW

                drawLine(
                    color = axisColor,
                    start = Offset(padX, midY),
                    end = Offset(padX + trackW, midY),
                    strokeWidth = hairlinePx,
                )
                drawLine(
                    color = crosshairColor,
                    start = Offset(midX, midY - crosshairHalfH),
                    end = Offset(midX, midY + crosshairHalfH),
                    strokeWidth = crosshairStrokePx,
                )
                drawLine(
                    color = effectColor,
                    start = Offset(ciLoX, midY),
                    end = Offset(ciHiX, midY),
                    strokeWidth = whiskerStrokePx,
                    cap = StrokeCap.Butt,
                )
                drawCircle(
                    color = effectColor,
                    radius = dotRadiusPx,
                    center = Offset(meanX, midY),
                )
            }
        }
    }

    val tickColor = if (highContrast) tokens.contentSecondary else tokens.contentTertiary
    val axisTickStyle = remember(tickColor) { GooseType.Coordinate.copy(color = tickColor) }
    val minTickText = signedEffectText(-targetSnapshot.effectAbsMax)
    val maxTickText = "${signedEffectText(targetSnapshot.effectAbsMax)}$unitSuffix"

    val legendWithColor = if (subdued) tokens.signalNeutralSilver else compoundColor
    val legendWithoutColor = tokens.contentTertiary
    val keyStyle = remember(tokens.contentSecondary) { GooseType.Coordinate.copy(color = tokens.contentSecondary) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S4),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                Box(Modifier.size(6.dp).background(legendWithColor, CircleShape))
                Text(text = "Nights after", style = keyStyle, maxLines = 1)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                Box(Modifier.size(6.dp).background(legendWithoutColor, CircleShape))
                Text(text = "Nights without", style = keyStyle, maxLines = 1)
            }
        }
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(96.dp)
                .then(kdeDraw),
        )
        Spacer(Modifier.height(GooseSpacing.S8))
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .then(axisDraw),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GooseSpacing.S8),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = minTickText, style = axisTickStyle, maxLines = 1)
            Text(text = "0", style = axisTickStyle, maxLines = 1)
            Text(text = maxTickText, style = axisTickStyle, maxLines = 1)
        }
        Spacer(Modifier.height(GooseSpacing.S8))
        Text(
            text = caption,
            style = GooseType.Coordinate.copy(color = tokens.contentTertiary),
        )
    }
}
