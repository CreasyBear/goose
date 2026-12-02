package com.noop.mg.ecg

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-JVM Poincaré / Lorenz R-R geometry and rhythm stability analyzer (`:mg-core`).
 *
 * Ports and extends NOOP's non-diagnostic `StrandAnalytics/RhythmScreener` geometry over R-peak
 * sample positions:
 * - Physiological R-R bounds (`250.0..2500.0 ms`) with explicit lead-off / dropout exclusion.
 * - 5-beat sliding local-median outlier tagging (`|RR[i] - localMedian| / localMedian > 0.20`)
 *   into [PairKind.NORMAL], [PairKind.PREMATURE_COUPLET], [PairKind.COMPENSATORY_PAUSE], and
 *   [PairKind.ARTIFACT].
 * - Clean NN metrics (`sdnnMs`, `rmssdMs`, `pnn50Pct`, `meanNnMs`, `minHrBpm`, `maxHrBpm`) plus
 *   Lorenz ellipse axes (`sd1Ms`, `sd2Ms`, `sd1Sd2Ratio`, `turningPointRate`).
 * - Strictly descriptive, non-diagnostic [RhythmStabilitySummary] copy.
 */
object EcgPoincareAnalysis {

    const val MIN_RR_MS: Double = 250.0
    const val MAX_RR_MS: Double = 2500.0
    const val ECTOPIC_RELATIVE_DEVIATION: Double = 0.20
    const val MIN_CLEAN_PAIRS_FOR_SUMMARY: Int = 8

    // Thresholds aligned with StrandAnalytics/RhythmScreener
    private const val TAU_RATIO: Double = 0.55
    private const val TAU_NORM_RMSSD: Double = 0.12
    private const val TAU_TURNING_POINT: Double = 0.90
    private const val TAU_ECTOPIC_FRACTION: Double = 0.04
    private const val RESPIRATORY_SD2_MIN_MS: Double = 35.0

    enum class PairKind {
        NORMAL,
        PREMATURE_COUPLET,
        COMPENSATORY_PAUSE,
        ARTIFACT,
    }

    enum class RhythmStabilitySummary(
        val headline: String,
        val detail: String,
    ) {
        TIGHT_CLUSTER(
            headline = "Tight R-R cluster",
            detail = "Tight R-R cluster · steady beat-to-beat cadence",
        ),
        RESPIRATORY_DISPERSION(
            headline = "Respiratory dispersion",
            detail = "Elongated identity-axis dispersion · respiratory modulation",
        ),
        ISOLATED_ECTOPY_PAUSE(
            headline = "Isolated step pairs",
            detail = "Steady cluster with isolated premature/pause pairs (>20% ΔR-R)",
        ),
        BROAD_SCATTER(
            headline = "Broad R-R scatter",
            detail = "Broad R-R scatter across beat pairs",
        ),
        LOW_SIGNAL_COVERAGE(
            headline = "Limited beat coverage",
            detail = "Fewer than 8 clean beat pairs",
        ),
    }

    data class PoincarePair(
        val index: Int,
        val rrNMs: Double,
        val rrNextMs: Double,
        val kind: PairKind,
    )

    data class PoincareResult(
        val rrIntervalsMs: List<Double>,
        val pairs: List<PoincarePair>,
        val cleanBeatPairCount: Int,
        val ectopicOrPausePairCount: Int,
        val artifactPairCount: Int,
        val meanNnMs: Double,
        val minHrBpm: Double,
        val maxHrBpm: Double,
        val sdnnMs: Double,
        val rmssdMs: Double,
        val pnn50Pct: Double,
        val sd1Ms: Double,
        val sd2Ms: Double,
        val sd1Sd2Ratio: Double,
        val turningPointRate: Double,
        val ectopicFraction: Double,
        val summary: RhythmStabilitySummary,
    )

    /** Extracts contiguous `null` sample dropout spans as `[startInclusive, endExclusive)` intervals. */
    fun extractLeadOffIntervals(samples: List<Int?>): List<Pair<Int, Int>> {
        if (samples.isEmpty()) return emptyList()
        val spans = ArrayList<Pair<Int, Int>>()
        var runStart = -1
        for (i in samples.indices) {
            if (samples[i] == null) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                spans.add(runStart to i)
                runStart = -1
            }
        }
        if (runStart >= 0) spans.add(runStart to samples.size)
        return spans
    }

    /** Convenience entry point taking raw nullable samples + R-peak timestamps in milliseconds. */
    fun analyzeFromSamplesAndPeaksMs(
        samples: List<Int?>,
        sampleRateHz: Int,
        peaksMs: List<Double>,
        extraLeadOffIntervals: List<Pair<Int, Int>> = emptyList(),
    ): PoincareResult {
        val safeHz = sampleRateHz.coerceAtLeast(1).toDouble()
        val peakIndices = peaksMs.filter { it.isFinite() && it >= 0.0 }.map { it * safeHz / 1000.0 }
        val leadOff = extractLeadOffIntervals(samples) + extraLeadOffIntervals
        return analyze(peakIndices = peakIndices, sampleRateHz = safeHz, leadOffIntervals = leadOff)
    }

    private data class RawInterval(
        val startSample: Double,
        val endSample: Double,
        val rrMs: Double,
        val overlapsLeadOff: Boolean,
        val inBounds: Boolean,
    )

    fun analyze(
        peakIndices: List<Double>,
        sampleRateHz: Double,
        leadOffIntervals: List<Pair<Int, Int>> = emptyList(),
    ): PoincareResult {
        if (!sampleRateHz.isFinite() || sampleRateHz <= 0.0 || peakIndices.size < 2) {
            return emptyResult()
        }

        val sortedPeaks = peakIndices
            .filter { it.isFinite() && it >= 0.0 }
            .sorted()
        if (sortedPeaks.size < 2) return emptyResult()

        val validLeadOff = leadOffIntervals.filter { (s, e) -> e > s }
        fun overlapsDropout(s0: Double, s1: Double): Boolean {
            if (validLeadOff.isEmpty()) return false
            val lo = floor(s0).toInt()
            val hi = ceil(s1).toInt()
            return validLeadOff.any { (ds, de) -> ds < hi && de > lo }
        }

        val rawIntervals = ArrayList<RawInterval>(sortedPeaks.size - 1)
        for (i in 0 until sortedPeaks.lastIndex) {
            val p0 = sortedPeaks[i]
            val p1 = sortedPeaks[i + 1]
            val rrMs = (p1 - p0) * 1000.0 / sampleRateHz
            if (!rrMs.isFinite() || rrMs <= 0.0) continue
            val leadOff = overlapsDropout(p0, p1)
            val inBounds = !leadOff && rrMs in MIN_RR_MS..MAX_RR_MS
            rawIntervals.add(RawInterval(p0, p1, rrMs, leadOff, inBounds))
        }
        if (rawIntervals.isEmpty()) return emptyResult()

        // Physiological non-dropout R-R series and mapping from raw index -> phys index
        val physRr = ArrayList<Double>(rawIntervals.size)
        val rawToPhysIdx = IntArray(rawIntervals.size) { -1 }
        for (i in rawIntervals.indices) {
            if (rawIntervals[i].inBounds) {
                rawToPhysIdx[i] = physRr.size
                physRr.add(rawIntervals[i].rrMs)
            }
        }

        // 5-beat sliding local medians over physiological R-R series
        val localMedians = DoubleArray(physRr.size) { idx ->
            val wStart = max(0, idx - 2)
            val wEnd = min(physRr.lastIndex, idx + 2)
            val window = DoubleArray(wEnd - wStart + 1) { k -> physRr[wStart + k] }
            medianInPlace(window)
        }
        val isOutlierPhys = BooleanArray(physRr.size) { idx ->
            val med = localMedians[idx]
            med > 0.0 && abs(physRr[idx] - med) / med > ECTOPIC_RELATIVE_DEVIATION
        }

        val pairs = ArrayList<PoincarePair>((rawIntervals.size - 1).coerceAtLeast(0))
        for (i in 0 until rawIntervals.lastIndex) {
            val cur = rawIntervals[i]
            val nxt = rawIntervals[i + 1]
            val contiguous = abs(nxt.startSample - cur.endSample) <= 1e-3
            if (!contiguous || cur.overlapsLeadOff || nxt.overlapsLeadOff || !cur.inBounds || !nxt.inBounds) {
                if (cur.overlapsLeadOff || nxt.overlapsLeadOff || !cur.inBounds || !nxt.inBounds) {
                    pairs.add(
                        PoincarePair(
                            index = pairs.size,
                            rrNMs = cur.rrMs.coerceIn(MIN_RR_MS, MAX_RR_MS),
                            rrNextMs = nxt.rrMs.coerceIn(MIN_RR_MS, MAX_RR_MS),
                            kind = PairKind.ARTIFACT,
                        ),
                    )
                }
                continue
            }

            val pIdxCur = rawToPhysIdx[i]
            val pIdxNxt = rawToPhysIdx[i + 1]
            val medCur = localMedians[pIdxCur]
            val medNxt = localMedians[pIdxNxt]
            val kind = when {
                cur.rrMs < (1.0 - ECTOPIC_RELATIVE_DEVIATION) * medCur -> PairKind.PREMATURE_COUPLET
                nxt.rrMs > (1.0 + ECTOPIC_RELATIVE_DEVIATION) * medNxt -> PairKind.COMPENSATORY_PAUSE
                cur.rrMs > (1.0 + ECTOPIC_RELATIVE_DEVIATION) * medCur -> PairKind.COMPENSATORY_PAUSE
                nxt.rrMs < (1.0 - ECTOPIC_RELATIVE_DEVIATION) * medNxt -> PairKind.PREMATURE_COUPLET
                else -> PairKind.NORMAL
            }
            pairs.add(
                PoincarePair(
                    index = pairs.size,
                    rrNMs = cur.rrMs,
                    rrNextMs = nxt.rrMs,
                    kind = kind,
                ),
            )
        }

        val nonArtifactPairs = pairs.filter { it.kind != PairKind.ARTIFACT }
        val ectopicOrPausePairs = nonArtifactPairs.count {
            it.kind == PairKind.PREMATURE_COUPLET || it.kind == PairKind.COMPENSATORY_PAUSE
        }
        val artifactPairs = pairs.count { it.kind == PairKind.ARTIFACT }

        if (physRr.size < 2) {
            val singleMean = physRr.firstOrNull() ?: 0.0
            val singleHr = if (singleMean > 0.0) 60_000.0 / singleMean else 0.0
            return PoincareResult(
                rrIntervalsMs = physRr,
                pairs = pairs,
                cleanBeatPairCount = 0,
                ectopicOrPausePairCount = ectopicOrPausePairs,
                artifactPairCount = artifactPairs,
                meanNnMs = singleMean,
                minHrBpm = singleHr,
                maxHrBpm = singleHr,
                sdnnMs = 0.0,
                rmssdMs = 0.0,
                pnn50Pct = 0.0,
                sd1Ms = 0.0,
                sd2Ms = 0.0,
                sd1Sd2Ratio = 0.0,
                turningPointRate = 0.0,
                ectopicFraction = 0.0,
                summary = RhythmStabilitySummary.LOW_SIGNAL_COVERAGE,
            )
        }

        // Raw whole-series stats (needed to distinguish choppy broad scatter from isolated ectopy)
        val rawTp = computeTurningPointRate(physRr)
        val outlierCount = isOutlierPhys.count { it }
        val ectFraction = outlierCount.toDouble() / physRr.size.toDouble()
        val rawStats = computeSeriesStats(physRr)
        val rawNormRmssd = if (rawStats.meanMs > 0.0) rawStats.rmssdMs / rawStats.meanMs else 0.0
        val isBroadChoppyScatter =
            rawStats.sd1Sd2Ratio >= TAU_RATIO &&
                rawNormRmssd >= TAU_NORM_RMSSD &&
                rawTp >= TAU_TURNING_POINT

        // Clean NN series: reject >20% local-median ectopy/pauses unless the whole series is choppy broad scatter
        val cleanNn = if (isBroadChoppyScatter) {
            physRr
        } else {
            val filtered = physRr.filterIndexed { idx, _ -> !isOutlierPhys[idx] }
            if (filtered.size >= 2) filtered else physRr
        }

        // Clean consecutive diffs (only across intervals that were adjacent in rawIntervals without dropouts/outliers)
        val cleanAdjacentDiffs = ArrayList<Double>()
        for (i in 0 until rawIntervals.lastIndex) {
            val curIdx = rawToPhysIdx[i]
            val nxtIdx = rawToPhysIdx[i + 1]
            if (curIdx < 0 || nxtIdx < 0) continue
            val contiguous = abs(rawIntervals[i + 1].startSample - rawIntervals[i].endSample) <= 1e-3
            if (!contiguous) continue
            if (!isBroadChoppyScatter && (isOutlierPhys[curIdx] || isOutlierPhys[nxtIdx])) continue
            cleanAdjacentDiffs.add(physRr[nxtIdx] - physRr[curIdx])
        }

        val stats = computeSeriesStats(cleanNn, cleanAdjacentDiffs.takeIf { it.isNotEmpty() })
        val cleanPairCount = nonArtifactPairs.count { it.kind == PairKind.NORMAL }
        val summary = when {
            nonArtifactPairs.size < MIN_CLEAN_PAIRS_FOR_SUMMARY -> RhythmStabilitySummary.LOW_SIGNAL_COVERAGE
            isBroadChoppyScatter -> RhythmStabilitySummary.BROAD_SCATTER
            (ectFraction >= TAU_ECTOPIC_FRACTION || ectopicOrPausePairs > 0) && rawTp < TAU_TURNING_POINT ->
                RhythmStabilitySummary.ISOLATED_ECTOPY_PAUSE
            stats.sd2Ms >= RESPIRATORY_SD2_MIN_MS && stats.sd1Sd2Ratio < TAU_RATIO ->
                RhythmStabilitySummary.RESPIRATORY_DISPERSION
            else -> RhythmStabilitySummary.TIGHT_CLUSTER
        }

        return PoincareResult(
            rrIntervalsMs = physRr,
            pairs = pairs,
            cleanBeatPairCount = cleanPairCount,
            ectopicOrPausePairCount = ectopicOrPausePairs,
            artifactPairCount = artifactPairs,
            meanNnMs = stats.meanMs,
            minHrBpm = stats.minHrBpm,
            maxHrBpm = stats.maxHrBpm,
            sdnnMs = stats.sdnnMs,
            rmssdMs = stats.rmssdMs,
            pnn50Pct = stats.pnn50Pct,
            sd1Ms = stats.sd1Ms,
            sd2Ms = stats.sd2Ms,
            sd1Sd2Ratio = stats.sd1Sd2Ratio,
            turningPointRate = rawTp,
            ectopicFraction = ectFraction,
            summary = summary,
        )
    }

    private data class SeriesStats(
        val meanMs: Double,
        val minHrBpm: Double,
        val maxHrBpm: Double,
        val sdnnMs: Double,
        val rmssdMs: Double,
        val pnn50Pct: Double,
        val sd1Ms: Double,
        val sd2Ms: Double,
        val sd1Sd2Ratio: Double,
    )

    private fun computeSeriesStats(
        nn: List<Double>,
        explicitDiffs: List<Double>? = null,
    ): SeriesStats {
        if (nn.isEmpty()) return SeriesStats(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val mean = nn.sum() / nn.size.toDouble()
        val minNn = nn.minOrNull() ?: mean
        val maxNn = nn.maxOrNull() ?: mean
        val minHr = if (maxNn > 0.0) 60_000.0 / maxNn else 0.0
        val maxHr = if (minNn > 0.0) 60_000.0 / minNn else 0.0

        val sdnn = if (nn.size >= 2) {
            val sumSq = nn.sumOf { d -> (d - mean) * (d - mean) }
            sqrt(sumSq / (nn.size - 1).toDouble())
        } else 0.0

        val diffs = explicitDiffs ?: if (nn.size >= 2) {
            List(nn.size - 1) { i -> nn[i + 1] - nn[i] }
        } else emptyList()

        val rmssd = if (diffs.isNotEmpty()) {
            sqrt(diffs.sumOf { it * it } / diffs.size.toDouble())
        } else 0.0

        val pnn50 = if (diffs.isNotEmpty()) {
            100.0 * diffs.count { abs(it) > 50.0 }.toDouble() / diffs.size.toDouble()
        } else 0.0

        val sd1 = rmssd / sqrt(2.0)
        val sd2 = sqrt(max(0.0, 2.0 * sdnn * sdnn - sd1 * sd1))
        val ratio = if (sd2 > 1e-6) sd1 / sd2 else 0.0

        return SeriesStats(
            meanMs = mean,
            minHrBpm = minHr,
            maxHrBpm = maxHr,
            sdnnMs = sdnn,
            rmssdMs = rmssd,
            pnn50Pct = pnn50,
            sd1Ms = sd1,
            sd2Ms = sd2,
            sd1Sd2Ratio = ratio,
        )
    }

    /** Normalized turning-point rate (interior direction flips divided by 2/3 random-walk expectation). */
    internal fun computeTurningPointRate(nn: List<Double>): Double {
        if (nn.size < 3) return 0.0
        var turns = 0
        for (i in 1 until nn.lastIndex) {
            val a = nn[i] - nn[i - 1]
            val b = nn[i + 1] - nn[i]
            if (a * b < 0.0) turns++
        }
        val interior = (nn.size - 2).toDouble()
        if (interior <= 0.0) return 0.0
        return (turns.toDouble() / interior) / (2.0 / 3.0)
    }

    private fun medianInPlace(arr: DoubleArray): Double {
        if (arr.isEmpty()) return 0.0
        arr.sort()
        val mid = arr.size / 2
        return if (arr.size % 2 == 1) arr[mid] else 0.5 * (arr[mid - 1] + arr[mid])
    }

    private fun emptyResult(): PoincareResult = PoincareResult(
        rrIntervalsMs = emptyList(),
        pairs = emptyList(),
        cleanBeatPairCount = 0,
        ectopicOrPausePairCount = 0,
        artifactPairCount = 0,
        meanNnMs = 0.0,
        minHrBpm = 0.0,
        maxHrBpm = 0.0,
        sdnnMs = 0.0,
        rmssdMs = 0.0,
        pnn50Pct = 0.0,
        sd1Ms = 0.0,
        sd2Ms = 0.0,
        sd1Sd2Ratio = 0.0,
        turningPointRate = 0.0,
        ectopicFraction = 0.0,
        summary = RhythmStabilitySummary.LOW_SIGNAL_COVERAGE,
    )
}
