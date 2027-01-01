package com.noop.biohack.pk

import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Mean, spread and quantiles over a series, for the presentation layer to render.
 *
 * Six Compose/presenter files carried a private copy of one of these — a pooled SD here, a quartile there, a median
 * taken with `sorted[n / 2]` somewhere else — and the copies disagreed about whether a missing value counts. That is
 * the baseline and z-score maths in the UI that the oracle fails a slice for (Gate 1 P0-1). There is one answer here, and it
 * is the Kotlin twin of Swift's `GooseBaselineStats`.
 *
 * Every function drops non-finite values first, so the denominator is always the number of values that existed.
 */
object GooseSeriesStats {
    /** The arithmetic mean of the finite values; `null` when none is. */
    fun mean(values: List<Double>): Double? {
        val finite = values.filter { it.isFinite() }
        return if (finite.isEmpty()) null else finite.sum() / finite.size
    }

    /** Population standard deviation (divided by `n`); `null` below [minimumCount] values. */
    fun populationSd(values: List<Double>, minimumCount: Int = 1): Double? {
        val finite = values.filter { it.isFinite() }
        if (finite.size < minimumCount || finite.isEmpty()) return null
        val m = finite.sum() / finite.size
        return sqrt(finite.sumOf { (it - m) * (it - m) } / finite.size)
    }

    /** Pooled variance of two segments, the quantity a change-point test compares against. */
    fun pooledVariance(left: List<Double>, right: List<Double>): Double? {
        val a = left.filter { it.isFinite() }
        val b = right.filter { it.isFinite() }
        if (a.isEmpty() || b.isEmpty()) return null
        val ma = a.sum() / a.size
        val mb = b.sum() / b.size
        val ss = a.sumOf { (it - ma) * (it - ma) } + b.sumOf { (it - mb) * (it - mb) }
        return ss / (a.size + b.size)
    }

    /**
     * Linear-interpolated quantile of the finite values (the `R-7` definition NumPy and Swift's
     * `GooseBaselineStats.quantile` both use). `null` when nothing is finite.
     */
    fun quantile(values: List<Double>, p: Double): Double? {
        val sorted = values.filter { it.isFinite() }.sorted()
        if (sorted.isEmpty()) return null
        if (sorted.size == 1) return sorted[0]
        val pos = p.coerceIn(0.0, 1.0) * (sorted.size - 1)
        val lo = floor(pos).toInt().coerceIn(0, sorted.lastIndex)
        val hi = (lo + 1).coerceAtMost(sorted.lastIndex)
        val weight = pos - lo
        return sorted[lo] * (1.0 - weight) + sorted[hi] * weight
    }

    /** The 25th, 50th and 75th percentiles together; `null` when nothing is finite. */
    fun quartiles(values: List<Double>): Triple<Double, Double, Double>? {
        val q25 = quantile(values, 0.25) ?: return null
        return Triple(q25, quantile(values, 0.50)!!, quantile(values, 0.75)!!)
    }

    /**
     * The true median: the middle value of an odd count, the mean of the two middle values of an even one.
     * `null` below [minimumCount] finite values — a median of two nights is not a personal baseline.
     */
    fun median(values: List<Double>, minimumCount: Int = 1): Double? {
        val sorted = values.filter { it.isFinite() }.sorted()
        if (sorted.size < minimumCount || sorted.isEmpty()) return null
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    /** `(value - centre) / spread`, with no result where the spread is not usable. */
    fun zScore(value: Double, centre: Double, spread: Double): Double? =
        if (!value.isFinite() || !centre.isFinite() || !spread.isFinite() || spread <= 0.0) null
        else (value - centre) / spread

    /** The sample standard deviation (divided by `n - 1`); `null` below two values, where spread has no meaning. */
    fun sampleSd(values: List<Double>): Double? {
        val finite = values.filter { it.isFinite() }
        if (finite.size < 2) return null
        val m = finite.sum() / finite.size
        return sqrt(finite.sumOf { (it - m) * (it - m) } / (finite.size - 1))
    }

    /** `sd / mean`: how much a series varies relative to its own level; `null` without a usable mean. */
    fun coefficientOfVariation(values: List<Double>, population: Boolean = true): Double? {
        val m = mean(values)?.takeIf { it != 0.0 } ?: return null
        val sd = (if (population) populationSd(values, minimumCount = 2) else sampleSd(values)) ?: return null
        return sd / m
    }

    /** The root mean square of [values] — the `RMS` in `RMSSD`, where the caller passes the successive differences. */
    fun rootMeanSquare(values: List<Double>): Double? {
        val finite = values.filter { it.isFinite() }
        if (finite.isEmpty()) return null
        return sqrt(finite.sumOf { it * it } / finite.size)
    }

    /** The lower median (`sorted[n / 2]`), which is what an overnight-low comparison and a smoothing filter both take. */
    fun lowerMedian(values: List<Double>): Double? =
        values.filter { it.isFinite() }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }

    /** [lowerMedian] for a series of whole numbers (a heart rate, a minute offset). */
    fun lowerMedianOfInts(values: List<Int>): Int? =
        values.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }

    /**
     * Where [value] falls in [values], as a 1–99 percentile rank. `null` when there is nothing to rank it against: a
     * a reading is never the 50th percentile of an empty history.
     */
    fun percentileRank(values: List<Double>, value: Double, epsilon: Double = 1e-9): Int? {
        val finite = values.filter { it.isFinite() }
        if (finite.isEmpty() || !value.isFinite()) return null
        val atOrBelow = finite.count { it <= value + epsilon }
        return ((atOrBelow.toDouble() / finite.size.toDouble()) * 100.0).roundToInt().coerceIn(1, 99)
    }

    /**
     * The quiet reference band a lane draws: `mean ± k · sigma` (population sigma), or `null` below [minimumCount]
     * values or where the series does not move.
     */
    fun meanSdBand(values: List<Double>, k: Double = 1.0, minimumCount: Int = 2): Pair<Double, Double>? {
        val m = mean(values) ?: return null
        val sd = populationSd(values, minimumCount = minimumCount)?.takeIf { it > 0.0 } ?: return null
        return band(m, sd, k)
    }

    /**
     * The circular standard deviation of a set of clock times, in minutes, from the resultant length `r` their unit
     * vectors sum to: `sqrt(-2 ln r)` in radians, carried round the 1,440-minute clock. Bedtimes are angles, not
     * numbers — 23:50 and 00:10 are twenty minutes apart, not twenty-three hours.
     */
    fun circularSdMinutes(resultantLength: Double): Double? {
        val r = resultantLength.coerceIn(1e-12, 1.0)
        if (!r.isFinite()) return null
        return sqrt(kotlin.math.max(0.0, -2.0 * kotlin.math.ln(r))) * 1_440.0 / (2.0 * kotlin.math.PI)
    }

    /** A symmetric band around [centre]: `centre ± k · sigma`. */
    fun band(centre: Double, sigma: Double, k: Double): Pair<Double, Double> =
        (centre - k * sigma) to (centre + k * sigma)

    /**
     * The PELT change-point detector's noise scale: the median absolute difference divided by the normal consistency
     * constant `Phi^-1(3/4) * sqrt(2)`, which makes it an unbiased sigma for Gaussian noise. The constant used to sit
     * inline in a Trends presenter (Gate 1 P0-1).
     */
    fun peltNoiseScale(medianAbsoluteDifference: Double): Double =
        medianAbsoluteDifference / 0.9538725524089398

    /** The equal-weight pooled variance of two segments from their standard deviations: `(a² + b²) / 2`. */
    fun pooledSegmentVariance(sdA: Double, sdB: Double): Double = (sdA * sdA + sdB * sdB) * 0.5

    /**
     * The circular mean of a set of clock times (minutes after midnight) and the resultant length `r` of their unit
     * vectors. `null` for no times, or where the times cancel out (`r ≈ 0`) and there is no mean direction. Bedtimes
     * are angles: the mean of 23:50 and 00:10 is 00:00, not 12:00. Two Compose files took it themselves (Gate 1 R3).
     */
    fun circularClockMean(clockMinutes: List<Int>): CircularClockMean? {
        if (clockMinutes.isEmpty()) return null
        var sumC = 0.0
        var sumS = 0.0
        for (m in clockMinutes) {
            val theta = 2.0 * kotlin.math.PI * ((((m % 1_440) + 1_440) % 1_440).toDouble() / 1_440.0)
            sumC += kotlin.math.cos(theta)
            sumS += kotlin.math.sin(theta)
        }
        val c = sumC / clockMinutes.size
        val s = sumS / clockMinutes.size
        val r = kotlin.math.hypot(c, s)
        if (r < 1e-9) return null
        var angle = kotlin.math.atan2(s, c)
        if (angle < 0.0) angle += 2.0 * kotlin.math.PI
        return CircularClockMean(((angle / (2.0 * kotlin.math.PI)) * 1_440.0).roundToInt() % 1_440, r)
    }

    /** The smallest, mean and largest of the finite values, and how many there were; `null` when none is finite. */
    fun minMeanMax(values: List<Double?>): MinMeanMax? {
        val finite = values.filterNotNull().filter { it.isFinite() }
        val m = mean(finite) ?: return null
        return MinMeanMax(min = finite.min(), mean = m, max = finite.max(), count = finite.size)
    }

    /**
     * A sparkline's points: about [targetPoints] of [values] taken at an even stride (the last one always kept), each
     * placed in `[floor, 1]` across the series' own range, which is never narrower than [minimumSpan]. Empty below two
     * values. The Compose workout card thinned and scaled its trace itself (Gate 1 R3 P0-1).
     */
    fun sparkline(values: List<Float>, targetPoints: Int, minimumSpan: Float, floor: Float = 0.05f): List<Float> {
        if (values.size < 2) return emptyList()
        val lo = values.min()
        val span = (values.max() - lo).coerceAtLeast(minimumSpan)
        val stride = (values.size / targetPoints.coerceAtLeast(1)).coerceAtLeast(1)
        return values.filterIndexed { i, _ -> i % stride == 0 || i == values.lastIndex }
            .map { ((it - lo) / span).coerceIn(floor, 1f) }
    }

    /** The square root of a variance, or 0 where it is not a usable number. */
    fun rootOrZero(variance: Double): Double =
        if (variance.isFinite() && variance > 0.0) sqrt(variance) else 0.0
}

/** A circular mean clock time in minutes after midnight, and the resultant length `r` (`1` = every time the same). */
data class CircularClockMean(val meanMinute: Int, val resultantLength: Double)

/** [GooseSeriesStats.minMeanMax]'s answer. */
data class MinMeanMax(val min: Double, val mean: Double, val max: Double, val count: Int)

/**
 * The overnight-SpO2 deviation rule: the wearer's own trailing median and the z-score away from it, with the
 * population fallback for a wearer who has not worn the strap enough nights yet.
 *
 * `VitalDeviationSignals` took the median and the z-score inline, with the three constants spelled out in the middle
 * of a presenter (Gate 1 P0-1). They are named here, and `null` is still the honest answer below `minimumNights`.
 */
object Spo2DeviationRule {
    /** Nights of Health Connect SpO2 before a personal median means anything. */
    const val MINIMUM_NIGHTS: Int = 5
    /** The personal spread, in percentage points, the z-score is measured in. */
    const val PERSONAL_SIGMA_PCT: Double = 0.75
    /** The population spread used while there is no personal median. */
    const val POPULATION_SIGMA_PCT: Double = 1.25
    /** The population centre used while there is no personal median. */
    const val POPULATION_CENTRE_PCT: Double = 96.5

    /** The trailing personal median, or `null` below [MINIMUM_NIGHTS] measured nights. */
    fun personalMedian(recentNights: List<Double>): Double? =
        GooseSeriesStats.median(recentNights, minimumCount = MINIMUM_NIGHTS)

    /** How far below the wearer's own median (or the population centre) tonight's reading is, in sigmas. */
    fun zScore(spo2Pct: Double, personalMedian: Double?): Double =
        if (personalMedian != null) (personalMedian - spo2Pct) / PERSONAL_SIGMA_PCT
        else (POPULATION_CENTRE_PCT - spo2Pct) / POPULATION_SIGMA_PCT
}

/**
 * How long a dose stays on board, for the surfaces that draw a horizon rather than a curve.
 *
 * `DoseActivityModels` fell back to a made-up four-hour half-life, `DoseDetailScreen` multiplied one by four inside a
 * loop, and `SubstancesCalendarScreen` guessed a 120 h depot — three different answers to the same question, each
 * written in a view (Gate 1 P0-1). There is one here, and a compound with no half-life gets no horizon at all.
 */
object PkClearanceHorizon {
    /** Half-lives after which a dose reads as cleared for a horizon mark: about 18 % of peak is left at 2.5. */
    const val CLEARED_HALF_LIVES: Double = 2.5

    /** Half-lives a depot counts as still active for, for the day shading that says it is still on board. */
    const val ACTIVE_HALF_LIVES: Double = 4.0

    /** A GLP-1 is dosed weekly, so its depot band is the week, whatever its half-life. */
    const val GLP1_DEPOT_SPAN_DAYS: Int = 7

    private const val MAX_ACTIVE_SEC: Long = 35L * 86_400L

    /** When a dose taken at [takenAtEpochSec] reads as cleared; `null` where the compound has no half-life. */
    fun clearedByEpochSec(halfLifeHours: Double?, takenAtEpochSec: Long): Long? =
        usable(halfLifeHours)?.let { takenAtEpochSec + (it * CLEARED_HALF_LIVES * 3_600.0).toLong() }

    /** When a depot stops counting as active, capped at 35 days. */
    fun activeWindowEndEpochSec(halfLifeHours: Double, takenAtEpochSec: Long): Long =
        takenAtEpochSec + (halfLifeHours * ACTIVE_HALF_LIVES * 3_600.0).toLong().coerceAtMost(MAX_ACTIVE_SEC)

    /** The depot band's width in days (7–14); `null` where the compound has no half-life. */
    fun depotSpanDays(halfLifeHours: Double?): Int? =
        usable(halfLifeHours)?.let { (it / 24.0).roundToInt().coerceIn(GLP1_DEPOT_SPAN_DAYS, 14) }

    /** The clock hour the dose-activity horizon bar opens at, and how many hours it spans. */
    const val BAR_START_HOUR: Int = 6
    const val BAR_SPAN_HOURS: Int = 20

    /**
     * The window a dose-activity bar is drawn over: [BAR_SPAN_HOURS] from local [BAR_START_HOUR] on [day]. It is
     * resolved through the zone, so a DST morning moves with the wall clock; the row drew it from a literal hour of
     * its own before (Gate 1 P0-1).
     */
    fun barWindow(day: java.time.LocalDate, zone: java.time.ZoneId): LongRange {
        val start = day.atTime(BAR_START_HOUR, 0).atZone(zone).toEpochSecond()
        return start..(start + BAR_SPAN_HOURS * 3_600L)
    }

    private fun usable(halfLifeHours: Double?): Double? = halfLifeHours?.takeIf { it.isFinite() && it > 0.0 }
}
