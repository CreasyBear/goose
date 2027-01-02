package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

private const val NO_CURVE = "There is no curve for this compound."
private const val BAND_STRENGTH = 0.18f

/**
 * The level before a dose, with it, and without it: the preview on the Log sheet. The twin of `GooseForecast.swift`: same name,
 * same parameters.
 *
 * - [with], [without]: the level with the dose about to be saved, and without it. No [with]: the compound has no model, and one
 *   sentence stands here in place of the plot. Saving still works.
 * - [low], [high]: the model's own spread, at the same moments as each other. Without both there is no band. Never a share of
 *   the level.
 * - [now]: the present moment. Outside [start] to [end] it has no beam and no dot.
 * - [byDay]: a weekly compound. Dates stand in place of times, and there is no bedtime.
 * - [line]: `Range at bed 106 to 190 mg est. This dose adds 95 mg est.`, whole, from the formatter, with the numbers of these
 *   same points.
 */
@Composable
fun GooseForecast(
    mark: GooseMark,
    measure: GooseLevelMeasure,
    without: List<GooseLevelPoint>,
    with: List<GooseLevelPoint>?,
    start: Long,
    end: Long,
    zone: ZoneId,
    now: Long?,
    modifier: Modifier = Modifier,
    low: List<GooseLevelPoint>? = null,
    high: List<GooseLevelPoint>? = null,
    bed: Long? = null,
    byDay: Boolean = false,
    line: String? = null,
    height: Dp = 136.dp,
) {
    if (with == null) {
        GooseText(NO_CURVE, GooseType.Body, modifier.padding(horizontal = GooseSpacing.PageMargin))
        return
    }
    val axis = remember(start, end, zone) { GooseChartAxis.Clock(start, end, zone) }
    val shownNow = axis.onPlot(now)
    val shownBed = bed?.takeIf { !byDay && axis.holds(GooseBeam.bed(it, zone)) }
    val highest = remember(with, without, high) { GooseLevelMath.highest(with + without + high.orEmpty()) }
    val scale = remember(highest, measure) { GooseLevelScale(highest, measure) }
    CompositionLocalProvider(LocalGoosePlotGround provides GooseTheme.tokens.sheet) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            GooseChartFrame(
                unit = scale.unitLabel,
                height = height,
                axis = axis,
                guides = scale.guides,
                ticks = remember(axis, byDay) { axis.ticks(byDay) },
                beams = listOfNotNull(shownNow?.let { GooseBeam.now(it) }, shownBed?.let { GooseBeam.bed(it, zone) }),
                read = { readForecast(with, it, measure, zone, byDay) },
            ) { area -> ForecastCurves(mark, without, with, low, high, highest, scale, now, shownBed, area) }
            if (line != null) GooseText(line, GooseType.Body, Modifier.padding(horizontal = GooseSpacing.PageMargin))
        }
    }
}

/** The level with the dose, by the row's rule and not the axis: 0.0042 mg reads `4.2 µg est.` */
private fun readForecast(
    with: List<GooseLevelPoint>,
    at: GoosePlotPosition,
    measure: GooseLevelMeasure,
    zone: ZoneId,
    byDay: Boolean,
): GoosePlotReading? {
    if (at !is GoosePlotPosition.Moment) return null
    val level = GooseLevelMath.level(with, at.sec) ?: return null
    val title = if (byDay) GooseFormatter.axisDate(Instant.ofEpochSecond(at.sec).atZone(zone).toLocalDate()) else GooseFormatter.time(at.sec, zone)
    return GoosePlotReading(title, listOf("" to GooseShown.Value(measure.readout(level))))
}

@Composable
private fun ForecastCurves(
    mark: GooseMark,
    without: List<GooseLevelPoint>,
    with: List<GooseLevelPoint>,
    low: List<GooseLevelPoint>?,
    high: List<GooseLevelPoint>?,
    highest: Double,
    scale: GooseLevelScale,
    present: Long?,
    bed: Long?,
    area: GoosePlotArea,
) {
    if (!(highest > 0)) return
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val glow = rememberGooseGlow()
    val colour = mark.curveColour(tokens)
    val bandColour = colour.copy(alpha = BAND_STRENGTH)
    val baseY: Float? = remember(area) { area.y(0f) }
    val band = remember(low, high, scale, area) { if (low == null || high == null) null else GooseForecastShape.band(low, high, scale, area) }
    val dashed = remember(without, with, highest, area) {
        area.line(GooseLevelMath.shares(GooseForecastShape.apart(without, with, highest), highest))
    }
    val dash = remember(density) {
        density.run {
            val gaps = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
            Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = gaps)
        }
    }
    val curve = remember(with, highest, area, colour, glow) {
        area.line(GooseLevelMath.shares(with, highest)).also { if (!it.isEmpty) glow.fill(it, colour, area.y(0f)) }
    }
    fun dot(points: List<GooseLevelPoint>, moment: Long?): Offset? {
        val level = if (moment == null) null else GooseLevelMath.level(points, moment)
        if (moment == null || level == null || level <= 0) return null
        return Offset(area.x(GoosePlotPosition.Moment(moment)), area.y(scale.share(level).toFloat()))
    }
    val atNow = remember(with, present, scale, area) { dot(with, area.onPlot(present)) }
    val atBed = remember(with, bed, scale, area) { dot(with, bed) }
    val atBedWithout = remember(without, bed, scale, area) { dot(without, bed) }
    val splitX = area.aheadX(present)
    Spacer(
        Modifier.fillMaxSize().graphicsLayer().drawBehind {
            if (band != null) drawPath(band, bandColour)
            drawPath(dashed, tokens.textSecondary, style = dash)
            drawGooseLevels(curve, colour, glow, splitX, baseY)
            if (atNow != null) drawGooseDot(atNow, colour, tokens.sheet)
            if (atBedWithout != null) drawGooseDot(atBedWithout, tokens.textSecondary, tokens.sheet)
            if (atBed != null) drawGooseDot(atBed, colour, tokens.sheet)
        },
    )
}

/** The two shapes only a forecast has. */
internal object GooseForecastShape {
    /** [without] where it is not the same as [with]: before the dose there is one line, not two on top of each other. */
    fun apart(without: List<GooseLevelPoint>, with: List<GooseLevelPoint>, top: Double): List<GooseLevelPoint> {
        val differs = without.map { point ->
            val other = GooseLevelMath.level(with, point.at)
            if (point.level == null || other == null) point.level != null else abs(other - point.level) > top * 0.002
        }
        fun isApart(index: Int): Boolean = differs.getOrNull(index) == true
        return without.indices.map { index ->
            val isDrawn = isApart(index) || isApart(index - 1) || isApart(index + 1)
            GooseLevelPoint(without[index].at, if (isDrawn) without[index].level else null)
        }
    }

    /** The room between the model's low and high. It breaks where either is missing. */
    fun band(low: List<GooseLevelPoint>, high: List<GooseLevelPoint>, scale: GooseLevelScale, area: GoosePlotArea): Path {
        val path = Path()
        val above = mutableListOf<Offset>()
        val below = mutableListOf<Offset>()
        fun end() {
            if (above.size > 1) {
                (above + below.reversed()).forEachIndexed { index, point ->
                    if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
                }
                path.close()
            }
            above.clear()
            below.clear()
        }
        for ((from, to) in low.zip(high)) {
            val lowest = from.level?.takeIf { it.isFinite() }
            val highest = to.level?.takeIf { it.isFinite() }
            if (from.at != to.at || lowest == null || highest == null) {
                end()
                continue
            }
            val x = area.x(GoosePlotPosition.Moment(from.at))
            above.add(Offset(x, area.y(scale.share(maxOf(0.0, highest)).toFloat())))
            below.add(Offset(x, area.y(scale.share(maxOf(0.0, lowest)).toFloat())))
        }
        end()
        return path
    }
}
