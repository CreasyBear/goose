package com.noop.ui.recovery

import com.noop.analytics.VitalBands
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.vitalsInRange
import com.noop.core.CoreRead
import com.noop.core.CoreUsualRange
import com.noop.prefs.TemperatureUnit
import com.noop.ui.VitalCount
import com.noop.ui.VitalDirection
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate

/** The five measured values for one date, against the ranges returned for that same date. */
internal class MonitorVitals(
    val date: LocalDate,
    row: CoreRead.Day?,
    ranges: Map<String, CoreUsualRange.Range>,
    val temp: TemperatureUnit = TemperatureUnit.CELSIUS,
) {
    class Item(
        val metric: GooseMetricKey,
        val name: String,
        val range: CoreUsualRange.Range?,
        val evaluation: VitalBandsBridge.VitalDayEvaluation,
        val reading: CoreRead.NightReading?,
    )

    val day = row?.takeIf { it.day == date.toString() }
    val items: List<Item>

    init {
        fun item(metric: GooseMetricKey, name: String, raw: Double?, reading: CoreRead.NightReading? = null): Item {
            val value = raw?.takeIf { it.isFinite() && when (metric) {
                GooseMetricKey.SkinTemp -> !VitalBands.isAbsoluteSkinTemp(it)
                GooseMetricKey.SpO2 -> it > 0 && it <= 100
                else -> it > 0
            } }
            val range = metric.coreReadMetric?.key?.let(ranges::get)?.takeUnless {
                metric == GooseMetricKey.SkinTemp && it is CoreUsualRange.Range.Own && VitalBands.isAbsoluteSkinTemp(it.high)
            }
            return Item(metric, name, range, VitalBandsBridge.evaluate(metric, date, value, range, temp), reading)
        }
        items = listOf(
            item(GooseMetricKey.Hrv, "HRV", day?.hrv, day?.hrvReading),
            item(GooseMetricKey.RestingHr, "Resting heart rate", day?.restingHr?.toDouble(), day?.restingHrReading),
            item(GooseMetricKey.RespRate, "Breathing", day?.respRate),
            item(GooseMetricKey.SkinTemp, "Skin temperature change", day?.skinTempDev),
            item(GooseMetricKey.SpO2, "Blood oxygen", day?.spo2),
        )
    }

    val count = VitalCount(
        inside = items.count { it.evaluation.direction.inRangeOrBetter },
        assessed = items.count { it.evaluation.direction != VitalDirection.NO_DATA },
        better = items.filter { it.evaluation.direction == VitalDirection.FAVORABLE }.map { it.name },
    )

    fun summary(compact: Boolean = false): String? = with(count) {
        if (assessed == 0) return@with null
        val text = if (compact) GooseFormatter.inRange(inside, assessed) else GooseFormatter.vitalsInRange(inside, assessed)
        text + qualifier
    }
}
