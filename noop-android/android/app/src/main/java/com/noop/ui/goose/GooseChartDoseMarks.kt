package com.noop.ui.goose

import android.content.Context
import com.noop.ui.glossary.GooseGlossary
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkStepMarker
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.PkCompoundCatalog
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Doses drawn on a wearable time chart (Trends and a metric's history): every logged dose is a mark on
 * its day, a changed dose carries its step label ("2.5→5 mg"), and the scrub readout names that day's
 * doses. Dose marks keep their own identity (dose ids), separate from the measured points.
 */
@Immutable
internal data class ChartDoseMarks(
    val firstDay: LocalDate,
    val lastDay: LocalDate,
    val dosesByDay: Map<LocalDate, List<DoseEvent>>,
    val stepMarkers: List<PkStepMarker>,
) {
    val isEmpty: Boolean get() = dosesByDay.isEmpty()
}

/** Inclusive first and last calendar day the series covers, or null when it has no dated points. */
internal fun chartDayBounds(points: List<ChartPoint>): Pair<LocalDate, LocalDate>? {
    val first = points.firstNotNullOfOrNull { it.day ?: it.endDay } ?: return null
    val last = points.lastOrNull { (it.endDay ?: it.day) != null }?.let { it.endDay ?: it.day } ?: return null
    return if (last.isBefore(first)) null else first to last
}

internal fun groupDosesByLocalDay(doses: List<DoseEvent>, zone: ZoneId): java.util.NavigableMap<LocalDate, List<DoseEvent>> {
    val out = java.util.TreeMap<LocalDate, MutableList<DoseEvent>>()
    for (dose in doses.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })) {
        val day = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate()
        out.getOrPut(day) { ArrayList() }.add(dose)
    }
    @Suppress("UNCHECKED_CAST")
    return out as java.util.NavigableMap<LocalDate, List<DoseEvent>>
}

private suspend fun loadChartDoseMarks(
    context: Context,
    firstDay: LocalDate,
    lastDay: LocalDate,
    zone: ZoneId,
): ChartDoseMarks? = try {
    val loader = PkSnapshotLoader.create(context)
    val startSec = firstDay.atStartOfDay(zone).toEpochSecond()
    val endSec = lastDay.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
    val byDay = groupDosesByLocalDay(loader.loadDosesForWindow(startSec, endSec), zone)
    val steps = if (byDay.isEmpty()) emptyList() else {
        val windowDays = (lastDay.toEpochDay() - firstDay.toEpochDay() + 1).toInt().coerceAtLeast(1)
        loader.loadMultiWeekStepMarkers(windowDays = windowDays, endDay = lastDay, zone = zone).markers
    }
    ChartDoseMarks(firstDay, lastDay, byDay, steps)
} catch (ce: CancellationException) {
    throw ce
} catch (unreadable: Exception) {
    // An unreadable journal leaves the chart as it is today: no marks, no readout names.
    null
}

/** Loads the doses for exactly the days [series] shows; null while loading, failed, or when the series has no days. */
@Composable
internal fun rememberChartDoseMarks(series: GooseChartSeries?, zone: ZoneId): ChartDoseMarks? {
    val context = LocalContext.current
    val bounds = remember(series?.points) { series?.let { chartDayBounds(it.points) } }
    val doseRevision by com.noop.biohack.BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var marks by remember(bounds, zone) { mutableStateOf<ChartDoseMarks?>(null) }
    LaunchedEffect(bounds, zone, doseRevision) {
        val (first, last) = bounds ?: run { marks = null; return@LaunchedEffect }
        marks = loadChartDoseMarks(context.applicationContext, first, last, zone)
    }
    return marks?.takeIf { bounds != null && it.firstDay == bounds.first && it.lastDay == bounds.second }
}

/** Maps titration / dose-step markers onto [points]' horizontal `[0, 1]` domain. */
internal fun mapPkStepMarkersToChartMarkers(stepMarkers: List<PkStepMarker>, points: List<ChartPoint>): List<ChartMarker> {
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

/**
 * Adds the dose-step labels to [series] unless it already carries markers (the metric page draws its own
 * step markers from the same loader).
 */
private fun attachDoseStepMarkers(series: GooseChartSeries, marks: ChartDoseMarks?): GooseChartSeries {
    if (marks == null || marks.stepMarkers.isEmpty() || series.markers.isNotEmpty()) return series
    val chartMarkers = mapPkStepMarkersToChartMarkers(marks.stepMarkers, series.points)
    if (chartMarkers.isEmpty()) return series
    return series.copy(
        markers = chartMarkers,
    )
}

/** The doses on [day] as one readout line, e.g. "Tirzepatide 5 mg · Coffee 80 mg"; null when none. */
internal fun formatChartDoseDayLine(doses: List<DoseEvent>, maxNamed: Int = 3): String? {
    if (doses.isEmpty()) return null
    val parts = doses.take(maxNamed).map { dose ->
        val name = GooseGlossary.formatCompoundName(dose.compoundId, dose.compoundName)
        if (dose.doseUnknown) name else "$name ${DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()}"
    }
    val more = doses.size - parts.size
    return (parts + listOfNotNull(if (more > 0) "+$more more" else null)).joinToString(" · ")
}

/** Adds the doses of the scrubbed day (or bucket) to the readout so it names the date and what was taken. */
internal fun enrichReadoutWithDoses(base: ScrubReadout, point: ChartPoint, marks: ChartDoseMarks?): ScrubReadout {
    if (marks == null) return base
    val start = point.day ?: point.endDay ?: return base
    val end = point.endDay ?: start
    val doses = if (start == end) {
        marks.dosesByDay[start].orEmpty()
    } else if (marks.dosesByDay is java.util.NavigableMap<LocalDate, List<DoseEvent>>) {
        marks.dosesByDay.subMap(start, true, end, true).values.flatten()
    } else {
        marks.dosesByDay.filterKeys { !it.isBefore(start) && !it.isAfter(end) }
            .toSortedMap().values.flatten()
    }
    val line = formatChartDoseDayLine(doses) ?: return base
    if (base.contextLabel.contains(line)) return base
    return base.copy(contextLabel = if (base.contextLabel.isBlank()) line else "${base.contextLabel} · $line")
}

/** What tapping a dose mark opens: the dose itself when the day has one, otherwise that day's substances. */
sealed interface ChartDoseMarkTarget {
    data class Dose(val doseId: String, val epochDay: Long) : ChartDoseMarkTarget
    data class Day(val epochDay: Long) : ChartDoseMarkTarget
}

internal fun resolveChartDoseMarkTarget(day: LocalDate, doses: List<DoseEvent>): ChartDoseMarkTarget? = when {
    doses.isEmpty() -> null
    doses.size == 1 -> ChartDoseMarkTarget.Dose(doses.single().id, day.toEpochDay())
    else -> ChartDoseMarkTarget.Day(day.toEpochDay())
}

/** Horizontal position (0..1 of the plot) of [day] on [points], or null when the day is off the chart. */
internal fun chartDayFraction(day: LocalDate, points: List<ChartPoint>): Double? {
    val matched = points.firstOrNull { pt ->
        val s = pt.day ?: pt.endDay
        val e = pt.endDay ?: pt.day
        s != null && e != null && !day.isBefore(s) && !day.isAfter(e)
    }
    return matched?.xFraction?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
}


/**
 * The one key for the dose marks drawn on a chart, shown in its resting legend line. The marks themselves sit in a
 * lane under the plot (dots at each dose day, step labels in the marks lane), never as boxes over the data.
 */
internal const val DOSE_MARK_KEY = "Marks: doses taken"

/**
 * Adds the logged doses to [series] as markers of the shared chart: the dose-step labels (unless the series
 * already carries markers) and one tappable entry mark per dose day, keyed by epoch day.
 */
internal fun attachDoseMarks(series: GooseChartSeries, marks: ChartDoseMarks?): GooseChartSeries {
    if (marks == null || marks.isEmpty) return series
    val entries = marks.dosesByDay.mapNotNull { (day, doses) ->
        chartDayFraction(day, series.points)?.let { fraction ->
            ChartEntryMark(
                fraction = fraction,
                tapKey = day.toEpochDay().toString(),
                description = "${GooseDateFormats(is24Hour = true).weekdayDayMonth(day)}: ${formatChartDoseDayLine(doses, maxNamed = doses.size)}",
                entryIds = doses.map { canonicalChartCompoundId(it) },
            )
        }
    }
    val legend = if (entries.isEmpty()) series.restLegendText else
        listOfNotNull(series.restLegendText?.takeIf { it.isNotBlank() }, DOSE_MARK_KEY).joinToString(" · ")
    return attachDoseStepMarkers(series, marks).copy(entryMarks = entries, restLegendText = legend)
}

/** Resolves an entry mark's tap key (epoch day) to what it opens and calls [onOpen]; ignores unknown keys. */
internal fun openDoseEntryMark(tapKey: String, marks: ChartDoseMarks?, onOpen: (ChartDoseMarkTarget) -> Unit) {
    val day = tapKey.toLongOrNull()?.let(LocalDate::ofEpochDay) ?: return
    resolveChartDoseMarkTarget(day, marks?.dosesByDay?.get(day).orEmpty())?.let(onOpen)
}

private fun canonicalChartCompoundId(dose: DoseEvent): String =
    GooseGlossary.resolveCanonicalCompoundId(dose.compoundId, PkCompoundCatalog.ALL) ?: dose.compoundId.lowercase(Locale.US)
