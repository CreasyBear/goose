package com.noop.ui.biohack

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.ui.goose.ChartHit
import com.noop.ui.goose.DayWindow
import com.noop.ui.JournalCohortView
import com.noop.ui.goose.PlotX
import com.noop.ui.goose.ValueState
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.floor

internal data class JournalDisclosurePolicy(
    val isRanked: Boolean,
    val allowDistribution: Boolean,
    val showResidualReadout: Boolean,
    val effectiveView: JournalCohortView,
) {
    companion object {
        fun resolve(
            row: JournalImpactRow?,
            obsSet: JournalImpactEngine.ObservationSet,
            requestedView: JournalCohortView,
        ): JournalDisclosurePolicy {
            val minGroup = minOf(obsSet.nYes, obsSet.nNo)
            val ranked = row?.status == JournalImpactStatus.Ranked &&
                row.effectDelta != null &&
                minGroup >= JournalImpactEngine.MIN_GROUP_SIZE
            return if (ranked) {
                JournalDisclosurePolicy(
                    isRanked = true,
                    allowDistribution = true,
                    showResidualReadout = true,
                    effectiveView = requestedView,
                )
            } else {
                JournalDisclosurePolicy(
                    isRanked = false,
                    allowDistribution = false,
                    showResidualReadout = false,
                    effectiveView = JournalCohortView.TIMELINE,
                )
            }
        }
    }
}

/**
 * Pure calendar-day positions for the Journal timeline (`P2 #11`):
 * positions observations strictly by calendar date over an explicit [DayWindow], preserves
 * absent days as [ValueState.Missing] in hit-testing, and breaks line paths across any gap.
 */
internal data class JournalTimelineDays(
    val window: DayWindow,
    val observations: List<JournalImpactEngine.ObservationPoint>,
    val observationByDayIndex: Map<Int, JournalImpactEngine.ObservationPoint>,
    val contiguousDayIndexSegments: List<List<Int>>,
) {
    val canonicalCount: Int
        get() = window.dayCount

    fun dayForIndex(index: Int): LocalDate = window.start.plusDays(index.toLong())

    fun xFractionForDayIndex(index: Int): Double {
        val n = window.dayCount.coerceAtLeast(1).toDouble()
        return ((index.toDouble() + 0.5) / n).coerceIn(0.0, 1.0)
    }

    fun hitAtX(plot: PlotX, x: Double): ChartHit {
        val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
        val n = window.dayCount
        if (n <= 0) return ChartHit.OutsidePlot
        val idx = floor(u * n.toDouble()).toInt().coerceIn(0, n - 1)
        return hitAtCanonicalIndex(idx) ?: ChartHit.OutsidePlot
    }

    fun hitAtCanonicalIndex(index: Int): ChartHit? {
        if (index < 0 || index >= window.dayCount) return null
        val day = dayForIndex(index)
        val obs = observationByDayIndex[index]
        val state = if (obs != null && obs.rawValue.isFinite()) {
            ValueState.Measured(obs.rawValue)
        } else {
            ValueState.Missing
        }
        return ChartHit.DayCell(day = day, canonicalIndex = index, state = state)
    }

    companion object {
        fun build(rawObservations: List<JournalImpactEngine.ObservationPoint>): JournalTimelineDays? {
            val sorted = rawObservations
                .filter { it.rawValue.isFinite() }
                .sortedBy { it.outcomeDate }
            if (sorted.isEmpty()) return null
            val start = sorted.first().outcomeDate
            val endExcl = sorted.last().outcomeDate.plusDays(1)
            val window = DayWindow(start, endExcl)
            val byIdx = LinkedHashMap<Int, JournalImpactEngine.ObservationPoint>(sorted.size)
            for (o in sorted) {
                val idx = ChronoUnit.DAYS.between(start, o.outcomeDate).toInt()
                byIdx[idx] = o
            }
            val segments = ArrayList<MutableList<Int>>()
            var cur: MutableList<Int>? = null
            val sortedIndices = byIdx.keys.sorted()
            for (idx in sortedIndices) {
                val existing = cur
                if (existing == null) {
                    cur = mutableListOf(idx)
                } else if (idx == existing.last() + 1) {
                    existing.add(idx)
                } else {
                    segments.add(existing)
                    cur = mutableListOf(idx)
                }
            }
            cur?.let { segments.add(it) }
            return JournalTimelineDays(
                window = window,
                observations = sorted,
                observationByDayIndex = byIdx,
                contiguousDayIndexSegments = segments,
            )
        }
    }
}

internal data class QuartileStats(
    val q25: Double,
    val median: Double,
    val q75: Double,
)

internal fun computeQuartileStats(values: List<Double>): QuartileStats? {
    val sorted = values.filter { it.isFinite() }.sorted()
    if (sorted.isEmpty()) return null
    fun quantile(p: Double): Double {
        if (sorted.size == 1) return sorted[0]
        val pos = p * (sorted.size - 1)
        val lo = floor(pos).toInt().coerceIn(0, sorted.lastIndex)
        val hi = (lo + 1).coerceAtMost(sorted.lastIndex)
        val weight = pos - lo
        return sorted[lo] * (1.0 - weight) + sorted[hi] * weight
    }
    return QuartileStats(
        q25 = quantile(0.25),
        median = quantile(0.50),
        q75 = quantile(0.75),
    )
}
