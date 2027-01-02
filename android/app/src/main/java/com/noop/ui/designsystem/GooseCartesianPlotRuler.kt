package com.noop.ui.designsystem

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/*
 * The graduated bottom ruler of GooseCartesianPlot: major/minor ticks on logical time bounds, tabular labels that
 * never collide, and midnight date chips on the 36-hour scale.
 */

/** The ruler's grain: `36h` hours with midnight chips, `21d` days, `90d` weeks with month labels. */
enum class RulerScale { Hours36, Days21, Days90 }

/** A ruler tick; [mark] false is a label with no tick line of its own (iOS lays its labels apart from its ticks). */
internal data class RulerTick(
    val epochMs: Long,
    val x: Float,
    val major: Boolean,
    val label: String? = null,
    val chip: Boolean = false,
    val mark: Boolean = true,
)

private val hourFormatter = DateTimeFormatter.ofPattern("HH", Locale.US)
internal val calendarDayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val monthFormat = DateTimeFormatter.ofPattern("MMM", Locale.US)

/**
 * Tick marks aligned to wall-clock boundaries inside [domain], projected onto `[left, right]`. Labels are placed by
 * priority (date chips first, then majors left to right) and dropped when they would come within [minGapPx] of a
 * label already placed or cross the ruler's edge, so no two timestamps overlap at any width.
 */
internal fun layoutRulerTicks(
    domain: LongRange,
    scale: RulerScale,
    left: Float,
    right: Float,
    zone: ZoneId,
    minGapPx: Float,
    chipPadPx: Float = 0f,
    labelWidth: (String) -> Float,
): List<RulerTick> {
    if (domain.isEmpty() || right <= left) return emptyList()
    val projection = CartesianProjection(domain, left, right)
    val start = Instant.ofEpochMilli(domain.first).atZone(zone)
    var cursor: ZonedDateTime = when (scale) {
        RulerScale.Hours36 -> start.truncatedTo(ChronoUnit.HOURS)
        RulerScale.Days21, RulerScale.Days90 -> start.truncatedTo(ChronoUnit.DAYS)
    }
    val raw = ArrayList<RulerTick>()
    var guard = 0
    while (guard++ < 2_000) {
        val epoch = cursor.toInstant().toEpochMilli()
        if (epoch > domain.last) break
        if (epoch >= domain.first) {
            val tick = when (scale) {
                RulerScale.Hours36 -> if (cursor.hour == 0) {
                    RulerTick(epoch, projection.x(epoch), true, calendarDayFormat.format(cursor), chip = true)
                } else {
                    val major = cursor.hour % 6 == 0
                    RulerTick(epoch, projection.x(epoch), major, if (major) hourFormatter.format(cursor) else null)
                }
                RulerScale.Days21 -> {
                    val major = cursor.dayOfWeek.value == 1
                    RulerTick(epoch, projection.x(epoch), major, if (major) calendarDayFormat.format(cursor) else null)
                }
                RulerScale.Days90 -> {
                    val month = cursor.dayOfMonth == 1
                    if (month || cursor.dayOfWeek.value == 1) {
                        RulerTick(epoch, projection.x(epoch), month, if (month) monthFormat.format(cursor) else null)
                    } else null
                }
            }
            tick?.let(raw::add)
        }
        cursor = if (scale == RulerScale.Hours36) cursor.plusHours(1) else cursor.plusDays(1)
    }
    val placed = ArrayList<ClosedFloatingPointRange<Float>>()
    val kept = HashSet<Int>()
    raw.indices.sortedWith(compareBy({ !raw[it].chip }, { it })).forEach { index ->
        val label = raw[index].label ?: return@forEach
        val half = labelWidth(label) / 2 + if (raw[index].chip) chipPadPx else 0f
        val span = (raw[index].x - half)..(raw[index].x + half)
        if (span.start < left || span.endInclusive > right) return@forEach
        if (placed.any { span.start < it.endInclusive + minGapPx && span.endInclusive + minGapPx > it.start }) return@forEach
        placed.add(span)
        kept.add(index)
    }
    return raw.mapIndexed { index, tick -> if (tick.label != null && index !in kept) tick.copy(label = null, chip = false) else tick }
}

/**
 * The ruler iOS lays out for an axis format (`GooseCartesianPlotRuler.layout`) over `[0, width]`. A 3-48 h clock span:
 * a tick each local hour, a major every six with its `HH:mm`, a date chip at each local midnight. Calendar days, or a
 * longer clock span: a tick each local midnight, a major every 7 days (14 past 35 days) and at the middle day, and the
 * first, middle and last dates. Anything else: 21 even ticks with the first, middle and last instants in [format].
 * Labels are placed by priority, kept inside the ruler and dropped when they come within [minGapPx] of one placed.
 */
internal fun layoutAxisRuler(
    domain: LongRange,
    format: PlotSpec.AxisFormat,
    width: Float,
    zone: ZoneId,
    minGapPx: Float,
    chipPadPx: Float = 0f,
    labelWidth: (String) -> Float,
): List<RulerTick> {
    if (domain.last <= domain.first || width <= 0f) return emptyList()
    val projection = CartesianProjection(domain, 0f, width)
    val span = domain.last.toDouble() - domain.first
    val hour = 3_600_000.0
    val marks = ArrayList<RulerTick>()
    val candidates = ArrayList<Pair<RulerTick, Int>>()
    fun label(epochMs: Long, x: Float, priority: Int, text: String, chip: Boolean = false) =
        candidates.add(RulerTick(epochMs, x, true, text, chip, mark = false) to priority)
    val start = Instant.ofEpochMilli(domain.first).atZone(zone)
    val clock = format == PlotSpec.AxisFormat.Clock24h
    if (clock && span >= 3 * hour && span <= 48 * hour) {
        var cursor = start.truncatedTo(ChronoUnit.HOURS).let { if (it.toInstant().toEpochMilli() < domain.first) it.plusHours(1) else it }
        var guard = 0
        while (guard++ < 64) {
            val epoch = cursor.toInstant().toEpochMilli()
            if (epoch > domain.last) break
            val x = projection.x(epoch)
            val major = cursor.hour % 6 == 0
            marks.add(RulerTick(epoch, x, major))
            if (cursor.hour == 0) label(epoch, x, 0, calendarDayFormat.format(cursor), chip = true)
            else if (major) label(epoch, x, 1, formatPlotAxisLabel(epoch, domain, PlotSpec.AxisFormat.Clock24h, zone))
            cursor = cursor.plusHours(1)
        }
    } else if (format == PlotSpec.AxisFormat.CalendarDays || (clock && span > 48 * hour)) {
        val startDay = start.toLocalDate().atStartOfDay(zone)
        val days = ChronoUnit.DAYS.between(startDay, Instant.ofEpochMilli(domain.last).atZone(zone)).coerceIn(1L, 3_660L)
        val majorEvery = if (days <= 35) 7L else 14L
        val middle = domain.first + (domain.last - domain.first) / 2
        val midDay = Instant.ofEpochMilli(middle).atZone(zone).toLocalDate().atStartOfDay(zone)
        for (offset in 0..days) {
            val day = startDay.plusDays(offset)
            val epoch = day.toInstant().toEpochMilli()
            if (epoch in domain) marks.add(RulerTick(epoch, projection.x(epoch), offset % majorEvery == 0L || day == midDay))
        }
        val text = { epoch: Long -> formatPlotAxisLabel(epoch, domain, PlotSpec.AxisFormat.CalendarDays, zone) }
        val midEpoch = midDay.toInstant().toEpochMilli()
        label(domain.first, 0f, 0, text(domain.first))
        label(domain.last, width, 0, text(domain.last))
        label(midEpoch, projection.x(midEpoch), 1, text(midEpoch))
    } else {
        for (i in 0..20) marks.add(RulerTick(timeAt(i / 20.0, domain), width * i / 20, i % 5 == 0))
        val middle = timeAt(.5, domain)
        label(domain.first, 0f, 0, formatPlotAxisLabel(domain.first, domain, format, zone))
        label(domain.last, width, 0, formatPlotAxisLabel(domain.last, domain, format, zone))
        label(middle, width / 2, 1, formatPlotAxisLabel(middle, domain, format, zone))
    }
    val placed = ArrayList<ClosedFloatingPointRange<Float>>()
    val kept = candidates.withIndex().sortedWith(compareBy({ it.value.second }, { it.index })).mapNotNull { (_, candidate) ->
        val tick = candidate.first
        val text = tick.label?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val w = minOf(width, labelWidth(text) + if (tick.chip) 2 * chipPadPx else 0f)
        val left = (tick.x - w / 2).coerceIn(0f, (width - w).coerceAtLeast(0f))
        val box = left..(left + w)
        if (placed.any { box.start < it.endInclusive + minGapPx && box.endInclusive + minGapPx > it.start }) null
        else tick.also { placed.add(box) }
    }
    return marks + kept.sortedBy { it.x }
}

/** The ruler: a hairline baseline, graduated ticks, tabular labels and midnight chips below [top]. */
internal fun DrawScope.drawRuler(ticks: List<RulerTick>, top: Float, labels: Map<String, TextLayoutResult>, colors: GooseTokens) {
    drawLine(colors.coreDivider, Offset(0f, top + .5f), Offset(size.width, top + .5f), 1f)
    ticks.forEach { tick ->
        val length = (if (tick.major) 6 else 3).dp.toPx()
        val x = kotlin.math.floor(tick.x) + .5f
        if (tick.mark) drawLine(if (tick.major) colors.contentSecondary else colors.coreMeta, Offset(x, top), Offset(x, top + length), 1f)
        val layout = tick.label?.let(labels::get) ?: return@forEach
        val labelTop = top + 8.dp.toPx()
        val left = (tick.x - layout.size.width / 2f).coerceIn(0f, (size.width - layout.size.width).coerceAtLeast(0f))
        if (tick.chip) {
            val pad = 4.dp.toPx()
            val height = layout.size.height.toFloat()
            drawRoundRect(colors.surfaceElevated, Offset(left - pad, labelTop), Size(layout.size.width + pad * 2, height), CornerRadius(height / 2))
        }
        drawText(layout, topLeft = Offset(left, labelTop))
    }
}

internal fun measureMarkerLabels(markers: List<PlotSpec.VerticalMarker>, range: LongRange, measurer: TextMeasurer, colors: GooseTokens) =
    buildMap {
        markers.forEachIndexed { index, marker ->
            if (marker.epochMs !in range) return@forEachIndexed
            val label = marker.label?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            put(index, measurer.measure(label, GooseType.AxisTabular.copy(color = colors.signal(marker.signal)), softWrap = false, maxLines = 1))
        }
    }

/**
 * A lane label's ink (iOS `captionInk`): its [CompositeLaneSpec.captionColor] when it has one, else its series' hue when
 * it plots one series (not stage blocks), else the meta grey. iOS draws the grey where Android draws the lone hue.
 */
internal fun CompositeLaneSpec.captionInk(colors: GooseTokens): Color =
    captionColor ?: series.singleOrNull()?.takeIf { kind != CompositeLaneSpec.Kind.StageBlocks }?.ink(colors) ?: colors.coreMeta

/** A lane's header label ([CompositeLaneSpec.caption], else its label) in its [captionInk]; null when unlabelled. */
internal fun laneLabel(lane: CompositeLaneSpec, measurer: TextMeasurer, colors: GooseTokens): TextLayoutResult? {
    val text = lane.caption ?: lane.label
    if (text.isBlank()) return null
    return measurer.measure(text, GooseType.AxisTabular.copy(color = lane.captionInk(colors)), softWrap = false, maxLines = 1)
}

/** Vertical markers through `[top, bottom]` with their labels; `pillAtTop` labels sit on a pill in the top rail. */
internal fun DrawScope.drawVerticalMarkers(
    markers: List<PlotSpec.VerticalMarker>,
    range: LongRange,
    colors: GooseTokens,
    layouts: Map<Int, TextLayoutResult>,
    dash: PathEffect,
    top: Float,
    bottom: Float,
    railTop: Float,
    x: (Long) -> Float,
) {
    val padH = 5.dp.toPx()
    val padV = 0.5.dp.toPx()
    // The rail's pills, placed together so none covers another ([railPillLefts]): a pill a finger's width from the next
    // (`Bed` 90 minutes after `Now` on a day's chart) is nudged beside it; one that cannot fit loses its label, never
    // half of it. Keyed by marker index; a pill left out of the map draws its line only.
    val pills = markers.indices.filter { i -> markers[i].pillAtTop && markers[i].epochMs in range && layouts[i] != null }
    val pillLefts = railPillLefts(
        centers = pills.map { x(markers[it].epochMs).coerceIn(0f, size.width) },
        widths = pills.map { (layouts.getValue(it).size.width + padH * 2).coerceAtMost(size.width) },
        width = size.width,
        gap = 2.dp.toPx(),
    ).withIndex().mapNotNull { (k, left) -> left?.let { pills[k] to it } }.toMap()
    val plain = markers.indices.filter { i -> !markers[i].pillAtTop && markers[i].epochMs in range && layouts[i] != null }
    val plainLefts = railPillLefts(
        centers = plain.map { x(markers[it].epochMs).coerceIn(0f, size.width) },
        widths = plain.map { (layouts.getValue(it).size.width + padH * 2).coerceAtMost(size.width) },
        width = size.width,
        gap = 4.dp.toPx(),
    ).withIndex().mapNotNull { (k, left) -> left?.let { plain[k] to it } }.toMap()
    markers.forEachIndexed { index, marker ->
        if (marker.epochMs !in range) return@forEachIndexed
        val mx = x(marker.epochMs).coerceIn(0f, size.width)
        val color = colors.signal(marker.signal)
        val layout = layouts[index]
        val hasPill = marker.pillAtTop && layout != null && index in pillLefts
        val boxW = if (layout != null) (layout.size.width + padH * 2).coerceAtMost(size.width) else 0f
        val boxH = if (layout != null) (layout.size.height + padV * 2).coerceAtMost(size.height) else 0f
        val boxLeft = (if (marker.pillAtTop) pillLefts[index] else plainLefts[index])
            ?: (mx - boxW / 2f).coerceIn(0f, (size.width - boxW).coerceAtLeast(0f))
        val boxTop = railTop.coerceAtMost((size.height - boxH).coerceAtLeast(0f))
        val lineTop = if (hasPill) maxOf(top, boxTop + boxH + 1.dp.toPx()).coerceAtMost(bottom) else top
        drawLine(color.copy(alpha = 0.85f), Offset(mx, lineTop), Offset(mx, bottom), 1.dp.toPx(), pathEffect = if (marker.dashed) dash else null)
        if (layout == null) return@forEachIndexed
        if (marker.pillAtTop && index !in pillLefts) return@forEachIndexed
        if (!marker.pillAtTop && index !in plainLefts) return@forEachIndexed
        if (marker.pillAtTop) {
            val corner = CornerRadius(boxH / 2f, boxH / 2f)
            drawRoundRect(colors.surfaceElevated.copy(alpha = 0.92f), Offset(boxLeft, boxTop), Size(boxW, boxH), corner)
            drawRoundRect(color.copy(alpha = 0.6f), Offset(boxLeft, boxTop), Size(boxW, boxH), corner, style = Stroke(1f))
        }
        drawText(layout, topLeft = Offset(boxLeft + padH, boxTop + padV))
    }
}
