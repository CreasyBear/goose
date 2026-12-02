package com.noop.mgcore

import kotlin.math.*

data class BeatInterval(val endMs: Double, val ms: Double)
data class EcgAnalysis(val peaks: List<Double>, val intervals: List<BeatInterval>, val template: List<Double>,
                       val templateBeats: Int, val mainsHz: Double, val mainsFraction: Double?)

object EcgSignalAnalysis {
    fun analyze(buffer: EcgBuffer): EcgAnalysis {
        val x = buffer.samples
        val hz = buffer.hz
        val peaks = mutableListOf<Double>()
        val intervals = mutableListOf<BeatInterval>()
        val templates = mutableListOf<List<Double>>()
        val frequency = abs(60.0 - hz * round(60.0 / hz))
        var power = 0.0
        var mains = 0.0
        var start = 0
        while (start < x.size) {
            if (x[start] == null) { start++; continue }
            var end = start + 1
            while (end < x.size && x[end] != null) end++
            val segment = (start until end).map { x[it]!!.toDouble() }
            val baseline = segment.sorted().medianSorted()
            val polarity = if (segment.max() - baseline >= baseline - segment.min()) 1 else -1
            val y = segment.map { (it - baseline) * polarity }
            val centers = detect(y, hz)
            val times = centers.map { (it + start) * 1000.0 / hz }
            peaks.addAll(times)
            times.zipWithNext { a, b -> intervals.add(BeatInterval(b, b - a)) }
            val before = (.24 * hz).roundToInt()
            val after = (.42 * hz).roundToInt()
            for (center in centers) {
                if (center - before < 0 || center + after >= segment.lastIndex) continue
                templates.add((-before..after).map { dx ->
                    val index = center + dx
                    val left = index.toInt()
                    segment[left] + (index-left)*(segment[left+1]-segment[left]) - baseline
                })
            }
            // Whole seconds give orthogonal frequency bins. Exclude gaps and partial windows.
            for (block in segment.chunked(hz)) {
                if (block.size != hz || frequency == 0.0) continue
                val mean = block.average()
                var re = 0.0
                var im = 0.0
                block.forEachIndexed { i, raw ->
                    val v = raw - mean
                    val angle = 2 * PI * frequency * i / hz
                    re += v * cos(angle)
                    im += v * sin(angle)
                    power += v*v
                }
                mains += (if (frequency == hz / 2.0) 1 else 2) * (re*re + im*im) / hz
            }
            start = end
        }
        val template = templates.firstOrNull()?.indices?.map { i -> templates.map { it[i] }.sorted().medianSorted() }.orEmpty()
        return EcgAnalysis(peaks.toList(), intervals.toList(), template, templates.size, frequency,
            if (power > 0) (mains/power).coerceIn(0.0, 1.0) else null)
    }

    private fun detect(y: List<Double>, hz: Int): List<Double> {
        if (y.size < 3) return emptyList()
        val noise = y.map(::abs).sorted().medianSorted()
        val threshold = max(3.0 * noise, .25 * y.max())
        val indices = mutableListOf<Int>()
        for (i in 1 until y.lastIndex) {
            if (y[i] <= threshold || y[i] <= y[i-1] || y[i] < y[i+1]) continue
            val previous = indices.lastOrNull()
            if (previous == null || i - previous >= .25 * hz) indices.add(i)
            else if (y[i] > y[previous]) indices[indices.lastIndex] = i
        }
        return indices.map { i ->
            i + .5 * (y[i-1] - y[i+1]) / (y[i-1] - 2*y[i] + y[i+1])
        }
    }
}

internal fun List<Double>.medianSorted(): Double =
    (this[(size-1)/2] + this[size/2]) / 2
