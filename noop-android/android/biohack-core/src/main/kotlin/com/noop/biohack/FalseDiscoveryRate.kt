package com.noop.biohack

/**
 * Benjamini–Hochberg false-discovery-rate control over one family of p-values. Pure arithmetic with no dependency,
 * shared by [JournalImpactEngine] here and by the app's `EffectRanker`, so both rank against one implementation.
 */
object FalseDiscoveryRate {
    data class Correction(val adjusted: List<Double>, val rejected: List<Boolean>)

    fun benjaminiYekutieli(pValues: List<Double>, q: Double): Correction {
        if (pValues.isEmpty()) return Correction(emptyList(), emptyList())
        val harmonic = (1..pValues.size).sumOf { 1.0 / it }
        val ranked = pValues.map { if (it in 0.0..1.0) it else Double.NaN }
        return Correction(adjusted(ranked).map { minOf(1.0, harmonic * it) }, rejected(ranked, q / harmonic))
    }

    /** Step-up procedure: per input p-value (same order), whether it is rejected at false-discovery rate [q]. Ties
     *  share the verdict of the tied group; non-finite p-values are never rejected but count towards m. */
    fun rejected(pValues: List<Double>, q: Double): List<Boolean> {
        val m = pValues.size
        if (m == 0) return emptyList()
        val order = pValues.indices.sortedBy { pValues[it] }
        var cutoff = -1
        for ((pos, i) in order.withIndex()) {
            if (pValues[i].isFinite() && pValues[i] <= (pos + 1).toDouble() / m * q) cutoff = pos
        }
        val out = MutableList(m) { false }
        if (cutoff < 0) return out
        val cutP = pValues[order[cutoff]]
        for (i in pValues.indices) if (pValues[i].isFinite() && pValues[i] <= cutP) out[i] = true
        return out
    }

    /** BH-adjusted p-values (q-values), same order as the input, monotone and capped at 1. */
    fun adjusted(pValues: List<Double>): List<Double> {
        val m = pValues.size
        if (m == 0) return emptyList()
        val order = pValues.indices.sortedBy { pValues[it] }
        val out = MutableList(m) { 1.0 }
        var running = 1.0
        for (pos in m - 1 downTo 0) {
            val i = order[pos]
            if (!pValues[i].isFinite()) continue
            running = minOf(running, pValues[i] * m / (pos + 1))
            out[i] = minOf(1.0, running)
        }
        return out
    }
}
