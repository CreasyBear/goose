package com.noop.ui.today

internal object TodayDialSources {
    /** The iOS `GoosePkSampling.sampleEpochs` grid: [count] samples from [start] across [span], integer-exact. */
    fun sampleEpochs(start: Long, span: Long, count: Int): LongArray =
        LongArray(count) { i -> if (count < 2) start else start + i.toLong() * span / (count - 1) }
}
