package com.noop.mgcore

import kotlin.math.abs
import kotlin.math.sqrt

data class AgreementReading(val id: String, val matched: Int, val ecgCount: Int, val opticalCount: Int,
                            val successivePairs: Int, val rmssdDifferenceMs: Double?) {
    val total get() = ecgCount + opticalCount
    val unmatchedRate: Double? get() = if (total > 0) (total - 2*matched).toDouble()/total else null
    val eligible get() = rmssdDifferenceMs?.isFinite() == true && successivePairs in 3 until matched &&
        matched <= minOf(ecgCount,opticalCount) && matched >= 0.8 * maxOf(ecgCount,opticalCount)
}

data class PooledAgreement(val n: Int, val meanDifferenceMs: Double?, val standardErrorMs: Double?)

object EcgAgreement {
    const val LABEL = "Within-device cross-modal agreement"

    /** Both streams must use the same origin. An endpoint must be unique in both search windows.
     * Require 80% coverage of each stream and three independently observed successor differences. */
    fun compare(id: String, ecg: List<BeatInterval>, optical: List<BeatInterval>, toleranceMs: Double,
                wholeSecondBins: Boolean = false): AgreementReading {
        require(toleranceMs.isFinite() && toleranceMs >= 0)
        if ((ecg + optical).any { !it.endMs.isFinite() || !it.ms.isFinite() || it.ms <= 0 })
            return AgreementReading(id,0,ecg.size,optical.size,0,null)
        val left = ecg.sortedBy { it.endMs }
        val right = optical.sortedBy { it.endMs }
        var matches = 0
        var pairs = 0
        var ecgSquares = 0.0
        var opticalSquares = 0.0
        var previousE = -2
        var previousO = -2
        for ((e, beat) in left.withIndex()) {
            val o = right.indices.singleOrNull { abs(beat.endMs-right[it].endMs) <= toleranceMs } ?: continue
            if (left.count { abs(it.endMs-right[o].endMs) <= toleranceMs } != 1) continue
            if (previousE == e-1 && previousO == o-1) {
                val elapsed = beat.endMs-left[e-1].endMs
                // A whole-second bin has no subsecond phase. For unique bilateral matches the ECG
                // endpoints also bound the optical span. Withhold a difference if its RR cannot span it.
                val opticalElapsed = right[o].endMs-right[o-1].endMs
                val opticalSuccessor = if (wholeSecondBins) {
                    opticalElapsed == 1000.0 && abs(elapsed-right[o].ms) < 50
                } else abs(opticalElapsed-right[o].ms) < 5
                if (abs(elapsed-beat.ms) < 5 && opticalSuccessor) {
                    val de = beat.ms-left[e-1].ms
                    val dr = right[o].ms-right[o-1].ms
                    ecgSquares += de*de
                    opticalSquares += dr*dr
                    pairs++
                }
            }
            previousE = e
            previousO = o
            matches++
        }
        val delta = if (pairs > 0) sqrt(opticalSquares/pairs)-sqrt(ecgSquares/pairs) else null
        val reading = AgreementReading(id,matches,left.size,right.size,pairs,delta)
        return if (reading.eligible) reading else reading.copy(rmssdDifferenceMs=null)
    }

    fun pool(readings: List<AgreementReading>): PooledAgreement {
        val values = readings.filter { it.eligible }.distinctBy { it.id }.map { it.rmssdDifferenceMs!! }
        if (values.size < 10) return PooledAgreement(values.size,null,null)
        val scale = values.maxOf(::abs)
        if (scale == 0.0) return PooledAgreement(values.size,0.0,0.0)
        val normalized = values.map { it/scale }
        val mean = normalized.average()
        val se = sqrt(normalized.sumOf { (it-mean)*(it-mean) } / ((values.size-1.0)*values.size))
        return PooledAgreement(values.size, mean*scale, se*scale)
    }
}
