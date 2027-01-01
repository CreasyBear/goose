package com.noop.ui.designsystem

import com.noop.domain.GooseSessionClocks

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.pk.DoseUnit
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * What a composite plot reads and places as words: the reading at the needle (its time, each lane's value by the lane's
 * own formatter and instant rule), axis label formatting and the rail's pills. Pure functions, on the host JVM; no drawing.
 */


internal fun formatPlotAxisLabel(
    epochMs: Long,
    domain: LongRange,
    axisFormat: PlotSpec.AxisFormat,
    zone: ZoneId = GooseSessionClocks.current().zone,
): String = when (axisFormat) {
    PlotSpec.AxisFormat.Clock24h -> com.noop.domain.GooseClockText.of(Instant.ofEpochMilli(epochMs).atZone(zone).toLocalTime())
    is PlotSpec.AxisFormat.RelativeHours -> {
        val diffHours = ((epochMs - axisFormat.originEpochMs) / 3_600_000.0).roundToInt()
        when {
            diffHours == 0 -> "0h"
            diffHours > 0 -> "+${diffHours}h"
            else -> "${diffHours}h"
        }
    }
    PlotSpec.AxisFormat.CalendarDays -> calendarDayFormat.format(Instant.ofEpochMilli(epochMs).atZone(zone))
    PlotSpec.AxisFormat.MinutesSeconds -> {
        val totalSec = ((epochMs - domain.first) / 1000L).coerceAtLeast(0L)
        "%d:%02d".format(Locale.US, totalSec / 60L, totalSec % 60L)
    }
    is PlotSpec.AxisFormat.Exposure -> {
        val safeScale = if (axisFormat.scale.isFinite() && axisFormat.scale > 0.0) axisFormat.scale else 1.0
        val level = epochMs * safeScale
        levelReadout(level, axisFormat.unit, estimated = false)?.text ?: "${GooseLevelFormat.level(level)} ${axisFormat.unit}".trim()
    }
}

/**
 * A level in the unit an old plot names, whole, by the one rule both phones share: its number and its unit move together, so
 * 0.0042 mg is `4.2 µg` and never `4.2 mg`. Null for a unit no level has, such as `%`.
 */
internal fun levelReadout(level: Double, unitLabel: String, estimated: Boolean = true): GooseReadout? {
    if (unitLabel == "g/dL") return GooseFormatter.bloodAlcohol(level, estimated)
    val unit = DoseUnit.entries.firstOrNull { it.symbol == unitLabel } ?: return null
    return GooseFormatter.level(level, unit, estimated)
}

/** The plot's own number for a lane with no [CompositeLaneSpec.valueFormat]: whole from 10, else one decimal. */
private fun formatReading(value: Double): String =
    if (abs(value) >= 10) "%.0f".format(Locale.US, value) else "%.1f".format(Locale.US, value)

/**
 * The value a reading reads from [samples] (sorted by time) at [cursor], by [reading]:
 *  - [CompositeLaneSpec.ScrubReading.NearerSample]: [sampleAtCursor]'s sample, exactly as every plot has read.
 *  - [CompositeLaneSpec.ScrubReading.Linear]: an exact hit is that sample (when finite); between the two samples around
 *    the cursor, the value linear between them at the cursor's own instant, under [sampleAtCursor]'s guards (both
 *    readings, one source and unit, no gap between them) plus both finite. Nothing outside the samples. The iPhone's
 *    `CorePlotTrace.value(in:at:domain:reading:)`.
 */
internal fun valueAtCursor(
    samples: List<PlotSpec.Sample>,
    cursor: Long,
    gaps: List<LongRange>,
    reading: CompositeLaneSpec.ScrubReading,
): Double? {
    if (reading == CompositeLaneSpec.ScrubReading.NearerSample) return sampleAtCursor(samples, cursor, gaps)?.value
    val index = samples.binarySearchBy(cursor) { it.epochMs }
    if (index >= 0) return samples[index].value?.takeIf { it.isFinite() }
    val right = -index - 1
    val before = samples.getOrNull(right - 1) ?: return null
    val after = samples.getOrNull(right) ?: return null
    val a = before.value?.takeIf { it.isFinite() } ?: return null
    val b = after.value?.takeIf { it.isFinite() } ?: return null
    if (before.source != after.source || before.unit != after.unit || after.epochMs <= before.epochMs) return null
    if (gaps.any { it.first <= after.epochMs && it.last >= before.epochMs }) return null
    val f = (cursor - before.epochMs).toDouble() / (after.epochMs - before.epochMs).toDouble()
    return a + (b - a) * f
}

/**
 * The callout and accessibility reading at [cursor]: time, then each charted lane's value or an honest dash, joined by
 * [CompositePlotSpec.readoutSeparator]. Each lane is read by its own [CompositeLaneSpec.scrubReading] and printed by
 * its own [CompositeLaneSpec.valueFormat] (the plot's own number when it has none). Stage lanes are not read.
 * [primaries] are each lane's [CompositeLaneSpec.readSeries] sorted by time.
 */
internal fun compositeReading(
    spec: CompositePlotSpec,
    cursor: Long,
    primaries: List<List<PlotSpec.Sample>> = readSeries(spec, spec.lanes.map { lane -> lane.series.map { s -> s.samples.sortedBy { it.epochMs } } }),
    clock: ((Long) -> String)? = null,
): String {
    val readsAClock = spec.axisFormat == PlotSpec.AxisFormat.Clock24h || (spec.axisFormat == null && spec.scale == RulerScale.Hours36)
    // [clock] (the phone's 12 or 24 hour time) where the plot reads its time as a clock and asks for the phone's
    // ([CompositePlotSpec.readingClockFollowsPhone]); every other plot prints its own `HH:mm` or day as before.
    val phone = clock?.takeIf { spec.readingClockFollowsPhone && readsAClock }
    val time = phone?.invoke(cursor)
        ?: spec.axisFormat?.let { formatPlotAxisLabel(cursor, spec.domain, it, spec.zone) }
        ?: if (spec.scale == RulerScale.Hours36) formatScrubClock(cursor, spec.zone)
        else formatPlotAxisLabel(cursor, spec.domain, PlotSpec.AxisFormat.CalendarDays, spec.zone)
    return (listOf(time) + compositeReadingClauses(spec, cursor, primaries)).joinToString(spec.readoutSeparator)
}

/**
 * The reading's clauses after its time, one per charted lane (stage lanes are not read): the lane's label, then its
 * value by its own [CompositeLaneSpec.valueFormat] and [CompositeLaneSpec.scrubReading] (or an honest dash), then its
 * unit. A lane that [CompositeLaneSpec.readsEverySeries] prints each series' value in that sample's own unit, joined
 * by the plot's separator, and is left out when none has one. A card that prints the reading in its own header (the
 * Doses chart) joins its own time to these, so the header and the plot's callout read one string.
 */
internal fun compositeReadingClauses(
    spec: CompositePlotSpec,
    cursor: Long,
    primaries: List<List<PlotSpec.Sample>> = readSeries(spec, spec.lanes.map { lane -> lane.series.map { s -> s.samples.sortedBy { it.epochMs } } }),
): List<String> {
    val space = if (spec.keepsClausesWhole) "\u00A0" else " "
    fun printsZero(number: String) = number.all { it == '0' || it == '.' }
    val focusedId = spec.focusedSeriesId?.takeIf { it.isNotBlank() }
    val laneIndices = spec.lanes.indices
        .filter { spec.lanes[it].hasData && !spec.lanes[it].kind.isStage }
        .let { indices ->
            if (focusedId == null) indices
            else indices.sortedBy { index -> if (spec.lanes[index].series.any { it.seriesId == focusedId }) 0 else 1 }
        }
    return laneIndices.mapNotNull { index ->
        val lane = spec.lanes[index]
        if (lane.readsEverySeries) {
            val orderedSeries = if (focusedId == null) lane.series
            else lane.series.sortedBy { s -> if (s.seriesId == focusedId) 0 else 1 }
            val values = orderedSeries.mapNotNull { series ->
                val sorted = series.samples.sortedBy { it.epochMs }
                val value = valueAtCursor(sorted, cursor, spec.gaps, lane.scrubReading) ?: return@mapNotNull null
                val number = lane.valueFormat?.invoke(value) ?: formatReading(value)
                if (spec.omitsZeroReadings && printsZero(number)) return@mapNotNull null
                val unit = sorted.firstOrNull { it.value != null }?.unit.orEmpty()
                if (unit.isBlank()) number else "$number$space$unit"
            }
            if (values.isEmpty()) return@mapNotNull null
            val joined = values.joinToString(spec.readoutSeparator)
            return@mapNotNull if (lane.label.isBlank()) joined else "${lane.label}$space$joined"
        }
        val value = valueAtCursor(primaries[index], cursor, spec.gaps, lane.scrubReading)
        val number = value?.let { lane.valueFormat?.invoke(it) ?: formatReading(it) }
        // A chart of levels lists only what prints above zero ([CompositePlotSpec.omitsZeroReadings]), and a lane with no
        // value at the needle is left out there too rather than printed as `—`: an unknown is not a measurement, and the
        // iPhone's readout leaves such a lane out.
        if (spec.omitsZeroReadings && (number == null || printsZero(number))) return@mapNotNull null
        listOfNotNull(lane.label.takeIf { it.isNotBlank() }, number ?: "—", lane.unit.takeIf { value != null && it.isNotBlank() })
            .joinToString(space)
    }
}

/** Each lane's [CompositeLaneSpec.readSeries] from its [sorted] series (the first when that index is out of range). */
internal fun readSeries(spec: CompositePlotSpec, sorted: List<List<List<PlotSpec.Sample>>>): List<List<PlotSpec.Sample>> {
    val focusedId = spec.focusedSeriesId?.takeIf { it.isNotBlank() }
    return sorted.mapIndexed { index, series ->
        val lane = spec.lanes[index]
        val focusedIdx = focusedId?.let { id -> lane.series.indexOfFirst { it.seriesId == id } }?.takeIf { it >= 0 }
        series.getOrNull(focusedIdx ?: lane.readSeries) ?: series.firstOrNull().orEmpty()
    }
}

/**
 * Where each top-rail pill starts, so no pill covers another: pills of [widths] centred on [centers] (in drawing
 * order, any order of time) inside `[0, width]`, at least [gap] apart. Each starts centred on its marker, clamped to
 * the rail; one that would cover the pill before it (in time) moves right beside it; a run pushed past the right edge
 * moves back left as a block. When the pills cannot all fit, the latest in time loses its label (null) and the rest are
 * placed again: a marker's line always draws, its label is whole or absent, never cut. The iPhone's chart places its
 * rail pills by the same rule (`GooseCartesianPlotRenderers.railPillLefts`).
 */
internal fun railPillLefts(centers: List<Float>, widths: List<Float>, width: Float, gap: Float): List<Float?> {
    require(centers.size == widths.size)
    val kept = centers.indices.sortedWith(compareBy<Int> { centers[it] }.thenBy { it }).toMutableList()
    while (kept.isNotEmpty()) {
        val lefts = FloatArray(kept.size)
        var edge = Float.NEGATIVE_INFINITY
        kept.forEachIndexed { k, i ->
            val wanted = (centers[i] - widths[i] / 2f).coerceIn(0f, (width - widths[i]).coerceAtLeast(0f))
            lefts[k] = if (edge == Float.NEGATIVE_INFINITY) wanted else maxOf(wanted, edge + gap)
            edge = lefts[k] + widths[i]
        }
        var limit = width
        for (k in kept.indices.reversed()) {
            val i = kept[k]
            lefts[k] = minOf(lefts[k], limit - widths[i])
            limit = lefts[k] - gap
        }
        if (lefts.isEmpty() || lefts[0] >= -0.5f) {
            val out = arrayOfNulls<Float>(centers.size)
            kept.forEachIndexed { k, i -> out[i] = maxOf(0f, lefts[k]) }
            return out.toList()
        }
        kept.removeAt(kept.lastIndex)
    }
    return List(centers.size) { null }
}
