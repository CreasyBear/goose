package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseMissing
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.instruments.drawDiagonalHatch
import java.time.Instant
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * One reading of a [GooseDayLine]. No [value]: the line breaks. [millis] are the thousandths after [at], for beats, which can share
 * a second.
 */
@Immutable
data class GooseDayLineReading(val at: Long, val value: Double?, val millis: Int = 0) {
    /** In thousandths of a second. */
    internal val moment: Long get() = at * 1_000 + millis
}

/**
 * A colour by what it is for, as `GooseColorRole` on the iPhone. The theme says which colour that is. It has the roles that a line can
 * have.
 */
enum class GooseColorRole { TextPrimary, Strain, Sleep }

private fun GooseColorRole.of(tokens: GooseTokens): Color = when (this) {
    GooseColorRole.TextPrimary -> tokens.textPrimary
    GooseColorRole.Strain -> tokens.strain
    GooseColorRole.Sleep -> tokens.sleep
}

/**
 * One line of a [GooseDayLine].
 *
 * - [name]: for the key. Two lines each need one: a colour alone says nothing.
 * - [readings]: in order of time, each as it was recorded.
 * - [colour]: white, [GooseColorRole.TextPrimary]. Strain for a session, for strain and for burned.
 * - [inSteps]: for what is added at once, such as a meal. Each value is the total from its moment on, and stands until the
 *   next one. So a long silence does not break it, nor does a strap that was off. Any other gap does.
 * - [estimatedFrom]: from here on the values are worked out, such as the battery. Give one at that moment: a silence before it
 *   is not bridged. Only these are drawn after now, at half strength. Without it the line stops at now.
 */
@Immutable
data class GooseDayLineSeries(
    val name: String?,
    val readings: List<GooseDayLineReading>,
    val colour: GooseColorRole,
    val inSteps: Boolean = false,
    val estimatedFrom: Long? = null,
)

enum class GooseDayLineHeight(internal val tall: Dp) {
    /** In a [GooseStack], under a row with its name and value. */
    Strip(44.dp),
    Plot(138.dp),

    /** Under the figure of the page. */
    Large(226.dp),
}

/**
 * A line as it is drawn: the readings that belong together, and nothing between them.
 *
 * A reading after now is drawn only where the values are worked out. See [shows]. Two readings are joined unless something
 * between them is not known: a gap, a silence that is too long, or the time from now until the values are worked out. All of it is
 * reckoned in thousandths of a second, because beats have them.
 */
internal class GooseDayLineStretches(
    line: GooseDayLineSeries,
    gaps: List<GooseNightGap>,
    longestSilence: Long,
    axis: GooseChartAxis.Clock,
    now: Long?,
) {
    /** [moment] is in thousandths of a second. */
    data class Point(val moment: Long, val value: Double) {
        val at: Long get() = Math.floorDiv(moment, 1_000L)
        val millis: Int get() = Math.floorMod(moment, 1_000L).toInt()
    }

    /** Where this line is not known: its gaps, and the moments at which it was given without a value. */
    private val unknown: List<LongRange>
    private val missing = mutableSetOf<Long>()
    val all: List<List<Point>>

    init {
        val workedOutFrom = line.estimatedFrom?.let { it * 1_000 } ?: Long.MAX_VALUE
        val present = now?.let { it * 1_000 } ?: Long.MAX_VALUE
        // A total does not change because the strap was off. Any other gap says that the total itself is not known.
        unknown = gaps.filter { !line.inSteps || it.reason != GooseMissing.NotWorn }.moments()
        val stretches = mutableListOf<List<Point>>()
        var current = mutableListOf<Point>()
        fun close() {
            if (current.isNotEmpty()) stretches.add(current)
            current = mutableListOf()
        }

        /** Until when a total stands after [held], at the latest until [next]. */
        fun stands(held: Long, next: Long): Long {
            val known = if (held >= workedOutFrom || workedOutFrom <= present) next else minOf(next, present)
            return unknown.filter { it.liesBetween(held, next) }.fold(known) { until, gap -> minOf(until, maxOf(gap.first, held)) }
        }

        /** Draws the total on to [next]. False when it is not known until there, and the line breaks. */
        fun hold(next: Long): Boolean {
            val held = current.lastOrNull()
            if (!line.inSteps || held == null) return true
            val until = stands(held.moment, next)
            if (until > held.moment) current.add(Point(until, held.value))
            return until >= next
        }

        fun isJoined(before: Long, next: Long): Boolean = when {
            unknown.any { it.liesBetween(before, next) } -> false
            before >= workedOutFrom -> true
            else -> next - before <= longestSilence * 1_000 && (next <= present || workedOutFrom <= present)
        }
        val shownReadings = line.readings.filter { it.isShown(line, axis, now) }
        shownReadings.forEach { reading ->
            val value = reading.value
            if (value == null || !value.isFinite()) missing.add(reading.moment)
        }
        for (reading in shownReadings) {
            val value = reading.value
            if (reading.moment in missing || value == null || !value.isFinite()) {
                hold(reading.moment)
                close()
                continue
            }
            val before = current.lastOrNull()
            if (before != null && !(if (line.inSteps) hold(reading.moment) else isJoined(before.moment, reading.moment))) close()
            current.add(Point(reading.moment, value))
        }
        val held = current.lastOrNull()
        if (held != null) hold(if (held.moment >= workedOutFrom) axis.end * 1_000 else minOf(axis.end * 1_000, present))
        close()
        all = stretches
    }

    /**
     * The value where the line passes [second]. Null where it does not, and where it is not known, also when the line is drawn up to
     * that very moment.
     */
    fun value(second: Long): Double? {
        val moment = second * 1_000
        if (moment in missing || unknown.any { moment in it }) return null
        val stretch = all.lastOrNull { it.first().moment <= moment } ?: return null
        val index = stretch.indexOfLast { it.moment <= moment }
        val before = stretch[index]
        if (before.moment == moment) return before.value
        val after = stretch.getOrNull(index + 1) ?: return null
        return before.value + (after.value - before.value) * (moment - before.moment).toDouble() / (after.moment - before.moment).toDouble()
    }
}

/** From its first moment to its last, in thousandths of a second. The moment at which it is over is no longer in it. */
private fun List<GooseNightGap>.moments(): List<LongRange> = filter { it.until > it.from }.map { it.from * 1_000 until it.until * 1_000 }

private fun LongRange.liesBetween(one: Long, next: Long): Boolean = first < next && last >= one

/** Whether a reading is on the plot. See [shows]. */
private fun GooseDayLineReading.isShown(line: GooseDayLineSeries, axis: GooseChartAxis.Clock, now: Long?): Boolean =
    axis.shows(moment, now, line.estimatedFrom)

/** Between two lines, so that neither label covers the other line. */
private const val LABEL_ROOM = 24.0

/**
 * The scale of a [GooseDayLine], and the values its lines stand at.
 *
 * [fixed] is for a measurement with a scale of its own. Otherwise it runs from a round number under the lowest of [values] to
 * one over the highest. The lines stand at round numbers, or at both ends of [target] where there is room for both labels:
 * [room] is the height from the lowest to the highest, in dp.
 */
@Immutable
internal class GooseDayLineScale(
    values: List<Double>,
    fixed: ClosedRange<Double>?,
    target: ClosedRange<Double>?,
    room: Double,
    labelRoom: Double = LABEL_ROOM,
) {
    val low: Double
    val high: Double

    /** Two at most. */
    val guides: List<Double>

    init {
        var least = fixed?.start ?: values.minOrNull() ?: 0.0
        var most = fixed?.endInclusive ?: values.maxOrNull() ?: 0.0
        if (most <= least) {
            // One value all day. It stands near the middle, and a scale that begins at 0 keeps its 0.
            least = if (least >= 0) maxOf(0.0, least - 3) else least - 3
            most += 3
        }
        val power = 10.0.pow(floor(log10((most - least) / 3)))
        // Counted in steps. A reading on a round number still has room for its glow, and only a scale from 0 begins at a value.
        fun under(step: Double): Double =
            if (fixed != null || least == 0.0) floor(least / step + 1e-9) else ceil(least / step - 1e-9) - 1
        fun over(step: Double): Double = floor(most / step + 1e-9) + (if (fixed == null) 1 else 0)
        val step = listOf(1, 2, 5, 10, 20).map { it * power }.firstOrNull { over(it) - under(it) <= 3 } ?: (50 * power)
        low = if (fixed == null) under(step) * step else least
        high = if (fixed == null) over(step) * step else most
        guides = if (target != null && target.start > low && target.endInclusive <= high &&
            (target.endInclusive - target.start) / (high - low) * room >= labelRoom
        ) {
            listOf(target.start, target.endInclusive)
        } else {
            listOf(1, 2).map { (under(step) + it) * step }.filter { it <= high + step * 1e-9 }
        }
    }

    /** The height of a value, from 0 to 1. */
    fun share(value: Double): Float = ((value - low) / (high - low)).toFloat()
}

/**
 * What was measured along one clock, as a line: a day, an hour, a session, or the days since a charge. The twin of
 * `GooseDayLine.swift`: same name, same parameters. A night with its sleep stages is a [GooseNightHeart].
 *
 * - [lines]: one, or two that share a unit and a scale. The first is drawn on top. Two have a key under the plot, also
 *   under a strip.
 * - [unit]: `bpm`, or `%, est. after now` where a line goes on after now. A strip leaves it to the row above it.
 * - [scale]: where the measurement has one, such as 0 to 3 for stress.
 * - [target]: a soft band.
 * - [gaps]: each breaks the line, for both lines. What is missing in one of two is a reading without a value. Where the strap
 *   was off it is hatched, "Not worn", and a line in steps goes on.
 * - [longestSilence]: in seconds. Two readings further apart are not joined: 15 minutes over a day, 30 seconds live.
 * - [valuesAtLeft]: for a line that only climbs.
 * - [now]: the present moment, on every day. Outside the clock it has no beam. A clock that lies ahead of it shows only what is
 *   worked out. A live page gives the moment of its latest reading, so that the line meets the beam with its dot.
 * - [guide]: writes a value of the scale, from the formatter.
 * - [read]: what a finger reads at a moment. Nothing there: "No reading".
 * - [emptyReason]: what stands in the middle when nothing was measured.
 * - [readEach]: for beats. The readings of the first line are then read one by one, and this says what stands at one, by its place in
 *   `readings`. [read] knows only a second, and two beats can share it. Which one a finger reaches: [GoosePlotStops].
 *
 * In a [GooseStack] the beams and the times are the stack's.
 */
@Composable
fun GooseDayLine(
    lines: List<GooseDayLineSeries>,
    unit: String,
    start: Long,
    end: Long,
    zone: ZoneId,
    guide: (Double) -> String,
    read: (Long) -> List<Pair<String, GooseShown>>,
    emptyReason: GooseMissing,
    modifier: Modifier = Modifier,
    scale: ClosedRange<Double>? = null,
    target: ClosedRange<Double>? = null,
    gaps: List<GooseNightGap> = emptyList(),
    longestSilence: Long = 900L,
    valuesAtLeft: Boolean = false,
    now: Long? = null,
    bed: Long? = null,
    height: GooseDayLineHeight = GooseDayLineHeight.Plot,
    loading: Boolean = false,
    readEach: ((Int) -> List<Pair<String, GooseShown>>)? = null,
) {
    val axis = remember(start, end, zone) { GooseChartAxis.Clock(start, end, zone) }
    val shownNow = axis.onPlot(now)
    val today = remember(now, zone) { now?.let { Instant.ofEpochSecond(it).atZone(zone).toLocalDate() } }
    val isStrip = height == GooseDayLineHeight.Strip
    val shownLines = remember(lines) { lines.take(2) }
    // One that begins at the end of the clock counts too: there nothing is known any more.
    val shownGaps = remember(gaps, start, end) { gaps.filter { it.until > start && it.from <= end } }
    val offWrist = remember(shownGaps, end) { shownGaps.filter { it.reason == GooseMissing.NotWorn && it.from < end } }
    val drawn = remember(shownLines, shownGaps, longestSilence, axis, now) {
        shownLines.map { GooseDayLineStretches(it, shownGaps, longestSilence, axis, now) }
    }
    // The page may give a new [readEach] each time, so only which readings are on the plot is remembered.
    val each = remember(shownLines, axis, now, readEach == null) {
        val line = shownLines.firstOrNull().takeIf { readEach != null }
        line?.readings?.indices?.filter { index ->
            val reading = line.readings[index]
            reading.value?.isFinite() == true && reading.isShown(line, axis, now)
        }.orEmpty()
    }
    val stops = if (readEach == null || shownLines.isEmpty()) {
        null
    } else {
        val readings = shownLines.first().readings
        GoosePlotStops(each.map { readings[it].moment }, longestSilence * 1_000, shownGaps.moments()) { stop ->
            GoosePlotReading(axis.label(GoosePlotPosition.Moment(readings[each[stop]].at), today), readEach(each[stop]))
        }
    }
    val hasReadings = drawn.any { it.all.isNotEmpty() }
    val fontScale = LocalDensity.current.fontScale
    val shown = remember(drawn, scale, target, height, fontScale) {
        val values = drawn.flatMap { line -> line.all.flatten().map { it.value } }
        val ends = if (target == null) emptyList() else listOf(target.start, target.endInclusive)
        // The top line, the times and the label of the highest line take the rest.
        GooseDayLineScale(values + ends, scale, target, height.tall.value - 56.0, labelRoom = 16.0 * fontScale + 8.0)
    }
    // Without a reading only a scale of its own has values to write. A strip has room for one.
    val guides = if (!hasReadings && scale == null) emptyList() else shown.guides.takeLast(if (isStrip) 1 else 2)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        CompositionLocalProvider(LocalGooseGuidesAtLeft provides valuesAtLeft) {
            GooseChartFrame(
                unit = if (isStrip) "" else unit,
                height = height.tall,
                axis = axis,
                guides = guides.map { GooseGuide(shown.share(it), guide(it)) },
                ticks = if (isStrip) emptyList() else remember(axis) { axis.ticks() },
                // A strip has no line above it for their names.
                beams = listOfNotNull(
                    shownNow?.let { if (isStrip) GooseBeam(GoosePlotPosition.Moment(it), GooseBeamKind.Now) else GooseBeam.now(it) },
                    bed?.let { if (isStrip) GooseBeam(GoosePlotPosition.Moment(it), GooseBeamKind.Bed) else GooseBeam.bed(it, zone) },
                ),
                read = { position ->
                    (position as? GoosePlotPosition.Moment)?.sec?.let { moment ->
                        GoosePlotReading(axis.label(position, today), if (readEach == null) read(moment) else emptyList())
                    }
                },
                emptyReason = if (hasReadings || loading) null else emptyReason,
                loading = loading,
                // `Eaten, Burned, est., kcal`
                spoken = (shownLines.mapNotNull { it.name } + unit).filter { it.isNotEmpty() }.joinToString(", "),
                stops = stops,
            ) { area ->
                Box(Modifier.fillMaxSize()) {
                    for (gap in offWrist) {
                        val from = GoosePlotPosition.Moment(maxOf(gap.from, start))
                        val until = GoosePlotPosition.Moment(minOf(gap.until, end))
                        GoosePlotGap(area, from, until, gap.reason)
                    }
                    GooseDayLines(shownLines, drawn, shown, target, area.onPlot(now), area.aheadX(now), area)
                }
            }
        }
        if (hasReadings && !loading && (shownLines.size == 2 || offWrist.isNotEmpty())) {
            GooseDayLineKeys(shownLines, unit, hasGap = offWrist.isNotEmpty())
        }
    }
}

/** The names of two lines, and what the hatching means: a short gap has no room for its words. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GooseDayLineKeys(lines: List<GooseDayLineSeries>, unit: String, hasGap: Boolean) {
    val tokens = GooseTheme.tokens
    FlowRow(
        // The reading says each name with its value, and each gap says its own words.
        Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageMargin).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        if (lines.size == 2) {
            for (line in lines) {
                // Every colour has its entry. Without a name it says what is measured.
                GooseDayLineKey(line.name ?: unit) { Spacer(Modifier.size(8.dp).background(line.colour.of(tokens), CircleShape)) }
            }
        }
        if (hasGap) {
            GooseDayLineKey(GooseMissing.NotWorn.text) {
                Spacer(
                    Modifier.size(width = 16.dp, height = 10.dp)
                        .drawBehind { drawDiagonalHatch(Offset.Zero, size, tokens.line, Color.Transparent, stepPx = 4.dp.toPx()) },
                )
            }
        }
    }
}

/** One entry of the key: a dot in the colour of its line, or the hatching of a gap. */
@Composable
private fun GooseDayLineKey(text: String, sign: @Composable () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
        sign()
        GooseText(text, GooseType.Detail)
    }
}

/** One line, ready to draw. */
private class DrawnDayLine(val path: Path, val colour: Color, val dot: Offset?)

/**
 * The band of the target, the lines, and a dot where a line meets the now beam. The first line is drawn last, so the other does
 * not cover it. The part after now begins at [aheadX], and it is not a number when there is none.
 */
@Composable
private fun GooseDayLines(
    lines: List<GooseDayLineSeries>,
    drawn: List<GooseDayLineStretches>,
    scale: GooseDayLineScale,
    target: ClosedRange<Double>?,
    now: Long?,
    aheadX: Float,
    area: GoosePlotArea,
) {
    val tokens = GooseTheme.tokens
    val ground = LocalGoosePlotGround.current ?: tokens.page
    val glow = rememberGooseGlow()
    val baseY: Float? = remember(area) { area.y(0f) }
    val ready = remember(lines, drawn, scale, now, area, glow, tokens) {
        lines.zip(drawn).asReversed().map { (line, stretches) ->
            val path = lineAlong(
                stretches.all.map { stretch -> stretch.map { Offset(area.x(GoosePlotPosition.Moment(it.at), it.millis), area.y(scale.share(it.value))) } },
            )
            val colour = line.colour.of(tokens)
            if (!path.isEmpty) glow.fill(path, colour, area.y(0f))
            DrawnDayLine(
                path = path,
                colour = colour,
                dot = nowDot(stretches, scale, now, area),
            )
        }
    }
    Spacer(
        Modifier.fillMaxSize().graphicsLayer().drawBehind {
            if (target != null) {
                val top = area.y(minOf(1f, scale.share(target.endInclusive)))
                val bottom = area.y(maxOf(0f, scale.share(target.start)))
                drawRect(tokens.textTertiary.copy(alpha = 0.17f), Offset(0f, top), Size(size.width, maxOf(0f, bottom - top)))
            }
            for (index in ready.indices) drawGooseLevels(ready[index].path, ready[index].colour, glow, aheadX, baseY)
            for (index in ready.indices) {
                val dot = ready[index].dot
                if (dot != null) drawGooseDot(dot, ready[index].colour, ground)
            }
        },
    )
}

/** Where the line passes the now beam. One that stopped before it, however little, has none: nothing was measured now. */
private fun nowDot(stretches: GooseDayLineStretches, scale: GooseDayLineScale, now: Long?, area: GoosePlotArea): Offset? {
    if (now == null) return null
    val value = stretches.value(now) ?: return null
    return Offset(area.x(GoosePlotPosition.Moment(now)), area.y(scale.share(value)))
}
