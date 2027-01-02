package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

data class VitalPoint(val atMs: Long, val value: Double?)
data class StressRead(
    val source: String,
    val mean: Double? = null,
    val note: String = "",
    val levels: List<VitalPoint> = emptyList(),
    val heart: List<List<VitalPoint>> = emptyList(),
    val bpm: Int? = null,
    val hrv: String? = null,
    val hrvMs: Double? = null,
    val liveLink: Boolean = false,
    val retry: Boolean = false,
    val sample: Boolean = false,
    val pacer: BreathRead? = null,
    val timeZone: ZoneId? = null,
)
enum class StressPageIntent { Breathe, Retry, Live }

/** Empty buckets are part of the clock axis even when only heart rate was recorded. */
internal class VitalTimeAxis(points: List<VitalPoint>, zone: ZoneId) {
    private val start = points.minOf { it.atMs }
    private val end = points.maxOf { it.atMs }
    private val span = end - start
    private val format = DateTimeFormatter.ofPattern(if (span < 120_000) "HH:mm:ss" else "HH:mm", Locale.US).withZone(zone)
    val labels = (if (span == 0L) listOf(start) else listOf(start, start + span / 2, end))
        .map { format.format(Instant.ofEpochMilli(it)) }

    fun fraction(atMs: Long) = if (span == 0L) 0.5f else (atMs - start).toFloat() / span
}

@Composable
internal fun VitalTrace(segments: List<List<VitalPoint>>, time: VitalTimeAxis, stress: Boolean = false) {
    val values = segments.flatten().mapNotNull { it.value?.takeIf(Double::isFinite) }
    if (values.isEmpty()) return
    val ticks = if (stress) listOf(3, 2, 1, 0) else {
        val bottom = (floor((values.min() - 2) / 5).toInt() * 5).coerceAtLeast(0)
        val step = (ceil((values.max() + 2 - bottom) / 10).toInt() * 5).coerceAtLeast(5)
        listOf(bottom + 2 * step, bottom + step, bottom)
    }
    val tokens = GooseTheme.tokens
    val gutter = with(LocalDensity.current) { 36.sp.toDp() }
    val halfLine = with(LocalDensity.current) { 8.sp.toDp() }
    Column(Modifier.fillMaxWidth().testTag(if (stress) "stress.plot" else "heart.plot")) {
        Row(Modifier.fillMaxWidth().height(112.dp + halfLine * 2)) {
            Canvas(Modifier.weight(1f).fillMaxHeight().padding(vertical = halfLine)) {
                for (i in ticks.indices) {
                    val y = size.height * i / ticks.lastIndex
                    drawLine(tokens.line, Offset(0f, y), Offset(size.width, y))
                }
                drawLine(tokens.line, Offset(center.x, 0f), Offset(center.x, size.height))
                segments.forEach { segment ->
                    var previous: Offset? = null
                    var previousMs = 0L
                    segment.forEach { point ->
                        val next = point.value?.takeIf(Double::isFinite)?.let {
                            val y = (ticks.first() - it) / (ticks.first() - ticks.last())
                            Offset(size.width * time.fraction(point.atMs), size.height * y.toFloat())
                        }
                        if (next != null) {
                            val before = previous
                            // A day point covers one hour. Missing hours and separate live stretches stay blank.
                            if (before == null || point.atMs - previousMs > 3_600_000L) drawCircle(tokens.textPrimary, 2.dp.toPx(), next)
                            else drawLine(tokens.textPrimary, before, next, 2.dp.toPx())
                        }
                        previous = next
                        previousMs = point.atMs
                    }
                }
            }
            Column(Modifier.width(gutter).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End) {
                ticks.forEach { GooseText(it.toString(), GooseType.Axis, color = tokens.textSecondary) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(end = gutter, top = 4.dp),
            horizontalArrangement = if (time.labels.size == 1) Arrangement.Center else Arrangement.SpaceBetween) {
            time.labels.forEach { GooseText(it, GooseType.Axis, color = tokens.textSecondary) }
        }
    }
}

@Composable
fun StressPage(read: StressRead, send: (StressPageIntent) -> Unit) {
    GooseText(read.source, GooseType.Body, color = GooseTheme.tokens.textSecondary)
    GooseText("Average stress while awake", GooseType.RowTitle)
    VitalFigure(read.mean?.let { String.format(java.util.Locale.US, "%.1f", it) }, "/ 3", "stress.mean")
    GooseText(read.note, GooseType.Body)
    val hasStress = read.levels.any { it.value?.isFinite() == true }
    val hasHeart = read.heart.any { part -> part.any { it.value?.isFinite() == true } }
    if ((hasStress || hasHeart) && read.timeZone != null) {
        val time = VitalTimeAxis(read.levels + read.heart.flatten(), read.timeZone)
        if (hasStress) {
            GooseText("Stress · 0–3", GooseType.SectionTitle)
            VitalTrace(listOf(read.levels), time, stress = true)
        }
        if (hasHeart) {
            GooseText("Heart rate · bpm", GooseType.SectionTitle)
            VitalTrace(read.heart, time)
        }
        GooseText("Gaps show missing readings or scores. During activity, heart rate may be recorded without a stress score.",
            GooseType.Detail, color = GooseTheme.tokens.textSecondary)
    }
    VitalLink("Breathing") { send(StressPageIntent.Breathe) }
    if (read.retry) VitalLink("Try again") { send(StressPageIntent.Retry) }
    if (read.liveLink) VitalLink("Live heart rate") { send(StressPageIntent.Live) }
}
