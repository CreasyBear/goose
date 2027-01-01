package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.pk.DoseUnit
import com.noop.domain.LogicalDay
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** The estimated level at one moment, in the plot's measure. Nothing where the model has none: the line breaks there. */
@Immutable
data class GooseHistoryPoint(val at: Long, val level: Double?)

/** The levels as the lines that may be drawn. */
internal object GooseHistoryLines {
    /** The points in runs, each ending where a level is missing. Every point of a run has a level. */
    fun runs(points: List<GooseHistoryPoint>): List<List<GooseHistoryPoint>> {
        val runs = mutableListOf(mutableListOf<GooseHistoryPoint>())
        points.sortedBy { it.at }.forEach { point ->
            if (point.level != null && point.level.isFinite()) {
                runs.last().add(point)
            } else if (runs.last().isNotEmpty()) {
                runs.add(mutableListOf())
            }
        }
        return runs.filter { it.isNotEmpty() }
    }

    /** The level at [moment], on the straight line between its two neighbours. Nothing outside the runs. */
    fun level(moment: Long, runs: List<List<GooseHistoryPoint>>): Double? {
        val run = runs.firstOrNull { it.first().at <= moment && it.last().at >= moment } ?: return null
        val next = run.indexOfFirst { it.at >= moment }
        if (next <= 0) return run.first().level
        val from = run[next - 1]
        val to = run[next]
        val low = from.level ?: return null
        val high = to.level ?: return null
        return low + (high - low) * (moment - from.at) / max(1L, to.at - from.at)
    }

    /** One run in two parts, what is before [now] and what is after it. They meet at [now]. */
    fun parts(run: List<GooseHistoryPoint>, now: Long?): Pair<List<GooseHistoryPoint>, List<GooseHistoryPoint>> {
        if (now == null) return run to emptyList()
        val meeting = listOfNotNull(level(now, listOf(run))?.let { GooseHistoryPoint(now, it) })
        return run.filter { it.at < now } + meeting to meeting + run.filter { it.at > now }
    }
}

private val PlotHeight = 138.dp

/** A Goose day opens at [LogicalDay.DEFAULT_ROLLOVER_HOUR] on the local clock. */
private fun dayStart(day: LocalDate, zone: ZoneId): Long = LogicalDay.start(day, zone)

/**
 * One compound over 7, 30 or 90 days, or all. The twin of `GooseHistoryPlot.swift`: same name, same parameters.
 *
 * [points] are the model's own levels, in [measure]: a dose's unit, or blood alcohol. [doses] are when each dose was taken: each is a dot on the base line,
 * and [openDose], the one the page is about, a larger dot. [mark] gives the colour of the compound's place; a compound
 * with no curve has no line. [first] and [last] are Goose days, both in the plot, and [last] may be a day still to come.
 * [today] is the day of the app's one clock: a date far from it has its year. [zone] is of the clock the dates are read on.
 * [now] is given only when the plot shows today; what comes after it is at half strength.
 */
@Composable
fun GooseHistoryPlot(
    points: List<GooseHistoryPoint>,
    measure: GooseLevelMeasure,
    doses: List<Long>,
    mark: GooseMark,
    first: LocalDate,
    last: LocalDate,
    today: LocalDate,
    zone: ZoneId,
    modifier: Modifier = Modifier,
    openDose: Long? = null,
    now: Long? = null,
) {
    val tokens = GooseTheme.tokens
    val lastDay = maxOf(first, last)
    val start = dayStart(first, zone)
    val end = dayStart(lastDay.plusDays(1), zone)
    val shownNow = now?.takeIf { it in start until end }
    val runs = remember(points, start, end) { GooseHistoryLines.runs(points.filter { it.at in start..end }) }
    val shownDoses = remember(doses, start, end) { doses.filter { it in start until end }.sorted() }
    val scale = remember(runs, measure) { GooseHistoryScale(runs.flatten().maxOfOrNull { it.level ?: 0.0 } ?: 0.0, measure) }
    val emptyReason = when {
        mark == GooseMark.NoCurve -> GooseMissing.NoCurve
        runs.isNotEmpty() -> null
        shownDoses.isEmpty() -> GooseMissing.NotLogged
        else -> GooseMissing.NotRecorded
    }
    val words = remember(runs, first, lastDay, today, shownNow, measure) {
        val days = "${GooseFormatter.shortDate(first, today)} to ${GooseFormatter.shortDate(lastDay, today)}"
        val level = shownNow?.let { GooseHistoryLines.level(it, runs) } ?: runs.lastOrNull()?.last()?.level
        listOfNotNull(days, level?.let { measure.readout(it).spoken }).joinToString(", ")
    }
    GooseChartFrame(
        unit = scale.unit,
        // The unit stands in it, and the times unless a stack has them.
        height = PlotHeight + GooseFrameLine * (if (LocalGooseStackPlace.current == null) 2 else 1),
        axis = GooseChartAxis.Clock(start, end, zone),
        modifier = modifier.fillMaxWidth(),
        guides = scale.guides,
        // The middle of the Goose day it names.
        ticks = gooseTickDays(first, lastDay).map { day ->
            val middle = (dayStart(day, zone) + dayStart(day.plusDays(1), zone)) / 2L
            GooseTick(GoosePlotPosition.Moment(middle), GooseFormatter.axisDate(day))
        },
        beams = listOfNotNull(shownNow?.let { GooseBeam(GoosePlotPosition.Moment(it), GooseBeamKind.Now, "Now") }),
        read = { position ->
            (position as? GoosePlotPosition.Moment)?.sec?.let { moment ->
                GooseHistoryLines.level(moment, runs)?.let {
                    GoosePlotReading(
                        GooseFormatter.dateTime(moment, zone, today = today),
                        listOf("" to GooseShown.Value(measure.readout(it))),
                    )
                }
            }
        },
        emptyReason = emptyReason,
    ) { area ->
        HistoryCurve(area, runs, scale, shownDoses, openDose, shownNow, markColour(mark, tokens), words)
    }
}

/** The old call, for a level in the unit of a dose. No new callers. */
@Composable
fun GooseHistoryPlot(
    points: List<GooseHistoryPoint>,
    unit: DoseUnit,
    doses: List<Long>,
    mark: GooseMark,
    first: LocalDate,
    last: LocalDate,
    today: LocalDate,
    zone: ZoneId,
    modifier: Modifier = Modifier,
    openDose: Long? = null,
    now: Long? = null,
) = GooseHistoryPlot(points, GooseLevelMeasure.Dose(unit), doses, mark, first, last, today, zone, modifier, openDose, now)

private fun markColour(mark: GooseMark, tokens: GooseTokens): Color = when (mark) {
    is GooseMark.Place -> tokens.compoundPalette[Math.floorMod(mark.n, tokens.compoundPalette.size)]
    GooseMark.NoCurve, GooseMark.NeverLogged -> tokens.textSecondary
}

@Composable
private fun HistoryCurve(
    area: GoosePlotArea,
    runs: List<List<GooseHistoryPoint>>,
    scale: GooseHistoryScale,
    doses: List<Long>,
    openDose: Long?,
    now: Long?,
    colour: Color,
    words: String,
) {
    val page = LocalGoosePlotGround.current ?: GooseTheme.tokens.page
    val glow = rememberGooseGlow()
    val base = area.y(0f)
    fun x(moment: Long) = area.x(GoosePlotPosition.Moment(moment))
    fun y(level: Double) = area.y(scale.share(level))
    val curves = remember(runs, scale, now, area.size) {
        runs.flatMap { run ->
            val (before, after) = GooseHistoryLines.parts(run, now)
            listOf(before to 1f, after to 0.5f)
        }.filter { (points, _) -> points.size > 1 }.map { (points, strength) ->
            Path().apply {
                points.forEachIndexed { index, point ->
                    val level = point.level ?: 0.0
                    if (index == 0) moveTo(x(point.at), y(level)) else lineTo(x(point.at), y(level))
                }
            } to strength
        }
    }
    Canvas(Modifier.fillMaxSize().clearAndSetSemantics { contentDescription = words }) {
        curves.forEach { (path, strength) -> drawGlowingCurve(path = path, colour = colour, glow = glow, strength = strength, baseY = base) }
        // They stand on the base line, and their lower half would be cut off at the edge of the plot.
        // Many doses get smaller dots, so that they stay apart.
        val small = (size.width / max(1, doses.size) * 0.7f).coerceIn(3.dp.toPx(), 8.dp.toPx())
        doses.forEach { if (it != openDose) historyDot(Offset(x(it), base - small / 2f), small, colour, page) }
        if (openDose != null && openDose in doses) {
            val large = 12.dp.toPx()
            historyDot(Offset(x(openDose), base - large / 2f), large, colour, page)
        }
        if (now != null) {
            GooseHistoryLines.level(now, runs)?.let { historyDot(Offset(x(now), y(it)), 8.dp.toPx(), colour, page) }
        }
    }
}

private fun DrawScope.historyDot(centre: Offset, across: Float, colour: Color, page: Color) {
    drawCircle(page, across * 0.75f, centre)
    drawCircle(colour, across / 2f, centre)
}

/** The scale of a compound's levels: from 0 to a little over the highest, with two lines at most. */
@Immutable
internal class GooseHistoryScale(highest: Double, measure: GooseLevelMeasure) {
    /** `mg est.`, one unit for the whole plot. */
    val unit: String
    val guides: List<GooseGuide>
    private val top: Double = if (highest > 0) highest * 1.2 else 1.0

    init {
        // The smallest step of 1, 2 or 5 that needs no third line.
        val power = 10.0.pow(floor(log10(top) - 1))
        var step = listOf(1, 2, 5, 10, 20, 50, 100).map { it * power }.firstOrNull { top / it < 3 } ?: top
        val shown: GooseLevelMeasure
        val factor: Double
        when (measure) {
            is GooseLevelMeasure.Dose -> {
                // The unit is the one of the lowest line, so every label is a number in it.
                val smaller = GooseFormatter.levelUnit(step, measure.unit)
                shown = GooseLevelMeasure.Dose(smaller)
                factor = measure.unit.toCanonicalFactor / smaller.toCanonicalFactor
            }
            GooseLevelMeasure.BloodAlcohol -> {
                // It has no smaller unit, and under 0.001 it is written as "under 0.001", which names no line.
                step = max(step, 0.001)
                shown = measure
                factor = 1.0
            }
        }
        unit = shown.readout(step * factor).parts.first().unit.orEmpty()
        guides = listOf(step, step * 2).filter { it <= top }.map {
            GooseGuide((it / top).toFloat(), shown.readout(it * factor).parts.first().number)
        }
    }

    fun share(level: Double): Float = (max(0.0, level) / top).toFloat()
}
