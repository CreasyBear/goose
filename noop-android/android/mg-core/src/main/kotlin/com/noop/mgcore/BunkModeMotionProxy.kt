package com.noop.mgcore

import kotlin.math.*

data class WristGravity(val second: Long, val x: Double, val y: Double, val z: Double)
data class SleepEpoch(val start: Long, val endExclusive: Long)
data class MotionNight(val samples: Int, val rmsG: Double, val xVariance: Double, val yVariance: Double,
                       val zVariance: Double, val swellBandRmsG: Double?, val stillFraction: Double, val classification: String)

object BunkModeMotionProxy {
    const val LABEL = "CAND · WRIST MOTION PROXY"

    /** Units are g. Subtract each 30-second window's mean orientation before pooling axis variance. */
    fun summarize(samples: List<WristGravity>, epochs: List<SleepEpoch>): MotionNight? {
        var n = 0
        val variance = DoubleArray(3)
        var still = 0
        var pairs = 0
        var bandPower = 0.0
        var completeWindows = 0
        val sorted = epochs.sortedBy { it.start }
        var e = 0
        val groups = samples.distinctBy { it.second }.sortedBy { it.second }.mapNotNull { sample ->
            while (e < sorted.size && sample.second >= sorted[e].endExclusive) e++
            val epoch = sorted.getOrNull(e) ?: return@mapNotNull null
            if (sample.second < epoch.start) null else (e to (sample.second-epoch.start)/30) to sample
        }.groupBy({ it.first }, { it.second })
        for (block in groups.values) {
            if (block.size < 2) continue
            val mean = doubleArrayOf(block.map { it.x }.average(), block.map { it.y }.average(), block.map { it.z }.average())
            for (s in block) {
                val a = doubleArrayOf(s.x, s.y, s.z)
                for (i in a.indices) variance[i] += (a[i]-mean[i])*(a[i]-mean[i])
            }
            // At 1 Hz, bins 2..6 of a contiguous 30 s window span periods of 5..15 s.
            if (block.size == 30 && block.last().second - block.first().second == 29L) {
                for (axis in listOf(WristGravity::x, WristGravity::y, WristGravity::z)) {
                    for (bin in 2..6) {
                        var re = 0.0
                        var im = 0.0
                        for ((j, sample) in block.withIndex()) {
                            val phase = 2 * PI * bin * j / block.size
                            re += axis(sample) * cos(phase)
                            im += axis(sample) * sin(phase)
                        }
                        bandPower += 2 * (re * re + im * im) / (block.size * block.size)
                    }
                }
                completeWindows++
            }
            n += block.size
            block.zipWithNext { a,b ->
                if (b.second == a.second+1) {
                    val dx = b.x-a.x
                    val dy = b.y-a.y
                    val dz = b.z-a.z
                    if (dx*dx + dy*dy + dz*dz < .02*.02) still++
                    pairs++
                }
            }
        }
        if (pairs == 0) return null
        val rms = sqrt(variance.sum()/n)
        val fraction = still.toDouble()/pairs
        val label = when {
            rms < .025 && fraction >= .85 -> "Anchor-like"
            rms >= .05 && fraction < .65 -> "Underway-like"
            else -> "Mixed"
        }
        return MotionNight(n, rms, variance[0]/n, variance[1]/n, variance[2]/n, if (completeWindows == 0) null else sqrt(bandPower/completeWindows), fraction, label)
    }
}
