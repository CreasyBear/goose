package com.noop.mg.ecg

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-JVM longitudinal 2-strip comparison engine (`:mg-core`).
 *
 * Aligns two saved Lead-I ECG strips onto a unified `-250 ms .. +450 ms` (`71` samples at `100 Hz`)
 * zero-mean median PQRST beat grid centered on R-peak (`index 25`), computes Pearson morphological
 * correlation `r`, extracts synchronized `10.0 s` (`100 Hz`) waveform preview windows, and derives
 * strictly descriptive delta copy.
 */
object EcgStripComparison {

    const val ALIGNED_HZ: Int = 100
    const val PRE_R_MS: Int = 250
    const val POST_R_MS: Int = 450
    const val ALIGNED_TEMPLATE_SAMPLES: Int = 71 // -250 ms .. +450 ms inclusive at 10 ms step
    const val ALIGNED_R_PEAK_INDEX: Int = 25
    const val PREVIEW_SECONDS: Int = 10
    const val PREVIEW_SAMPLES_100HZ: Int = PREVIEW_SECONDS * ALIGNED_HZ

    data class StripSnapshot(
        val id: String,
        val label: String,
        val capturedAtEpochSec: Long = 0L,
        val sampleRateHz: Int = ALIGNED_HZ,
        val samples: List<Int?> = emptyList(),
        val meanHrBpm: Double? = null,
        val meanRrMs: Double? = null,
        val rmssdMs: Double? = null,
        val sdnnMs: Double? = null,
        val sd1Ms: Double? = null,
        val qrsMs: Double? = null,
        val qtcMs: Double? = null,
        val templateCountsOrMv: List<Double> = emptyList(),
        val templateRIndex: Int? = null,
    )

    data class ComparisonResult(
        val baselineId: String,
        val candidateId: String,
        val baselineLabel: String,
        val candidateLabel: String,
        val hrDeltaBpm: Double?,
        val meanRrDeltaMs: Double?,
        val rmssdDeltaMs: Double?,
        val sdnnDeltaMs: Double?,
        val sd1DeltaMs: Double?,
        val qrsDeltaMs: Double?,
        val qtcDeltaMs: Double?,
        val alignedBaselineTemplate: List<Double>,
        val alignedCandidateTemplate: List<Double>,
        val rPeakAlignedIndex: Int,
        val templateCorrelationR: Double?,
        val baselinePreview10s: List<Int?>,
        val candidatePreview10s: List<Int?>,
        val summaryTakeaway: String,
    )

    fun compare(baseline: StripSnapshot, candidate: StripSnapshot): ComparisonResult {
        fun delta(base: Double?, cand: Double?): Double? =
            if (base != null && cand != null && base.isFinite() && cand.isFinite()) cand - base else null

        val hrDelta = delta(baseline.meanHrBpm, candidate.meanHrBpm)
        val rrDelta = delta(baseline.meanRrMs, candidate.meanRrMs)
        val rmssdDelta = delta(baseline.rmssdMs, candidate.rmssdMs)
        val sdnnDelta = delta(baseline.sdnnMs, candidate.sdnnMs)
        val sd1Delta = delta(baseline.sd1Ms, candidate.sd1Ms)
        val qrsDelta = delta(baseline.qrsMs, candidate.qrsMs)
        val qtcDelta = delta(baseline.qtcMs, candidate.qtcMs)

        val alignedBase = alignTemplateTo100HzWindow(
            template = baseline.templateCountsOrMv,
            sampleRateHz = baseline.sampleRateHz,
            explicitRIndex = baseline.templateRIndex,
        )
        val alignedCand = alignTemplateTo100HzWindow(
            template = candidate.templateCountsOrMv,
            sampleRateHz = candidate.sampleRateHz,
            explicitRIndex = candidate.templateRIndex,
        )

        val corr = if (alignedBase.size == ALIGNED_TEMPLATE_SAMPLES && alignedCand.size == ALIGNED_TEMPLATE_SAMPLES) {
            pearsonCorrelation(alignedBase, alignedCand)
        } else {
            null
        }

        val basePreview = extractPreview10sAt100Hz(baseline.samples, baseline.sampleRateHz)
        val candPreview = extractPreview10sAt100Hz(candidate.samples, candidate.sampleRateHz)

        val takeaway = buildSummaryTakeaway(
            hrDelta = hrDelta,
            rmssdDelta = rmssdDelta,
            corr = corr,
        )

        return ComparisonResult(
            baselineId = baseline.id,
            candidateId = candidate.id,
            baselineLabel = baseline.label,
            candidateLabel = candidate.label,
            hrDeltaBpm = hrDelta,
            meanRrDeltaMs = rrDelta,
            rmssdDeltaMs = rmssdDelta,
            sdnnDeltaMs = sdnnDelta,
            sd1DeltaMs = sd1Delta,
            qrsDeltaMs = qrsDelta,
            qtcDeltaMs = qtcDelta,
            alignedBaselineTemplate = alignedBase,
            alignedCandidateTemplate = alignedCand,
            rPeakAlignedIndex = ALIGNED_R_PEAK_INDEX,
            templateCorrelationR = corr,
            baselinePreview10s = basePreview,
            candidatePreview10s = candPreview,
            summaryTakeaway = takeaway,
        )
    }

    /**
     * Resamples a median PQRST beat template around [explicitRIndex] (or peak magnitude index when null)
     * onto `-250 ms .. +450 ms` (`71` samples at `100 Hz`) with zero-mean baseline centering.
     */
    fun alignTemplateTo100HzWindow(
        template: List<Double>,
        sampleRateHz: Int,
        explicitRIndex: Int? = null,
    ): List<Double> {
        val clean = template.filter { it.isFinite() }
        if (clean.size < 5 || sampleRateHz <= 0) return emptyList()

        val rIdx = (explicitRIndex?.takeIf { it in clean.indices })
            ?: clean.indices.maxByOrNull { abs(clean[it]) }
            ?: return emptyList()

        val hz = sampleRateHz.toDouble()
        val rawAligned = DoubleArray(ALIGNED_TEMPLATE_SAMPLES) { k ->
            val offsetSec = ((k - ALIGNED_R_PEAK_INDEX) * 10).toDouble() / 1000.0
            val srcPos = rIdx.toDouble() + offsetSec * hz
            sampleLinearClamped(clean, srcPos)
        }

        val mean = rawAligned.average()
        // Normalize raw ADC counts (nominal 1000 counts/mV) to mV-equivalent scale if template is in counts
        val maxAbs = rawAligned.maxOfOrNull { abs(it - mean) } ?: 0.0
        val unitDivisor = if (maxAbs > 25.0) 1000.0 else 1.0
        return List(ALIGNED_TEMPLATE_SAMPLES) { i -> (rawAligned[i] - mean) / unitDivisor }
    }

    internal fun pearsonCorrelation(a: List<Double>, b: List<Double>): Double? {
        if (a.size != b.size || a.size < 3) return null
        val meanA = a.average()
        val meanB = b.average()
        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (i in a.indices) {
            val da = a[i] - meanA
            val db = b[i] - meanB
            num += da * db
            denA += da * da
            denB += db * db
        }
        val denom = sqrt(denA * denB)
        if (denom <= 1e-12 || !denom.isFinite()) return null
        return (num / denom).coerceIn(-1.0, 1.0)
    }

    internal fun extractPreview10sAt100Hz(samples: List<Int?>, sampleRateHz: Int): List<Int?> {
        if (samples.isEmpty() || sampleRateHz <= 0) return emptyList()
        if (sampleRateHz == ALIGNED_HZ) {
            return if (samples.size <= PREVIEW_SAMPLES_100HZ) {
                samples.toList()
            } else {
                samples.subList(0, PREVIEW_SAMPLES_100HZ).toList()
            }
        }
        val durationSec = samples.size.toDouble() / sampleRateHz.toDouble()
        val outCount = minOf(PREVIEW_SAMPLES_100HZ, (durationSec * ALIGNED_HZ).roundToInt().coerceAtLeast(1))
        return List(outCount) { k ->
            val srcPos = (k.toDouble() / ALIGNED_HZ.toDouble()) * sampleRateHz.toDouble()
            val i0 = floor(srcPos).toInt().coerceIn(0, samples.lastIndex)
            val i1 = (i0 + 1).coerceIn(0, samples.lastIndex)
            val v0 = samples[i0]
            val v1 = samples[i1]
            if (v0 == null || v1 == null) {
                v0 ?: v1
            } else {
                val frac = srcPos - i0.toDouble()
                (v0.toDouble() + frac * (v1 - v0).toDouble()).roundToInt()
            }
        }
    }

    private fun sampleLinearClamped(values: List<Double>, pos: Double): Double {
        if (pos <= 0.0) return values.first()
        if (pos >= values.lastIndex.toDouble()) return values.last()
        val i0 = floor(pos).toInt().coerceIn(0, values.lastIndex)
        val i1 = (i0 + 1).coerceIn(0, values.lastIndex)
        val frac = pos - i0.toDouble()
        return values[i0] + frac * (values[i1] - values[i0])
    }

    private fun signedIntText(delta: Double, unit: String): String {
        val rounded = delta.roundToInt()
        return when {
            rounded > 0 -> "+$rounded $unit"
            rounded < 0 -> "−${abs(rounded)} $unit"
            else -> "0 $unit"
        }
    }

    private fun buildSummaryTakeaway(
        hrDelta: Double?,
        rmssdDelta: Double?,
        corr: Double?,
    ): String {
        val parts = ArrayList<String>(3)
        if (hrDelta != null) parts.add(signedIntText(hrDelta, "bpm"))
        if (rmssdDelta != null) parts.add("RMSSD ${signedIntText(rmssdDelta, "ms")} vs baseline")
        if (corr != null) parts.add(String.format(Locale.US, "PQRST morphology r = %.2f", corr))
        return if (parts.isEmpty()) "Select two strips with clean beats for delta comparison"
        else parts.joinToString(" · ")
    }
}
