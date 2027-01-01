package com.noop.ui.biohack

import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.ui.designsystem.field.INTERFEROMETER_MIN_NIGHTS
import com.noop.ui.designsystem.field.InterferometerTabSeries
import com.noop.ui.designsystem.field.computeAdjustedInterferometerEffects
import java.time.LocalDate

/** Tabs for a page drawn from hand-made nights. The app's own tabs are the core's; this only fills a layout. */
internal fun fixtureImpactTabs(withOutcomes: List<PkDayBodyOutcome>, withoutOutcomes: List<PkDayBodyOutcome>): List<DoseImpactTab> {
    val nights = (withoutOutcomes + withOutcomes).sortedBy { it.dayIso }.distinctBy { it.dayIso }
    val samples = DoseImpactMetric.entries.associateWith { values(it, withOutcomes) to values(it, withoutOutcomes) }
    val adjusted = computeAdjustedInterferometerEffects(
        tabs = DoseImpactMetric.entries.map { metric ->
            val (withArr, withoutArr) = samples.getValue(metric)
            InterferometerTabSeries(
                metricKey = metric.name, withSamples = withArr, withoutSamples = withoutArr, polarity = metric.polarity,
                chronologicalSeries = nights.mapNotNull { night ->
                    values(metric, listOf(night)).firstOrNull()?.let { LocalDate.parse(night.dayIso).toEpochDay() to it }
                },
            )
        },
        minWithNights = INTERFEROMETER_MIN_NIGHTS,
    )
    return DoseImpactMetric.entries.map { metric ->
        val (withArr, withoutArr) = samples.getValue(metric)
        DoseImpactTab(metric, withArr, withoutArr, adjusted.getValue(metric.name))
    }
}

private fun values(metric: DoseImpactMetric, nights: List<PkDayBodyOutcome>): FloatArray = nights.mapNotNull {
    when (metric) {
        DoseImpactMetric.HRV -> it.hrvMs
        DoseImpactMetric.RHR -> it.restingHrBpm
        DoseImpactMetric.DEEP_SLEEP -> it.deepMinutes
    }?.toFloat()
}.toFloatArray()
