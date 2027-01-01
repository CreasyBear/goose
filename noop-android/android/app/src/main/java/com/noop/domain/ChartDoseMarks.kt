package com.noop.domain

import com.noop.biohack.DoseEvent
import com.noop.biohack.PkStepMarker
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.ClinicalCatalog
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Doses drawn on a wearable time chart: pure domain calculations, zero Android/Compose imports.
 */
data class ChartDoseMarks(
    val firstDay: LocalDate,
    val lastDay: LocalDate,
    val dosesByDay: Map<LocalDate, List<DoseEvent>>,
    val stepMarkers: List<PkStepMarker>,
) {
    val isEmpty: Boolean get() = dosesByDay.isEmpty()
}

/** Inclusive first and last calendar day the series covers, or null when it has no dated points. */
fun chartDayBounds(points: List<ChartPoint>): Pair<LocalDate, LocalDate>? {
    val first = points.firstNotNullOfOrNull { it.day ?: it.endDay } ?: return null
    val last = points.lastOrNull { (it.endDay ?: it.day) != null }?.let { it.endDay ?: it.day } ?: return null
    return if (last.isBefore(first)) null else first to last
}

fun groupDosesByLocalDay(doses: List<DoseEvent>, zone: ZoneId): java.util.NavigableMap<LocalDate, List<DoseEvent>> {
    val out = java.util.TreeMap<LocalDate, MutableList<DoseEvent>>()
    for (dose in doses.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })) {
        val day = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate()
        out.getOrPut(day) { ArrayList() }.add(dose)
    }
    @Suppress("UNCHECKED_CAST")
    return out as java.util.NavigableMap<LocalDate, List<DoseEvent>>
}

/** Maps titration / dose-step markers onto [points]' horizontal `[0, 1]` domain. */
fun mapPkStepMarkersToChartMarkers(stepMarkers: List<PkStepMarker>, points: List<ChartPoint>): List<ChartMarker> {
    if (stepMarkers.isEmpty() || points.isEmpty()) return emptyList()
    val firstDay = points.firstNotNullOfOrNull { it.day ?: it.endDay }
    val lastDay = points.lastOrNull { (it.endDay ?: it.day) != null }?.let { it.endDay ?: it.day }
    val spanDays = if (firstDay != null && lastDay != null) (lastDay.toEpochDay() - firstDay.toEpochDay()).coerceAtLeast(1L).toDouble() else null

    return stepMarkers.mapNotNull { marker ->
        val day = try { LocalDate.parse(marker.dayIso) } catch (_: Throwable) { return@mapNotNull null }
        val matchedPt = points.firstOrNull { pt ->
            val s = pt.day ?: pt.endDay
            val e = pt.endDay ?: pt.day
            s != null && e != null && !day.isBefore(s) && !day.isAfter(e)
        }
        val fraction = matchedPt?.xFraction ?: run {
            if (firstDay == null || lastDay == null || spanDays == null || day.isBefore(firstDay) || day.isAfter(lastDay)) return@mapNotNull null
            ((day.toEpochDay() - firstDay.toEpochDay()).toDouble() / spanDays).coerceIn(0.0, 1.0)
        }
        if (!fraction.isFinite()) return@mapNotNull null
        ChartMarker(fraction.coerceIn(0.0, 1.0), marker.epochSec, label = marker.shortLabel, detailText = marker.detailLabel, isWarning = marker.isWarning)
    }
}

private fun attachDoseStepMarkers(series: GooseChartSeries, marks: ChartDoseMarks?): GooseChartSeries {
    if (marks == null || marks.stepMarkers.isEmpty() || series.markers.isNotEmpty()) return series
    val chartMarkers = mapPkStepMarkersToChartMarkers(marks.stepMarkers, series.points)
    if (chartMarkers.isEmpty()) return series
    return series.copy(markers = chartMarkers)
}

/** The doses on [day] as one readout line, e.g. "Tirzepatide 5 mg · Coffee 80 mg"; null when none. */
fun formatChartDoseDayLine(doses: List<DoseEvent>, maxNamed: Int = 3): String? {
    if (doses.isEmpty()) return null
    val parts = doses.take(maxNamed).map { dose ->
        val name = formatCompoundDisplayName(dose.compoundId, dose.compoundName)
        if (dose.doseUnknown) name else "$name ${GooseFormatter.amount(dose.doseAmount, dose.doseUnit).text}"
    }
    val more = doses.size - parts.size
    return (parts + listOfNotNull(if (more > 0) "+$more more" else null)).joinToString(" · ")
}

/** What tapping a dose mark opens: the dose itself when the day has one, otherwise that day's substances. */
sealed interface ChartDoseMarkTarget {
    data class Dose(val doseId: String, val epochDay: Long) : ChartDoseMarkTarget
    data class Day(val epochDay: Long) : ChartDoseMarkTarget
}

fun resolveChartDoseMarkTarget(day: LocalDate, doses: List<DoseEvent>): ChartDoseMarkTarget? = when {
    doses.isEmpty() -> null
    doses.size == 1 -> ChartDoseMarkTarget.Dose(doses.single().id, day.toEpochDay())
    else -> ChartDoseMarkTarget.Day(day.toEpochDay())
}

/** Horizontal position (0..1 of the plot) of [day] on [points], or null when the day is off the chart. */
fun chartDayFraction(day: LocalDate, points: List<ChartPoint>): Double? {
    val matched = points.firstOrNull { pt ->
        val s = pt.day ?: pt.endDay
        val e = pt.endDay ?: pt.day
        s != null && e != null && !day.isBefore(s) && !day.isAfter(e)
    }
    return matched?.xFraction?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
}

const val DOSE_MARK_KEY = "Marks: doses taken"

private val fallbackWeekdayDayMonthFmt = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)

fun attachDoseMarks(
    series: GooseChartSeries,
    marks: ChartDoseMarks?,
    formatDayLabel: (LocalDate) -> String = { it.format(fallbackWeekdayDayMonthFmt) },
): GooseChartSeries {
    if (marks == null || marks.isEmpty) return series
    val entries = marks.dosesByDay.mapNotNull { (day, doses) ->
        chartDayFraction(day, series.points)?.let { fraction ->
            ChartEntryMark(
                fraction = fraction,
                tapKey = day.toEpochDay().toString(),
                description = "${formatDayLabel(day)}: ${formatChartDoseDayLine(doses, maxNamed = doses.size)}",
                entryIds = doses.map { canonicalChartCompoundId(it) },
            )
        }
    }
    val legend = if (entries.isEmpty()) series.restLegendText else
        listOfNotNull(series.restLegendText?.takeIf { it.isNotBlank() }, DOSE_MARK_KEY).joinToString(" · ")
    return attachDoseStepMarkers(series, marks).copy(entryMarks = entries, restLegendText = legend)
}

/** Resolves an entry mark's tap key (epoch day) to what it opens and calls [onOpen]; ignores unknown keys. */
fun openDoseEntryMark(tapKey: String, marks: ChartDoseMarks?, onOpen: (ChartDoseMarkTarget) -> Unit) {
    val day = tapKey.toLongOrNull()?.let(LocalDate::ofEpochDay) ?: return
    resolveChartDoseMarkTarget(day, marks?.dosesByDay?.get(day).orEmpty())?.let(onOpen)
}

private fun canonicalChartCompoundId(dose: DoseEvent): String =
    resolveCanonicalCompoundId(dose.compoundId, ClinicalCatalog.ALL) ?: dose.compoundId.lowercase(Locale.US)
