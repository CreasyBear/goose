package com.noop.analytics

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * HrvArtefacts.kt — Clean-room Lipponen & Tarvainen (2019) beat-interval artefact classifier
 * and gap-aware corrector.
 *
 * Faithful Kotlin twin of `StrandAnalytics/HRVArtefacts.swift`.
 *
 * Published reference (clean-room implementation directly from the published equations; no
 * third-party code copied):
 *   Lipponen J.A., Tarvainen M.P., "A robust algorithm for heart rate variability time series
 *   artefact correction using novel beat classification", J. Med. Eng. Technol. 43(3):173–181,
 *   2019 (DOI: 10.1080/03091902.2019.1640306).
 *
 * Equation summary (single contiguous hardware-qualified run x[0..n-1] in ms):
 *   - Gross physical pre-screen: non-finite, <= 0, < 150 ms, or > 4000 ms break the run before
 *     threshold estimation. Final physiological NN gate is [300, 2000] ms AFTER classification
 *     and bounded repair.
 *   - Eq. (1): d[i] = x[i] - x[i-1] (i > 0); d[0] = (x[n-1] - x[0]) / (n - 1) for n >= 2 else 0.
 *   - Eq. (2): Th1[i] = 5.2 * QD(|d|) over centered clipped 91-beat neighborhood (i-45..i+45),
 *              QD = (Q75 - Q25) / 2 using exact linear-interpolation quantiles; D[i] = d[i] / Th1[i].
 *   - Eq. (3)-(5): m[i] = median(x[max(0,i-5)..min(n-1,i+5)]) (11-beat centered clipped window);
 *                  e[i] = x[i] - m[i], doubled if negative;
 *                  Th2[i] = 5.2 * QD(|e|) over centered clipped 91-beat neighborhood;
 *                  Z[i] = e[i] / Th2[i].
 *   - Homogeneous quantized-series floor: when Th1_raw == 0 or Th2_raw == 0, use m[i] / 100.0.
 *   - Subspaces S1/S2 (c1 = 0.13, c2 = 0.17, strict inequalities):
 *       S12[i] = max(D[i-1], D[i+1]) if D[i] > 0 else (min(D[i-1], D[i+1]) if D[i] < 0 else 0)
 *       S22[i] = min(D[i+1], D[i+2]) if D[i] >= 0 else max(D[i+1], D[i+2])
 *   - Single-pass ascending scan on interior indices 2..(n-3) (runs with n < 5 skip L-T).
 *   - Immutable-footprint gap-aware correction reusing [HrvAnalyzer.CleanSeries].
 */
object HrvArtefacts {

    // ── Constants (pinned identically to Swift HRVArtefacts) ─────────────────

    const val GROSS_MIN_MS: Double = 150.0
    const val GROSS_MAX_MS: Double = 4000.0
    const val NN_MIN_MS: Double = 300.0
    const val NN_MAX_MS: Double = 2000.0
    const val MIN_BEATS: Int = 20
    const val ECTOPIC_THRESHOLD: Double = 0.20
    const val ECTOPIC_WINDOW_RADIUS: Int = 2
    const val DEFAULT_SPOT_MAX_REJECTED_FRACTION: Double = 0.35
    const val MIN_RUN_LENGTH: Int = 5
    const val MEDIAN_RADIUS: Int = 5
    const val THRESHOLD_RADIUS: Int = 45
    const val ALPHA: Double = 5.2
    const val C1: Double = 0.13
    const val C2: Double = 0.17
    const val Z_THRESHOLD: Double = 3.0

    // ── Types ────────────────────────────────────────────────────────────────

    /** Per-beat classification label. Raw values match Swift `HRVArtefacts.BeatClass`. */
    enum class BeatClass(val rawValue: Int) {
        NORMAL(0),
        ECTOPIC(1),
        MISSED(2),
        EXTRA(3),
        LONG(4),
        SHORT(5),
        EXTRA_CONSUMED(6),
        RANGE_REJECTED(7);

        companion object {
            fun fromRaw(raw: Int): BeatClass = entries.first { it.rawValue == raw }
        }
    }

    /** Exact accounting of artefact classes and distinct affected originals. */
    data class Counts(
        val nInput: Int,
        val nObservedNormal: Int,
        val nReconstructed: Int,
        val nEctopic: Int,
        val nMissed: Int,
        val nExtra: Int,
        val nLongShort: Int,
        val nRangeRejected: Int,
        val affectedOriginalCount: Int,
    )

    data class CleanSeries(val nn: List<Double>, val contiguous: List<Boolean>)

    data class HrvResult(
        val rmssd: Double?,
        val sdnn: Double?,
        val meanNN: Double?,
        val pnn50: Double?,
        val nInput: Int,
        val nClean: Int,
    ) {
        companion object {
            fun empty(nInput: Int): HrvResult =
                HrvResult(rmssd = null, sdnn = null, meanNN = null, pnn50 = null, nInput = nInput, nClean = 0)
        }
    }

    /** Output of [correct] / [clean]. */
    data class CleanResult(
        val series: CleanSeries,
        val originalIndices: List<Int>,
        val isObserved: List<Boolean>,
        val classes: List<BeatClass>,
        val affectedOriginals: List<Boolean>,
        val counts: Counts,
    )

    /** Computed feature vectors for a single gross-valid contiguous run. */
    data class Features(
        val d: DoubleArray,
        val m: DoubleArray,
        val e: DoubleArray,
        val th1: DoubleArray,
        val th2: DoubleArray,
        val dNorm: DoubleArray,
        val zNorm: DoubleArray,
    )

    // ── Exact Deterministic Quantile & Median Kernels ────────────────────────

    /**
     * Exact sorted linear-interpolation quantile:
     * `h = (len - 1) * p`, `q = v[floor(h)] + (h - floor(h)) * (v[ceil(h)] - v[floor(h)])`.
     */
    fun linearQuantile(values: List<Double>, p: Double): Double {
        require(values.isNotEmpty()) { "linearQuantile requires non-empty input" }
        val sorted = DoubleArray(values.size) { values[it] }
        sorted.sort()
        return linearQuantileSorted(sorted, sorted.size, p)
    }

    private fun linearQuantileSorted(sorted: DoubleArray, len: Int, p: Double): Double {
        if (len == 1) return sorted[0]
        val h = (len - 1).toDouble() * p
        val lo = floor(h).toInt()
        val hi = ceil(h).toInt()
        if (lo == hi) return sorted[lo]
        return sorted[lo] + (h - lo.toDouble()) * (sorted[hi] - sorted[lo])
    }

    /** Exact arithmetic-midpoint median over a non-empty list of finite values. */
    fun exactMedian(values: List<Double>): Double {
        require(values.isNotEmpty()) { "exactMedian requires non-empty input" }
        val sorted = DoubleArray(values.size) { values[it] }
        sorted.sort()
        return exactMedianSorted(sorted, sorted.size)
    }

    private fun exactMedianSorted(sorted: DoubleArray, len: Int): Double {
        val mid = len / 2
        return if (len % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    fun isGrossValid(x: Double): Boolean = x.isFinite() && x >= GROSS_MIN_MS && x <= GROSS_MAX_MS

    fun isFinalNNValid(x: Double): Boolean = x.isFinite() && x >= NN_MIN_MS && x <= NN_MAX_MS

    // ── Feature & Adaptive Threshold Computation ─────────────────────────────

    fun computeFeatures(x: List<Double>): Features {
        val n = x.size
        if (n == 0) {
            return Features(
                DoubleArray(0), DoubleArray(0), DoubleArray(0),
                DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0),
            )
        }

        val d = DoubleArray(n)
        if (n >= 2) {
            d[0] = (x[n - 1] - x[0]) / (n - 1).toDouble()
            for (i in 1 until n) {
                d[i] = x[i] - x[i - 1]
            }
        }

        val m = DoubleArray(n)
        val e = DoubleArray(n)
        val absD = DoubleArray(n)
        val absE = DoubleArray(n)
        val medBuf = DoubleArray(2 * MEDIAN_RADIUS + 1)

        for (i in 0 until n) {
            val lo = max(0, i - MEDIAN_RADIUS)
            val hi = min(n - 1, i + MEDIAN_RADIUS)
            val len = hi - lo + 1
            for (k in 0 until len) medBuf[k] = x[lo + k]
            medBuf.sort(0, len)
            val mi = exactMedianSorted(medBuf, len)
            m[i] = mi
            val rawE = x[i] - mi
            val ei = if (rawE < 0.0) rawE * 2.0 else rawE
            e[i] = ei
            absD[i] = abs(d[i])
            absE[i] = abs(ei)
        }

        val th1 = DoubleArray(n)
        val th2 = DoubleArray(n)
        val D = DoubleArray(n)
        val Z = DoubleArray(n)
        val winBuf = DoubleArray(2 * THRESHOLD_RADIUS + 1)

        for (i in 0 until n) {
            val lo = max(0, i - THRESHOLD_RADIUS)
            val hi = min(n - 1, i + THRESHOLD_RADIUS)
            val len = hi - lo + 1

            for (k in 0 until len) winBuf[k] = absD[lo + k]
            winBuf.sort(0, len)
            val qd1 = (linearQuantileSorted(winBuf, len, 0.75) - linearQuantileSorted(winBuf, len, 0.25)) / 2.0
            val rawTh1 = ALPHA * qd1
            val effTh1 = if (rawTh1 > 0.0) rawTh1 else (m[i] / 100.0)
            th1[i] = effTh1

            for (k in 0 until len) winBuf[k] = absE[lo + k]
            winBuf.sort(0, len)
            val qd2 = (linearQuantileSorted(winBuf, len, 0.75) - linearQuantileSorted(winBuf, len, 0.25)) / 2.0
            val rawTh2 = ALPHA * qd2
            val effTh2 = if (rawTh2 > 0.0) rawTh2 else (m[i] / 100.0)
            th2[i] = effTh2

            D[i] = if (effTh1 > 0.0) d[i] / effTh1 else 0.0
            Z[i] = if (effTh2 > 0.0) e[i] / effTh2 else 0.0
        }

        return Features(d, m, e, th1, th2, D, Z)
    }

    // ── Classification ───────────────────────────────────────────────────────

    fun classify(rr: List<Double>): List<BeatClass> {
        val n = rr.size
        if (n == 0) return emptyList()
        val out = Array(n) { BeatClass.NORMAL }
        var idx = 0
        while (idx < n) {
            if (!isGrossValid(rr[idx])) {
                out[idx] = BeatClass.RANGE_REJECTED
                idx += 1
                continue
            }
            val runStart = idx
            while (idx < n && isGrossValid(rr[idx])) {
                idx += 1
            }
            val runClasses = classifyContiguousRun(rr.subList(runStart, idx))
            for (k in runClasses.indices) {
                out[runStart + k] = runClasses[k]
            }
        }
        return out.toList()
    }

    fun classifyContiguousRun(x: List<Double>): List<BeatClass> {
        val n = x.size
        val classes = Array(n) { BeatClass.NORMAL }
        if (n < MIN_RUN_LENGTH) return classes.toList()

        val feat = computeFeatures(x)
        val D = feat.dNorm
        val Z = feat.zNorm
        val m = feat.m
        val th2 = feat.th2

        fun s12(i: Int): Double = when {
            D[i] > 0.0 -> max(D[i - 1], D[i + 1])
            D[i] < 0.0 -> min(D[i - 1], D[i + 1])
            else -> 0.0
        }

        fun s22(i: Int): Double = if (D[i] >= 0.0) {
            min(D[i + 1], D[i + 2])
        } else {
            max(D[i + 1], D[i + 2])
        }

        fun classifyLongShortBranch(j: Int) {
            if (classes[j] != BeatClass.NORMAL) return
            val lj = D[j] > 1.0 && s22(j) < -1.0
            val sj = D[j] < -1.0 && s22(j) > 1.0
            val medOnly = abs(Z[j]) > Z_THRESHOLD
            if (!lj && !sj && !medOnly) return

            if (sj && j + 1 < n && classes[j + 1] == BeatClass.NORMAL && abs(x[j] + x[j + 1] - m[j]) < th2[j]) {
                classes[j] = BeatClass.EXTRA
                classes[j + 1] = BeatClass.EXTRA_CONSUMED
                return
            }
            if (lj && abs(x[j] / 2.0 - m[j]) < th2[j]) {
                classes[j] = BeatClass.MISSED
                return
            }
            when {
                lj -> classes[j] = BeatClass.LONG
                sj -> classes[j] = BeatClass.SHORT
                x[j] - m[j] > 0.0 -> classes[j] = BeatClass.LONG
                x[j] - m[j] < 0.0 -> classes[j] = BeatClass.SHORT
            }
        }

        var i = 2
        while (i <= n - 3) {
            if (classes[i] != BeatClass.NORMAL) {
                i += 1
                continue
            }
            if (abs(D[i]) <= 1.0) {
                i += 1
                continue
            }

            val s12i = s12(i)
            val isEctopic = (D[i] > 1.0 && s12i < -C1 * D[i] - C2) ||
                (D[i] < -1.0 && s12i > -C1 * D[i] + C2)
            if (isEctopic) {
                classes[i] = BeatClass.ECTOPIC
                i += 1
                continue
            }

            classifyLongShortBranch(i)

            if (i + 1 <= n - 3 && classes[i + 1] == BeatClass.NORMAL && abs(D[i + 1]) < abs(D[i + 2])) {
                classifyLongShortBranch(i + 1)
                i += 2
            } else {
                i += 1
            }
        }

        return classes.toList()
    }

    // ── Immutable-Footprint Gap-Aware Correction ─────────────────────────────

    private data class Footprint(
        val start: Int,
        val end: Int,
        val kind: BeatClass,
        val anchor: Int,
    )

    private sealed interface GroupAction {
        data class Repair(val vals: List<Double>, val origs: List<Int>) : GroupAction
        data object Drop : GroupAction
    }

    private data class Group(val start: Int, val end: Int, val action: GroupAction)

    fun clean(rr: List<Double>, dropOnly: Boolean = false): CleanResult {
        val classes = classify(rr)
        return correct(rr, classes, dropOnly)
    }

    fun correct(
        rr: List<Double>,
        inputClasses: List<BeatClass>,
        dropOnly: Boolean = false,
    ): CleanResult {
        require(rr.size == inputClasses.size) { "rr and classes must have the same length" }
        val n = rr.size
        if (n == 0) {
            return CleanResult(
                series = CleanSeries(emptyList(), emptyList()),
                originalIndices = emptyList(),
                isObserved = emptyList(),
                classes = emptyList(),
                affectedOriginals = emptyList(),
                counts = Counts(0, 0, 0, 0, 0, 0, 0, 0, 0),
            )
        }

        val outNN = ArrayList<Double>(n)
        val outContig = ArrayList<Boolean>(n)
        val outOrigIdx = ArrayList<Int>(n)
        val outObserved = ArrayList<Boolean>(n)

        val affected = BooleanArray(n)
        val effectiveClasses = Array(n) { inputClasses[it] }

        var nObservedNormal = 0
        var nReconstructed = 0
        var nEctopic = 0
        var nMissed = 0
        var nExtra = 0
        var nLongShort = 0
        var nRangeRejected = 0

        var idx = 0
        while (idx < n) {
            if (!isGrossValid(rr[idx]) || inputClasses[idx] == BeatClass.RANGE_REJECTED) {
                effectiveClasses[idx] = BeatClass.RANGE_REJECTED
                affected[idx] = true
                nRangeRejected += 1
                idx += 1
                continue
            }

            val runStart = idx
            while (idx < n && isGrossValid(rr[idx]) && inputClasses[idx] != BeatClass.RANGE_REJECTED) {
                idx += 1
            }
            val runLen = idx - runStart
            val subX = rr.subList(runStart, idx)
            val subC = inputClasses.subList(runStart, idx)

            for (k in 0 until runLen) {
                when (subC[k]) {
                    BeatClass.ECTOPIC -> nEctopic += 1
                    BeatClass.MISSED -> nMissed += 1
                    BeatClass.EXTRA -> nExtra += 1
                    BeatClass.LONG, BeatClass.SHORT -> nLongShort += 1
                    BeatClass.NORMAL, BeatClass.EXTRA_CONSUMED, BeatClass.RANGE_REJECTED -> Unit
                }
            }
            var features: Features? = null

            val footprints = ArrayList<Footprint>()
            for (k in 0 until runLen) {
                when (subC[k]) {
                    BeatClass.MISSED -> footprints.add(Footprint(k, k, BeatClass.MISSED, k))
                    BeatClass.EXTRA -> footprints.add(Footprint(k, min(runLen - 1, k + 1), BeatClass.EXTRA, k))
                    BeatClass.ECTOPIC, BeatClass.LONG, BeatClass.SHORT ->
                        footprints.add(Footprint(k, min(runLen - 1, k + 1), subC[k], k))
                    BeatClass.NORMAL, BeatClass.EXTRA_CONSUMED, BeatClass.RANGE_REJECTED -> Unit
                }
            }

            val inAnyFootprint = BooleanArray(runLen)
            for (fp in footprints) {
                for (k in fp.start..fp.end) inAnyFootprint[k] = true
            }

            val groups = ArrayList<Group>()
            var fIdx = 0
            while (fIdx < footprints.size) {
                val gStart = footprints[fIdx].start
                var gEnd = footprints[fIdx].end
                var count = 1
                while (fIdx + count < footprints.size && footprints[fIdx + count].start <= gEnd + 1) {
                    gEnd = max(gEnd, footprints[fIdx + count].end)
                    count += 1
                }

                val action: GroupAction = if (count > 1 || dropOnly) {
                    GroupAction.Drop
                } else {
                    val fp = footprints[fIdx]
                    when (fp.kind) {
                        BeatClass.MISSED -> {
                            val half = subX[fp.anchor] / 2.0
                            if (isFinalNNValid(half)) {
                                GroupAction.Repair(listOf(half, half), listOf(fp.anchor, fp.anchor))
                            } else GroupAction.Drop
                        }
                        BeatClass.EXTRA -> {
                            if (fp.end != fp.anchor + 1) GroupAction.Drop
                            else {
                                val merged = subX[fp.anchor] + subX[fp.end]
                                if (isFinalNNValid(merged)) {
                                    GroupAction.Repair(listOf(merged), listOf(fp.end))
                                } else GroupAction.Drop
                            }
                        }
                        BeatClass.ECTOPIC, BeatClass.LONG, BeatClass.SHORT -> {
                            if (fp.end == fp.anchor + 1 &&
                                fp.start > 0 && fp.end + 1 < runLen &&
                                subC[fp.start - 1] == BeatClass.NORMAL && subC[fp.end + 1] == BeatClass.NORMAL &&
                                !inAnyFootprint[fp.start - 1] && !inAnyFootprint[fp.end + 1] &&
                                isFinalNNValid(subX[fp.start - 1]) && isFinalNNValid(subX[fp.end + 1])
                            ) {
                                val feat = features ?: computeFeatures(subX).also { features = it }
                                val mid = (subX[fp.anchor] + subX[fp.end]) / 2.0
                                if (abs(mid - feat.m[fp.anchor]) < feat.th2[fp.anchor] && isFinalNNValid(mid)) {
                                    GroupAction.Repair(listOf(mid, mid), listOf(fp.anchor, fp.end))
                                } else GroupAction.Drop
                            } else GroupAction.Drop
                        }
                        else -> GroupAction.Drop
                    }
                }

                groups.add(Group(gStart, gEnd, action))
                fIdx += count
            }

            var canContinue = false
            var gPtr = 0
            var k = 0
            while (k < runLen) {
                if (gPtr < groups.size && k == groups[gPtr].start) {
                    val g = groups[gPtr]
                    for (u in g.start..g.end) {
                        affected[runStart + u] = true
                    }
                    when (val act = g.action) {
                        is GroupAction.Repair -> {
                            for (mIdx in act.vals.indices) {
                                outNN.add(act.vals[mIdx])
                                outContig.add(canContinue)
                                outOrigIdx.add(runStart + act.origs[mIdx])
                                outObserved.add(false)
                                nReconstructed += 1
                                canContinue = true
                            }
                        }
                        GroupAction.Drop -> {
                            canContinue = false
                        }
                    }
                    k = g.end + 1
                    gPtr += 1
                    continue
                }

                val v = subX[k]
                if (isFinalNNValid(v)) {
                    outNN.add(v)
                    outContig.add(canContinue)
                    outOrigIdx.add(runStart + k)
                    outObserved.add(true)
                    nObservedNormal += 1
                    canContinue = true
                } else {
                    affected[runStart + k] = true
                    nRangeRejected += 1
                    canContinue = false
                }
                k += 1
            }
        }

        val affectedCount = affected.count { it }
        return CleanResult(
            series = CleanSeries(outNN, outContig),
            originalIndices = outOrigIdx,
            isObserved = outObserved,
            classes = effectiveClasses.toList(),
            affectedOriginals = affected.toList(),
            counts = Counts(
                nInput = n,
                nObservedNormal = nObservedNormal,
                nReconstructed = nReconstructed,
                nEctopic = nEctopic,
                nMissed = nMissed,
                nExtra = nExtra,
                nLongShort = nLongShort,
                nRangeRejected = nRangeRejected,
                affectedOriginalCount = affectedCount,
            ),
        )
    }

    // ── Lag-1 Successive-Difference Autocorrelation ──────────────────────────

    fun lag1DiffAutocorrelation(nn: List<Double>, contiguous: List<Boolean>): Double? {
        require(nn.size == contiguous.size) { "nn and contiguous must have the same length" }
        if (nn.size < 3) return null
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        for (i in 1 until nn.size - 1) {
            if (contiguous[i] && contiguous[i + 1]) {
                xs.add(nn[i] - nn[i - 1])
                ys.add(nn[i + 1] - nn[i])
            }
        }
        return pearson(xs, ys)
    }

    fun pearson(xs: List<Double>, ys: List<Double>): Double? {
        if (xs.size != ys.size || xs.size < 2) return null
        val n = xs.size.toDouble()
        var sumX = 0.0
        var sumY = 0.0
        for (i in xs.indices) {
            sumX += xs[i]
            sumY += ys[i]
        }
        val meanX = sumX / n
        val meanY = sumY / n
        var cov = 0.0
        var varX = 0.0
        var varY = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - meanX
            val dy = ys[i] - meanY
            cov += dx * dy
            varX += dx * dx
            varY += dy * dy
        }
        val denom = sqrt(varX * varY)
        if (!(denom > 0.0) || !denom.isFinite()) return null
        return cov / denom
    }

    fun rmssdRaw(nn: List<Double>): Double? {
        if (nn.size < 2) return null
        var sumSq = 0.0
        for (i in 1 until nn.size) {
            val d = nn[i] - nn[i - 1]
            sumSq += d * d
        }
        return sqrt(sumSq / (nn.size - 1).toDouble())
    }

    fun sdnnRaw(nn: List<Double>): Double? {
        if (nn.size < 2) return null
        val mean = nn.sum() / nn.size.toDouble()
        var ss = 0.0
        for (v in nn) {
            val d = v - mean
            ss += d * d
        }
        return sqrt(ss / (nn.size - 1).toDouble())
    }

    fun rangeFilter(rr: List<Double>): List<Double> = rr.filter { it >= NN_MIN_MS && it <= NN_MAX_MS }

    fun rejectEctopic(nn: List<Double>): List<Double> {
        if (nn.size <= ECTOPIC_WINDOW_RADIUS) return nn
        val kept = ArrayList<Double>(nn.size)
        val neighbours = ArrayList<Double>(2 * ECTOPIC_WINDOW_RADIUS)
        for (i in nn.indices) {
            val lo = maxOf(0, i - ECTOPIC_WINDOW_RADIUS)
            val hi = minOf(nn.size - 1, i + ECTOPIC_WINDOW_RADIUS)
            neighbours.clear()
            for (j in lo..hi) {
                if (j != i) neighbours.add(nn[j])
            }
            if (neighbours.size < 2) {
                kept.add(nn[i])
                continue
            }
            val med = linearQuantile(neighbours.sorted(), 0.5)
            if (med <= 0 || abs(nn[i] - med) / med <= ECTOPIC_THRESHOLD) {
                kept.add(nn[i])
            }
        }
        return kept
    }

    fun cleanRR(rr: List<Double>): List<Double> = rejectEctopic(rangeFilter(rr))

    fun cleanRRGapAware(rr: List<Double>): CleanSeries {
        val rangedIdx = ArrayList<Int>(rr.size)
        val rangedVal = ArrayList<Double>(rr.size)
        for (i in rr.indices) {
            val v = rr[i]
            if (v >= NN_MIN_MS && v <= NN_MAX_MS) {
                rangedIdx.add(i)
                rangedVal.add(v)
            }
        }
        val keptOrig = ArrayList<Int>(rangedVal.size)
        val keptVal = ArrayList<Double>(rangedVal.size)
        if (rangedVal.size <= ECTOPIC_WINDOW_RADIUS) {
            for (k in rangedVal.indices) {
                keptOrig.add(rangedIdx[k])
                keptVal.add(rangedVal[k])
            }
        } else {
            val neighbours = ArrayList<Double>(2 * ECTOPIC_WINDOW_RADIUS)
            for (i in rangedVal.indices) {
                val lo = maxOf(0, i - ECTOPIC_WINDOW_RADIUS)
                val hi = minOf(rangedVal.size - 1, i + ECTOPIC_WINDOW_RADIUS)
                neighbours.clear()
                for (j in lo..hi) if (j != i) neighbours.add(rangedVal[j])
                val keep = when {
                    neighbours.size < 2 -> true
                    else -> {
                        val med = linearQuantile(neighbours.sorted(), 0.5)
                        med <= 0 || abs(rangedVal[i] - med) / med <= ECTOPIC_THRESHOLD
                    }
                }
                if (keep) {
                    keptOrig.add(rangedIdx[i])
                    keptVal.add(rangedVal[i])
                }
            }
        }
        val contiguous = ArrayList<Boolean>(keptVal.size)
        for (i in keptVal.indices) contiguous.add(i > 0 && keptOrig[i] == keptOrig[i - 1] + 1)
        return CleanSeries(keptVal, contiguous)
    }

    fun rmssdGapAware(nn: List<Double>, contiguous: List<Boolean>): Double? {
        require(nn.size == contiguous.size) { "nn and contiguous must be the same length" }
        var sumSq = 0.0
        var count = 0
        for (i in 1 until nn.size) {
            if (!contiguous[i]) continue
            val d = nn[i] - nn[i - 1]
            sumSq += d * d
            count += 1
        }
        return if (count < 1) null else sqrt(sumSq / count.toDouble())
    }

    fun pnn50GapAware(nn: List<Double>, contiguous: List<Boolean>): Double? {
        require(nn.size == contiguous.size) { "nn and contiguous must be the same length" }
        var nn50 = 0
        var pairs = 0
        for (i in 1 until nn.size) {
            if (!contiguous[i]) continue
            if (abs(nn[i] - nn[i - 1]) > 50.0) nn50 += 1
            pairs += 1
        }
        return if (pairs < 1) null else nn50.toDouble() / pairs.toDouble() * 100.0
    }

    fun analyzeRaw(rawRR: List<Double>, maxRejectedFraction: Double? = null): HrvResult {
        val nInput = rawRR.size
        val cleaned = cleanRRGapAware(rawRR)
        val clean = cleaned.nn
        if (clean.size < MIN_BEATS) return HrvResult.empty(nInput)
        if (maxRejectedFraction != null && nInput > 0 && 1.0 - clean.size.toDouble() / nInput.toDouble() > maxRejectedFraction) {
            return HrvResult.empty(nInput)
        }
        val rmssd = rmssdGapAware(cleaned.nn, cleaned.contiguous)
        val sdnn = sdnnRaw(clean)
        val mean = clean.sum() / clean.size.toDouble()
        val pnn50 = pnn50GapAware(cleaned.nn, cleaned.contiguous)
        return HrvResult(rmssd = rmssd, sdnn = sdnn, meanNN = mean, pnn50 = pnn50, nInput = nInput, nClean = clean.size)
    }
}
