package com.noop.core

import com.noop.data.DailyMetric

/**
 * The Recovery and Strain each day shows, from the core's one answer (`read.series`). Where a day holds two, the core has
 * chosen (SHARED-037): a merge of rows on the phone takes its scores from here and chooses nothing.
 */
internal object CoreShownScores {
    /**
     * [rows] with their Recovery and Strain replaced by the core's. A day the core shows none for has none, the Recovery
     * of a night still arriving included. While the core's store is not open there is nothing to ask, and [rows] come back
     * as they are; asking whether it is open does not load the core. Blocking: off the main thread only.
     */
    fun onto(rows: List<DailyMetric>): List<DailyMetric> {
        if (rows.isEmpty() || !CoreRuntime.running) return rows
        val from = rows.minOf { it.day }
        val to = rows.maxOf { it.day }
        fun shown(metric: CoreRead.Metric) = CoreRead.series(metric, from, to).associate { it.day to it.value }
        val recovery = shown(CoreRead.Metric.Charge)
        val strain = shown(CoreRead.Metric.Effort)
        return rows.map { it.copy(recovery = recovery[it.day], strain = strain[it.day]) }
    }
}
