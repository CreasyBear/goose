package com.noop.biohack

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Three-state journal observation for [JournalImpactEngine]: explicit Yes vs No; Unlogged days
 * are excluded rather than treated as No controls.
 */
data class JournalBehaviorRow(
    val date: LocalDate,
    val canonical: String,
    val answeredYes: Boolean?,
    val displayName: String = canonical,
)

sealed interface JournalImpactStatus {
    data class Building(
        val nYes: Int,
        val nNo: Int,
        val target: Int = JournalImpactEngine.MIN_GROUP_SIZE,
    ) : JournalImpactStatus

    data object Ranked : JournalImpactStatus
}

data class JournalImpactRow(
    val canonical: String,
    val displayName: String,
    val outcome: String,
    val nYes: Int,
    val nNo: Int,
    val lagDays: Int,
    val effectDelta: Double?,
    val ciLow: Double?,
    val ciHigh: Double?,
    val excludesZero: Boolean,
    val fdrSignificant: Boolean,
    val feverDaysExcluded: Int,
    val status: JournalImpactStatus = if (effectDelta != null) {
        JournalImpactStatus.Ranked
    } else {
        JournalImpactStatus.Building(nYes, nNo, JournalImpactEngine.MIN_GROUP_SIZE)
    },
    val pValue: Double? = null,
    val adjustedP: Double? = null,
    val balance: JournalCovariateBalance = JournalCovariateBalance(emptyList(), null),
    val byRejected: Boolean = fdrSignificant,
)

/**
 * Pure-Kotlin longitudinal journal-impact estimator calibrated against synthetic drift, fever
 * confounding, and wear-gap benchmarks:
 * - Excludes fever days on BOTH behavior day `d` and outcome day `d + L` (`L in {0, 1, 2}`).
 * - Detrends outcomes via calendar-day trailing 30-day median excluding active + fever days
 *   (`cal_day_ex_active`), falling back to 60 calendar days when sparse without crossing `> 30d`
 *   wear gaps and abstaining when `< 7` valid prior baseline days exist.
 * - Runs 3-day moving-block bootstrap (`B = 2000`, deterministic seed) paired with Newey-West
 *   lag-1 HAC variance and exact Student-t p-value.
 * - Gates ranked effects strictly at `min(nYes, nNo) >= 10` (`1..9` emits `Building` with
 *   `effectDelta == null`) and applies Benjamini–Yekutieli FDR at `q = 0.10` across the
 *   full `(behavior × lag × displayed_outcomes)` test family.
 */
object JournalImpactEngine {

    internal val LAG_SET: List<Int> = listOf(0, 1, 2)
    const val MIN_GROUP_SIZE: Int = 10
    internal const val FDR_Q: Double = 0.10
    internal const val BLOCK_LENGTH_DAYS: Int = BlockBootstrapStats.DEFAULT_BLOCK_LENGTH_DAYS
    internal const val BOOTSTRAP_ITERATIONS: Int = BlockBootstrapStats.DEFAULT_ITERATIONS

    private data class CandidateEval(
        val canonical: String,
        val displayName: String,
        val outcome: String,
        val lagDays: Int,
        val nYes: Int,
        val nNo: Int,
        val feverDaysExcluded: Int,
        val effectDelta: Double,
        val ciLow: Double,
        val ciHigh: Double,
        val excludesZero: Boolean,
        val tStat: Double,
        val pValue: Double,
        val balance: JournalCovariateBalance,
    )

    private data class BuildingCandidate(
        val lagDays: Int,
        val nYes: Int,
        val nNo: Int,
        val feverDaysExcluded: Int,
        val balance: JournalCovariateBalance,
    )

    fun evaluate(
        outcomesByName: Map<String, Map<LocalDate, Double>>,
        journalRows: List<JournalBehaviorRow>,
        feverDays: Set<LocalDate> = emptySet(),
        seed: Long = 42L,
        bootstrapIterations: Int = BOOTSTRAP_ITERATIONS,
        fdrQ: Double = FDR_Q,
        covariates: Map<JournalCovariate, Map<LocalDate, Double>> = emptyMap(),
        imbalanceThreshold: Double = 0.35,
        followingNightOnly: Boolean = false,
    ): List<JournalImpactRow> {
        require(imbalanceThreshold.isFinite() && imbalanceThreshold >= 0.0)
        if (outcomesByName.isEmpty() || journalRows.isEmpty()) return emptyList()

        // Drop unlogged (answeredYes == null); last write wins per (canonical, date)
        val displayByCanonical = LinkedHashMap<String, String>()
        val answersByCanonical = LinkedHashMap<String, MutableMap<LocalDate, Boolean>>()
        for (row in journalRows) {
            val answer = row.answeredYes ?: continue
            displayByCanonical[row.canonical] = row.displayName
            answersByCanonical.getOrPut(row.canonical) { LinkedHashMap() }[row.date] = answer
        }
        if (answersByCanonical.isEmpty()) return emptyList()

        val feverIso = feverDays.mapTo(HashSet()) { it.toString() }
        val sortedOutcomes = outcomesByName.keys.sorted()
        val sortedCanonicals = answersByCanonical.keys.sorted()

        val perPairRanked = ArrayList<Pair<Pair<String, String>, List<CandidateEval>>>()
        val perPairBuilding = HashMap<Pair<String, String>, BuildingCandidate>()
        val familyP = ArrayList<Double>()

        for (outcome in sortedOutcomes) {
            val rawSeries = outcomesByName.getValue(outcome)
            if (rawSeries.isEmpty()) continue
            val datedSeries = rawSeries.entries
                .filter { it.value.isFinite() }
                .sortedBy { it.key }
                .map { DatedMetric(it.key.toString(), it.value) }
            if (datedSeries.isEmpty()) continue

            for (canonical in sortedCanonicals) {
                val answers = answersByCanonical.getValue(canonical)
                val displayName = displayByCanonical[canonical] ?: canonical
                val yesDates = answers.filterValues { it }.keys
                val noDates = answers.filterValues { !it }.keys
                val activeIso = yesDates.mapTo(HashSet()) { it.toString() }

                val detrended = BlockBootstrapStats.detrendCausalTrailingMedian(
                    series = datedSeries,
                    windowDays = BlockBootstrapStats.DEFAULT_TRAILING_WINDOW_DAYS,
                    excludedBaselineDates = activeIso + feverIso,
                    fallbackWindowDays = BlockBootstrapStats.DEFAULT_FALLBACK_WINDOW_DAYS,
                    minPriorDays = BlockBootstrapStats.DEFAULT_MIN_PRIOR_DAYS,
                    maxGapDays = BlockBootstrapStats.DEFAULT_TRAILING_WINDOW_DAYS,
                )
                val residualByDate = HashMap<LocalDate, Double>(detrended.size)
                for (pt in detrended) {
                    if (!pt.abstained && pt.residual.isFinite()) {
                        runCatching { LocalDate.parse(pt.date) }.getOrNull()?.let { d ->
                            residualByDate[d] = pt.residual
                        }
                    }
                }

                val rankedCands = ArrayList<CandidateEval>(LAG_SET.size)
                var bestBuilding: BuildingCandidate? = null

                for (lag in LAG_SET) {
                    // Limit the tested family before ranking and multiple-comparison adjustment.
                    if (followingNightOnly && lag != 1) continue
                    val yesPairs = ArrayList<Pair<LocalDate, Double>>()
                    val noPairs = ArrayList<Pair<LocalDate, Double>>()
                    val feverExcludedKeys = HashSet<LocalDate>()

                    for (d in yesDates.sorted()) {
                        val outDate = d.plusDays(lag.toLong())
                        if (d in feverDays || outDate in feverDays) {
                            feverExcludedKeys.add(d)
                            continue
                        }
                        val res = residualByDate[outDate] ?: continue
                        yesPairs.add(d to res)
                    }
                    for (d in noDates.sorted()) {
                        val outDate = d.plusDays(lag.toLong())
                        if (d in feverDays || outDate in feverDays) {
                            feverExcludedKeys.add(d)
                            continue
                        }
                        val res = residualByDate[outDate] ?: continue
                        noPairs.add(d to res)
                    }

                    val nYes = yesPairs.size
                    val nNo = noPairs.size
                    val minN = minOf(nYes, nNo)

                    val balance = JournalCovariateBalance.evaluate(
                        yesPairs.map { it.first }, noPairs.map { it.first }, covariates, imbalanceThreshold,
                    )
                    if (minN >= MIN_GROUP_SIZE) {
                        val yesVals = DoubleArray(nYes) { yesPairs[it].second }
                        val noVals = DoubleArray(nNo) { noPairs[it].second }
                        val delta = yesVals.average() - noVals.average()

                        val pairSeed = deterministicSeed(seed, canonical, outcome, lag)
                        val (ciLow, ciHigh) = movingBlockCi95(
                            noVals = noVals,
                            yesVals = yesVals,
                            blockLengthDays = BLOCK_LENGTH_DAYS,
                            iterations = bootstrapIterations,
                            seed = pairSeed,
                        )
                        val excludesZero = ciLow > 0.0 || ciHigh < 0.0
                        val (tStat, pVal) = neweyWestStudentT(yesPairs, noPairs)

                        val eval = CandidateEval(
                            canonical = canonical,
                            displayName = displayName,
                            outcome = outcome,
                            lagDays = lag,
                            nYes = nYes,
                            nNo = nNo,
                            feverDaysExcluded = feverExcludedKeys.size,
                            effectDelta = delta,
                            ciLow = ciLow,
                            ciHigh = ciHigh,
                            excludesZero = excludesZero,
                            tStat = tStat,
                            pValue = pVal,
                            balance = balance,
                        )
                        rankedCands.add(eval)
                        familyP.add(pVal)
                    } else if (nYes > 0 || nNo > 0) {
                        val cand = BuildingCandidate(lag, nYes, nNo, feverExcludedKeys.size, balance)
                        val cur = bestBuilding
                        if (cur == null ||
                            minOf(cand.nYes, cand.nNo) > minOf(cur.nYes, cur.nNo) ||
                            (minOf(cand.nYes, cand.nNo) == minOf(cur.nYes, cur.nNo) &&
                                cand.nYes + cand.nNo > cur.nYes + cur.nNo)
                        ) {
                            bestBuilding = cand
                        }
                    }
                }

                val key = canonical to outcome
                perPairRanked.add(key to rankedCands)
                if (rankedCands.isEmpty() && bestBuilding != null) {
                    perPairBuilding[key] = bestBuilding
                }
            }
        }

        val by = FalseDiscoveryRate.benjaminiYekutieli(familyP, fdrQ)

        val rows = ArrayList<JournalImpactRow>(perPairRanked.size)
        var offset = 0
        for ((key, cands) in perPairRanked) {
            val (canonical, outcome) = key
            val displayName = displayByCanonical[canonical] ?: canonical
            if (cands.isNotEmpty()) {
                var bestIdx = 0
                for (i in 1 until cands.size) {
                    val c = cands[i]
                    val b = cands[bestIdx]
                    if (abs(c.tStat) > abs(b.tStat) ||
                        (abs(c.tStat) == abs(b.tStat) && c.lagDays < b.lagDays)
                    ) {
                        bestIdx = i
                    }
                }
                val best = cands[bestIdx]
                val famIdx = offset + bestIdx
                val qVal = by.adjusted[famIdx]
                val sig = by.rejected[famIdx] && best.excludesZero
                rows.add(
                    JournalImpactRow(
                        canonical = canonical,
                        displayName = displayName,
                        outcome = outcome,
                        nYes = best.nYes,
                        nNo = best.nNo,
                        lagDays = best.lagDays,
                        effectDelta = best.effectDelta,
                        ciLow = best.ciLow,
                        ciHigh = best.ciHigh,
                        excludesZero = best.excludesZero,
                        fdrSignificant = sig,
                        byRejected = by.rejected[famIdx],
                        feverDaysExcluded = best.feverDaysExcluded,
                        status = JournalImpactStatus.Ranked,
                        pValue = best.pValue,
                        adjustedP = qVal,
                        balance = best.balance,
                    ),
                )
                offset += cands.size
            } else {
                val b = perPairBuilding[key] ?: continue
                rows.add(
                    JournalImpactRow(
                        canonical = canonical,
                        displayName = displayName,
                        outcome = outcome,
                        nYes = b.nYes,
                        nNo = b.nNo,
                        lagDays = b.lagDays,
                        effectDelta = null,
                        ciLow = null,
                        ciHigh = null,
                        excludesZero = false,
                        fdrSignificant = false,
                        feverDaysExcluded = b.feverDaysExcluded,
                        status = JournalImpactStatus.Building(b.nYes, b.nNo, MIN_GROUP_SIZE),
                        pValue = null,
                        adjustedP = null,
                        balance = b.balance,
                    ),
                )
            }
        }

        return rows.sortedWith(
            compareByDescending<JournalImpactRow> { it.fdrSignificant }
                .thenByDescending { it.status == JournalImpactStatus.Ranked }
                .thenByDescending { abs(it.effectDelta ?: 0.0) }
                .thenBy { it.outcome }
                .thenBy { it.canonical },
        )
    }

    private fun movingBlockCi95(
        noVals: DoubleArray,
        yesVals: DoubleArray,
        blockLengthDays: Int,
        iterations: Int,
        seed: Long,
    ): Pair<Double, Double> {
        val rng = Random(seed)
        val deltas = DoubleArray(iterations)
        for (i in 0 until iterations) {
            val noMean = BlockBootstrapStats.sampleMovingBlockMean(noVals, blockLengthDays, rng)
            val yesMean = BlockBootstrapStats.sampleMovingBlockMean(yesVals, blockLengthDays, rng)
            deltas[i] = yesMean - noMean
        }
        deltas.sort()
        return BlockBootstrapStats.percentileSorted(deltas, 0.025) to
            BlockBootstrapStats.percentileSorted(deltas, 0.975)
    }

    /**
     * Newey-West lag-1 HAC variance (`w_1 = 0.5` Bartlett kernel) over consecutive calendar days
     * paired with Welch-Satterthwaite degrees of freedom and exact two-sided Student-t p-value.
     */
    internal fun neweyWestStudentT(
        yesPairs: List<Pair<LocalDate, Double>>,
        noPairs: List<Pair<LocalDate, Double>>,
    ): Pair<Double, Double> {
        val n1 = yesPairs.size
        val n2 = noPairs.size
        if (n1 < 2 || n2 < 2) return 0.0 to 1.0

        val m1 = yesPairs.sumOf { it.second } / n1
        val m2 = noPairs.sumOf { it.second } / n2
        val v1 = neweyWestLag1Variance(yesPairs, m1)
        val v2 = neweyWestLag1Variance(noPairs, m2)

        val se1Sq = v1 / n1
        val se2Sq = v2 / n2
        val seSq = se1Sq + se2Sq
        if (seSq <= 1e-18) {
            return if (abs(m1 - m2) < 1e-12) 0.0 to 1.0 else Double.POSITIVE_INFINITY to 0.0
        }
        val t = (m1 - m2) / sqrt(seSq)
        val dfNum = seSq * seSq
        val dfDen = (se1Sq * se1Sq) / (n1 - 1) + (se2Sq * se2Sq) / (n2 - 1)
        val df = if (dfDen > 0.0) max(1.0, dfNum / dfDen) else (n1 + n2 - 2).toDouble()
        val p = studentTTwoSidedP(abs(t), df)
        return t to p
    }

    private fun neweyWestLag1Variance(series: List<Pair<LocalDate, Double>>, mean: Double): Double {
        val n = series.size
        if (n < 2) return 0.0
        var sumSq = 0.0
        var lag1Cov = 0.0
        for (i in 0 until n) {
            val e = series[i].second - mean
            sumSq += e * e
            if (i > 0 && ChronoUnit.DAYS.between(series[i - 1].first, series[i].first) == 1L) {
                val ePrev = series[i - 1].second - mean
                lag1Cov += e * ePrev
            }
        }
        val gamma0 = sumSq / (n - 1)
        val gamma1 = lag1Cov / (n - 1)
        // Bartlett weight at lag 1 (L = 1) is 1 - 1/(L+1) = 0.5 -> 2 * 0.5 * gamma1 = gamma1.
        // Floor at gamma0 to stay conservative against negative sample autocorrelation noise.
        return max(gamma0, gamma0 + gamma1)
    }

    /** Exact two-sided Student-t p-value via regularized incomplete beta `I_{df/(df + t^2)}(df/2, 1/2)`. */
    internal fun studentTTwoSidedP(absT: Double, df: Double): Double {
        if (!absT.isFinite() || !df.isFinite() || df <= 0.0) return 1.0
        if (absT == 0.0) return 1.0
        val x = df / (df + absT * absT)
        return regularizedIncompleteBeta(x, df * 0.5, 0.5).coerceIn(0.0, 1.0)
    }

    private fun regularizedIncompleteBeta(x: Double, a: Double, b: Double): Double {
        if (x <= 0.0) return 0.0
        if (x >= 1.0) return 1.0
        val bt = exp(
            logGamma(a + b) - logGamma(a) - logGamma(b) +
                a * ln(x) + b * ln(1.0 - x),
        )
        return if (x < (a + 1.0) / (a + b + 2.0)) {
            bt * betaContinuedFraction(x, a, b) / a
        } else {
            1.0 - bt * betaContinuedFraction(1.0 - x, b, a) / b
        }
    }

    /** Modified Lentz continued fraction for incomplete beta (Numerical Recipes). */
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

    /** Lanczos log-Gamma approximation (`g = 7`, accuracy `< 1e-13`). */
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
        val x = z - 1.0
        var ag = coeffs[0]
        for (i in 1 until coeffs.size) {
            ag += coeffs[i] / (x + i)
        }
        val t = x + 7.5
        return 0.5 * ln(2.0 * Math.PI) + (x + 0.5) * ln(t) - t + ln(ag)
    }

    data class ObservationPoint(
        val behaviorDate: LocalDate,
        val outcomeDate: LocalDate,
        val answeredYes: Boolean,
        val rawValue: Double,
        val residualValue: Double,
    )

    data class ObservationSet(
        val canonical: String,
        val displayName: String,
        val outcome: String,
        val lagDays: Int,
        val observations: List<ObservationPoint>,
        val feverExcludedDates: Set<LocalDate>,
        val nYes: Int,
        val nNo: Int,
        val meanYesResidual: Double?,
        val meanNoResidual: Double?,
        val effectDelta: Double?,
    )

    /**
     * Additive pure-Kotlin observation extractor reusing [evaluate]'s exact detrending, lag, and
     * fever-exclusion path so distribution/timeline drilldowns match `nYes`, `nNo`, and `effectDelta`.
     */
    fun extractObservations(
        outcomeSeries: Map<LocalDate, Double>,
        journalRows: List<JournalBehaviorRow>,
        canonical: String,
        outcome: String,
        lagDays: Int,
        feverDays: Set<LocalDate> = emptySet(),
    ): ObservationSet {
        var displayName = canonical
        val answers = LinkedHashMap<LocalDate, Boolean>()
        for (row in journalRows) {
            if (row.canonical != canonical) continue
            val answer = row.answeredYes ?: continue
            displayName = row.displayName
            answers[row.date] = answer
        }
        val datedSeries = outcomeSeries.entries
            .filter { it.value.isFinite() }
            .sortedBy { it.key }
            .map { DatedMetric(it.key.toString(), it.value) }
        if (datedSeries.isEmpty() || answers.isEmpty()) {
            return ObservationSet(
                canonical = canonical,
                displayName = displayName,
                outcome = outcome,
                lagDays = lagDays,
                observations = emptyList(),
                feverExcludedDates = emptySet(),
                nYes = 0,
                nNo = 0,
                meanYesResidual = null,
                meanNoResidual = null,
                effectDelta = null,
            )
        }
        val feverIso = feverDays.mapTo(HashSet()) { it.toString() }
        val yesDates = answers.filterValues { it }.keys
        val noDates = answers.filterValues { !it }.keys
        val activeIso = yesDates.mapTo(HashSet()) { it.toString() }

        val detrended = BlockBootstrapStats.detrendCausalTrailingMedian(
            series = datedSeries,
            windowDays = BlockBootstrapStats.DEFAULT_TRAILING_WINDOW_DAYS,
            excludedBaselineDates = activeIso + feverIso,
            fallbackWindowDays = BlockBootstrapStats.DEFAULT_FALLBACK_WINDOW_DAYS,
            minPriorDays = BlockBootstrapStats.DEFAULT_MIN_PRIOR_DAYS,
            maxGapDays = BlockBootstrapStats.DEFAULT_TRAILING_WINDOW_DAYS,
        )
        val residualByDate = HashMap<LocalDate, Double>(detrended.size)
        for (pt in detrended) {
            if (!pt.abstained && pt.residual.isFinite()) {
                runCatching { LocalDate.parse(pt.date) }.getOrNull()?.let { d ->
                    residualByDate[d] = pt.residual
                }
            }
        }

        val obs = ArrayList<ObservationPoint>()
        val feverExcluded = LinkedHashSet<LocalDate>()
        var yesSum = 0.0
        var yesCount = 0
        var noSum = 0.0
        var noCount = 0

        for (d in yesDates.sorted()) {
            val outDate = d.plusDays(lagDays.toLong())
            if (d in feverDays || outDate in feverDays) {
                feverExcluded.add(d)
                continue
            }
            val res = residualByDate[outDate] ?: continue
            val raw = outcomeSeries[outDate]?.takeIf { it.isFinite() } ?: continue
            obs.add(ObservationPoint(d, outDate, answeredYes = true, rawValue = raw, residualValue = res))
            yesSum += res
            yesCount++
        }
        for (d in noDates.sorted()) {
            val outDate = d.plusDays(lagDays.toLong())
            if (d in feverDays || outDate in feverDays) {
                feverExcluded.add(d)
                continue
            }
            val res = residualByDate[outDate] ?: continue
            val raw = outcomeSeries[outDate]?.takeIf { it.isFinite() } ?: continue
            obs.add(ObservationPoint(d, outDate, answeredYes = false, rawValue = raw, residualValue = res))
            noSum += res
            noCount++
        }
        obs.sortBy { it.outcomeDate }
        val meetsMinGroup = yesCount >= MIN_GROUP_SIZE && noCount >= MIN_GROUP_SIZE
        val meanYes = if (meetsMinGroup) yesSum / yesCount else null
        val meanNo = if (meetsMinGroup) noSum / noCount else null
        val delta = if (meanYes != null && meanNo != null) meanYes - meanNo else null
        return ObservationSet(
            canonical = canonical,
            displayName = displayName,
            outcome = outcome,
            lagDays = lagDays,
            observations = obs,
            feverExcludedDates = feverExcluded,
            nYes = yesCount,
            nNo = noCount,
            meanYesResidual = meanYes,
            meanNoResidual = meanNo,
            effectDelta = delta,
        )
    }

    private fun deterministicSeed(baseSeed: Long, canonical: String, outcome: String, lag: Int): Long {
        var h = baseSeed
        for (ch in canonical) h = h * 31L + ch.code
        h = h * 31L + 7L
        for (ch in outcome) h = h * 31L + ch.code
        return h * 31L + lag.toLong()
    }
}
