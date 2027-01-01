package com.noop.ui.designsystem

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.*

/*
 * GoosePolarDial: polar (r, theta) only. A clockwise 24-hour horology ring with 00 at the top, perimeter arcs from
 * pre-computed spans, an open centre well with a slot, and a red scrub needle. No axis, grid or Cartesian layout.
 */

/** A span drawn on a perimeter ring; ring 0 is outermost. Inputs are pre-computed: the dial derives nothing. An
 * arc of a compound ([compoundId]) is drawn in the compound's colour, not [signal]'s. */
@Immutable data class PolarArc(val startEpochMs: Long, val endEpochMs: Long, val signal: Signal, val ring: Int = 0, val compoundId: String? = null)

/** A radial mark, such as a bedtime cutoff. */
@Immutable data class PolarMark(val epochMs: Long, val signal: Signal, val dashed: Boolean = true)

/** One biological day on a polar dial. The day may be 23 h or 25 h across a DST change. */
@Immutable
data class PolarDialSpec(
    val id: String,
    val spoken: String,
    val dayStartEpochMs: Long,
    val dayEndEpochMs: Long,
    val arcs: List<PolarArc> = emptyList(),
    val marks: List<PolarMark> = emptyList(),
    val events: List<Long> = emptyList(),
    val cursor: Long? = null,
    val scrubEnabled: Boolean = true,
    val hourLabels: Boolean = true,
    val ticksPerHour: Int = 4,
    val glow: Signal? = null,
    val glowAlpha: Float = .2f,
    val centerLabel: String? = null,
    val pinCursorOnRelease: Boolean = false,
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    val domain: LongRange get() = dayStartEpochMs..dayEndEpochMs

    companion object {
        /** The local day of [date] in [zone]: 24 h, or 23 h / 25 h on a DST transition. */
        fun biologicalDay(date: LocalDate, zone: ZoneId): LongRange =
            date.atStartOfDay(zone).toInstant().toEpochMilli()..date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

/** Screen angle in degrees: day start at -90 (top), increasing clockwise, a full turn over the day's real length. */
internal fun polarAngleDeg(epochMs: Long, start: Long, end: Long): Double {
    val span = (end - start).toDouble()
    return -90.0 + if (span <= 0) 0.0 else (epochMs - start) / span * 360.0
}

/** The instant under a pointer offset ([dx], [dy]) from the dial centre. */
internal fun polarEpochAt(dx: Float, dy: Float, start: Long, end: Long): Long {
    val degrees = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
    val turn = ((degrees + 90.0) % 360.0 + 360.0) % 360.0 / 360.0
    return start + Math.round(turn * (end - start))
}

private fun Offset.polar(degrees: Double, r: Float) = Offset(x + cos(Math.toRadians(degrees)).toFloat() * r, y + sin(Math.toRadians(degrees)).toFloat() * r)

/**
 * [wellRadius]: the open centre's radius. Null keeps `0.26` of the side with the padded, centred slot; set, the slot
 * fills a well of exactly that radius (no padding, no `centerLabel`) and lays its content out itself. It follows
 * [center] so a positional call that ends in the slot keeps compiling.
 */
@Composable
fun GoosePolarDial(
    spec: PolarDialSpec,
    modifier: Modifier = Modifier,
    syncCursor: PlotSyncCursor? = null,
    send: Send = {},
    center: Slot = {},
    wellRadius: Dp? = null,
) {
    val colors = GooseTheme.colors
    val haptic = LocalHapticFeedback.current
    val measurer = rememberTextMeasurer()
    val latest by rememberUpdatedState(spec)
    val latestSend by rememberUpdatedState(send)
    val latestSync by rememberUpdatedState(syncCursor)
    var dragged by remember(spec.id, spec.domain) { mutableStateOf<Long?>(null) }
    var lastDetent by remember { mutableLongStateOf(0L) }
    val valid = spec.dayEndEpochMs > spec.dayStartEpochMs
    fun scrubTo(epoch: Long?) {
        val quarter = 3_600_000L / latest.ticksPerHour.coerceIn(1, 12)
        val snapped = epoch?.let { snapEpoch(it, latest.dayStartEpochMs, quarter).coerceIn(latest.domain) }
        val now = SystemClock.elapsedRealtime()
        val previous = dragged
        if (snapped != null && previous != null && GooseMotion.detent(previous, snapped, now - lastDetent, true)) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            lastDetent = now
        }
        if (snapped == previous && snapped != null) return
        dragged = snapped
        latestSync?.cursorEpochMs = snapped
        latestSend(Event(latest.id, Event.Command.Scrub(snapped)))
    }
    val gesture = if (!spec.scrubEnabled || !valid) Modifier else Modifier.pointerInput(spec.id, spec.domain) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val hub = Offset(size.width / 2f, size.height / 2f)
            val radius = min(size.width, size.height) / 2f - 2.dp.toPx()
            val from = down.position - hub
            val dist = from.getDistance()
            // Only the ring scrubs: the centre well belongs to its slot, and radial motion belongs to the page.
            if (radius <= 0f || dist < radius * .55f || dist > radius + 12.dp.toPx()) return@awaitEachGesture
            var engaged: Offset? = null
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed || change.isConsumed) break
                val move = change.position - down.position
                if (move.getDistance() > slop) {
                    val radial = abs(move.x * from.x + move.y * from.y) / dist.coerceAtLeast(1f)
                    val tangential = abs(-move.x * from.y + move.y * from.x) / dist.coerceAtLeast(1f)
                    if (tangential < radial * .5f && abs(move.y) > abs(move.x)) break
                    change.consume()
                    engaged = change.position
                    break
                }
            }
            val first = engaged ?: return@awaitEachGesture
            fun at(p: Offset) = scrubTo(polarEpochAt(p.x - hub.x, p.y - hub.y, latest.dayStartEpochMs, latest.dayEndEpochMs))
            at(down.position)
            at(first)
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed || change.isConsumed) break
                    change.consume()
                    at(change.position)
                }
            } finally {
                if (latest.pinCursorOnRelease) dragged = null else scrubTo(null)
            }
        }
    }
    val reading = spec.cursor?.takeIf { valid && it in spec.domain }?.let { formatScrubClock(it, spec.zone) }
    val accessible = Modifier.semantics {
        contentDescription = spec.spoken
        reading?.let { stateDescription = it }
        if (spec.scrubEnabled && valid) customActions = listOf(
            CustomAccessibilityAction("Previous hour") { scrubTo((dragged ?: spec.cursor ?: spec.dayStartEpochMs) - 3_600_000L); true },
            CustomAccessibilityAction("Next hour") { scrubTo((dragged ?: spec.cursor ?: spec.dayStartEpochMs) + 3_600_000L); true },
            CustomAccessibilityAction("Clear cursor") { scrubTo(null); true },
        )
    }
    BoxWithConstraints(modifier.then(gesture).then(accessible), contentAlignment = Alignment.Center) {
        val well = wellRadius?.let { it * 2 } ?: (min(maxWidth.value, maxHeight.value).dp * .52f)
        Spacer(Modifier.matchParentSize().drawWithCache {
            val labels = if (!spec.hourLabels || !valid) emptyMap() else polarHourTicks(spec.dayStartEpochMs, spec.dayEndEpochMs, spec.zone)
                .mapNotNull { it.label }.associateWith { measurer.measure(it, GooseType.AxisTabular.copy(color = colors.coreMeta), softWrap = false) }
            onDrawBehind {
                val cursor = dragged ?: syncCursor?.cursorEpochMs ?: spec.cursor
                drawPolarDial(spec, colors, labels, cursor, measurer, well.toPx() / 2)
            }
        })
        Box(Modifier.size(well).clip(CircleShape).background(lerp(colors.surfaceSlab, colors.surfaceElevated, .7f), CircleShape), Alignment.Center) {
            if (wellRadius != null) {
                center()
            } else {
                Column(Modifier.fillMaxSize().padding(8.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                    Box(Modifier.weight(1f, fill = false), contentAlignment = Alignment.Center) { center() }
                    spec.centerLabel?.let { CoreText(it, size = 12, color = colors.coreMeta) }
                }
            }
        }
    }
}

/** Draw the dial. [labels] and [measurer] may be absent (widgets); then the ring carries ticks only. */
internal fun DrawScope.drawPolarDial(
    spec: PolarDialSpec,
    colors: GooseTokens,
    labels: Map<String, TextLayoutResult>,
    cursor: Long?,
    measurer: TextMeasurer?,
    wellRadius: Float = size.minDimension * .26f,
) {
    val start = spec.dayStartEpochMs
    val end = spec.dayEndEpochMs
    val radius = size.minDimension / 2 - 2.dp.toPx()
    if (end <= start || radius <= 0f) return
    val hub = center
    fun angle(t: Long) = polarAngleDeg(t, start, end)
    drawCircle(colors.surfaceInstrument, radius)
    spec.glow?.let { signal ->
        val alpha = spec.glowAlpha.coerceIn(0f, 1f)
        if (alpha > 0f) drawCircle(Brush.radialGradient(listOf(colors.signal(signal).copy(alpha = alpha), Color.Transparent), hub, radius), radius)
    }
    drawCircle(colors.coreRimOrb, radius, style = Stroke(1f))
    val arcWidth = 4.dp.toPx()
    val rings = spec.arcs.map { it.ring }.distinct()
    fun ringRadius(ring: Int) = radius - arcWidth / 2 - 2.dp.toPx() - ring * (arcWidth + 3.dp.toPx())
    rings.forEach { ring -> ringRadius(ring).takeIf { it > wellRadius }?.let { drawCircle(colors.trackSubtle, it, style = Stroke(arcWidth)) } }
    spec.arcs.forEach { arc ->
        val r = ringRadius(arc.ring)
        if (r <= wellRadius || arc.endEpochMs <= arc.startEpochMs) return@forEach
        val sweep = ((arc.endEpochMs - arc.startEpochMs).toDouble() / (end - start) * 360.0).toFloat()
        val ink = arc.compoundId?.let { GooseCompoundColors.forCompound(it, colors) } ?: colors.signal(arc.signal)
        drawArc(ink, angle(arc.startEpochMs).toFloat(), sweep, false, hub - Offset(r, r), Size(2 * r, 2 * r),
            style = Stroke(arcWidth, cap = StrokeCap.Round))
    }
    val tickOuter = ringRadius((rings.maxOrNull() ?: -1) + 1) + arcWidth / 2
    val perHour = spec.ticksPerHour.coerceIn(1, 12)
    val step = 3_600_000L / perHour
    var t = start
    while (t < end) {
        val hour = (t - start) % 3_600_000L == 0L
        val length = (if (hour) 7 else 4).dp.toPx()
        drawLine(if (hour) colors.contentPrimary else colors.coreMeta, hub.polar(angle(t), tickOuter), hub.polar(angle(t), tickOuter - length),
            if (hour) 1.25.dp.toPx() else 1f)
        t += step
    }
    val labelRadius = tickOuter - 9.dp.toPx() - 8.dp.toPx()
    val drawnLabels = if (labelRadius > wellRadius) {
        polarHourTicks(start, end, spec.zone).mapNotNull { tick -> tick.label?.let(labels::get)?.let { tick.angleDeg to it } }
    } else emptyList()
    drawnLabels.forEach { (angleDeg, layout) ->
        val at = hub.polar(angleDeg, labelRadius)
        drawText(layout, topLeft = Offset(at.x - layout.size.width / 2f, at.y - layout.size.height / 2f))
    }
    // A mark beside a numeral stops at the numeral band and resumes at the ticks; only drawn numerals split a mark.
    val bandInner = labelRadius - (drawnLabels.maxOfOrNull { it.second.size.height } ?: 0) / 2f - 2.dp.toPx()
    val tickInner = tickOuter - 7.dp.toPx()
    val halfTurnDeg = if (labelRadius > 0f) {
        Math.toDegrees(((drawnLabels.maxOfOrNull { it.second.size.width } ?: 0) / 2f + 4.dp.toPx()).toDouble() / labelRadius)
    } else 0.0
    val labelAngles = drawnLabels.map { it.first }
    val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
    spec.marks.filter { it.epochMs in spec.domain }.forEach { mark ->
        val markAngle = angle(mark.epochMs)
        polarRadialSpans(markAngle, wellRadius, radius - 2.dp.toPx(), labelAngles, bandInner, tickInner, halfTurnDeg).forEach { span ->
            drawLine(colors.signal(mark.signal).copy(alpha = .85f), hub.polar(markAngle, span.start), hub.polar(markAngle, span.endInclusive),
                1.dp.toPx(), pathEffect = if (mark.dashed) dash else null)
        }
    }
    spec.events.filter { it in spec.domain }.forEach { drawCircle(colors.signalPkCaffeine, 3.dp.toPx(), hub.polar(angle(it), tickOuter - 3.dp.toPx())) }
    val at = cursor?.takeIf { it in spec.domain } ?: return
    // The needle lives on the chapter ring only: it ends at the inner tick boundary, so it never overprints a numeral.
    drawLine(colors.coreNeedle, hub.polar(angle(at), polarNeedleInnerRadius(tickOuter, density)), hub.polar(angle(at), radius),
        GooseNeedleStroke.toPx(), cap = StrokeCap.Round)
    drawCircle(colors.coreField, 3.dp.toPx(), hub.polar(angle(at), ringRadius(0)))
    drawCircle(colors.coreNeedle, 3.dp.toPx(), hub.polar(angle(at), ringRadius(0)), style = Stroke(1.25.dp.toPx()))
    // The callout is pinned in the open band above the well (over the Pixel Goose), clear of the numerals and of the
    // well's caption; the needle no longer crosses that band, so it is never covered. A wide well pushes it toward the
    // numerals, never into the well.
    val text = measurer?.measure(formatScrubClock(at, spec.zone), GooseType.AxisTabular.copy(color = colors.contentPrimary), softWrap = false) ?: return
    val numeralInner = labelRadius - (labels.values.maxOfOrNull { it.size.height } ?: 0) / 2f
    val anchor = hub.polar(-90.0, polarCalloutRadius(numeralInner, wellRadius, text.size.height.toFloat()))
    val pad = 5.dp.toPx()
    val box = Size(text.size.width + pad * 2, text.size.height.toFloat())
    val topLeft = Offset((anchor.x - box.width / 2).coerceIn(0f, size.width - box.width), (anchor.y - box.height / 2).coerceIn(0f, size.height - box.height))
    drawRoundRect(colors.surfaceElevated, topLeft, box, CornerRadius(box.height / 2))
    drawRoundRect(colors.coreNeedle, topLeft, box, CornerRadius(box.height / 2), style = Stroke(1f))
    drawText(text, topLeft = topLeft + Offset(pad, 0f))
}
