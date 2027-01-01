package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

/**
 * One reading of a [GooseTrendLaneView]. Several may share a place: around a dose, each dose has one on each of its nights.
 * [at] is a day, or a night counted from a dose. A lane has one or the other, and never a moment. [shown] is the value as it is
 * written, or why there is none; `NotWorn` hatches the day. [value] is where it stands on the lane's scale. It counts only when
 * [shown] is a value.
 */
@Immutable
data class GooseTrendDay(val at: GoosePlotPosition, val shown: GooseShown, val value: Double) {
    /** Nothing for a day without a reading, whatever [value] says. */
    val reading: Double? get() = value.takeIf { shown.withReason() is GooseShown.Value && it.isFinite() }
}

/**
 * One end of a scale: the number, and how the formatter writes it. Percent and hours keep their sign, `98%` and `6h`. Any
 * other unit is left out, because the value above the strip has it: `95` for HRV.
 */
@Immutable
data class GooseTrendEnd(val value: Double, val label: GooseReadout)

@Immutable
sealed interface GooseTrendColour {
    data object White : GooseTrendColour
    data class Domain(val colour: Color) : GooseTrendColour

    /** Recovery only: the line takes the colour of each band it runs through. */
    data object Bands : GooseTrendColour
}

/**
 * One place of a lane, with everything that was read there. [count] is the day or the night as a number: the next one is 1 more.
 * [isNotWorn]: the strap was off every time.
 */
internal data class GooseTrendPlace(val at: GoosePlotPosition, val count: Long, val readings: Int, val isNotWorn: Boolean)

/** The average as the lines that may be drawn. */
internal object GooseTrendLines {
    /** Every place in [days] once, from the first to the last. */
    fun places(days: List<GooseTrendDay>): List<GooseTrendPlace> =
        days.groupBy { it.at }.mapNotNull { (at, here) ->
            number(at)?.let { count ->
                GooseTrendPlace(
                    at, count, readings = here.count { it.reading != null },
                    isNotWorn = here.all { it.shown == GooseShown.Missing(GooseMissing.NotWorn) },
                )
            }
        }.sortedBy { it.count }

    /**
     * How much there is of what `least` asks for. Over days it is the days with a reading, however many each of them has. Around
     * a dose each night has an average of its own, so it is the readings of the night with the most.
     */
    fun have(places: List<GooseTrendPlace>, aroundDose: Boolean): Int =
        if (aroundDose) places.maxOfOrNull { it.readings } ?: 0 else places.count { it.readings > 0 }

    /**
     * The average in runs of places that follow each other. A place with fewer readings than [least], without an average, or
     * left out ends a run, so nothing is ever drawn across it. A run also ends before each place in [startsAnew].
     */
    fun runs(
        places: List<GooseTrendPlace>,
        average: Map<GoosePlotPosition, Double>,
        startsAnew: Set<GoosePlotPosition> = emptySet(),
        least: Int = 1,
    ): List<List<Pair<GoosePlotPosition, Double>>> {
        val runs = mutableListOf<MutableList<Pair<GoosePlotPosition, Double>>>()
        var before: Long? = null
        for (place in places) {
            if (place.readings < max(1, least)) continue
            val mean = average[place.at]
            if (mean == null || !mean.isFinite()) continue
            if (before != null && before + 1 == place.count && place.at !in startsAnew) {
                runs.last().add(place.at to mean)
            } else {
                runs.add(mutableListOf(place.at to mean))
            }
            before = place.count
        }
        return runs
    }

    /** Side by side places that were not worn, as one stretch. */
    fun notWorn(places: List<GooseTrendPlace>): List<Pair<GooseTrendPlace, GooseTrendPlace>> {
        val stretches = mutableListOf<Pair<GooseTrendPlace, GooseTrendPlace>>()
        places.filter { it.isNotWorn }.forEach { place ->
            val last = stretches.lastOrNull()
            if (last != null && last.second.count + 1 == place.count) {
                stretches[stretches.lastIndex] = last.first to place
            } else {
                stretches.add(place to place)
            }
        }
        return stretches
    }

    /** Null for a moment. */
    private fun number(at: GoosePlotPosition): Long? = when (at) {
        is GoosePlotPosition.Day -> at.day.toEpochDay()
        is GoosePlotPosition.Night -> at.night.toLong()
        is GoosePlotPosition.Moment -> null
    }

    /** A run of Recovery, as x and score, cut where it goes from one band to the next. Each piece begins where the one before it ends. */
    fun bands(run: List<Pair<Float, Double>>): List<List<Pair<Float, Double>>> {
        val pieces = mutableListOf<MutableList<Pair<Float, Double>>>()
        run.zipWithNext().forEach { (from, to) ->
            val cuts = listOf(GooseRecoveryBands.MIDDLE_FROM, GooseRecoveryBands.GOOD_FROM)
                .filter { min(from.second, to.second) < it && it < max(from.second, to.second) }
                .map { (it - from.second) / (to.second - from.second) }
                .sorted()
            var begin = from
            (cuts + 1.0).forEach { share ->
                val end = from.first + (to.first - from.first) * share.toFloat() to from.second + (to.second - from.second) * share
                val last = pieces.lastOrNull()
                if (last != null && band(last) == band(listOf(begin, end))) last.add(end) else pieces.add(mutableListOf(begin, end))
                begin = end
            }
        }
        return pieces
    }

    /** The band of a piece: 2 is high. It is read in the middle of its first step, because both its ends may lie on an edge. */
    private fun band(piece: List<Pair<Float, Double>>): Int {
        val score = middle(piece)
        return if (score >= GooseRecoveryBands.GOOD_FROM) 2 else if (score >= GooseRecoveryBands.MIDDLE_FROM) 1 else 0
    }

    fun middle(piece: List<Pair<Float, Double>>): Double = (piece[0].second + piece[1].second) / 2.0
}

/** The height of the lowest reading, as a share of the plot. */
private const val FLOOR = 0.1f

/** A flat average stops this far short of the edge of its last column, so its round end stands clear of the mark. */
private val ClearOfMark = 3.dp

/**
 * One measurement over weeks, or over the nights around a dose: its name and value, and a strip under them. The twin of
 * `GooseTrendLaneView.swift`: same name, same parameters. The core's `GooseTrendLane` is the measurement; this is the part that
 * draws one.
 *
 * - [shown]: the value of the page's day. For a step or two periods, their difference.
 * - [days]: every day of the range, or every night around the dose, so that its axis is the stack's. A place without a reading
 *   says why.
 * - [today]: the day of the app's one clock. A date far from it has its year.
 * - [average]: the 7-day average on each day, or the average of each night, from places with a reading only. The caller works it
 *   out. For a step it is the average of the whole side, the same on every day of it.
 * - [usual]: the user's own range. Nothing while there is none.
 * - [guide]: a faint line for what is expected of everyone, where there is no usual range: 95 for blood oxygen.
 * - [scaleLow], [scaleHigh]: every reading lies between them.
 * - [open]: the measurement's page. Without it there is no chevron.
 * - [detail]: the line under the name: `63%, then 72%`.
 * - [height]: 44 in a list of lanes, 138 for two that are read against each other, 226 alone on a page.
 * - [guides]: at 138 and 226, up to two lines across with their values. `at` is 0 at [scaleLow] and 1 at [scaleHigh]. They stand
 *   in place of the numbers of the two ends. Where they do not fit, the key under the plot has them.
 * - [startsAnew]: the line ends before each of these places. The first day after a step.
 * - [least]: how many days with a reading the average needs, 7. Around a dose, how many readings each night needs, 3.
 *
 * The beams, the mark and the dates are those of the [GooseStack] it stands in, also when it stands there alone. A finger reads
 * a day here. On nights around a dose the page gives the reading, through the stack's `read`: the night, its average and how
 * many nights that rests on.
 */
@Composable
fun GooseTrendLaneView(
    name: String,
    shown: GooseShown,
    days: List<GooseTrendDay>,
    today: LocalDate,
    average: Map<GoosePlotPosition, Double>,
    scaleLow: GooseTrendEnd,
    scaleHigh: GooseTrendEnd,
    colour: GooseTrendColour,
    modifier: Modifier = Modifier,
    usual: GooseTrack.Band? = null,
    open: (() -> Unit)? = null,
    guide: Double? = null,
    detail: String? = null,
    height: GooseDayLineHeight = GooseDayLineHeight.Strip,
    guides: List<GooseGuide> = emptyList(),
    startsAnew: Set<GoosePlotPosition> = emptySet(),
    least: Int = 7,
) {
    val places = remember(days) { GooseTrendLines.places(days) }
    // A strip has no room for a line with its value.
    val across = if (height == GooseDayLineHeight.Strip) emptyList() else guides.take(2)
    Column(modifier.fillMaxWidth()) {
        GooseListRow(
            title = name,
            kind = if (open == null) GooseRowKind.Reading(shown) else GooseRowKind.Value(shown),
            modifier = Modifier.padding(horizontal = GooseSpacing.PageMargin),
            detail = detail,
            open = open,
        )
        val first = places.firstOrNull()?.at
        val last = places.lastOrNull()?.at
        val range = when {
            first is GoosePlotPosition.Day && last is GoosePlotPosition.Day -> GooseChartAxis.Days(first.day, last.day)
            first is GoosePlotPosition.Night && last is GoosePlotPosition.Night -> GooseChartAxis.Nights(first.night, last.night)
            else -> null
        }
        // Nothing was given, so there is no range. The frame still says why. It has no place that a finger could read, so it leaves
        // the finger of its stack alone.
        val axis = range ?: GooseChartAxis.Nights(0, 0)
        val stack = LocalGooseStackPlace.current.takeIf { range != null }
        val isNights = axis is GooseChartAxis.Nights
        val have = GooseTrendLines.have(places, aroundDose = isNights)
        val isLoading = have == 0 && (shown == GooseShown.Loading || days.any { it.shown == GooseShown.Loading })
        val few = when {
            have >= least -> null
            isNights -> GooseMissing.TooFewDoseNights(have, least)
            else -> GooseMissing.TooFewNights(have, least)
        }
        val line = 16.dp * LocalDensity.current.fontScale
        val shownGuides = across.map { GooseGuide(at = FLOOR + (1f - FLOOR) * it.at, label = it.label) }
        // In very large text the lowest number needs more.
        val tall = maxOf(height.tall, line * 2 + GooseSpacing.S8)
        var fit by remember { mutableStateOf(GooseGuideFit()) }
        // `Lines at 50% and 70%`
        val linesAt = remember(across) {
            GooseFormatter.linesAt(across.sortedBy { it.at }.map { GooseReadout(listOf(GooseReadoutPart(it.label))) })
        }
        // It keeps its room, so nothing moves when the readings come.
        Box(if (have > 0) Modifier else Modifier.alpha(0f).clearAndSetSemantics {}) {
            TrendLegend(
                few, missingUnit(shown, days, scaleHigh), hasHatching = places.any { it.isNotWorn },
                scaleHigh.takeIf { across.isEmpty() }, line,
            )
        }
        CompositionLocalProvider(LocalGooseStackPlace provides stack) {
            GooseChartFrame(
                unit = "",
                height = tall,
                axis = axis,
                // Without a reading there is no scale either.
                guides = if (have == 0) emptyList() else shownGuides.withoutNumbers(),
                read = (axis as? GooseChartAxis.Days)?.let {
                    { position: GoosePlotPosition -> dayReading(name, days, position, today) }
                },
                // With no reading at all: why the value itself has none, else that there are no nights.
                emptyReason = if (have == 0 && !isLoading) (shown.withReason() as? GooseShown.Missing)?.reason ?: GooseMissing.NoNights else null,
                loading = isLoading,
                spoken = name,
            ) { area ->
                TrendStrip(
                    area, days, places, average, usual, guide, scaleLow, scaleHigh, colour,
                    isStrip = height == GooseDayLineHeight.Strip, startsAnew,
                    leastHere = if (isNights) least else 1,
                    few = few != null,
                    guides = shownGuides,
                    fit = fit,
                    measured = { fit = it },
                    line = with(LocalDensity.current) { line.toPx() },
                )
            }
        }
        if (have > 0 && across.isNotEmpty()) {
            // Outside GooseChartFrame so GoosePlotReader's overlay never blocks TalkBack from hearing the guide values.
            Box(Modifier.semantics { contentDescription = linesAt })
        }
        if (have > 0 && across.isNotEmpty() && fit.isInKey) {
            GooseGuideKeyEntry(
                linesAt,
                Modifier.padding(horizontal = GooseSpacing.PageMargin).padding(top = GooseSpacing.S8).clearAndSetSemantics {},
            )
        }
    }
}

/** The unit of the two ends, where neither they nor the value of the row have it: `ms`, on a day without a reading. */
private fun missingUnit(shown: GooseShown, days: List<GooseTrendDay>, scaleHigh: GooseTrendEnd): String? {
    if (shown.withReason() is GooseShown.Value || scaleHigh.label.parts.any { it.unit != null }) return null
    val written = days.firstOrNull { it.reading != null }?.shown as? GooseShown.Value
    return written?.readout?.parts?.firstOrNull()?.unit
}

private fun dayReading(name: String, days: List<GooseTrendDay>, position: GoosePlotPosition, today: LocalDate): GoosePlotReading? {
    val here = days.filter { it.at == position }
    if (position !is GoosePlotPosition.Day || here.isEmpty()) return null
    return GoosePlotReading(GooseFormatter.shortDate(position.day, today), here.map { name to it.shown.withReason() })
}

/**
 * The line over the strip: what has to be said about it, and the highest number of its scale. They stand here and not in the
 * strip, so no reading runs behind them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrendLegend(tooFew: GooseMissing?, unit: String?, hasHatching: Boolean, scaleHigh: GooseTrendEnd?, line: Dp) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageMargin).heightIn(min = if (scaleHigh == null) 0.dp else line),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        verticalAlignment = Alignment.Bottom,
    ) {
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            if (tooFew != null) GooseText(tooFew.text, GooseType.Axis)
            if (unit != null) GooseText(unit, GooseType.Axis, Modifier.clearAndSetSemantics {})
            if (hasHatching) GooseNotWornKey(GooseType.Axis)
        }
        if (scaleHigh != null) {
            GooseText(scaleHigh.label, GooseType.Axis, Modifier.clearAndSetSemantics {}, color = GooseTheme.tokens.textTertiary)
        }
    }
}

@Composable
private fun TrendStrip(
    area: GoosePlotArea,
    days: List<GooseTrendDay>,
    places: List<GooseTrendPlace>,
    average: Map<GoosePlotPosition, Double>,
    usual: GooseTrack.Band?,
    guide: Double?,
    scaleLow: GooseTrendEnd,
    scaleHigh: GooseTrendEnd,
    colour: GooseTrendColour,
    isStrip: Boolean,
    startsAnew: Set<GoosePlotPosition>,
    leastHere: Int,
    few: Boolean,
    guides: List<GooseGuide>,
    fit: GooseGuideFit,
    measured: (GooseGuideFit) -> Unit,
    line: Float,
) {
    val tokens = GooseTheme.tokens
    val glow = rememberGooseGlow()
    val density = LocalDensity.current
    val base = area.y(0f)
    val halfColumn = area.size.width / (places.last().count - places.first().count + 1) / 2f

    fun y(value: Double): Float {
        val share = (value - scaleLow.value) / max(scaleHigh.value - scaleLow.value, Double.MIN_VALUE)
        return area.y((FLOOR + (1f - FLOOR) * share).toFloat())
    }
    fun path(points: List<Pair<Float, Double>>) = Path().apply {
        points.forEachIndexed { index, (x, value) -> if (index == 0) moveTo(x, y(value)) else lineTo(x, y(value)) }
    }
    val lines = remember(places, average, startsAnew, leastHere, few, scaleLow, scaleHigh, colour, tokens, area, density) {
        if (few) return@remember emptyList<Pair<Path, Color>>()
        // The average of a side of a step holds for all of its days, so it reaches over the whole of their columns.
        val reach = if (startsAnew.isEmpty()) 0f else max(0f, halfColumn - with(density) { ClearOfMark.toPx() })
        GooseTrendLines.runs(places, average, startsAnew, leastHere).flatMap { run ->
            var points = run.map { (at, mean) -> area.x(at) to mean }
            // An average with a gap on both sides is a dot. In a step it is a line as wide as its column.
            if (startsAnew.isNotEmpty() || points.size == 1) {
                val (firstX, firstMean) = points.first()
                val (lastX, lastMean) = points.last()
                points = listOf(firstX - reach to firstMean) + points + (lastX + reach to lastMean)
            }
            when (colour) {
                GooseTrendColour.White -> listOf(path(points) to tokens.textPrimary)
                is GooseTrendColour.Domain -> listOf(path(points) to colour.colour)
                GooseTrendColour.Bands -> GooseTrendLines.bands(points).map { path(it) to GooseRecoveryBands.colour(GooseTrendLines.middle(it), tokens) }
            }
        }
    }
    // The outer edges of the columns of each stretch.
    val notWorn = remember(places, area) {
        GooseTrendLines.notWorn(places).map { (first, last) -> area.x(first.at) - halfColumn to area.x(last.at) + halfColumn }
    }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            if (usual != null) {
                val top = max(0f, y(usual.high))
                val bottom = min(base, y(usual.low))
                drawRect(tokens.textTertiary.copy(alpha = 0.17f), Offset(0f, top), Size(size.width, max(0f, bottom - top)))
            }
            guide?.let { drawLine(tokens.faintLine, Offset(0f, y(it)), Offset(size.width, y(it)), 1.dp.toPx()) }
            notWorn.forEach { (from, until) -> drawGooseNotWorn(Offset(from, 0f), Size(until - from, base), tokens.textTertiary) }
            val isDense = places.size > 30
            val radius = (if (few || (!isStrip && !isDense)) 2.5.dp else if (isDense && isStrip) 1.dp else 1.5.dp).toPx()
            val dot = tokens.textPrimary.copy(alpha = if (few) 0.8f else if (isStrip) 0.45f else 0.5f)
            days.forEach { day -> day.reading?.let { drawCircle(dot, radius, Offset(area.x(day.at), y(it))) } }
            lines.forEach { (path, hue) -> drawGlowingCurve(path = path, colour = hue, glow = glow) }
        }
        // `Not worn` in a gap, as wide as it is drawn. It gives way to the numbers of the lines, because the key has it too.
        var gapWord by remember { mutableStateOf<Int?>(null) }
        val margin = with(density) { GooseSpacing.PageMargin.toPx() }
        fun isLeftOfNumbers(middle: Float): Boolean {
            val wide = gapWord?.toFloat() ?: return false
            if (guides.isEmpty() || fit.isInKey) return true
            val end = plotLabelMiddle(middle, wide, area.size.width, margin) + wide / 2f
            return end + with(density) { GooseSpacing.S4.toPx() } <= area.size.width - margin - fit.widest
        }
        notWorn.forEach { (from, until) ->
            val middle = (from + until) / 2f
            if (until - from > line * 4f) {
                // Over the line of the lowest number.
                GoosePlotLabel(middle, (base - line) / 2f) {
                    GooseText(
                        GooseMissing.NotWorn.text, GooseType.Axis,
                        // The key says it, for every gap.
                        Modifier.onSizeChanged { gapWord = it.width }.alpha(if (isLeftOfNumbers(middle)) 1f else 0f).clearAndSetSemantics {},
                        color = tokens.textSecondary,
                    )
                }
            }
        }
        // Over the readings, with the rim that every number in a plot has.
        if (guides.isEmpty()) {
            Box(Modifier.fillMaxSize().clearAndSetSemantics {}) {
                GoosePlotLabel(area.size.width, base, GoosePlotLabelEdge.Bottom) { GoosePlotNumber(scaleLow.label, color = tokens.textTertiary) }
            }
        } else {
            GooseGuideNumbers(area, guides, most = max(0f, area.size.width - 2f * margin), fit = measured)
        }
    }
}
