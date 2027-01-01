package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.pk.DoseUnit
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import java.time.ZoneId
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

// Estimated levels over one day, and what every plot of a level shares: its points, its scale, and how a value is read. The
// twin of `GooseLevelPlot.swift`: same names, same parameters.

/** One estimated level. No [level]: the curve breaks. */
@Immutable
data class GooseLevelPoint(val at: Long, val level: Double?)

/**
 * What a level is measured in. It writes a level by the row's rule, so a value under a finger matches the row: 0.0042 mg reads
 * `4.2 µg est.`
 */
@Immutable
sealed interface GooseLevelMeasure {
    data class Dose(val unit: DoseUnit) : GooseLevelMeasure

    /** In g/dL. */
    data object BloodAlcohol : GooseLevelMeasure

    fun readout(level: Double): GooseReadout = when (this) {
        is Dose -> GooseFormatter.level(level, unit)
        BloodAlcohol -> GooseFormatter.bloodAlcohol(level)
    }
}

/**
 * One compound's level over a day. [points] are in order of time. [peak] is the highest level of this compound, when it lies
 * outside [points]: a curve is drawn as a share of its own peak.
 */
@Immutable
data class GooseLevelCurve(
    val mark: GooseMark,
    val name: String,
    val measure: GooseLevelMeasure,
    val points: List<GooseLevelPoint>,
    val peak: Double? = null,
) {
    /** The level that stands at the top of the plot: its own peak, and never less than what is drawn. */
    val top: Double = maxOf(peak ?: 0.0, GooseLevelMath.highest(points))
}

object GooseLevelMath {
    /** Under this share of the peak a level is on the base line, and no line is drawn along it. */
    private const val FLOOR = 0.005

    fun highest(points: List<GooseLevelPoint>): Double {
        var highest = 0.0
        for (point in points) if (point.level != null && point.level.isFinite()) highest = maxOf(highest, point.level)
        return highest
    }

    /**
     * The level at a moment, in a straight line between the two points around it. Null outside the points, and when either of
     * the two is missing.
     */
    fun level(points: List<GooseLevelPoint>, at: Long): Double? {
        val found = points.binarySearchBy(at) { it.at }
        fun known(index: Int): Double? = points.getOrNull(index)?.level?.takeIf { it.isFinite() }
        if (found >= 0) return known(found)
        val next = -found - 1
        val before = known(next - 1) ?: return null
        val after = known(next) ?: return null
        val part = (at - points[next - 1].at).toDouble() / (points[next].at - points[next - 1].at).toDouble()
        return before + (after - before) * part
    }

    /** [points] as shares of [top]. A stretch of zero is left out, but for the point a curve climbs from or falls to. */
    fun shares(points: List<GooseLevelPoint>, top: Double): List<GoosePlotPoint> {
        if (!(top > 0)) return emptyList()
        val shares = points.map { point -> point.level?.takeIf { it.isFinite() }?.let { maxOf(0.0, it) / top } }
        fun isUp(index: Int): Boolean = (shares.getOrNull(index) ?: 0.0) > FLOOR
        return points.indices.map { index ->
            val isDrawn = isUp(index) || isUp(index - 1) || isUp(index + 1)
            GoosePlotPoint(GoosePlotPosition.Moment(points[index].at), if (isDrawn) shares[index]?.toFloat() else null)
        }
    }

    /** Where a curve has its compound's mark: at now, or at its highest point on a past day. Null when nothing is left. */
    fun marked(points: List<GooseLevelPoint>, now: Long?): GooseLevelPoint? {
        if (now != null) return level(points, now)?.takeIf { it > 0 }?.let { GooseLevelPoint(now, it) }
        val top = highest(points)
        return if (top > 0) points.firstOrNull { it.level == top } else null
    }
}

/**
 * The scale of a plot in a compound's own unit: one unit for all of it, the one its highest value takes. The points are divided
 * by the same factor. Used by [GooseForecast] and by any plot of one compound.
 */
@Immutable
class GooseLevelScale(highest: Double, measure: GooseLevelMeasure) {
    /** `mg est.` */
    val unitLabel: String

    /** The highest value, in the unit of the label. */
    val top: Double

    /** One line at a round value below the top. None on a plot of zeros. */
    val guides: List<GooseGuide>
    private val factor: Double

    init {
        val safe = if (highest.isFinite()) maxOf(0.0, highest) else 0.0
        val shown = when (measure) {
            is GooseLevelMeasure.Dose -> GooseLevelMeasure.Dose(GooseFormatter.levelUnit(safe, measure.unit))
            GooseLevelMeasure.BloodAlcohol -> GooseLevelMeasure.BloodAlcohol
        }
        factor = if (measure is GooseLevelMeasure.Dose && shown is GooseLevelMeasure.Dose) {
            measure.unit.toCanonicalFactor / shown.unit.toCanonicalFactor
        } else {
            1.0
        }
        top = safe * factor
        unitLabel = shown.readout(top).parts.last().unit.orEmpty()
        val round = roundBelow(top)
        // The number alone: the unit label above the plot has the unit and the `est.` A value the formatter would write in
        // another unit gets no line.
        val label = round?.let { shown.readout(it).parts.last() }
        guides = if (round == null || label == null || label.unit != unitLabel) emptyList()
        else listOf(GooseGuide((round / top).toFloat(), label.number))
    }

    /** The height of a level, from 0 to 1. */
    fun share(level: Double): Double = if (top > 0) level * factor / top else 0.0
}

/** The largest of 1, 2 and 5, times a power of ten, that is not above [top]. */
private fun roundBelow(top: Double): Double? {
    if (!(top > 0)) return null
    val power = 10.0.pow(floor(log10(top)))
    return listOf(5, 2, 1).map { it * power }.firstOrNull { it <= top }
}

/** The colour of its curve. A compound that was never logged has none yet, and its forecast is white. */
internal fun GooseMark.curveColour(tokens: GooseTokens): Color = when (this) {
    is GooseMark.Place -> tokens.compoundPalette[Math.floorMod(n, tokens.compoundPalette.size)]
    GooseMark.NoCurve -> tokens.textTertiary
    GooseMark.NeverLogged -> tokens.textPrimary
}

/**
 * The levels of several compounds over one day, each as a share of its own peak, or one compound in its own unit. It draws what
 * it is given and chooses nothing. Which compounds one plot draws, and in what order, is the core's rule alone: `biohack.levelChoice`.
 *
 * - [curves]: the choice's `drawn`, in its order. The first is drawn on top and read out first.
 * - [others]: the names of the choice's `notDrawn`, in its order. They stand under the plot.
 * - [start], [end]: 04:00 and the next 04:00. On Sleep planner from 6 hours before bed to 9 hours after it.
 * - [now]: the present moment, on every day. Outside the plot it has no beam. A plot that lies ahead of it, such as tonight's
 *   seen at noon, is dim from its left edge. On a past day nothing is dim.
 * - [height]: 138 on Today, 226 in Journal.
 * - [emptyReason]: what stands in the middle when there is no curve.
 * - [loadingText]: while it loads, these words in the middle in place of the bar. See [GooseChartFrame].
 * - [ownUnit]: the user chose one compound, or has only one on board. With exactly one curve the plot is in that compound's
 *   unit, `mg est.`, and its grid values are amounts. The page then gives no [others].
 */
@Composable
fun GooseLevelPlot(
    curves: List<GooseLevelCurve>,
    start: Long,
    end: Long,
    zone: ZoneId,
    height: Dp,
    modifier: Modifier = Modifier,
    others: List<String> = emptyList(),
    now: Long? = null,
    bed: Long? = null,
    emptyReason: GooseMissing = GooseMissing.NotLogged,
    loading: Boolean = false,
    loadingText: String? = null,
    ownUnit: Boolean = false,
    marksBed: Boolean = false,
) {
    val axis = remember(start, end, zone) { GooseChartAxis.Clock(start, end, zone) }
    // The curve runs from 0 to its own top either way, so only the words of the scale change.
    val scale = remember(curves, ownUnit) { curves.singleOrNull()?.takeIf { ownUnit }?.let { GooseLevelScale(it.top, it.measure) } }
    val shownNow = axis.onPlot(now)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseChartFrame(
            unit = scale?.unitLabel ?: LEVEL_PLOT_UNIT,
            height = height,
            axis = axis,
            guides = scale?.guides ?: LevelPlotGuides,
            ticks = remember(axis) { axis.ticks() },
            beams = listOfNotNull(shownNow?.let { GooseBeam.now(it) }, bed?.let { GooseBeam.bed(it, zone) }),
            read = { readLevels(curves, it, zone) },
            emptyReason = if (curves.isEmpty() && !loading) emptyReason else null,
            loading = loading,
            loadingText = loadingText,
        ) { area -> GooseLevelCurves(curves, now, area, bed = if (marksBed && !loading) bed else null) }
        if (others.isNotEmpty() && !loading) {
            GooseText(GooseFormatter.notInPlot(others), GooseType.Detail, Modifier.padding(horizontal = GooseSpacing.PageMargin))
        }
    }
}

private const val LEVEL_PLOT_UNIT = "% of peak, est."
private val LevelPlotGuides = listOf(GooseGuide(1f, "100"), GooseGuide(0.5f, "50"))

/** Every compound with a level at that moment, whole: its number, its unit and its `est.` */
internal fun readLevels(curves: List<GooseLevelCurve>, at: GoosePlotPosition, zone: ZoneId): GoosePlotReading? {
    if (at !is GoosePlotPosition.Moment) return null
    val values = curves.mapNotNull { curve ->
        val level = GooseLevelMath.level(curve.points, at.sec) ?: return@mapNotNull null
        if (level > 0) curve.name to GooseShown.Value(curve.measure.readout(level)) else null
    }
    return if (values.isEmpty()) null else GoosePlotReading(GooseFormatter.time(at.sec, zone), values)
}

/** One curve, ready to draw. [splitX] is not a number on a past day, where nothing is dimmed. */
private class DrawnLevels(
    val line: Path, val mark: GooseMark, val colour: Color, val splitX: Float, val markAt: Offset?, val bedAt: Offset?,
)

/**
 * The curves of a level plot or a lane, each with its compound's mark where it meets the now beam, or at its highest point on a
 * past day, and 8 inside the plot at least. One that lies ahead has neither yet. [now] is the present moment, also when it is not on the plot. The first curve is
 * drawn last, so none covers it.
 */
@Composable
internal fun GooseLevelCurves(curves: List<GooseLevelCurve>, now: Long?, area: GoosePlotArea, bed: Long? = null) {
    val tokens = GooseTheme.tokens
    val ground = LocalGoosePlotGround.current ?: tokens.page
    val glow = rememberGooseGlow()
    val baseY: Float? = remember(area) { area.y(0f) }
    val aheadX = area.aheadX(now)
    val nowOnPlot = area.onPlot(now)
    val markEdge = with(LocalDensity.current) { 8.dp.toPx() }
    val bedOnPlot = area.onPlot(bed)?.takeUnless { it == nowOnPlot }
    val levels = remember(curves, now, bedOnPlot, area, tokens, glow, markEdge) {
        curves.asReversed().map { curve ->
            val shares = GooseLevelMath.shares(curve.points, curve.top)
            val line = area.line(shares)
            // Interpolate only the visible curve. A gap or suppressed baseline has no crossing.
            val bedAt = bedOnPlot?.let { at ->
                val drawn = curve.points.zip(shares) { point, share -> GooseLevelPoint(point.at, share.share?.toDouble()) }
                GooseLevelMath.level(drawn, at)?.takeIf { it.isFinite() && it > 0 }?.let { share ->
                    Offset(area.x(GoosePlotPosition.Moment(at)), area.y(share.toFloat()))
                }
            }
            val colour = curve.mark.curveColour(tokens)
            if (!line.isEmpty) glow.fill(line, colour, area.y(0f))
            // On the beam where there is one. Without a beam the plot is over, or it lies ahead and there is nothing to mark yet.
            val marked = if (nowOnPlot != null || aheadX.isNaN()) GooseLevelMath.marked(curve.points, nowOnPlot) else null
            // 8 inside the plot at least, so that the mark is whole.
            val place = marked?.let { area.markPlace(it.at, markEdge) }
            val level = place?.let { GooseLevelMath.level(curve.points, it.second) } ?: marked?.level
            DrawnLevels(
                line = line,
                mark = curve.mark,
                colour = colour,
                splitX = aheadX,
                bedAt = bedAt,
                markAt = if (place == null || level == null) null else Offset(place.first, area.y((level / curve.top).toFloat())),
            )
        }
    }
    Spacer(
        Modifier.fillMaxSize().graphicsLayer().drawBehind {
            for (index in levels.indices) drawGooseLevels(levels[index].line, levels[index].colour, glow, levels[index].splitX, baseY)
            for (index in levels.indices) {
                val level = levels[index]
                level.bedAt?.let { drawGooseMark(level.mark, it, level.colour, ground) }
                val at = level.markAt
                if (at != null) drawGooseMark(level.mark, at, level.colour, ground)
            }
        },
    )
}

/**
 * A compound's mark on its curve, as in the lists: dot, square, ring or square ring. 8 across, with an edge in the colour of the
 * surface. Two compounds of one colour have rows under the plot, and the shape says which of them the curve is.
 */
internal fun DrawScope.drawGooseMark(mark: GooseMark, at: Offset, colour: Color, edge: Color) {
    if (!at.x.isFinite() || !at.y.isFinite()) return
    val form = if (mark is GooseMark.Place) Math.floorMod(mark.n / 4, 4) else 0
    drawMarkForm(form, at, 10.dp.toPx(), edge)
    drawMarkForm(form, at, 8.dp.toPx(), colour)
    if (form >= 2) drawMarkForm(form, at, 4.dp.toPx(), edge)
}

private fun DrawScope.drawMarkForm(form: Int, at: Offset, across: Float, paint: Color) {
    if (form % 2 == 0) drawCircle(paint, across / 2f, at)
    else drawRect(paint, Offset(at.x - across / 2f, at.y - across / 2f), Size(across, across))
}

/** A curve of levels: full strength up to [splitX], half after it. On a past day [splitX] is not a number and nothing is split. */
internal fun DrawScope.drawGooseLevels(line: Path, colour: Color, glow: GooseGlow, splitX: Float, baseY: Float?) {
    if (splitX.isNaN()) {
        drawGlowingCurve(line, colour, glow, baseY = baseY)
        return
    }
    val split = splitX.coerceIn(0f, size.width)
    clipRect(right = split) { drawGlowingCurve(line, colour, glow, baseY = baseY) }
    clipRect(left = split) { drawGlowingCurve(line, colour, glow, strength = 0.5f, baseY = baseY) }
}
