package com.noop.ui.designsystem.components

import android.graphics.BlurMaskFilter
import android.graphics.LinearGradient
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.domain.LogicalDay
import com.noop.domain.logicalDay
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.ScrubFeel
import com.noop.ui.designsystem.cartesianScrub
import com.noop.ui.designsystem.detent
import com.noop.ui.designsystem.instruments.drawDiagonalHatch
import com.noop.ui.designsystem.railPillLefts
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// The one frame round every plot: the unit, the names of the beams, the grid, the times, and reading with a finger. The twin
// of `GooseChartFrame.swift`: same names, same parameters, same sizes.

// ---- The axis ----

/** A place on an axis: a moment, in seconds since 1970, a day, or a night counted from a dose. */
@Immutable
sealed interface GoosePlotPosition {
    data class Moment(val sec: Long) : GoosePlotPosition
    data class Day(val day: LocalDate) : GoosePlotPosition

    /** 0 is the first night after the dose, −1 the night before it. */
    data class Night(val night: Int) : GoosePlotPosition
}

/** The clock, the days or the nights a plot runs over, from its left edge to its right edge. */
@Immutable
sealed interface GooseChartAxis {
    data class Clock(val start: Long, val end: Long, val zone: ZoneId) : GooseChartAxis

    /** Both days are on it. Each has a column of the same width. */
    data class Days(val first: LocalDate, val last: LocalDate) : GooseChartAxis

    /** Nights around a dose, both on it: −3 to 3. Each has a column of the same width. */
    data class Nights(val first: Int, val last: Int) : GooseChartAxis
}

/** Most times or dates under a plot. */
private const val MOST_TICKS = 5

/** Most nights named under a plot: `−3` to `+3`. */
private const val MOST_NIGHTS = 7
private const val DAY_SEC = 86_400L

/**
 * The steps a clock may have, in seconds: from a second to 12 hours, then whole days. Each is at most 2.5 times the one before
 * it, so a clock never has fewer than two times under it, but for one of a few seconds.
 */
private val ClockSteps =
    listOf(1L, 2L, 5L, 10L, 15L, 30L, 60L, 120L, 300L, 600L, 900L, 1_800L, 3_600L, 7_200L, 10_800L, 21_600L, 43_200L)
private val DaySteps = listOf(1L, 2L, 7L, 14L, 28L, 91L, 182L, 364L).map { it * DAY_SEC }

private val GooseChartAxis.Days.count: Long get() = maxOf(1L, last.toEpochDay() - first.toEpochDay() + 1)
private val GooseChartAxis.Nights.count: Int get() = maxOf(1, last - first + 1)

private val GooseChartAxis.clockLength: Long? get() = (this as? GooseChartAxis.Clock)?.let { it.end - it.start }

/**
 * Up to two hours a finger reads whole seconds, and the reading says them. On a longer clock a minute is only a few points
 * wide.
 */
private val GooseChartAxis.readsSeconds: Boolean get() = clockLength.let { it != null && it <= 7_200L }

/** Where [at] is on a plot by itself. See [GoosePlotSpan], which is the one owner. */
internal fun GooseChartAxis.fraction(at: GoosePlotPosition): Double? = GoosePlotSpan(this).place(at)

/** Where [beam] stands. A mark on a day stands where the day begins, because the change is between two nights. */
internal fun GooseChartAxis.fraction(beam: GooseBeam): Double? {
    val at = beam.at
    return if (beam.kind == GooseBeamKind.Mark && at is GoosePlotPosition.Day) GoosePlotSpan(this).edges(at.day)?.first else fraction(at)
}

/**
 * Whether a [moment], in thousandths of a second, is on the clock. Said here and nowhere else: its first moment is on it, and its last
 * one too, so a live plot may end at now. But where the next Goose day begins at its end, that moment belongs to the next day and is
 * not on it.
 */
internal fun GooseChartAxis.contains(moment: Long): Boolean {
    if (this !is GooseChartAxis.Clock || end <= start || moment < start * 1_000) return false
    return moment < end * 1_000 || (moment == end * 1_000 && gooseDayStart(gooseDay(end, zone), zone) != end)
}

/** The Goose day that a moment belongs to, and when one opens: 04:00 on the clock of [zone]. Both moments are in seconds. */
private fun gooseDay(moment: Long, zone: ZoneId): LocalDate = logicalDay(Instant.ofEpochSecond(moment), zone)
private fun gooseDayStart(day: LocalDate, zone: ZoneId): Long = LogicalDay.start(day, zone)

/** The steps of a screen reader along the axis: a day, a night, or a twenty-fourth of the clock. */
private val GooseChartAxis.steps: Int
    get() = when (this) {
        is GooseChartAxis.Clock -> 24
        is GooseChartAxis.Days -> count.toInt()
        is GooseChartAxis.Nights -> count
    }

private fun GooseChartAxis.step(from: GoosePlotPosition, direction: Int): GoosePlotPosition = when {
    this is GooseChartAxis.Clock && from is GoosePlotPosition.Moment ->
        GoosePlotPosition.Moment((from.sec + direction * maxOf(1L, (end - start) / 24)).coerceIn(start, lastSecond))
    this is GooseChartAxis.Days && from is GoosePlotPosition.Day ->
        GoosePlotPosition.Day(first.plusDays((from.day.toEpochDay() - first.toEpochDay() + direction).coerceIn(0, count - 1)))
    this is GooseChartAxis.Nights && from is GoosePlotPosition.Night ->
        GoosePlotPosition.Night(first + (from.night - first + direction).coerceIn(0, count - 1))
    else -> from
}

/** The last second a finger reads on a clock. */
private val GooseChartAxis.Clock.lastSecond: Long
    get() = if (contains(end * 1_000)) end else maxOf(start, end - (if (readsSeconds) 1 else 60))

/** The place at the right edge. */
private val GooseChartAxis.lastPosition: GoosePlotPosition
    get() = when (this) {
        is GooseChartAxis.Clock -> GoosePlotPosition.Moment(lastSecond)
        is GooseChartAxis.Days -> GoosePlotPosition.Day(last)
        is GooseChartAxis.Nights -> GoosePlotPosition.Night(last)
    }

/** The part of the axis a finger feels as one step: a quarter of an hour, a day, or a night. */
private fun detentOf(at: GoosePlotPosition): Long = when (at) {
    is GoosePlotPosition.Moment -> at.sec / 900
    is GoosePlotPosition.Day -> at.day.toEpochDay()
    is GoosePlotPosition.Night -> at.night.toLong()
}

/**
 * What a finger reads there, and the only place that says how: `14:40`, on a short clock `14:40:25`, over several days
 * `Tue 22 Dec, 14:40`, `22 Dec`, or `2 nights after`. [today] decides whether a date needs its year.
 * Without it the year is always there: it is never wrong, only longer.
 */
internal fun GooseChartAxis.label(at: GoosePlotPosition, today: LocalDate? = null): String = when (at) {
    is GoosePlotPosition.Day -> GooseFormatter.axisDate(at.day)
    is GoosePlotPosition.Night -> GooseFormatter.nightFromDose(at.night)
    is GoosePlotPosition.Moment -> when {
        this !is GooseChartAxis.Clock -> GooseFormatter.noValue
        readsSeconds -> GooseFormatter.timeWithSeconds(at.sec, zone)
        end - start <= 25 * 3_600L -> GooseFormatter.time(at.sec, zone)
        else -> {
            val farAway = Instant.ofEpochSecond(at.sec).atZone(zone).toLocalDate().plusDays(400)
            GooseFormatter.dateTime(at.sec, zone, today = today ?: farAway)
        }
    }
}

/**
 * From its first moment, day or night to its last: `04:00 to 04:00`. Not what a finger reads at the edges, because that is rounded.
 */
internal fun GooseChartAxis.spanned(today: LocalDate? = null): String {
    val ends: Pair<GoosePlotPosition, GoosePlotPosition> = when (this) {
        is GooseChartAxis.Clock -> GoosePlotPosition.Moment(start) to GoosePlotPosition.Moment(end)
        is GooseChartAxis.Days -> GoosePlotPosition.Day(first) to GoosePlotPosition.Day(last)
        is GooseChartAxis.Nights -> GoosePlotPosition.Night(first) to GoosePlotPosition.Night(last)
    }
    return "${label(ends.first, today)} to ${label(ends.second, today)}"
}

/**
 * The times or dates of this axis: whole steps of the local clock, at most five. Midnight is a date where the axis is longer
 * than a day. Nights are counted from the dose, `−3` to `+3`, at most seven, and 0 is one of them.
 * [byDay] leaves out every other time, for a compound taken once a week.
 */
fun GooseChartAxis.ticks(byDay: Boolean = false): List<GooseTick> = when (this) {
    is GooseChartAxis.Days -> {
        val step = (count + MOST_TICKS - 1) / MOST_TICKS
        (last.toEpochDay() downTo first.toEpochDay() step step).reversed().map { epochDay ->
            val day = LocalDate.ofEpochDay(epochDay)
            GooseTick(GoosePlotPosition.Day(day), GooseFormatter.axisDate(day))
        }
    }
    is GooseChartAxis.Nights -> nightTicks()
    is GooseChartAxis.Clock -> clockTicks(byDay)
}

private fun GooseChartAxis.Nights.nightTicks(): List<GooseTick> {
    var step = 1
    var nights = (first..last).toList()
    while (nights.size > MOST_NIGHTS) {
        step += 1
        nights = (first..last).filter { it % step == 0 }
    }
    return nights.map { GooseTick(GoosePlotPosition.Night(it), GooseFormatter.change(from = 0.0, to = it.toDouble(), unit = null).text) }
}

private fun GooseChartAxis.Clock.clockTicks(byDay: Boolean): List<GooseTick> {
    if (end <= start) return emptyList()
    for (step in if (byDay) DaySteps else ClockSteps + DaySteps) {
        val moments = moments(step)
        if (moments.size > MOST_TICKS) continue
        return moments.map { moment ->
            val day = Instant.ofEpochSecond(moment).atZone(zone).toLocalDate()
            val isDate = step >= DAY_SEC || (end - start > 25 * 3_600L && moment == day.atStartOfDay(zone).toEpochSecond())
            val label = when {
                isDate -> GooseFormatter.axisDate(day)
                step < 60 -> GooseFormatter.timeWithSeconds(moment, zone)
                else -> GooseFormatter.time(moment, zone)
            }
            GooseTick(GoosePlotPosition.Moment(moment), label)
        }
    }
    return emptyList()
}

/** Every whole [step] of the local clock on this axis. It gives up past the most a plot may show. */
private fun GooseChartAxis.Clock.moments(step: Long): List<Long> {
    val onTheClock = start + zone.rules.getOffset(Instant.ofEpochSecond(start)).totalSeconds
    // Up to half an hour the steps go by the time that passes. A clock moves by half hours at the least, so they stay on whole
    // ones, and in the hour that it shows twice, both have their times.
    if (step <= 1_800L) {
        val first = start + Math.floorMod(-onTheClock, step)
        return generateSequence(first) { it + step }.takeWhile { it <= end }.take(MOST_TICKS + 1).toList()
    }
    var local = Math.floorDiv(onTheClock, step) * step
    val out = mutableListOf<Long>()
    while (out.size <= MOST_TICKS) {
        val moment = LocalDateTime.ofEpochSecond(local, 0, ZoneOffset.UTC).atZone(zone).toEpochSecond()
        if (moment > end) break
        if (moment >= start) out.add(moment)
        local += step
    }
    return out
}

// ---- Where things stand ----

/**
 * One place in time that every plot of a stack can find on its own axis. A moment is in whole thousandths of a second, with the zone
 * that says to which Goose day it belongs.
 */
@Immutable
internal sealed interface GoosePlotSpot {
    data class Moment(val millis: Long, val zone: ZoneId) : GoosePlotSpot
    data class Day(val day: LocalDate) : GoosePlotSpot
    data class Night(val night: Int) : GoosePlotSpot
}

/** A column of a day in whole parts, whatever the day's length. */
private const val PARTS = 86_400_000L

/**
 * Where things stand across a plot. The one owner: curves, beams, times and the finger all ask it.
 *
 * A plot by itself stands on its [own] axis. In a stack every plot stands on the stack's, so one line down the stack is one moment in
 * all of them. One can have a clock and the next days. A Goose day goes from 04:00 to 04:00 on the clock of its zone, and has 23 or 25
 * hours where the clocks change, so the two agree there as well.
 *
 * [place] leads from a moment to a point, and [spot] from a point to a moment. Both reckon in whole numbers, and nobody else makes a
 * time out of a share of the width. From one plot to another only the spot goes, through [position], without a point.
 */
@Immutable
internal data class GoosePlotSpan(val own: GooseChartAxis, val stack: GooseChartAxis? = null) {
    /** The axis it stands on. Nights are counted from a dose and have no dates, so they stand only among nights. */
    private val ground: GooseChartAxis =
        if (stack == null || (own is GooseChartAxis.Nights) != (stack is GooseChartAxis.Nights)) own else stack
    private val ownZone: ZoneId? = (own as? GooseChartAxis.Clock)?.zone

    private fun opens(day: LocalDate, zone: ZoneId): Long = gooseDayStart(day, zone) * 1_000
    private fun closes(day: LocalDate, zone: ZoneId): Long = opens(day.plusDays(1), zone)
    private fun dayOf(moment: Long, zone: ZoneId): LocalDate = gooseDay(Math.floorDiv(moment, 1_000L), zone)

    // From a moment to a point.

    /**
     * From 0 at the left edge to 1 at the right, and beyond them for what lies outside. Null where the axis has no such place. A day or
     * a night is the middle of its column.
     */
    fun place(spot: GoosePlotSpot): Double? = when (spot) {
        is GoosePlotSpot.Moment -> when (ground) {
            is GooseChartAxis.Clock ->
                if (ground.end <= ground.start) null
                else (spot.millis - ground.start * 1_000).toDouble() / ((ground.end - ground.start) * 1_000).toDouble()
            is GooseChartAxis.Days -> {
                val day = dayOf(spot.millis, spot.zone)
                val opens = opens(day, spot.zone)
                val dayShare = (spot.millis - opens).toDouble() / maxOf(1L, closes(day, spot.zone) - opens).toDouble()
                ((day.toEpochDay() - ground.first.toEpochDay()).toDouble() + dayShare) / ground.count.toDouble()
            }
            is GooseChartAxis.Nights -> null
        }
        is GoosePlotSpot.Day -> edges(spot.day)?.let { (from, to) -> (from + to) / 2 }
        is GoosePlotSpot.Night -> (ground as? GooseChartAxis.Nights)?.let { (spot.night - it.first + 0.5) / it.count }
    }

    /** The same for a place on the plot's own axis. [millis] are for beats. */
    fun place(at: GoosePlotPosition, millis: Int = 0): Double? = spotOf(at, millis)?.let { place(it) }

    /** The edges of a Goose day. */
    fun edges(day: LocalDate): Pair<Double, Double>? = when (ground) {
        is GooseChartAxis.Clock -> {
            val from = place(GoosePlotSpot.Moment(opens(day, ground.zone), ground.zone))
            val to = place(GoosePlotSpot.Moment(closes(day, ground.zone), ground.zone))
            if (from == null || to == null) null else from to to
        }
        is GooseChartAxis.Days -> {
            val index = (day.toEpochDay() - ground.first.toEpochDay()).toDouble()
            index / ground.count to (index + 1) / ground.count
        }
        is GooseChartAxis.Nights -> null
    }

    /** The part of the width that is the plot's own. In a stack its clock can be shorter than the stack's. */
    val extent: Pair<Double, Double>
        get() {
            val (from, to) = when (own) {
                is GooseChartAxis.Clock ->
                    place(GoosePlotSpot.Moment(own.start * 1_000, own.zone)) to place(GoosePlotSpot.Moment(own.end * 1_000, own.zone))
                is GooseChartAxis.Days -> edges(own.first)?.first to edges(own.last)?.second
                is GooseChartAxis.Nights -> 0.0 to 1.0
            }
            return (from ?: 0.0).coerceIn(0.0, 1.0) to (to ?: 1.0).coerceIn(0.0, 1.0)
        }

    // From a point to a moment.

    /**
     * What a finger at [place] points at: a day, a night, or a moment. A moment is a whole minute, on a short clock a whole second, and
     * with [isExact] a thousandth of one.
     */
    fun spot(place: Double, isExact: Boolean = false): GoosePlotSpot {
        val share = if (place.isFinite()) place.coerceIn(0.0, 1.0) else 0.0
        return when (ground) {
            is GooseChartAxis.Clock -> {
                val from = ground.start * 1_000
                val passed = (((ground.end - ground.start) * 1_000).toDouble() * share).roundToLong()
                onOwn(from + passed, ground.zone, from, isExact) { !ground.contains(it) }
            }
            is GooseChartAxis.Days -> {
                val passed = ((ground.count * PARTS).toDouble() * share).roundToLong()
                val index = minOf(ground.count - 1, passed / PARTS)
                val day = ground.first.plusDays(index)
                if (ownZone == null) return GoosePlotSpot.Day(day)
                val from = opens(day, ownZone)
                val until = closes(day, ownZone)
                val offset = ((passed - index * PARTS).toDouble() * (until - from).toDouble() / PARTS.toDouble()).roundToLong()
                onOwn(from + offset, ownZone, from, isExact) {
                    index == ground.count - 1 && it >= until
                }
            }
            is GooseChartAxis.Nights -> {
                val passed = ((ground.count * PARTS).toDouble() * share).roundToLong()
                GoosePlotSpot.Night(ground.first + minOf(ground.count - 1L, passed / PARTS).toInt())
            }
        }
    }

    /** How long the width is, in thousandths of a second. Null without a clock. */
    val length: Long?
        get() {
            val from = spot(0.0, isExact = true) as? GoosePlotSpot.Moment ?: return null
            val until = spot(1.0, isExact = true) as? GoosePlotSpot.Moment ?: return null
            return until.millis - from.millis
        }

    /** How long one screen point is at [moment], in thousandths of a second. Null without a clock. */
    fun pointLength(moment: Long, width: Double): Long? {
        if (!(width > 0)) return null
        if (ground is GooseChartAxis.Days && ownZone != null) {
            val day = dayOf(moment, ownZone)
            val spanMillis = closes(day, ownZone) - opens(day, ownZone)
            return ((spanMillis * ground.count).toDouble() / width).toLong()
        }
        return length?.let { (it / width).toLong() }
    }

    /** [moment] as the clock axis reads it. [isPast] says that it is past the last one of the width. */
    private inline fun onOwn(moment: Long, zone: ZoneId, from: Long, isExact: Boolean, isPast: (Long) -> Boolean): GoosePlotSpot {
        val showsSeconds = if (ownZone != null) own.readsSeconds else ground.readsSeconds
        // 25.6 seconds are still 25, as on a clock. A minute is the nearest one.
        val unit = if (isExact) 1L else if (showsSeconds) 1_000L else 60_000L
        val passed = moment - from
        val whole = from + (passed + (if (showsSeconds) 0L else unit / 2)) / unit * unit
        return GoosePlotSpot.Moment(if (isPast(whole)) from + (passed - 1) / unit * unit else whole, zone)
    }

    // From one plot to another.

    /** What the plot's own axis has at [spot]. Null outside its own hours or days. */
    fun position(spot: GoosePlotSpot): GoosePlotPosition? = when (own) {
        is GooseChartAxis.Clock -> momentOf(spot)?.let { GoosePlotPosition.Moment(Math.floorDiv(it, 1_000L)) }
        is GooseChartAxis.Days -> when (spot) {
            is GoosePlotSpot.Moment -> dayOf(spot.millis, spot.zone)
            is GoosePlotSpot.Day -> spot.day
            is GoosePlotSpot.Night -> null
        }?.takeIf { it in own.first..own.last }?.let { GoosePlotPosition.Day(it) }
        is GooseChartAxis.Nights ->
            (spot as? GoosePlotSpot.Night)?.night?.takeIf { it in own.first..own.last }?.let { GoosePlotPosition.Night(it) }
    }

    /** The moment at [spot] in thousandths of a second. A day is its middle. Null outside the plot's own hours, and without a clock. */
    fun momentOf(spot: GoosePlotSpot): Long? = when (spot) {
        is GoosePlotSpot.Moment -> spot.millis
        is GoosePlotSpot.Day -> ownZone?.let { (opens(spot.day, it) + closes(spot.day, it)) / 2 }
        is GoosePlotSpot.Night -> null
    }?.takeIf { own.contains(it) }

    fun spotOf(at: GoosePlotPosition, millis: Int = 0): GoosePlotSpot? = when (at) {
        is GoosePlotPosition.Moment -> ownZone?.let { GoosePlotSpot.Moment(at.sec * 1_000 + millis, it) }
        is GoosePlotPosition.Day -> GoosePlotSpot.Day(at.day)
        is GoosePlotPosition.Night -> GoosePlotSpot.Night(at.night)
    }

    /** What a finger at [place] reads. */
    fun position(place: Double): GoosePlotPosition? = position(spot(place))

    /**
     * [now] where it has a beam: on the plot's own clock and on that of the stack. A stack of days has no beam for a moment, so nothing
     * in it is marked at now either. With [ahead] and [shows] the one owner of what a plot has at now and after it: the beams of a plot
     * and of a stack, the dot and a compound's mark ask this, what is dim asks [ahead], and a reading asks [shows].
     */
    fun onPlot(now: Long?): Long? = now?.takeIf { own.contains(it * 1_000) && (stack ?: own).contains(it * 1_000) }
}

/** The same for a plot by itself, and for the stack. */
internal fun GooseChartAxis.onPlot(now: Long?): Long? = GoosePlotSpan(this).onPlot(now)

/** The moment from which all of the clock lies ahead. Null when none of it does: on a past day. */
internal fun GooseChartAxis.ahead(now: Long?): Long? =
    if (now == null || this !is GooseChartAxis.Clock || now >= end) null else maxOf(now, start)

/**
 * Whether a reading at [moment], in thousandths of a second, is on the clock. After [now] only when it is worked out. [now] and
 * [workedOutFrom] are in seconds.
 */
internal fun GooseChartAxis.shows(moment: Long, now: Long?, workedOutFrom: Long?): Boolean =
    contains(moment) && (now == null || moment <= now * 1_000 || (workedOutFrom != null && moment >= workedOutFrom * 1_000))

/** A line across the plot with its value. [at] is 0 at the base line and 1 at the top. */
@Immutable
data class GooseGuide(val at: Float, val label: String)

/** A time or a date under the plot. */
@Immutable
data class GooseTick(val at: GoosePlotPosition, val label: String)

/**
 * What a finger reads at one place: the time or the date, and each value with its name. An empty name is left out. With no
 * values the frame says "No reading" after the title.
 */
@Immutable
data class GoosePlotReading(val title: String, val values: List<Pair<String, GooseShown>>)

// ---- The plotting area ----

/** The room a plot draws in, in pixels, edge to edge, between the top line and the times. */
@Immutable
class GoosePlotArea internal constructor(
    val size: Size,
    axis: GooseChartAxis,
    /** The room above the highest value, where its label stands. */
    private val headroom: Float = 0f,
    /** The axis of the stack the plot is in. */
    stack: GooseChartAxis? = null,
) {
    private val span = GoosePlotSpan(axis, stack)

    /** Not a number when the axis has no such place. [millis] are the thousandths of a moment, such as a beat's. */
    fun x(at: GoosePlotPosition, millis: Int = 0): Float = span.place(at, millis)?.let { (it * size.width).toFloat() } ?: Float.NaN

    /**
     * Where a compound's mark for [moment] stands whole: there, or [edge] inside where that is nearer to an edge of the plot, with the
     * moment of that place. So the mark moves along its curve and is never cut.
     */
    internal fun markPlace(moment: Long, edge: Float): Pair<Float, Long> {
        val place = x(GoosePlotPosition.Moment(moment))
        val (left, right) = own
        if (!place.isFinite() || right - left <= 2 * edge) return place to moment
        val inside = place.coerceIn(left + edge, right - edge)
        val spot = if (inside == place) null else span.spot((inside / size.width).toDouble(), isExact = true)
        return if (spot is GoosePlotSpot.Moment) inside to Math.floorDiv(spot.millis, 1_000L) else place to moment
    }

    /** Where the part after [now] begins. Not a number when none of it does. See [GooseChartAxis.ahead]. */
    fun aheadX(now: Long?): Float = span.own.ahead(now)?.let { x(GoosePlotPosition.Moment(it)) } ?: Float.NaN

    /** [now] where it has a beam. See [GoosePlotSpan.onPlot]. */
    fun onPlot(now: Long?): Long? = span.onPlot(now)

    /** The part of the width that is the plot's own, from its left edge to its right. */
    internal val own: Pair<Float, Float> = span.extent.let { (from, to) -> (from * size.width).toFloat() to (to * size.width).toFloat() }

    /** 0 is the base line, 1 the highest value. */
    fun y(share: Float): Float = size.height - share * maxOf(0f, size.height - headroom)
}

/** One reading on a curve. [share] is its height, from 0 to 1. Null where there is no reading. */
@Immutable
data class GoosePlotPoint(val at: GoosePlotPosition, val share: Float?)

/** Where a curve breaks. */
object GooseStretches {
    /**
     * The readings that belong together. A stretch ends at a point with no reading, and where two readings are more than
     * [longestStep] seconds apart. A curve is drawn along each stretch and never from one to the next.
     */
    fun of(points: List<GoosePlotPoint>, longestStep: Long? = null): List<List<GoosePlotPoint>> {
        val stretches = mutableListOf<List<GoosePlotPoint>>()
        var current = mutableListOf<GoosePlotPoint>()
        fun end() {
            if (current.isNotEmpty()) stretches.add(current)
            current = mutableListOf()
        }
        for (point in points) {
            if (point.share == null || !point.share.isFinite()) {
                end()
                continue
            }
            val before = current.lastOrNull()?.at
            if (longestStep != null && before is GoosePlotPosition.Moment && point.at is GoosePlotPosition.Moment &&
                point.at.sec - before.sec > longestStep
            ) {
                end()
            }
            current.add(point)
        }
        end()
        return stretches
    }
}

/** The line through [points], in order of time, broken at every gap. A reading with a gap on both sides is a dot. Remember it. */
fun GoosePlotArea.line(points: List<GoosePlotPoint>, longestStep: Long? = null): Path =
    lineAlong(GooseStretches.of(points, longestStep).map { stretch -> stretch.map { Offset(x(it.at), y(it.share ?: 0f)) } })

/** The line along each of [stretches], and nothing between them. One point is a dot. Remember it. */
internal fun lineAlong(stretches: List<List<Offset>>): Path {
    val path = Path()
    for (stretch in stretches) {
        val places = stretch.filter { it.x.isFinite() }
        val first = places.firstOrNull() ?: continue
        path.moveTo(first.x, first.y)
        for (place in if (places.size == 1) places else places.drop(1)) path.lineTo(place.x, place.y)
    }
    return path
}

// ---- Curves that glow ----

private val CurveCore = 2.2.dp
private val WideGlow = 4.4.dp
private val WideBlur = 7.dp
private val TightBlur = 2.dp
private const val CURVE_FILL = 0.32f

/** Fills kept for curves already drawn: the four a plot may have, and as many it had before. */
private const val FILLS_KEPT = 8

/** What [drawGlowingCurve] draws with. One is enough for all the curves of a plot. See [rememberGooseGlow]. */
@Stable
class GooseGlow internal constructor(density: Density) {
    internal val line = with(density) { Stroke(CurveCore.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round) }

    // Android 8 and 8.1 may ignore the blur, and would then draw a hard wide line. They get the line and its fill.
    private val blurs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    private val wide = if (blurs) with(density) { blurred(WideGlow.toPx(), WideBlur.toPx()) } else null
    private val tight = if (blurs) with(density) { blurred(CurveCore.toPx(), TightBlur.toPx()) } else null

    private val fills = arrayOfNulls<Fill>(FILLS_KEPT)
    private var nextFill = 0

    internal class Fill(val path: Path, val colour: Color, val baseY: Float, val area: android.graphics.Path, val paint: android.graphics.Paint)

    /**
     * The fill under [path], made once and kept. Call it where the path is remembered, and [drawGlowingCurve] makes nothing
     * while it draws.
     */
    internal fun fill(path: Path, colour: Color, baseY: Float): Fill {
        for (index in fills.indices) {
            val kept = fills[index]
            if (kept != null && kept.path === path && kept.colour == colour && kept.baseY == baseY) return kept
        }
        val area = areaUnder(path, baseY)
        val bounds = RectF().also { area.computeBounds(it, true) }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, bounds.top, 0f, maxOf(baseY, bounds.top + 1f),
                colour.copy(alpha = colour.alpha * CURVE_FILL).toArgb(), colour.copy(alpha = 0f).toArgb(), Shader.TileMode.CLAMP,
            )
        }
        return Fill(path, colour, baseY, area, paint).also {
            fills[nextFill] = it
            nextFill = (nextFill + 1) % FILLS_KEPT
        }
    }

    internal fun draw(scope: DrawScope, path: Path, colour: Color) {
        if (wide == null || tight == null) return
        val argb = colour.toArgb()
        wide.color = argb
        tight.color = argb
        scope.drawIntoCanvas {
            it.nativeCanvas.drawPath(path.asAndroidPath(), wide)
            it.nativeCanvas.drawPath(path.asAndroidPath(), tight)
        }
    }

    private fun blurred(width: Float, blur: Float) = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = width
        strokeCap = android.graphics.Paint.Cap.ROUND
        strokeJoin = android.graphics.Paint.Join.ROUND
        // Android spreads a radius of r as a blur of 0.57735 r + 0.5. The iPhone takes the blur itself.
        maskFilter = BlurMaskFilter(maxOf(1f, (blur - 0.5f) / 0.57735f), BlurMaskFilter.Blur.NORMAL)
    }
}

/** The room between each stretch of [path] and the base line. Two stretches are never joined. */
private fun areaUnder(path: Path, baseY: Float): android.graphics.Path {
    val area = android.graphics.Path()
    val measure = PathMeasure(path.asAndroidPath(), false)
    val first = FloatArray(2)
    val last = FloatArray(2)
    do {
        val length = measure.length
        if (length <= 0f) continue
        val stretch = android.graphics.Path()
        measure.getSegment(0f, length, stretch, true)
        measure.getPosTan(0f, first, null)
        measure.getPosTan(length, last, null)
        stretch.lineTo(last[0], baseY)
        stretch.lineTo(first[0], baseY)
        stretch.close()
        area.addPath(stretch)
    } while (measure.nextContour())
    return area
}

/** The paints and filters a glowing curve needs, made once. */
@Composable
fun rememberGooseGlow(): GooseGlow {
    val density = LocalDensity.current
    return remember(density) { GooseGlow(density) }
}

/**
 * A curve: a wide soft glow, a tight glow, a solid line, and a fill that fades to nothing at [baseY]. Without [baseY] there
 * is no fill. [strength] is 0.5 for an estimate after now. Remember [path]: the fill is kept by it.
 */
fun DrawScope.drawGlowingCurve(path: Path, colour: Color, glow: GooseGlow, strength: Float = 1f, baseY: Float? = null) {
    if (path.isEmpty) return
    val lit = colour.copy(alpha = colour.alpha * strength)
    glow.draw(this, path, lit)
    drawPath(path, lit, style = glow.line)
    if (baseY == null) return
    val fill = glow.fill(path, colour, baseY)
    fill.paint.alpha = (255 * strength).roundToInt()
    drawIntoCanvas { it.nativeCanvas.drawPath(fill.area, fill.paint) }
}

/** The dot where a curve meets a beam: 8 across, with an edge in the colour of the surface, so it stands off the curve. */
internal fun DrawScope.drawGooseDot(at: Offset, colour: Color, edge: Color) {
    if (!at.x.isFinite() || !at.y.isFinite()) return
    drawCircle(edge, 5.dp.toPx(), at)
    drawCircle(colour, 4.dp.toPx(), at)
}

/**
 * A stretch with nothing in it, for inside a frame: hatched, with its reason in the middle when there is room. The strap was
 * off: `Not worn`.
 */
@Composable
fun GoosePlotGap(area: GoosePlotArea, from: GoosePlotPosition, to: GoosePlotPosition, reason: GooseMissing) {
    val left = area.x(from)
    val right = area.x(to)
    if (!left.isFinite() || !right.isFinite() || right <= left) return
    val stroke = GooseTheme.tokens.line
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind { drawDiagonalHatch(Offset(left, 0f), Size(right - left, size.height), stroke, Color.Transparent) }
            .clearAndSetSemantics { contentDescription = reason.text },
    ) {
        GooseText(
            reason.text, GooseType.Axis, lines = 1,
            modifier = Modifier.layout { measurable, constraints ->
                val text = measurable.measure(Constraints())
                layout(constraints.maxWidth, constraints.maxHeight) {
                    if (text.width <= right - left) {
                        text.place(((left + right - text.width) / 2f).roundToInt(), (constraints.maxHeight - text.height) / 2)
                    }
                }
            },
        )
    }
}

// ---- The finger ----

// Which readings can be reached, on a plot whose readings are read one by one, such as beats:
//
// - A finger reads the nearest one within its reach, and never one on the other side of a gap. In a gap, and further from every
//   reading than the reach, there is nothing to read.
// - Where one point of the screen holds more than one, a slow finger goes from each to the next, one for every point it moves. The
//   next one has to stand within a point too, with no gap before it. Otherwise the run is over, and the finger goes to where it is,
//   as a quick one does.
// - A screen reader goes from each to the next, also over a gap, and also where two share one moment. Its first step reads the one
//   nearest to now.
//
// [GoosePlotStops] owns which one comes next, and [GoosePlotTouch] what is slow.

/** The readings of a plot that are read one by one. All moments are in whole thousandths of a second. */
class GoosePlotStops internal constructor(
    /** The moment of each, in order. Two can be the same. */
    internal val moments: List<Long>,
    /** How near a finger has to be. */
    private val reach: Long,
    /** Where nothing was measured. A gap holds its first moment and its last given here. */
    private val gaps: List<LongRange>,
    /** What stands at one, by its place in [moments]. */
    internal val read: (Int) -> GoosePlotReading?,
) {
    /** The one a finger at [moment] reads. */
    internal fun near(moment: Long): Int? {
        if (gaps.any { moment in it }) return null
        val next = first { it >= moment }
        return listOf(next - 1, next)
            .filter { it in moments.indices && abs(moments[it] - moment) <= reach && isOpen(moments[it], moment) }
            .minByOrNull { abs(moments[it] - moment) }
    }

    /** Neither moment lies in a gap, and no gap lies between the two. */
    internal fun isOpen(one: Long, other: Long): Boolean =
        gaps.none { one in it || other in it || (it.first < maxOf(one, other) && it.last >= minOf(one, other)) }

    /**
     * The next one for a slow finger, or the one before, or [index] itself where [direction] is 0. Null where a point of the screen,
     * [point] long, holds no more than one, or where the run ends.
     */
    internal fun slowStep(index: Int, direction: Int, point: Long): Int? {
        fun isBeside(other: Int): Boolean =
            other in moments.indices && abs(moments[other] - moments[index]) <= point && isOpen(moments[other], moments[index])
        if (direction != 0) return if (isBeside(index + direction)) index + direction else null
        return if (isBeside(index - 1) || isBeside(index + 1)) index else null
    }

    /** [direction] readings on from [index]. It stays at the first and at the last. */
    internal fun step(index: Int, direction: Int): Int = (index + direction).coerceIn(0, moments.lastIndex)

    /** The next one after a moment at which nothing is read, or the one before it. */
    internal fun step(moment: Long, direction: Int): Int {
        val next = first { it > moment }
        return step(if (direction > 0) next else next - 1, 0)
    }

    /** The one nearest to [moment], however far. */
    internal fun nearest(moment: Long): Int {
        val next = first { it >= moment }
        val before = step(next, -1)
        val after = step(next, 0)
        return if (abs(moments[before] - moment) <= abs(moments[after] - moment)) before else after
    }

    /** The place of the first moment that [isPast], in a list in order. Its size when there is none. */
    private inline fun first(isPast: (Long) -> Boolean): Int {
        var low = 0
        var high = moments.size
        while (low < high) {
            val middle = (low + high) / 2
            if (isPast(moments[middle])) high = middle else low = middle + 1
        }
        return low
    }
}

/** Tells a slow finger from a quick one, in dp and seconds. */
internal class GoosePlotTouch(private var x: Double, time: Double) {
    private var sinceX = x
    private var sinceTime = time
    private var isSlow = true

    /** Points that were moved and have not been a step yet. */
    private var rest = 0.0

    /**
     * One step on or back for a slow finger, or 0 when it has not moved a whole point yet. Never more than one, so that no reading is
     * passed unseen: what is left comes with the next move. Null for a quick finger.
     */
    fun step(to: Double, time: Double): Int? {
        val passed = time - sinceTime
        val isQuick = abs(to - sinceX) > SLOWEST * maxOf(passed, WATCH)
        if (isQuick || passed >= WATCH) {
            isSlow = !isQuick
            sinceX = to
            sinceTime = time
        }
        rest = if (isSlow) rest + to - x else 0.0
        x = to
        if (!isSlow) return null
        if (abs(rest) < 1) return 0
        val step = if (rest > 0) 1 else -1
        rest -= step
        return step
    }

    private companion object {
        /** Points a second. */
        const val SLOWEST = 24.0

        /** How long a finger is watched before it is called slow again. A quick one is known at once. */
        const val WATCH = 0.1
    }
}

/** What a finger reads on one plot: one of the readings that are read one by one, a place on its axis, or nothing. */
internal sealed interface GoosePlotChoice {
    data class Stop(val index: Int) : GoosePlotChoice
    data class At(val position: GoosePlotPosition) : GoosePlotChoice
    data object Nothing : GoosePlotChoice
}

/**
 * How a finger reads one plot, or a stack: what stands there, and what is said of it. The readout and the screen reader both ask it, so
 * they cannot differ.
 */
internal class GoosePlotCursor(
    val span: GoosePlotSpan,
    private val read: ((GoosePlotPosition) -> GoosePlotReading?)?,
    val part: GoosePlotPart,
    /** Decides whether a date needs its year. See [GooseChartAxis.label]. */
    private val today: LocalDate? = null,
    val stops: GoosePlotStops? = null,
) {
    /** What the plot has at a spot, whichever plot of the stack the finger is on. */
    fun choice(spot: GoosePlotSpot): GoosePlotChoice {
        if (stops == null) return span.position(spot)?.let { GoosePlotChoice.At(it) } ?: GoosePlotChoice.Nothing
        return span.momentOf(spot)?.let { stops.near(it) }?.let { GoosePlotChoice.Stop(it) } ?: GoosePlotChoice.Nothing
    }

    /** The spot a finger at [place] reads: that of a reading, or the place itself. */
    fun spot(place: Double): GoosePlotSpot {
        if (stops == null) return span.spot(place)
        val exact = span.spot(place, isExact = true)
        return spotOf(choice(exact)) ?: exact
    }

    /** Where a slow finger goes from [choice] on a plot [width] wide, in dp. Null where it goes to where it is. */
    fun slowStep(choice: GoosePlotChoice?, direction: Int, width: Double): GoosePlotChoice? {
        if (stops == null || choice !is GoosePlotChoice.Stop || choice.index !in stops.moments.indices) return null
        val point = span.pointLength(stops.moments[choice.index], width) ?: return null
        return stops.slowStep(choice.index, direction, point)?.let { GoosePlotChoice.Stop(it) }
    }

    fun spotOf(choice: GoosePlotChoice): GoosePlotSpot? = when (choice) {
        is GoosePlotChoice.Stop -> stops?.moments?.getOrNull(choice.index)
            ?.let { span.spotOf(GoosePlotPosition.Moment(Math.floorDiv(it, 1_000L)), Math.floorMod(it, 1_000L).toInt()) }
        is GoosePlotChoice.At -> span.spotOf(choice.position)
        GoosePlotChoice.Nothing -> null
    }

    fun reading(choice: GoosePlotChoice): GoosePlotReading? = when (choice) {
        is GoosePlotChoice.Stop -> stops?.read?.invoke(choice.index)
        is GoosePlotChoice.At -> read?.invoke(choice.position)
        GoosePlotChoice.Nothing -> null
    }

    fun title(spot: GoosePlotSpot, reading: GoosePlotReading?): String =
        reading?.title ?: span.position(spot)?.let { span.own.label(it, today) } ?: GooseFormatter.noValue

    /**
     * A plot without a value says so. A stack only when it was asked for one and has nothing there. A title alone from it means
     * that the values are its plots'.
     */
    fun saysNoReading(reading: GoosePlotReading?): Boolean = if (part == GoosePlotPart.Stack) read != null && reading == null else true

    /** One step of a screen reader, from what is read now, or from [now] or the right edge when nothing is. */
    fun step(spot: GoosePlotSpot?, choice: GoosePlotChoice?, now: GoosePlotPosition?, direction: Int): GoosePlotChoice {
        val start = now ?: span.own.lastPosition
        if (stops == null || stops.moments.isEmpty()) {
            return GoosePlotChoice.At(span.own.step(spot?.let { span.position(it) } ?: start, direction))
        }
        if (choice is GoosePlotChoice.Stop) return GoosePlotChoice.Stop(stops.step(choice.index, direction))
        val moment = spot?.let { span.momentOf(it) }
        if (moment != null) return GoosePlotChoice.Stop(stops.step(moment, direction))
        return GoosePlotChoice.Stop(stops.nearest(span.spotOf(start)?.let { span.momentOf(it) } ?: 0L))
    }
}

/**
 * What a finger reads. Only what follows the finger looks at it, so the curves are not drawn again.
 *
 * It holds a spot and not a place of the width: each plot of a stack finds its own moment, day or night there, and the beam stands at
 * it. So when a live plot moves on under a finger, the beam and every value stay at the same moment.
 */
@Stable
internal class GoosePlotFinger {
    var at: GoosePlotSpot? by mutableStateOf(null)
        private set

    /** Which reading of a plot was chosen. Two can share one moment, so the spot does not say it. */
    private var chosen: Chosen? by mutableStateOf(null)
    private var touch: GoosePlotTouch? = null
    private var feltAt = 0L

    private class Chosen(val plot: Any, val index: Int)

    /** What [cursor] reads now. [plot] says whose it is. */
    fun choice(cursor: GoosePlotCursor, plot: Any): GoosePlotChoice? {
        val spot = at ?: return null
        val mine = chosen?.takeIf { it.plot === plot }?.let { GoosePlotChoice.Stop(it.index) }
        // New readings can have come in under the finger, so the index counts only while it is still at the spot.
        return if (mine != null && cursor.spotOf(mine) == spot) mine else cursor.choice(spot)
    }

    /** A finger at [x] on a plot [width] wide, in dp. [now] is in milliseconds. True when it should feel a step. */
    fun move(x: Double, width: Double, cursor: GoosePlotCursor, plot: Any, now: Long): Boolean {
        if (!(width > 0)) return false
        val step = touch?.step(x, now / 1_000.0)
        if (touch == null) touch = GoosePlotTouch(x, now / 1_000.0)
        val next = step?.let { cursor.slowStep(choice(cursor, plot), it, width) } as? GoosePlotChoice.Stop
        val stops = cursor.stops
        val rawMoment = cursor.span.momentOf(cursor.span.spot(x / width, isExact = true))
        if (next != null && stops != null && next.index in stops.moments.indices &&
            rawMoment != null && stops.isOpen(stops.moments[next.index], rawMoment)
        ) {
            return choose(next, cursor, plot, now)
        }
        chosen = null
        return rest(cursor.spot(x / width), cursor, now)
    }

    /** Keeps the beam and the reading on the same stop when live readings update under a held finger. */
    fun sync(cursor: GoosePlotCursor, plot: Any, now: Long) {
        val spot = at ?: return
        val mine = chosen?.takeIf { it.plot === plot } ?: return
        if (cursor.spotOf(GoosePlotChoice.Stop(mine.index)) == spot) return
        val fallback = cursor.choice(spot)
        if (fallback is GoosePlotChoice.Stop) {
            choose(fallback, cursor, plot, now)
        } else {
            chosen = null
        }
    }

    /** True when the finger should feel a step. */
    fun choose(choice: GoosePlotChoice, cursor: GoosePlotCursor, plot: Any, now: Long): Boolean {
        chosen = (choice as? GoosePlotChoice.Stop)?.let { Chosen(plot, it.index) }
        return rest(cursor.spotOf(choice), cursor, now)
    }

    private fun rest(spot: GoosePlotSpot?, cursor: GoosePlotCursor, now: Long): Boolean {
        val before = at?.let { cursor.span.position(it) }
        val next = spot?.let { cursor.span.position(it) }
        if (spot == at) return false
        at = spot
        if (before == null || next == null || !GooseMotion.detent(detentOf(before), detentOf(next), now - feltAt, true)) return false
        feltAt = now
        return true
    }

    fun lift() {
        at = null
        chosen = null
        touch = null
    }
}

/** Whose reading it is. */
internal enum class GoosePlotPart { Plot, InStack, Stack }

/**
 * What a plot inside a [GooseStack] shares with the others: the finger, and the [axis] they all stand on. The stack draws the beams
 * and the times.
 */
@Immutable
internal class GooseStackPlace(val finger: GoosePlotFinger, val reads: Boolean, val axis: GooseChartAxis)

/** Set by [GooseStack] for the plots in it. */
internal val LocalGooseStackPlace = compositionLocalOf<GooseStackPlace?> { null }

/** The values of the grid stand at the left. For a line that only climbs through the day: strain, eaten, burned. */
val LocalGooseGuidesAtLeft = staticCompositionLocalOf { false }

/** The surface a plot stands on. Null is the page; a sheet passes its own. */
internal val LocalGoosePlotGround = compositionLocalOf<Color?> { null }

/** True while a finger readout stands over the plot. */
internal val LocalGoosePlotIsReading = compositionLocalOf { false }

// ---- The frame ----

/** The top line, or the times, with the gap beside it: 16 and 4. */
private val LineRoom = 20.dp

/** Room for the glow of the highest point, where no line has a label. */
private val GlowRoom = 6.dp

/** The blur of the rim round a number over a plot. It fades within about twice as much. */
private val RimBlur = 1.5.dp

/** Between two names in the top line. */
private val Between = GooseSpacing.S8

/** Between two times or dates. */
private val BetweenTicks = GooseSpacing.S16

/**
 * The frame round a plot. It runs edge to edge and its labels keep the 20 margin.
 *
 * - [height]: the plot with its top line and its times, at the default text size. Larger text adds to it.
 * - [guides]: the base line and at most two others, or three when the lowest of them is not at 0. The base line is always drawn,
 *   with or without a label.
 * - [ticks]: at most five, and seven on an axis of nights. One that comes nearer than 16 to another is left out, never one of the two
 *   ends.
 * - [beams]: drawn behind the plot. One outside the axis is left out.
 * - [read]: what a finger moved sideways reads. Null at that place: "No reading". Without [read] no finger is followed.
 * - [emptyReason]: stands in the middle in place of the plot and the beams.
 * - [loadingText]: stands in the middle while it loads, in place of the bar: "Loading Mon 21 Dec". Only for the first plot of a page
 *   about a day.
 * - [spoken]: what a screen reader calls the plot, where the [unit] does not say it.
 * - [stops]: the readings a finger goes to one by one. Away from them it reads [read].
 * - [plot]: draws in the area it is given. It is not drawn again while a finger moves.
 *
 * An empty [unit] with no named beam has no top line. In a [GooseStack] the beams, their names and the times are the stack's,
 * and the frame leaves them out.
 */
@Composable
fun GooseChartFrame(
    unit: String,
    height: Dp,
    axis: GooseChartAxis,
    modifier: Modifier = Modifier,
    guides: List<GooseGuide> = emptyList(),
    ticks: List<GooseTick> = emptyList(),
    beams: List<GooseBeam> = emptyList(),
    read: ((GoosePlotPosition) -> GoosePlotReading?)? = null,
    emptyReason: GooseMissing? = null,
    loading: Boolean = false,
    loadingText: String? = null,
    spoken: String? = null,
    stops: GoosePlotStops? = null,
    plot: @Composable (GoosePlotArea) -> Unit,
) {
    val stack = LocalGooseStackPlace.current
    val ownFinger = remember { GoosePlotFinger() }
    val isEmpty = emptyReason != null || loading
    val ownBeams = if (stack != null || isEmpty) emptyList() else axis.shown(beams)
    val mostTicks = if (axis is GooseChartAxis.Nights) MOST_NIGHTS else MOST_TICKS
    val ownTicks = if (stack == null) ticks.filter { axis.fraction(it.at) != null }.take(mostTicks) else emptyList()
    val reading = if (isEmpty) null else read
    val part = if (stack == null) GoosePlotPart.Plot else GoosePlotPart.InStack
    val cursor = GoosePlotCursor(GoosePlotSpan(axis, stack?.axis), reading, part, stops = if (isEmpty) null else stops)
    val finger = if (reading != null || stack?.reads == true) stack?.finger ?: ownFinger else null
    LaunchedEffect(stops?.moments) {
        finger?.sync(cursor, ownFinger, SystemClock.elapsedRealtime())
    }
    val hasTop = unit.isNotEmpty() || ownBeams.any { it.name != null }
    val plotHeight = maxOf(1.dp, height - (if (hasTop) LineRoom else 0.dp) - (if (ownTicks.isEmpty()) 0.dp else LineRoom))
    Box(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            if (hasTop) GoosePlotTopLine(unit, axis, ownBeams, if (reading == null) null else finger)
            Box(Modifier.fillMaxWidth().height(plotHeight)) {
                BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().goosePlotScrub(cursor, finger, ownFinger)) {
                    val size = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                    val labelRoom = with(LocalDensity.current) { GooseType.Axis.lineHeight.toPx() }
                    val headroom = with(LocalDensity.current) {
                        // One line of Axis at the user's text size, for the label above the highest line.
                        if (guides.isEmpty()) GlowRoom.toPx() else labelRoom
                    }
                    val area = remember(axis, size, headroom, stack?.axis) { GoosePlotArea(size, axis, headroom, stack?.axis) }
                    if (stack == null && !isEmpty) {
                        GooseBeams(axis, ownBeams, finger, Modifier.fillMaxSize()) {
                            finger?.let { f -> f.choice(cursor, ownFinger)?.let { cursor.spotOf(it) } ?: f.at }
                        }
                    }
                    GoosePlotGrid(area, guides)
                    // The lines stand under the data, the numbers over it.
                    if (isEmpty) {
                        Box(Modifier.fillMaxSize().padding(horizontal = GooseSpacing.PageMargin), contentAlignment = Alignment.Center) {
                            val words = emptyReason?.text ?: loadingText
                            if (words != null) GooseText(words, GooseType.Body.copy(textAlign = TextAlign.Center))
                            else GoosePlaceholder(width = 120.dp)
                        }
                    } else {
                        // In a stack a plot draws its own hours and not those around them.
                        val (left, right) = area.own
                        val isReading = reading != null && finger?.at != null
                        CompositionLocalProvider(LocalGoosePlotIsReading provides isReading) {
                            Box(Modifier.fillMaxSize().drawWithContent { clipRect(left = left, right = right) { this@drawWithContent.drawContent() } }) {
                                plot(area)
                            }
                        }
                    }
                    GoosePlotGuideLabels(area, guides, labelRoom)
                }
                if (reading != null && finger != null) {
                    GoosePlotReader(spoken ?: unit, ownBeams, cursor, finger, ownFinger, Modifier.fillMaxSize())
                }
            }
            if (ownTicks.isNotEmpty()) GoosePlotTicks(axis, ownTicks)
        }
        if (reading != null && finger != null) GoosePlotReadout(cursor, finger, ownFinger)
    }
}

/** A finger held still for a moment reads where it rests, as on the iPhone. */
private val PlotFeel = ScrubFeel(holdToScrub = true)

/** A finger moved sideways moves [finger]. One moved up or down is left to the page. [plot] says whose finger it is. */
@Composable
private fun Modifier.goosePlotScrub(cursor: GoosePlotCursor, finger: GoosePlotFinger?, plot: Any): Modifier {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    // Only the gesture reads it, so nothing is drawn again for it.
    val width = remember { FloatArray(1) }
    // A plot that gets new readings under a finger goes on with them.
    val latest by rememberUpdatedState(cursor)
    return onSizeChanged { width[0] = it.width / density.density }.cartesianScrub(
        // Not the axis: that of a live plot moves on under the finger.
        finger != null, finger, density,
        pinOnRelease = { false },
        feel = { PlotFeel },
        onScrub = { fraction, _ ->
            if (finger?.move(fraction * width[0], width[0].toDouble(), latest, plot, SystemClock.elapsedRealtime()) == true) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        },
        onRelease = { finger?.lift() },
    )
}

/** The lines over the base line: two at most, and three when none is at 0, as over the stages of a night. */
private fun List<GooseGuide>.others(): List<GooseGuide> = filter { it.at > 0f }.take(if (any { it.at <= 0f }) 2 else 3)

/** The base line and the other lines, under the data. */
@Composable
private fun GoosePlotGrid(area: GoosePlotArea, guides: List<GooseGuide>) {
    val tokens = GooseTheme.tokens
    val others = remember(guides) { guides.others() }
    Spacer(
        Modifier.fillMaxSize().drawBehind {
            val line = Size(size.width, 1.dp.toPx())
            drawRect(tokens.line, Offset(0f, size.height - line.height), line)
            for (index in others.indices) drawRect(tokens.faintLine, Offset(0f, area.y(others[index].at)), line)
        },
    )
}

/** The value of each line above it, over the data, so that a curve passes behind a number and never through a digit. */
@Composable
private fun GoosePlotGuideLabels(area: GoosePlotArea, guides: List<GooseGuide>, labelRoom: Float) {
    val atLeft = LocalGooseGuidesAtLeft.current
    val shown = remember(guides, area.size, labelRoom) {
        val base = guides.firstOrNull { it.at <= 0f }
        val candidates = (guides.others() + listOfNotNull(base)).sortedByDescending { it.at }
        buildList {
            var lastY: Float? = null
            for (guide in candidates) {
                val y = area.y(maxOf(0f, guide.at))
                if (y < labelRoom - 0.5f) continue
                val prev = lastY
                if (prev != null && y - prev < labelRoom) continue
                add(guide)
                lastY = y
            }
        }
    }
    for (guide in shown) GoosePlotGuideLabel(guide.label, area.y(maxOf(0f, guide.at)), atLeft)
}

@Composable
private fun GoosePlotGuideLabel(text: String, lineY: Float, atLeft: Boolean) {
    GoosePlotNumber(
        text,
        modifier = Modifier.clearAndSetSemantics {}.layout { measurable, constraints ->
            val label = measurable.measure(Constraints())
            val margin = GooseSpacing.PageMargin.roundToPx()
            layout(constraints.maxWidth, constraints.maxHeight) {
                label.place(if (atLeft) margin else constraints.maxWidth - margin - label.width, lineY.roundToInt() - label.height)
            }
        },
    )
}

/**
 * A number that stands over a plot, in Axis, with a soft rim about 3 wide in the colour of the ground. A rim and not a box: a box
 * would cut a hole in the colour under a curve.
 */
@Composable
internal fun GoosePlotNumber(text: String, modifier: Modifier = Modifier, color: Color = GooseTheme.tokens.textTertiary) {
    PlotRim(modifier) { role, ground -> GooseText(text, role, color = ground ?: color, lines = 1) }
}

/** The same for a number with its unit from the formatter. */
@Composable
internal fun GoosePlotNumber(text: GooseReadout, modifier: Modifier = Modifier, color: Color = GooseTheme.tokens.textTertiary) {
    PlotRim(modifier) { role, ground ->
        // A readout draws its unit in a colour of its own, so the copies under it are plain words.
        if (ground == null) GooseText(text, role, color = color, lines = 1) else GooseText(text.text, role, color = ground, lines = 1)
    }
}

/** A feathered ground halo knocks out bright curves inside and between digits without cutting a sharp box in curve fills. */
@Composable
private fun PlotRim(modifier: Modifier, number: @Composable (role: TextStyle, ground: Color?) -> Unit) {
    val ground = LocalGoosePlotGround.current ?: GooseTheme.tokens.page
    val density = LocalDensity.current
    val role = remember(ground, density) {
        // Android spreads a radius of r as a blur of 0.57735 r + 0.5. The iPhone takes the blur itself.
        val radius = maxOf(1f, (with(density) { RimBlur.toPx() } - 0.5f) / 0.57735f)
        GooseType.Axis.copy(shadow = Shadow(ground, Offset.Zero, radius))
    }
    val haloPaint = remember(ground, density) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = ground.toArgb()
                val blur = maxOf(1f, (with(density) { 2.5.dp.toPx() } - 0.5f) / 0.57735f)
                maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
            }
        } else {
            null
        }
    }
    Box(
        modifier.drawBehind {
            val outX = 3.dp.toPx()
            val inY = 2.dp.toPx()
            val tall = maxOf(1f, size.height - 2f * inY)
            val radius = tall / 2f
            if (haloPaint != null) {
                drawIntoCanvas {
                    it.nativeCanvas.drawRoundRect(-outX, inY, size.width + outX, size.height - inY, radius, radius, haloPaint)
                }
            } else {
                drawRoundRect(
                    ground.copy(alpha = 0.85f),
                    Offset(-outX / 2f, inY),
                    Size(size.width + outX, tall),
                    CornerRadius(radius, radius),
                )
            }
        },
    ) {
        Box(Modifier.clearAndSetSemantics {}) {
            number(role, ground)
            number(role, ground)
        }
        number(role, null)
    }
}

/**
 * The unit at the left and the names of the beams at their beams. While [finger] reads, the reading stands here instead. A
 * null [finger] never replaces it.
 */
@Composable
internal fun GoosePlotTopLine(unit: String, axis: GooseChartAxis, beams: List<GooseBeam>, finger: GoosePlotFinger?) {
    val tokens = GooseTheme.tokens
    val named = beams.filter { it.name != null }
    Layout(
        content = {
            GooseText(GooseReadout(listOf(GooseReadoutPart(unit))), GooseType.Axis)
            for (beam in named) {
                GooseText(beam.name.orEmpty(), GooseType.Axis, color = if (beam.kind == GooseBeamKind.Bed) tokens.bedWord else tokens.textPrimary)
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            // [GoosePlotReader] says the same words with the reading.
            .then(if (finger != null) Modifier.clearAndSetSemantics {} else Modifier)
            .graphicsLayer { alpha = if (finger?.at == null) 1f else 0f },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val margin = GooseSpacing.PageMargin.roundToPx()
        // In very large text one name can be wider than the plot. It goes on under itself.
        val labels = measurables.map { it.measure(Constraints(maxWidth = maxOf(0, width - 2 * margin))) }
        val placed = GoosePlotLabels.topLine(
            width = width.toFloat(), margin = margin.toFloat(), between = Between.toPx(),
            unit = labels.first().width.toFloat(),
            centres = named.map { ((axis.fraction(it) ?: 0.0) * width).toFloat() },
            widths = labels.drop(1).map { it.width.toFloat() },
        )
        // The reading stands here too, so the line keeps its height when it has no words of its own.
        val heights = IntArray(placed.rows) { (LineRoom - GooseSpacing.S4).roundToPx() }
        labels.forEachIndexed { index, label ->
            val row = if (index == 0) 0 else placed.names[index - 1].row
            heights[row] = maxOf(heights[row], label.height)
        }
        layout(width, heights.sum()) {
            labels.first().place(margin, 0)
            placed.names.forEachIndexed { index, name -> labels[index + 1].place(name.left.roundToInt(), heights.take(name.row).sum()) }
        }
    }
}

/** The times or dates, each centred under its place. The night of the dose is in Primary. */
@Composable
internal fun GoosePlotTicks(axis: GooseChartAxis, ticks: List<GooseTick>) {
    val tokens = GooseTheme.tokens
    Layout(
        content = {
            for (tick in ticks) {
                if (tick.at == GoosePlotPosition.Night(0)) GooseText(tick.label, GooseType.Axis, color = tokens.textPrimary, lines = 1)
                else GooseText(tick.label, GooseType.Axis, lines = 1)
            }
        },
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) { measurables, constraints ->
        val labels = measurables.map { it.measure(Constraints()) }
        val width = constraints.maxWidth
        val lefts = GoosePlotLabels.ticks(
            width = width.toFloat(), margin = GooseSpacing.PageMargin.toPx(), between = BetweenTicks.toPx(),
            centres = ticks.map { ((axis.fraction(it.at) ?: 0.0) * width).toFloat() },
            widths = labels.map { it.width.toFloat() },
        )
        layout(width, labels.maxOfOrNull { it.height } ?: 0) {
            lefts.forEachIndexed { index, left -> if (left != null) labels[index].place(left.roundToInt(), 0) }
        }
    }
}

private const val NO_READING = "No reading"

/**
 * What the finger reads, in place of the top line. More than one row goes down over the plot and moves nothing. A plot in a
 * stack leaves the place to the stack, and the stack leaves to its plots what they read, so that neither says it twice.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GoosePlotReadout(
    cursor: GoosePlotCursor,
    finger: GoosePlotFinger,
    /** Whose readout it is. */
    plot: Any,
) {
    val at = finger.at ?: return
    val choice = finger.choice(cursor, plot) ?: return
    val reading = cursor.reading(choice)
    val tokens = GooseTheme.tokens
    FlowRow(
        Modifier
            .clearAndSetSemantics {}
            .padding(horizontal = GooseSpacing.PageMargin)
            .background(LocalGoosePlotGround.current ?: tokens.page),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        if (cursor.part != GoosePlotPart.InStack) GooseText(cursor.title(at, reading), GooseType.Axis, color = tokens.textPrimary)
        if (reading == null || reading.values.isEmpty()) {
            if (cursor.saysNoReading(reading)) GooseText(NO_READING, GooseType.Axis, color = tokens.textSecondary)
        } else {
            for ((name, shown) in reading.values) {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    if (name.isNotEmpty()) GooseText(name, GooseType.Axis, Modifier.alignByBaseline().weight(1f, fill = false), color = tokens.textSecondary)
                    when (val written = shown.withReason()) {
                        is GooseShown.Value -> GooseText(written.readout, GooseType.Axis, Modifier.alignByBaseline(), color = tokens.textPrimary)
                        is GooseShown.Missing -> GooseText(
                            "${GooseFormatter.noValue} ${written.reason.text}", GooseType.Axis, Modifier.alignByBaseline(), color = tokens.textSecondary,
                        )
                        GooseShown.Loading -> GoosePlaceholder(width = 40.dp)
                    }
                }
            }
        }
    }
}

/** The plot for a screen reader: its name or its unit, the reading, and steps along the axis. */
@Composable
internal fun GoosePlotReader(
    name: String,
    beams: List<GooseBeam>,
    cursor: GoosePlotCursor,
    finger: GoosePlotFinger,
    /** Whose reader it is. */
    plot: Any,
    modifier: Modifier,
) {
    val label = remember(name, beams) {
        val words = GooseReadout(listOf(GooseReadoutPart(name))).spoken
        (listOf(words) + beams.mapNotNull { it.name }).filter { it.isNotEmpty() }.joinToString(", ")
    }
    Spacer(
        modifier.semantics {
            contentDescription = label
            val at = finger.at
            val choice = finger.choice(cursor, plot)
            // Without words of its own TalkBack would read the place on the axis as a percentage.
            stateDescription = if (at == null || choice == null) "" else spokenReading(cursor, at, choice)
            val now = beams.firstOrNull { it.kind == GooseBeamKind.Now }?.at
            // TalkBack only says where it wants to go. One step on or back from here is one step of the cursor. With nothing read
            // yet it stands past the last one, so that a step back is there also when there is only one reading.
            val moments = cursor.stops?.moments.orEmpty()
            val place = (at ?: now?.let { cursor.span.spotOf(it) })?.let { cursor.span.place(it) } ?: 1.0
            val (current, last) = when {
                moments.isEmpty() -> (place * cursor.span.own.steps).toFloat() to cursor.span.own.steps.toFloat()
                choice is GoosePlotChoice.Stop -> choice.index.toFloat() to moments.lastIndex.toFloat()
                at != null -> (cursor.step(at, choice, now, -1) as GoosePlotChoice.Stop).index + 0.5f to moments.size.toFloat()
                else -> moments.size.toFloat() to moments.size.toFloat()
            }
            progressBarRangeInfo = ProgressBarRangeInfo(current.coerceIn(0f, last), 0f..last, maxOf(0, last.toInt() - 1))
            setProgress { target ->
                val next = when {
                    abs(target - current) <= 1.01f -> cursor.step(at, choice, now, if (target > current) 1 else -1)
                    moments.isEmpty() -> cursor.choice(cursor.spot(target.toDouble() / last))
                    else -> GoosePlotChoice.Stop(target.roundToInt().coerceIn(moments.indices))
                }
                finger.choose(next, cursor, plot, SystemClock.elapsedRealtime())
                true
            }
        },
    )
}

private fun spokenReading(cursor: GoosePlotCursor, at: GoosePlotSpot, choice: GoosePlotChoice): String {
    val reading = cursor.reading(choice)
    if (reading == null || reading.values.isEmpty()) {
        val title = cursor.title(at, reading)
        return if (cursor.saysNoReading(reading)) "$title, $NO_READING" else title
    }
    val values = reading.values.map { (name, shown) ->
        if (name.isEmpty()) shown.aloud() else "$name ${shown.aloud()}"
    }
    return (listOf(reading.title) + values).joinToString(", ")
}

// ---- Where the labels stand ----

/** Where the labels of a plot stand. None covers another, and none is left out above the plot. */
internal object GoosePlotLabels {
    class Name(val left: Float, val row: Int)

    class TopLine(val names: List<Name>, val rows: Int)

    /**
     * The left edge and the row of each name, and how many rows there are. The unit is at the left, on the first row, and has it to
     * itself when a name stands there. A name is centred on its beam and pushed aside by the next one. One that has no room goes
     * to the next row: a line down the plot without its name says nothing.
     */
    fun topLine(width: Float, margin: Float, between: Float, unit: Float, centres: List<Float>, widths: List<Float>): TopLine {
        val names = MutableList(widths.size) { Name(margin, 0) }
        var waiting = widths.indices.toList()
        var row = 0
        while (waiting.isNotEmpty()) {
            val lefts = railPillLefts(waiting.map { centres[it] - margin }, waiting.map { widths[it] }, maxOf(0f, width - 2 * margin), between)
            waiting.forEachIndexed { index, name -> names[name] = Name((lefts[index] ?: 0f) + margin, row) }
            val left = waiting.filterIndexed { index, _ -> lefts[index] == null }
            if (left.size == waiting.size) break
            waiting = left
            row += 1
        }
        val first = names.filter { it.row == 0 }.minOfOrNull { it.left }
        val unitAlone = unit > 0f && first != null && margin + unit + between > first
        val placed = if (unitAlone) names.map { Name(it.left, it.row + 1) } else names
        return TopLine(placed, (placed.maxOfOrNull { it.row } ?: 0) + 1)
    }

    /**
     * The left edge of each time. It is centred under its place. One nearer than [between] to the one before it or to the last is left
     * out, but never the first or the last: they say where the plot begins and ends. No plot needs a rule of its own for it.
     */
    fun ticks(width: Float, margin: Float, between: Float, centres: List<Float>, widths: List<Float>): List<Float?> {
        val lefts = centres.indices.map { maxOf(margin, minOf(centres[it] - widths[it] / 2f, width - margin - widths[it])) }
        var edge = Float.NEGATIVE_INFINITY
        return lefts.mapIndexed { index, left ->
            val isEnd = index == 0 || index == lefts.lastIndex
            if (!isEnd && (left < edge + between || left + widths[index] + between > lefts.last())) return@mapIndexed null
            edge = left + widths[index]
            left
        }
    }
}
