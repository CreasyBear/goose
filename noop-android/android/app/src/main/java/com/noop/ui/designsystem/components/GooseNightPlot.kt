package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.twin.SchmittHysteresisResolver
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One night, or one day, of a [GooseNightPlot]. [height] is the share of the full height, 0 to 1, on the scale of the
 * guides. For Recovery it is the score over 100. It counts only when [shown] is a value.
 */
@Immutable
data class GooseNight(val day: LocalDate, val shown: GooseShown, val height: Double, val beside: GooseNightBeside? = null)

/** The second value of a day, in the same unit and on the same scale as the first: burned beside eaten. */
@Immutable
data class GooseNightBeside(val shown: GooseShown, val height: Double)

/**
 * The doses of one compound, as a row over the nights that followed them. [days] is the Goose day of each dose, 04:00 to 04:00:
 * a day with two doses is there twice. [open] goes to the compound's page; without it there is no chevron.
 */
@Immutable
data class GooseNightDoses(val name: String, val mark: GooseMark, val days: List<LocalDate>, val open: (() -> Unit)? = null)

@Immutable
sealed interface GooseNightColour {
    /** Recovery only: the colour of its band. */
    data object Bands : GooseNightColour

    /** Any other measurement: its domain colour, or `textPrimary` for a vital, which has none. */
    data class Domain(val colour: Color) : GooseNightColour
}

/** How a night is drawn. What is shown decides it, so a night without a reading never becomes a low column. */
internal sealed interface GooseNightColumn {
    data class Bar(val share: Double) : GooseNightColumn

    /** Not scored yet: an empty dashed column. */
    data object Unscored : GooseNightColumn

    /** No night: the dash at the base line. */
    data object None : GooseNightColumn

    /** It is coming: a bar in place of the number. */
    data object Waiting : GooseNightColumn

    companion object {
        fun of(night: GooseNight): GooseNightColumn = of(night.shown, night.height)

        fun of(value: GooseShown, height: Double): GooseNightColumn = when (val shown = value.withReason()) {
            is GooseShown.Value -> if (height.isFinite()) Bar(height.coerceIn(0.0, 1.0)) else None
            is GooseShown.Missing -> if (shown.reason == GooseMissing.Settling) Unscored else None
            GooseShown.Loading -> Waiting
        }
    }
}

/** Recovery's three bands, by the whole number that is printed, so a colour never belongs to another number. */
internal object GooseRecoveryBands {
    const val GOOD_FROM = SchmittHysteresisResolver.GREEN_CHARGE_ENTER_PCT
    const val MIDDLE_FROM = SchmittHysteresisResolver.LOW_CHARGE_ENTER_PCT

    fun colour(score: Double, tokens: GooseTokens): Color =
        if (score >= GOOD_FROM) tokens.good else if (score >= MIDDLE_FROM) tokens.middle else tokens.low
}

/** The height [GooseChartFrame] takes for its top line, and as much for its times. */
internal val GooseFrameLine = 20.dp

/** The days named under a plot over many days: four at most, evenly apart, back from the last. */
internal fun gooseTickDays(first: LocalDate, last: LocalDate): List<LocalDate> {
    val count = max(1L, last.toEpochDay() - first.toEpochDay() + 1)
    return (last.toEpochDay() downTo first.toEpochDay() step (count + 3) / 4).reversed().map(LocalDate::ofEpochDay)
}

/**
 * How the numbers of a plot's lines across are read, from their sizes as they are drawn. [isInKey]: all of them stand in the key under
 * the plot, because one has no place at its line. [widest] is the widest one, in pixels.
 */
@Immutable
internal data class GooseGuideFit(val isInKey: Boolean = false, val widest: Float = 0f)

/**
 * The numbers of up to two lines across a plot, over its data. A number stands at its own line, at the right and on it, or in the key
 * under the plot. It is never moved, and all of a plot's numbers go together. This is the one place that asks whether they fit. The
 * frame draws the lines, from [withoutNumbers].
 *
 * [most] is the width that a number may have. A plot with columns leaves the widest one free at its right, up to a quarter. [fit]
 * gets the answer.
 */
@Composable
internal fun GooseGuideNumbers(
    area: GoosePlotArea,
    guides: List<GooseGuide>,
    most: Float = Float.POSITIVE_INFINITY,
    hidden: Boolean = false,
    fit: (GooseGuideFit) -> Unit,
) {
    val isReading = LocalGoosePlotIsReading.current
    val sizes = remember { mutableStateMapOf<Int, IntSize>() }
    val known = guides.indices.mapNotNull { sizes[it] }
    val now = if (known.size < guides.size) {
        null
    } else {
        GooseGuideFit(isInKey = !guideNumbersFit(guides.map { area.y(it.at) }, known, most), widest = (known.maxOfOrNull { it.width } ?: 0).toFloat())
    }
    val report by rememberUpdatedState(fit)
    LaunchedEffect(now) { if (now != null) report(now) }
    // Not known before they have been drawn once, and hidden while a finger readout stands over the plot.
    Box(Modifier.fillMaxSize().alpha(if (now?.isInKey == false && !hidden && !isReading) 1f else 0f).clearAndSetSemantics {}) {
        guides.forEachIndexed { index, guide ->
            GoosePlotLabel(area.size.width, area.y(guide.at), GoosePlotLabelEdge.Bottom) {
                GoosePlotNumber(guide.label, Modifier.onSizeChanged { sizes[index] = it })
            }
        }
    }
}

/** The same lines without their numbers, for the frame. */
internal fun List<GooseGuide>.withoutNumbers(): List<GooseGuide> = map { it.copy(label = "") }

/**
 * Do all the numbers of a plot fit at their lines? They do when two lines are at least one line of text apart, when none is cut off at
 * the top, and when none is wider than [most].
 */
internal fun guideNumbersFit(lines: List<Float>, sizes: List<IntSize>, most: Float): Boolean {
    val high = (sizes.maxOfOrNull { it.height } ?: 0).toFloat()
    val widest = sizes.maxOfOrNull { it.width } ?: 0
    val areApart = lines.size < 2 || abs(lines[0] - lines[1]) >= high
    return areApart && lines.all { it >= high } && widest <= most
}

/** One entry of the key for a line across: a piece of the line, then its name and its value, `Need 8h 30m`. */
@Composable
internal fun GooseGuideKeyEntry(text: String, modifier: Modifier = Modifier) {
    val colour = GooseTheme.tokens.textTertiary
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp, 1.dp).background(colour))
        GooseText(text, GooseType.Detail)
    }
}

/** Which edge of a [GoosePlotLabel] stands on its `y`. */
internal enum class GoosePlotLabelEdge { Bottom, Centre, Top }

/** One text or bar at a point of a plot, in pixels, never nearer to the screen edge than the margin. */
@Composable
internal fun GoosePlotLabel(x: Float, y: Float, edge: GoosePlotLabelEdge = GoosePlotLabelEdge.Centre, content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxSize().layout { measurable, constraints ->
            val placed = measurable.measure(Constraints())
            val room = constraints.maxWidth
            val middle = plotLabelMiddle(x, placed.width.toFloat(), room.toFloat(), GooseSpacing.PageMargin.toPx())
            val top = when (edge) {
                GoosePlotLabelEdge.Bottom -> y - placed.height
                GoosePlotLabelEdge.Centre -> y - placed.height / 2f
                GoosePlotLabelEdge.Top -> y
            }
            layout(room, if (constraints.hasBoundedHeight) constraints.maxHeight else placed.height) {
                placed.place((middle - placed.width / 2f).roundToInt(), top.roundToInt())
            }
        },
    ) { content() }
}

/** The middle of a label that is [wide], in a plot of this [width]. */
internal fun plotLabelMiddle(x: Float, wide: Float, width: Float, margin: Float): Float {
    val least = margin + wide / 2f
    return if (least > width / 2f) width / 2f else x.coerceIn(least, width - least)
}

/**
 * Where the columns stand. Widths are dp. [guideRoom] is the width of the widest name of the guides, which stands free at the right,
 * and [scale] how much larger than standard text is. [isPaired] says that a day has two columns.
 */
internal class GooseNightLayout(
    val first: LocalDate,
    to: LocalDate,
    private val width: Float,
    guideRoom: Float,
    scale: Float,
    isPaired: Boolean,
) {
    val count: Int = max(0L, to.toEpochDay() - first.toEpochDay()).toInt() + 1
    val isNumbered: Boolean get() = count <= NUMBERED
    val last: LocalDate get() = first.plusDays(count - 1L)

    // The names under the first and the last column keep the margin, and the number over the last one keeps clear of the guides.
    private val half = if (isPaired) 16f else WIDEST / 2f
    private val name = if (count <= NUMBERED) max(half, 14f * scale) else half
    private val left = GooseSpacing.PageMargin.value + name
    private val right = width - GooseSpacing.PageMargin.value - (if (guideRoom > 0f) guideRoom + GooseSpacing.S8.value else 0f) - name
    val pitch: Float = ((right - left) / max(1, count - 1)).coerceIn(1f, 56f)
    val columnWidth: Float = min(16f, pitch * 0.6f)
    val chosenWidth: Float = min(WIDEST, max(columnWidth * 1.4f, columnWidth + 2f))

    /** Of each of two columns side by side. */
    val pairWidth: Float = min(14f, pitch * 0.3f)

    /** From the middle of the day to the middle of either. */
    val pairOffset: Float = (pairWidth + min(4f, pitch * 0.1f)) / 2f

    /** Columns nearer to each other than this have no room for the dash. */
    val hasRoomForDash: Boolean = (if (isPaired) 2f * pairOffset else pitch) >= 12f

    fun x(day: LocalDate): Float = left + pitch * (day.toEpochDay() - first.toEpochDay())

    /** The day whose column is nearest to [x]. */
    fun day(x: Float): LocalDate = first.plusDays(((x - left) / pitch).roundToInt().coerceIn(0, count - 1).toLong())

    // The frame's clock axis, so that the columns can keep clear of the margin and of the guides' names. A day stands at
    // its noon.
    private val secondsPerDp: Double = 86_400.0 / pitch
    val start: Long = moment(first) - (left * secondsPerDp).toLong()
    val end: Long = start + (width * secondsPerDp).toLong()

    fun day(position: GoosePlotPosition): LocalDate = when (position) {
        is GoosePlotPosition.Day -> position.day
        is GoosePlotPosition.Moment -> day(((position.sec - start) / secondsPerDp).toFloat())
        // This plot has a clock, and a clock never gives a night counted from a dose.
        is GoosePlotPosition.Night -> first
    }

    companion object {
        /** Up to this many columns carry their number, their weekday and their date. */
        const val NUMBERED = 7
        private const val WIDEST = 22f

        fun moment(day: LocalDate): Long = day.toEpochDay() * 86_400L + 43_200L
    }
}

/** A column of 100%. */
private val FullHeight = 180.dp

/** One line of `Axis` at the standard text size. */
private val Line = 16.dp

/**
 * One value for each of 7, 14, 30 or 90 nights or days, as columns. The twin of `GooseNightPlot.swift`: same name, same
 * parameters.
 *
 * [nights] has every day of the range, from the oldest to the newest; a day without a night is given as missing.
 * [chosen] is the day of the page: its column is wider, brighter and glows. [today] is the day of the app's one clock: a date
 * far from it has its year. [guides] are up to two named lines,
 * `High 67`, `Need 8h`, on the same scale as the heights. Where the names do not fit in the plot, both stand in the key under it. A tap on a night opens that day.
 *
 * [doses] is a row for each compound over the columns, with its mark over each day it was taken. A night's `day` is then the day
 * of the doses, its value is the score of the next morning, and [open] gets the day of the doses. [besideColour] and
 * [names] are for two values a day, eaten and burned: the colour of the second column, and the key under the plot. With
 * either of them a day has two columns, also when no day has a second value. The two stand side by side without numbers, and the
 * chosen day is brighter and not wider. [saysUnit]: the unit stands over the plot. Only for two values a day with no figure over
 * them, such as eaten and burned: under a figure of the same measurement the figure has said it. [spoken] is what a screen reader calls the
 * measurement, such as `Recovery`; without it a night is its date and its value. With doses it also stands over the columns:
 * `Recovery the morning after`. Without it `The morning after` stands there.
 *
 * The line under it, `6 nights scored, average 72%`, is the page's: only the caller knows the average.
 */
@Composable
fun GooseNightPlot(
    nights: List<GooseNight>,
    colour: GooseNightColour,
    chosen: LocalDate,
    today: LocalDate,
    open: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    guides: List<GooseGuide> = emptyList(),
    doses: List<GooseNightDoses> = emptyList(),
    besideColour: Color? = null,
    names: Pair<String, String>? = null,
    saysUnit: Boolean = false,
    spoken: String? = null,
) {
    val tokens = GooseTheme.tokens
    val fontScale = LocalDensity.current.fontScale
    val line = Line * fontScale
    val named = guides.take(2)
    val first = nights.firstOrNull()?.day ?: chosen
    val last = nights.lastOrNull()?.day ?: chosen
    val isPaired = isPairedPlot(nights, names, besideColour)
    val secondColour = besideColour ?: tokens.textSecondary
    val unit = remember(nights) { sharedUnit(nights.map { it.shown }) ?: sharedUnit(nights.mapNotNull { it.beside?.shown }) }
    val saidUnit = if (saysUnit) unit.orEmpty() else ""
    // The numbers stand over the columns, so the scale ends below the top of the plot: 4 and one line of number, or two for
    // lengths of time. That room and the room for the names are always there, so nothing moves when another range is chosen.
    val hasTwoLines = !isPaired && nights.any { ((it.shown as? GooseShown.Value)?.readout?.parts?.size ?: 0) > 1 }
    val height = FullHeight + GooseSpacing.S4 + line * (if (hasTwoLines) 2 else 1)
    val nameRoom = GooseSpacing.S4 + line * 2
    // The frame keeps a line free at the top for the number of a line across, or 6 for the glow, and [scale] takes that back.
    val free = if (named.isEmpty() || nights.isEmpty()) 6.dp else with(LocalDensity.current) { GooseType.Axis.lineHeight.toDp() }
    val scale = FullHeight / (height - free)
    val shownGuides = named.map { GooseGuide(at = it.at * scale, label = it.label) }
    var fit by remember { mutableStateOf(GooseGuideFit()) }
    val numberWidthsPx = remember { mutableStateMapOf<LocalDate, Int>() }
    val density = LocalDensity.current
    val widestGuideDp = with(density) { fit.widest.toDp().value }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val plotWidth = maxWidth.value
        val guidesInKey = named.isNotEmpty() && (
            fit.isInKey || run {
                if (fit.widest <= 0f || nights.isEmpty()) return@run false
                val inlineLayout = GooseNightLayout(first, last, plotWidth, guideRoom = widestGuideDp, scale = fontScale, isPaired = isPaired)
                if (!inlineLayout.isNumbered) return@run false
                if (fontScale <= 1.2f && inlineLayout.pitch < 28f * fontScale) return@run true
                if (isPaired) return@run false
                val minNumberDp = 16f * fontScale
                for (index in 0 until nights.lastIndex) {
                    val leftNight = nights[index]
                    val rightNight = nights[index + 1]
                    if (GooseNightColumn.of(leftNight) is GooseNightColumn.Bar && GooseNightColumn.of(rightNight) is GooseNightColumn.Bar) {
                        val leftDp = max(with(density) { (numberWidthsPx[leftNight.day] ?: 0).toDp().value }, minNumberDp)
                        val rightDp = max(with(density) { (numberWidthsPx[rightNight.day] ?: 0).toDp().value }, minNumberDp)
                        if ((leftDp + rightDp) / 2f + GooseSpacing.S8.value > inlineLayout.pitch) return@run true
                    }
                }
                val lastNight = nights.last()
                if (GooseNightColumn.of(lastNight) is GooseNightColumn.Bar) {
                    val lastDp = max(with(density) { (numberWidthsPx[lastNight.day] ?: 0).toDp().value }, minNumberDp)
                    val rightEdge = max(GooseSpacing.PageMargin.value + lastDp, inlineLayout.x(lastNight.day) + lastDp / 2f)
                    if (rightEdge + GooseSpacing.S8.value > plotWidth - GooseSpacing.PageMargin.value - widestGuideDp) return@run true
                }
                false
            }
            )
        // From the top down.
        val linesInKey = if (guidesInKey) named.sortedByDescending { it.at }.map { it.label } else emptyList()
        val guideRoom = if (named.isEmpty() || guidesInKey) 0f else widestGuideDp
        val layout = remember(first, last, plotWidth, guideRoom, fontScale, isPaired) {
            GooseNightLayout(first, last, plotWidth, guideRoom = guideRoom, scale = fontScale, isPaired = isPaired)
        }
        val hasNames = layout.isNumbered && nights.isNotEmpty()
        val ticks = if (layout.isNumbered || nights.isEmpty()) {
            emptyList()
        } else {
            gooseTickDays(first, last).map { GooseTick(GoosePlotPosition.Moment(GooseNightLayout.moment(it)), GooseFormatter.axisDate(it)) }
        }
        val datesHeight = if (ticks.isEmpty()) 0.dp else GooseFrameLine
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S20)) {
            // Without a night there is no range, and no day to stand over.
            if (doses.isNotEmpty() && nights.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) { doses.forEach { NightDoseRow(it, layout) } }
            }
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                if (doses.isNotEmpty()) NightTitle(spoken)
                Box(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .tapBesideReading { x ->
                                // The plot is one area: a tap anywhere takes the nearest night.
                                if (nights.isNotEmpty()) open(layout.day(x))
                            }
                            .clearAndSetSemantics {}
                            // The base line stands where it does with names under it.
                            .padding(bottom = if (hasNames) 0.dp else nameRoom - datesHeight),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        GooseChartFrame(
                            unit = saidUnit,
                            height = height + (if (saidUnit.isEmpty()) 0.dp else GooseFrameLine) + datesHeight,
                            axis = GooseChartAxis.Clock(layout.start, layout.end, ZoneOffset.UTC),
                            // Without a night there is no scale either.
                            guides = if (nights.isEmpty()) emptyList() else shownGuides.withoutNumbers(),
                            ticks = ticks,
                            read = { position ->
                                val day = layout.day(position)
                                nights.firstOrNull { it.day == day }?.let {
                                    GoosePlotReading(GooseFormatter.shortDate(day, today), nightValues(it, isPaired, names))
                                }
                            },
                            emptyReason = if (nights.isEmpty()) GooseMissing.NoNights else null,
                        ) { area ->
                            NightColumns(
                                nights, colour, secondColour, isPaired, chosen, unit != null, area, layout, scale,
                                onNumberWidth = { day, wide -> numberWidthsPx[day] = wide },
                            )
                            GooseGuideNumbers(area, shownGuides, most = area.size.width / 4f, hidden = guidesInKey) { fit = it }
                        }
                        if (hasNames) NightNames(nights, chosen, layout, fontScale)
                    }
                    // What TalkBack reads: the names of the lines, then each night at its place, or that there is none.
                    Box(Modifier.matchParentSize()) {
                        val around = if (nights.isEmpty()) listOf(GooseMissing.NoNights.text) else named.map { it.label }
                        if (around.isNotEmpty()) Box(Modifier.fillMaxSize().semantics { contentDescription = around.joinToString(", ") })
                        nights.forEach { night ->
                            key(night.day) {
                                val words = spokenNight(night, today, doses, isPaired, names, spoken)
                                Box(
                                    Modifier
                                        .offset(x = (layout.x(night.day) - layout.pitch / 2f).dp)
                                        .width(layout.pitch.dp)
                                        .fillMaxHeight()
                                        .semantics {
                                            contentDescription = words
                                            role = Role.Button
                                            if (night.day == chosen) selected = true
                                            onClick { open(night.day); true }
                                        },
                                )
                            }
                        }
                    }
                }
                if (nights.isNotEmpty() && (isPaired && names != null || linesInKey.isNotEmpty())) {
                    NightKey(names, (colour as? GooseNightColour.Domain)?.colour ?: tokens.textPrimary, secondColour, linesInKey)
                }
            }
        }
    }
}

/**
 * The page asks for two values a day by naming them, and not by having the second. So a week without any burned energy is still a
 * comparison, with a dash and a reason for each day.
 */
internal fun isPairedPlot(nights: List<GooseNight>, names: Pair<String, String>?, besideColour: Color?): Boolean =
    names != null || besideColour != null || nights.any { it.beside != null }

/** One value, or both with their names. */
private fun nightValues(night: GooseNight, isPaired: Boolean, names: Pair<String, String>?): List<Pair<String, GooseShown>> {
    if (!isPaired) return listOf("" to night.shown.withReason())
    // A day that has no second value was given none.
    val second = night.beside?.shown ?: GooseShown.Missing(GooseMissing.NotLoaded)
    return listOf(names?.first.orEmpty() to night.shown.withReason(), names?.second.orEmpty() to second.withReason())
}

/** The names of two values a day, and the lines whose numbers do not fit in the plot. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NightKey(names: Pair<String, String>?, first: Color, second: Color, lines: List<String>) {
    FlowRow(
        // Each day says both names with their values, and the plot says its lines in either form.
        Modifier.padding(horizontal = GooseSpacing.PageMargin).padding(top = GooseSpacing.S8).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        names?.let { listOf(it.first to first, it.second to second) }.orEmpty().forEach { (name, colour) ->
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(colour, CircleShape))
                GooseText(name, GooseType.Detail)
            }
        }
        lines.forEach { GooseGuideKeyEntry(it) }
    }
}

/** One column of a day: what it shows, how far its middle is from the middle of the day, and how wide it is, both in dp. */
private class NightBar(val column: GooseNightColumn, val offset: Float, val width: Float, val isSecond: Boolean)

private fun barsOf(night: GooseNight, layout: GooseNightLayout, isPaired: Boolean, isChosen: Boolean): List<NightBar> {
    if (!isPaired) {
        val width = if (isChosen) layout.chosenWidth else layout.columnWidth
        return listOf(NightBar(GooseNightColumn.of(night), 0f, width, isSecond = false))
    }
    val second = night.beside?.let { GooseNightColumn.of(it.shown, it.height) } ?: GooseNightColumn.None
    return listOf(
        NightBar(GooseNightColumn.of(night), -layout.pairOffset, layout.pairWidth, isSecond = false),
        NightBar(second, layout.pairOffset, layout.pairWidth, isSecond = true),
    )
}

@Composable
private fun NightColumns(
    nights: List<GooseNight>,
    colour: GooseNightColour,
    secondColour: Color,
    isPaired: Boolean,
    chosen: LocalDate,
    unitIsNamed: Boolean,
    area: GoosePlotArea,
    layout: GooseNightLayout,
    scale: Float,
    onNumberWidth: (LocalDate, Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val glow = rememberGooseGlow()
    val gap = with(LocalDensity.current) { GooseSpacing.S4.toPx() }
    val base = area.y(0f)
    val density = LocalDensity.current
    fun x(night: GooseNight, bar: NightBar) =
        area.x(GoosePlotPosition.Moment(GooseNightLayout.moment(night.day))) + with(density) { bar.offset.dp.toPx() }
    val edge = remember { Path() }
    val dashes = with(LocalDensity.current) { remember(this) { PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())) } }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            nights.forEach { night ->
                val isChosen = night.day == chosen
                barsOf(night, layout, isPaired, isChosen).forEach { bar ->
                    val width = bar.width.dp.toPx()
                    val left = x(night, bar) - width / 2f
                    when (val column = bar.column) {
                        is GooseNightColumn.Bar -> {
                            val hue = when {
                                bar.isSecond -> secondColour
                                colour is GooseNightColour.Domain -> colour.colour
                                else -> GooseRecoveryBands.colour(column.share * 100.0, tokens)
                            }
                            val top = area.y(column.share.toFloat() * scale)
                            drawColumn(hue, isChosen, left, top, width, base)
                            if (isChosen) {
                                edge.reset()
                                edge.moveTo(left, top)
                                edge.lineTo(left + width, top)
                                drawGlowingCurve(path = edge, colour = hue, glow = glow)
                            }
                        }
                        GooseNightColumn.Unscored -> {
                            val top = area.y(scale)
                            drawRect(tokens.textTertiary, Offset(left, top), Size(width, base - top), style = Stroke(1.25.dp.toPx(), pathEffect = dashes))
                        }
                        // Too narrow for the dash itself.
                        GooseNightColumn.None -> if (!layout.hasRoomForDash) {
                            drawRect(tokens.textTertiary, Offset(left, base - Line.toPx() * fontScale / 2f), Size(width, 1.5.dp.toPx()))
                        }
                        GooseNightColumn.Waiting -> Unit
                    }
                }
            }
        }
        nights.forEach { night ->
            key(night.day) {
                barsOf(night, layout, isPaired, night.day == chosen).forEach { bar ->
                    val middle = x(night, bar)
                    when (val column = bar.column) {
                        // Two numbers side by side do not fit. A finger reads them.
                        is GooseNightColumn.Bar -> if (layout.isNumbered && !isPaired) {
                            GoosePlotLabel(middle, area.y(column.share.toFloat() * scale) - gap, GoosePlotLabelEdge.Bottom) {
                                Box(Modifier.onSizeChanged { onNumberWidth(night.day, it.width) }) {
                                    NightNumber(night, if (night.day == chosen) tokens.textPrimary else tokens.textSecondary, unitIsNamed)
                                }
                            }
                        }
                        GooseNightColumn.None -> if (layout.hasRoomForDash) {
                            GoosePlotLabel(middle, base - gap, GoosePlotLabelEdge.Bottom) { GooseText(GooseFormatter.noValue, GooseType.Axis) }
                        }
                        GooseNightColumn.Waiting -> if (layout.isNumbered) {
                            GoosePlotLabel(middle, base - gap, GoosePlotLabelEdge.Bottom) { GoosePlaceholder(width = bar.width.dp) }
                        }
                        GooseNightColumn.Unscored -> Unit
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawColumn(hue: Color, isChosen: Boolean, left: Float, top: Float, width: Float, base: Float) {
    drawRect(
        Brush.verticalGradient(listOf(hue.copy(alpha = if (isChosen) 0.9f else 0.6f), hue.copy(alpha = 0.04f)), startY = top, endY = max(base, top + 1f)),
        Offset(left, top),
        Size(width, base - top),
    )
    if (!isChosen) {
        val edge = 1.dp.toPx()
        drawRect(hue.copy(alpha = 0.6f), Offset(left, top - edge), Size(width, edge * 2f))
    }
}

/**
 * A length of time takes two lines, `7h` over `40m`. A number whose unit is the same on every night stands alone: the unit is
 * said once, by the figure over the plot, or by the plot itself.
 */
@Composable
private fun NightNumber(night: GooseNight, color: Color, unitIsNamed: Boolean) {
    val readout = (night.shown as? GooseShown.Value)?.readout ?: return
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (unitIsNamed) {
            GooseText(GooseReadout(listOf(GooseReadoutPart(readout.parts.first().number))), GooseType.Axis, color = color)
        } else {
            readout.parts.forEach { GooseText(GooseReadout(listOf(it)), GooseType.Axis, color = color) }
        }
    }
}

/** The unit that every number has, and nothing when they differ, have none or come in two parts. */
private fun sharedUnit(values: List<GooseShown>): String? {
    val readouts = values.mapNotNull { (it.withReason() as? GooseShown.Value)?.readout }
    val unit = readouts.firstOrNull()?.parts?.singleOrNull()?.unit ?: return null
    return unit.takeIf { readouts.all { it.parts.singleOrNull()?.unit == unit } }
}

/** The weekday and the date under each column. In very large text every second or third one, back from the last. */
@Composable
private fun NightNames(nights: List<GooseNight>, chosen: LocalDate, layout: GooseNightLayout, scale: Float) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val step = max(1, ceil(28f * scale / layout.pitch).toInt())
    Box(Modifier.fillMaxWidth().height(Line * scale * 2)) {
        nights.forEachIndexed { index, night ->
            if ((nights.size - 1 - index) % step == 0) {
                val color = if (night.day == chosen) tokens.textPrimary else tokens.textTertiary
                GoosePlotLabel(with(density) { layout.x(night.day).dp.toPx() }, 0f, GoosePlotLabelEdge.Top) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        GooseText(GooseFormatter.weekday(night.day), GooseType.Axis, color = color)
                        GooseText(night.day.dayOfMonth.toString(), GooseType.Axis, color = color)
                    }
                }
            }
        }
    }
}

private const val MORNING_AFTER = "the morning after"

/** `Sat 19 Dec, Caffeine, Semaglutide (SC Weekly), Recovery 72% the morning after` */
private fun spokenNight(
    night: GooseNight,
    today: LocalDate,
    doses: List<GooseNightDoses>,
    isPaired: Boolean,
    names: Pair<String, String>?,
    spoken: String?,
): String {
    val taken = doses.filter { night.day in it.days }.map { it.name }
    val after = MORNING_AFTER.takeIf { doses.isNotEmpty() && night.shown.withReason() is GooseShown.Value }
    val said = nightValues(night, isPaired, names).joinToString(", ") { (name, shown) -> if (name.isEmpty()) shown.aloud() else "$name ${shown.aloud()}" }
    val value = listOfNotNull(spoken, said, after).joinToString(" ")
    return (listOf(GooseFormatter.shortDate(night.day, today)) + taken + value).joinToString(", ")
}

/** The row has 8 above and below its words, so 12 stand between two rows, and its marks come 4 under the name. */
@Composable
private fun NightDoseRow(doses: GooseNightDoses, layout: GooseNightLayout) {
    val days = doses.days.filter { it in layout.first..layout.last }
    val count = GooseFormatter.counted(days.size.toLong(), "dose")
    val open = doses.open
    val source = remember { MutableInteractionSource() }
    val tap = if (open == null) Modifier else Modifier.clickable(source, indication = null, role = Role.Button, onClick = open)
    Column(
        tap.gooseRowPress(source, inSheet = false, reach = GooseSpacing.Zero)
            .semantics(mergeDescendants = true) { contentDescription = "${doses.name}, $count" },
        verticalArrangement = Arrangement.spacedBy(-GooseSpacing.S4),
    ) {
        GooseRowFace(
            title = doses.name,
            muted = false,
            lines = emptyList(),
            minHeight = 0.dp,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageMargin).clearAndSetSemantics {},
            opens = open != null,
            lead = { GooseCompoundMark(doses.mark) },
        ) { GooseText(count, GooseType.Body) }
        // The clock of the columns, so a mark stands over its night at every width.
        GooseEventLine(days.map { GooseEvent(GooseNightLayout.moment(it), GooseEvent.Kind.Dose(doses.mark)) }, layout.start, layout.end)
    }
}

/**
 * `Recovery the morning after`, or without a name `The morning after`, between the doses and the nights, where a page cannot put
 * anything. It always stands there: without it a score reads as the one of the day of the doses.
 */
@Composable
private fun NightTitle(name: String?) {
    Row(
        Modifier.padding(horizontal = GooseSpacing.PageMargin).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        if (name != null) {
            GooseText(name, GooseType.RowTitle, Modifier.alignByBaseline().weight(1f, fill = false))
            GooseText(MORNING_AFTER, GooseType.Detail, Modifier.alignByBaseline())
        } else {
            GooseText("The morning after", GooseType.RowTitle)
        }
    }
}

/**
 * A tap that takes nothing from the frame's reading finger: it watches before the frame does and consumes no event. A
 * finger that moved, up, down or sideways, did not tap. [tap] gets the place in dp.
 */
@Composable
private fun Modifier.tapBesideReading(tap: (Float) -> Unit): Modifier {
    val latest by rememberUpdatedState(tap)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var stayed = true
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                if (change == null) {
                    stayed = false
                    break
                }
                if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) stayed = false
                if (!change.pressed) break
            }
            if (stayed) latest(down.position.x.toDp().value)
        }
    }
}
