package com.noop.ui.designsystem.components

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.os.Build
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

// The day as a clock of 24 hours, noon at the top. The twin of `GooseDial.swift`: same names, same parameters, same sizes.

/**
 * Last night's sleep, from one moment to a later one, in seconds since 1970.
 *
 * [zone] and [place] are the clock and the place it was slept on: "Sydney". Leave out what is not known. They change only the
 * words in the key. The arc stands on the dial's own clock, like everything else on it.
 */
@Immutable
data class GooseDialSpan(val start: Long, val end: Long, val zone: ZoneId? = null, val place: String? = null)

/**
 * The compound on the inner ring: the one the user chose, or the one with the largest share of its limit at bed. [from] is when
 * the dose was taken, [until] when it falls below its limit. With no limit, [until] is when it falls to 1% of its last dose, or
 * the end of the day. The part after [estimatedFrom] is dim, on today only: nothing is dimmed on a past
 * day.
 */
@Immutable
data class GooseDialCompound(val mark: GooseMark, val name: String, val from: Long, val until: Long, val estimatedFrom: Long?)

/** A dose that was taken. One that is snoozed or still due is not on the ring, so the caller leaves it out. */
@Immutable
data class GooseDialDose(val at: Long, val mark: GooseMark, val spoken: String)

/**
 * What stands under the Recovery figure. A band has its words and the colour of its dot from one place, so they cannot
 * disagree. Anything else, such as "Recovery" or "Loading Mon 21 Dec", has no dot.
 */
@Immutable
sealed interface GooseDialBand {
    val text: String
    val tone: GooseTone

    /** A band is a score's. Without one, only words of their own can stand there. */
    fun under(shown: GooseShown): GooseDialBand? = takeIf { shown is GooseShown.Value || tone == GooseTone.None }

    data object High : GooseDialBand {
        override val text get() = "High recovery"
        override val tone get() = GooseTone.Good
    }

    data object Middle : GooseDialBand {
        override val text get() = "Middle recovery"
        override val tone get() = GooseTone.Middle
    }

    data object Low : GooseDialBand {
        override val text get() = "Low recovery"
        override val tone get() = GooseTone.Low
    }

    data class Words(override val text: String) : GooseDialBand {
        override val tone get() = GooseTone.None
    }
}

/**
 * Where a moment stands on the dial, and which moment stands at an angle. Degrees clockwise from the top.
 * The same arithmetic as `GooseDialClock` in `GooseDial.swift`.
 */
internal object GooseDialClock {
    private const val DAY = 86_400L

    /** `(minutes after midnight − 720) / 1440 × 360`, from 0 up to 360. */
    fun angle(minutes: Double): Double {
        val turn = ((minutes - 720) / 1_440 * 360) % 360
        return if (turn < 0) turn + 360 else turn
    }

    /** The angle of the time the local clock shows at [moment]. When the clocks go back, two moments share an angle. */
    fun angle(moment: Long, zone: ZoneId): Double = angle(minutes = Math.floorMod(localSeconds(moment, zone), DAY) / 60.0)

    /** Where an arc starts and how far it goes, in degrees. */
    data class Arc(val start: Double, val sweep: Double)

    /**
     * The places on the dial from [start] to [end], a full turn at most. By the local clock, so an arc ends at the angle of
     * [end].
     *
     * Where the clocks go back, the time before and after stands on the hour it was, so 01:45 to 01:15 is 01:45 to 02:00 and
     * 01:00 to 01:15. Where they meet they are one arc. No arc for no time.
     */
    fun arcs(start: Long, end: Long, zone: ZoneId): List<Arc> = pieces(start, end, zone).map { (from, to) ->
        Arc(angle(minutes = Math.floorMod(from, DAY) / 60.0), ((to - from) / DAY.toDouble() * 360).coerceIn(0.0, 360.0))
    }

    /** The same in words, for a screen reader: `18:00 to 01:05`, or `01:45 to 02:00 and 01:00 to 01:15` where two arcs stand. */
    fun words(start: Long, end: Long, zone: ZoneId): String {
        val each = pieces(start, end, zone)
        if (each.size < 2) return GooseFormatter.timeRange(start, end, zone)
        return each.joinToString(" and ") { (from, to) -> "${clock(from)} to ${clock(to)}" }
    }

    private fun clock(local: Long): String =
        GooseFormatter.time(minutesAfterMidnight = (Math.floorMod(local, DAY) / 60).toInt())

    /** What lies between two moments, in seconds of the local clock. */
    private fun pieces(start: Long, end: Long, zone: ZoneId): List<Pair<Long, Long>> {
        if (end <= start) return emptyList()
        val from = localSeconds(start, zone)
        val to = localSeconds(end, zone)
        val offset = from - start
        if (to - end >= offset) return listOf(from to to)
        // The first second on the new clock.
        var before = start
        var turn = end
        while (turn - before > 1) {
            val middle = before + (turn - before) / 2
            if (localSeconds(middle, zone) - middle == offset) before = middle else turn = middle
        }
        val left = turn + offset
        val again = localSeconds(turn, zone)
        if (from > again && to < from) return listOf(from to left, again to to)
        return listOf(min(from, again) to max(left, to))
    }

    /** 04:00 on the next date: 23, 24 or 25 hours after [dayStart]. */
    fun dayEnd(dayStart: Long, zone: ZoneId): Long = momentAt(localSeconds(dayStart, zone) + DAY, zone)

    /**
     * The minute at [angle] in the day that starts at [dayStart]. A time the clocks skip gives the time they jumped to. One that
     * comes twice gives the pass that lies in [drawn], so that what is read belongs to the arc under the finger, and the first
     * when both or neither do.
     */
    fun moment(angle: Double, dayStart: Long, zone: ZoneId, drawn: Pair<Long, Long>? = null): Long {
        val first = firstMoment(angle, dayStart, zone)
        if (drawn == null || first in drawn.first..drawn.second) return first
        val second = first + (localSeconds(first, zone) - first) - (localSeconds(first + DAY, zone) - (first + DAY))
        val isPass = second > first && localSeconds(second, zone) == localSeconds(first, zone)
        return if (isPass && second in drawn.first..drawn.second) second else first
    }

    private fun firstMoment(angle: Double, dayStart: Long, zone: ZoneId): Long {
        val start = localSeconds(dayStart, zone)
        val minutes = (angle / 360 * 1_440).roundToLong() + 720
        val local = start - Math.floorMod(start, DAY) + (minutes % 1_440) * 60
        return momentAt(if (local < start) local + DAY else local, zone)
    }

    /**
     * The angle of each dose's mark, in the order given. Marks that would touch are set side by side, [pitch] degrees apart,
     * around the times they stand for.
     */
    fun markAngles(doses: List<Long>, dayStart: Long, zone: ZoneId, pitch: Double): List<Double> {
        val first = angle(dayStart, zone)
        val turned = doses.map { at -> (angle(at, zone) - first).let { if (it < 0) it + 360 else it } }
        val groups = mutableListOf<Pair<Double, List<Int>>>()
        for (index in doses.indices.sortedBy { turned[it] }) {
            var centre = turned[index]
            var members = listOf(index)
            while (groups.isNotEmpty()) {
                val (lastCentre, lastMembers) = groups.last()
                val count = lastMembers.size + members.size
                if (centre - lastCentre >= count / 2.0 * pitch) break
                centre = (lastCentre * lastMembers.size + centre * members.size) / count
                members = lastMembers + members
                groups.removeAt(groups.lastIndex)
            }
            groups += centre to members
        }
        val out = turned.toMutableList()
        for ((centre, members) in groups) {
            members.forEachIndexed { place, index ->
                out[index] = (first + centre + (place - (members.size - 1) / 2.0) * pitch + 360) % 360
            }
        }
        return out
    }

    private fun localSeconds(moment: Long, zone: ZoneId): Long =
        moment + zone.rules.getOffset(Instant.ofEpochSecond(moment)).totalSeconds

    private fun momentAt(local: Long, zone: ZoneId): Long =
        LocalDateTime.ofEpochSecond(local, 0, ZoneOffset.UTC).atZone(zone).toEpochSecond()
}

/** The dial's sizes. The same numbers as `GooseDialSize` in `GooseDial.swift`. */
internal object GooseDialSize {
    /** The face is as wide as the page allows, up to this. */
    val Widest = 320.dp

    /** From the edge of the face to the middle of the outer ring, and from one ring to the next. */
    val RingInset = 24.dp
    val RingStep = 14.dp
    val OuterWidth = 7.dp
    val InnerWidth = 5.dp

    /** From the edge of the face to the middle of an hour's numerals. */
    val NumeralInset = 8.dp

    /** A beam crosses both rings and stands out this much at each end. */
    val BeamOver = 4.dp
    /** The core of the white beam, and of the one for bed. */
    val BeamWidth = 3.dp
    val BedWidth = 2.5.dp

    /** The black on each side of a beam's core. A wider one turns the beam black. */
    val BeamRim = 1.dp
    val BeamHalo = 22.dp
    val Mark = 8.dp

    /** The black rim that parts a mark from the ring under it. */
    val Rim = 2.dp

    /**
     * The square the goose view stands in. It holds the twin at its own size, which it must not scale. The goose stands
     * between [GooseTop] and [WaterFoot] of it.
     */
    val Pond = 196.dp
    val GooseTop = 68.dp
    val WaterFoot = 159.dp

    /** The figure at 40, grown to its most, 1.2 times. */
    val Figure = 48.dp

    /** Room over the standing goose for a honk and a hat. */
    val Headroom = 32.dp

    /** What stands in the key's place may use the gap below it. `GooseHomePage` puts the next part 24 under the dial. */
    val RoomBelow = 24.dp

    /** The compound in the key takes a tap from the 12 above its line to this far below it: 48 in all. */
    val TapAbove = 12.dp
    val TapBelow = 18.dp

    /** It is never less than this, both ways, when the user has smaller text. */
    val Tap = 48.dp

    /** A finger is read while it is at least this share of the radius from the centre. */
    const val READS_FROM = 0.5f

    /** The numerals stand between the edge and the outer ring. Two steps larger is all the room there. */
    const val NUMERAL_SCALE = 1.3f

    /** The middle of ring [index], 0 outermost, on a face of [radius]. */
    fun ring(index: Int, radius: Dp): Dp = radius - RingInset - RingStep * index

    fun width(index: Int): Dp = if (index == 0) OuterWidth else InnerWidth

    /** The radius of the open centre, inside the two rings: whole, as on the other phone. */
    fun centre(radius: Dp): Dp = floor((ring(1, radius) - InnerWidth / 2).value).coerceAtLeast(0f).dp
}

/** How far under the middle of the goose's own square the middle of the dial is. Null outside a dial: then no Pond stands behind it. */
internal val LocalGooseDialMiddle = compositionLocalOf<Dp?> { null }

private fun dialPoint(centre: Offset, radius: Float, angle: Double): Offset {
    val radians = angle * PI / 180
    return Offset(centre.x + (sin(radians) * radius).toFloat(), centre.y - (cos(radians) * radius).toFloat())
}

/**
 * The day as a clock of 24 hours, on Today: noon at the top, midnight at the bottom, the goose and the Pond in the middle.
 *
 * - [now]: read on today only. A past day has no now beam and nothing is dimmed.
 * - [recovery]: a missing one shows the dash and its reason, and no comparison. While it loads, [band] says which day, in
 *   words of its own.
 * - [band]: the core's band for that score. Without a score only [GooseDialBand.Words] are drawn.
 * - [read]: what the finger reads at a moment, best first: the heart rate, then the compound on the ring. The line under the
 *   dial shows them all, and keeps room for the longest reading of the day. Nothing at all reads "No reading".
 * - [chooseCompound]: opens the sheet "On the dial". Give it when two or more compounds are on board, and also with one that has
 *   no limit at bed, because the ring is then empty. The compound in the key is a button, or it reads "Choose a compound".
 * - [says]: what the goose says, in the key's place while it is given. Take it away after 1.6 seconds, or 3 with a number in it.
 *   A finger on the ring takes the line at once. Whoever took the tap speaks the words to a screen reader: the line is not read.
 * - [place]: where a past day ended, when [zone] is not this phone's: "Sydney". Today is always on the phone's clock.
 * - [pond]: the live goose view, unchanged. It takes its own touches: a tap honks, and a long press opens the Pond.
 *
 * It fills the width it is given and brings its own key, so a page has no other key for it.
 */
@Composable
fun GooseDial(
    zone: ZoneId,
    dayStart: Long,
    isToday: Boolean,
    now: Long,
    recovery: GooseShown,
    read: (Long) -> List<Pair<String, GooseShown>>,
    openTimeline: () -> Unit,
    openPond: () -> Unit,
    pond: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    sleep: GooseDialSpan? = null,
    bedCompound: GooseDialCompound? = null,
    doses: List<GooseDialDose> = emptyList(),
    bed: Long? = null,
    band: GooseDialBand? = null,
    comparison: String? = null,
    chooseCompound: (() -> Unit)? = null,
    says: String? = null,
    place: String? = null,
) {
    val tokens = GooseTheme.tokens
    val nowHere = now.takeIf { isToday }
    // The moment under the finger. Only the beam and the key read it, so a drag never recomposes the goose.
    val finger = remember(zone, dayStart) { mutableStateOf<Long?>(null) }
    val arcs = remember(sleep, bedCompound, zone, dayStart, nowHere == null, tokens) {
        dialArcs(sleep, bedCompound, zone, dayStart, isToday, tokens)
    }
    // The last word of the key on a past day that has another clock: "Sydney time".
    val placeWords = if (isToday) null else placeWords(place)
    val shown = recovery.withReason()
    val bandHere = band?.under(shown)
    // The reason for a missing recovery is `GooseFigure`'s to draw. There is then nothing to compare.
    val line = comparison.takeIf { shown !is GooseShown.Missing }
    val spokenRecovery = listOfNotNull("Recovery", shown.aloud(), bandHere?.text, line).joinToString(", ")

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseDialLayout(
            face = { GooseDialRing(finger, zone, dayStart, nowHere, bed, arcs, bedCompound?.onDay(dayStart, zone), doses, spoken(zone, dayStart, sleep, bedCompound, doses, nowHere, bed, placeWords), read) },
            figure = {
                GooseFigure(
                    shown = shown,
                    size = GooseFigureSize.Small,
                    modifier = Modifier.clearAndSetSemantics { contentDescription = spokenRecovery },
                )
            },
            words = { GooseDialWords(bandHere, line) },
            pond = pond,
            timeline = { GooseButton(label = "Timeline", kind = GooseButtonKind.Quiet, opensPage = true, press = openTimeline) },
            pondButton = { GooseButton(label = "Pond", kind = GooseButtonKind.Quiet, opensPage = true, press = openPond) },
        )
        GooseDialKey(
            finger = finger,
            zone = zone,
            dayStart = dayStart,
            night = sleep?.let { nightWords(it, zone, isToday, always = false) },
            compound = bedCompound,
            // The marks on the ring, each once, four at most.
            marks = remember(doses) { doses.map { it.mark }.distinct().take(4) },
            now = nowHere != null,
            bed = bed != null,
            place = placeWords,
            says = says,
            chooseCompound = chooseCompound,
            read = read,
        )
    }
}

private fun dialArcs(
    sleep: GooseDialSpan?,
    compound: GooseDialCompound?,
    zone: ZoneId,
    dayStart: Long,
    isToday: Boolean,
    tokens: GooseTokens,
): List<GooseDialArc> = buildList {
    if (sleep != null) {
        GooseDialClock.arcs(sleep.start, sleep.end, zone).forEach { add(GooseDialArc(0, it.start, it.sweep, tokens.sleep)) }
    }
    val part = compound?.onDay(dayStart, zone)
    if (compound != null && part != null) {
        val (from, until) = part
        val dimFrom = if (isToday) min(max(compound.estimatedFrom ?: until, from), until) else until
        val colour = markColour(compound.mark, tokens)
        for ((start, end, dim) in listOf(Triple(dimFrom, until, true), Triple(from, dimFrom, false))) {
            GooseDialClock.arcs(start, end, zone).forEach { add(GooseDialArc(1, it.start, it.sweep, colour, dim)) }
        }
    }
}

/**
 * The part of its time that falls on this day: what the ring draws and what is said of it. A dose from the evening before would
 * otherwise stand on this evening's hours. Null when it has none.
 */
private fun GooseDialCompound.onDay(dayStart: Long, zone: ZoneId): Pair<Long, Long>? {
    val start = max(from, dayStart)
    val end = min(until, GooseDialClock.dayEnd(dayStart, zone))
    return if (start < end) start to end else null
}

private fun markColour(mark: GooseMark, tokens: GooseTokens): Color {
    val palette = tokens.compoundPalette
    return if (mark is GooseMark.Place && palette.isNotEmpty()) palette[Math.floorMod(mark.n, palette.size)] else tokens.textTertiary
}

private fun spoken(
    zone: ZoneId,
    dayStart: Long,
    sleep: GooseDialSpan?,
    compound: GooseDialCompound?,
    doses: List<GooseDialDose>,
    now: Long?,
    bed: Long?,
    place: String?,
): String = buildList {
    add("Day dial")
    sleep?.let { add(nightWords(it, zone, isToday = now != null, always = true)) }
    val part = compound?.onDay(dayStart, zone)
    if (compound != null && part != null) {
        val (from, until) = part
        val isWhole = from == dayStart && until == GooseDialClock.dayEnd(dayStart, zone)
        add("${compound.name}, ${if (isWhole) "all day" else GooseDialClock.words(from, until, zone)}")
    }
    doses.forEach { add(it.spoken) }
    now?.let { add("Now, ${GooseFormatter.time(it, zone)}") }
    bed?.let { add("Bed, ${GooseFormatter.time(it, zone)}") }
    place?.let { add(it) }
}.joinToString(". ")

/**
 * "Last night", or "The night before" on a past day. A night slept on another clock stands at other hours than the bedside
 * clock showed, so its own come after it: "Last night, 22:18 to 06:45 Sydney time". It was another clock if it differed from
 * the dial's at either end. Not when the place is not known. [always] gives the hours on the dial's clock too, for a screen reader.
 */
private fun nightWords(night: GooseDialSpan, zone: ZoneId, isToday: Boolean, always: Boolean): String {
    val name = if (isToday) "Last night" else "The night before"
    val slept = night.zone
    val place = placeWords(night.place)
    val ends = listOf(night.start, night.end).map(Instant::ofEpochSecond)
    if (slept != null && place != null && ends.any { slept.rules.getOffset(it) != zone.rules.getOffset(it) }) {
        return "$name, ${GooseFormatter.timeRange(night.start, night.end, slept)} $place"
    }
    return if (always) "$name, ${GooseDialClock.words(night.start, night.end, zone)}" else name
}

/** "Sydney time". Null for a place that is not known, and for one that is only spaces. */
private fun placeWords(place: String?): String? = place?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it time" }

/** The band in words, and the comparison under it. The figure says all of it aloud. */
@Composable
private fun GooseDialWords(band: GooseDialBand?, line: String?) {
    val tokens = GooseTheme.tokens
    Column(
        Modifier.clearAndSetSemantics {},
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        if (band != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                val dot = when (band.tone) {
                    GooseTone.Good -> tokens.good
                    GooseTone.Middle -> tokens.middle
                    GooseTone.Low -> tokens.low
                    GooseTone.None -> null
                }
                if (dot != null) Box(Modifier.size(GooseDialSize.Mark).background(dot, CircleShape))
                GooseText(band.text, GooseType.Body.copy(textAlign = TextAlign.Center), color = tokens.textPrimary)
            }
        }
        if (line != null) GooseText(line, GooseType.Detail.copy(textAlign = TextAlign.Center))
    }
}

// ---- Layout -----------------------------------------------------------------------------------------------------------

private enum class DialPart { Face, Figure, Words, Pond, Timeline, PondButton }

/**
 * The face on top, the centre in it, and the two buttons in the lower corners.
 *
 * The buttons rise beside the face as far as its edge lets them, at any text size. Words that do not fit inside the inner
 * ring, on a very narrow phone or at large text, stand under the dial.
 */
@Composable
private fun GooseDialLayout(
    face: @Composable () -> Unit,
    figure: @Composable () -> Unit,
    words: @Composable () -> Unit,
    pond: @Composable () -> Unit,
    timeline: @Composable () -> Unit,
    pondButton: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box(Modifier.layoutId(DialPart.Face)) { face() }
            Box(Modifier.layoutId(DialPart.Figure)) { figure() }
            Box(Modifier.layoutId(DialPart.Words), contentAlignment = Alignment.TopCenter) { words() }
            // A burst or a tall hat stops at the inner ring.
            BoxWithConstraints(Modifier.layoutId(DialPart.Pond).clip(CircleShape), contentAlignment = Alignment.TopCenter) {
                // Rounded up to a whole pixel, so the twin never finds less than its own size and scales itself.
                val side = with(LocalDensity.current) { ceil(GooseDialSize.Pond.toPx() - 1e-3f).toDp() }
                val top = GooseDialSize.Headroom - GooseDialSize.GooseTop
                // The goose stands at the same place under the top of the circle on every phone, so how far the middle of the dial is
                // from it depends on the dial's size. The Pond behind it is drawn round that middle.
                val middle = maxHeight / 2 - top - side / 2
                Box(Modifier.offset(y = top).requiredSize(side), contentAlignment = Alignment.Center) {
                    CompositionLocalProvider(LocalGooseDialMiddle provides middle) { pond() }
                }
            }
            Box(Modifier.layoutId(DialPart.Timeline)) { timeline() }
            Box(Modifier.layoutId(DialPart.PondButton)) { pondButton() }
        },
    ) { measurables, constraints ->
        fun part(part: DialPart) = measurables.first { it.layoutId == part }
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else GooseDialSize.Widest.roundToPx()
        val faceSide = min(width, GooseDialSize.Widest.roundToPx())
        val radius = faceSide / 2f
        val centre = GooseDialSize.centre(radius.toDp()).toPx()
        val gap = GooseSpacing.S4.toPx()
        val loose = Constraints(maxWidth = width)

        val facePlaced = part(DialPart.Face).measure(Constraints.fixed(faceSide, faceSide))
        val centreSide = (centre * 2).roundToInt()
        val pondPlaced = part(DialPart.Pond).measure(Constraints.fixed(centreSide, centreSide))
        val timelinePlaced = part(DialPart.Timeline).measure(loose)
        val pondButtonPlaced = part(DialPart.PondButton).measure(loose)

        val gooseSlotTop = radius - centre + (GooseDialSize.Headroom - GooseDialSize.GooseTop).toPx()
        val figureTop = gooseSlotTop + GooseDialSize.WaterFoot.toPx() + gap
        // As wide as the circle is at the foot of the figure, at its largest.
        val foot = min(figureTop + GooseDialSize.Figure.toPx() - radius, centre)
        val figureWidth = 2 * sqrt(max(centre * centre - foot * foot, 0f))
        val figurePlaced = part(DialPart.Figure).measure(Constraints(maxWidth = figureWidth.toInt()))
        var wordsTop = figureTop + figurePlaced.height + gap

        // How far from the middle a button's inner edge stands, and how low the face still reaches there.
        val buttonHeight = max(timelinePlaced.height, pondButtonPlaced.height)
        val inner = max(width / 2f - max(timelinePlaced.width, pondButtonPlaced.width), 0f)
        val reach = radius + gap
        val faceFoot = if (inner < reach) sqrt(reach * reach - inner * inner) else 0f
        val buttonsTop = radius + max(faceFoot, radius - buttonHeight)
        var height = buttonsTop + buttonHeight

        val limit = (1.2f * centre).roundToInt()
        val wordsPart = part(DialPart.Words)
        val wordsWidth = min(wordsPart.maxIntrinsicWidth(Constraints.Infinity), limit)
        val wordsHeight = wordsPart.minIntrinsicHeight(limit)
        val inside = hypot(wordsWidth / 2f, wordsTop + wordsHeight - radius) <= centre
        val wordsPlaced = wordsPart.measure(Constraints(maxWidth = if (inside) limit else width))
        if (!inside) {
            wordsTop = height + GooseSpacing.S12.toPx()
            height = wordsTop + wordsPlaced.height
        }

        layout(width, ceil(height).toInt()) {
            facePlaced.place((width - faceSide) / 2, 0)
            figurePlaced.place((width - figurePlaced.width) / 2, figureTop.roundToInt())
            wordsPlaced.place((width - wordsPlaced.width) / 2, wordsTop.roundToInt())
            pondPlaced.place((width - centreSide) / 2, (faceSide - centreSide) / 2)
            timelinePlaced.place(0, buttonsTop.roundToInt())
            pondButtonPlaced.place(width - pondButtonPlaced.width, buttonsTop.roundToInt())
        }
    }
}

// ---- Ring -------------------------------------------------------------------------------------------------------------

/** The face with its beams and marks. */
@Composable
private fun GooseDialRing(
    finger: MutableState<Long?>,
    zone: ZoneId,
    dayStart: Long,
    now: Long?,
    bed: Long?,
    arcs: List<GooseDialArc>,
    /** When the compound on the ring is drawn. */
    drawn: Pair<Long, Long>?,
    doses: List<GooseDialDose>,
    spoken: String,
    read: (Long) -> List<Pair<String, GooseShown>>,
) {
    val tokens = GooseTheme.tokens
    // TalkBack's way round the dial, from now, or from noon on a past day.
    fun step(seconds: Long): Boolean {
        val from = finger.value ?: now ?: GooseDialClock.moment(0.0, dayStart, zone)
        finger.value = (from + seconds).coerceIn(dayStart, GooseDialClock.dayEnd(dayStart, zone) - 60)
        return true
    }
    Box(
        Modifier
            .fillMaxSize()
            .semantics {
                contentDescription = spoken
                finger.value?.let { stateDescription = spokenReading(it, zone, read) }
                customActions = listOf(
                    CustomAccessibilityAction("An hour earlier") { step(-3_600) },
                    CustomAccessibilityAction("An hour later") { step(3_600) },
                    CustomAccessibilityAction("Stop reading") { finger.value = null; true },
                )
            }
            .gooseDialDrag(zone to dayStart) { angle -> finger.value = angle?.let { GooseDialClock.moment(it, dayStart, zone, drawn) } },
    ) {
        GooseDialFace(
            arcs = arcs,
            // The white beam stands at the finger while it reads, and at now otherwise.
            beams = {
                buildList {
                    bed?.let { add(GooseDialBeam(GooseDialClock.angle(it, zone), tokens.bedBeam, GooseDialSize.BedWidth)) }
                    (finger.value ?: now)?.let { add(GooseDialBeam(GooseDialClock.angle(it, zone), tokens.nowBeam)) }
                }
            },
        )
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                doses.forEach { dose ->
                    Box(Modifier.background(tokens.page, CircleShape).padding(GooseDialSize.Rim)) { GooseCompoundMark(mark = dose.mark) }
                }
            },
        ) { measurables, constraints ->
            val placeables = measurables.map { it.measure(Constraints()) }
            val side = min(constraints.maxWidth, constraints.maxHeight)
            val radius = GooseDialSize.ring(1, (side / 2f).toDp()).toPx().coerceAtLeast(1f)
            val apart = (GooseDialSize.Mark + GooseDialSize.Rim * 2).toPx() / radius * 180 / PI
            val angles = GooseDialClock.markAngles(doses.map { it.at }, dayStart, zone, apart)
            layout(constraints.maxWidth, constraints.maxHeight) {
                val centre = Offset(constraints.maxWidth / 2f, constraints.maxHeight / 2f)
                placeables.forEachIndexed { index, mark ->
                    val at = dialPoint(centre, radius, angles[index])
                    mark.place((at.x - mark.width / 2f).roundToInt(), (at.y - mark.height / 2f).roundToInt())
                }
            }
        }
    }
}

/**
 * A finger that sets off sideways on the ring reads: [onAngle] has its angle, and null when it lets go. One that sets off up
 * or down belongs to the page, wherever on the dial it landed. Nothing is read near the middle, where a small move would jump
 * hours.
 */
@Composable
internal fun Modifier.gooseDialDrag(key: Any?, onAngle: (Double?) -> Unit): Modifier {
    val latest by rememberUpdatedState(onAngle)
    return pointerInput(key) {
        fun angle(at: Offset): Double? {
            val dx = at.x - size.width / 2f
            val dy = at.y - size.height / 2f
            if (hypot(dx, dy) < min(size.width, size.height) / 2f * GooseDialSize.READS_FROM) return null
            val degrees = atan2(dx, -dy) * 180 / PI
            return if (degrees < 0) degrees + 360 else degrees
        }
        // On the ring itself: not in a corner of the square, where the buttons are.
        fun onRing(at: Offset): Boolean =
            angle(at) != null && hypot(at.x - size.width / 2f, at.y - size.height / 2f) <= min(size.width, size.height) / 2f
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var engaged = false
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed || change.isConsumed) break
                    if (!engaged) {
                        val move = change.position - down.position
                        if (move.getDistance() <= viewConfiguration.touchSlop) continue
                        if (abs(move.y) >= abs(move.x) || !onRing(down.position)) break
                        engaged = true
                    }
                    change.consume()
                    angle(change.position)?.let { latest(it) }
                }
            } finally {
                if (engaged) latest(null)
            }
        }
    }
}

// ---- Key and reading --------------------------------------------------------------------------------------------------

/**
 * The line under the dial: what each part of it is, what the finger reads while it is down, or what the goose says.
 *
 * All of it is always shown, and nothing below moves for it: at rest it already has room for the key and, with the gap below,
 * for the longest of the day's 24 hourly readings. Something longer still than that makes it higher while it stands there. It
 * is never cut and never covers the row below. With nothing to name, on a day that is loading or empty, it keeps one line.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GooseDialKey(
    finger: State<Long?>,
    zone: ZoneId,
    dayStart: Long,
    night: String?,
    compound: GooseDialCompound?,
    marks: List<GooseMark>,
    now: Boolean,
    bed: Boolean,
    place: String?,
    says: String?,
    chooseCompound: (() -> Unit)?,
    read: (Long) -> List<Pair<String, GooseShown>>,
) {
    val tokens = GooseTheme.tokens
    val moment = finger.value
    val atRest = moment == null && says == null
    // A drag does not look for it again.
    val longest = remember(dayStart, zone, read) { longestReading(dayStart, zone, read) }
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Box(contentAlignment = Alignment.TopCenter) {
                GooseText(GooseFormatter.time(0L, zone), GooseType.Detail, Modifier.alpha(0f).clearAndSetSemantics {})
                FlowRow(
                    Modifier.alpha(if (atRest) 1f else 0f),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    if (night != null) DialKeyEntry(night) { Box(Modifier.size(GooseDialSize.Mark).background(tokens.sleep, CircleShape)) }
                    if (chooseCompound != null) {
                        DialKeyChoice(compound, enabled = atRest, open = chooseCompound)
                    } else if (compound != null) {
                        DialKeyEntry(compound.name) { GooseCompoundMark(mark = compound.mark) }
                    }
                    if (marks.isNotEmpty()) {
                        DialKeyEntry("Dose") {
                            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) { marks.forEach { GooseCompoundMark(mark = it) } }
                        }
                    }
                    if (now) DialKeyEntry("Now") { DialKeyBeam(tokens.nowBeam) }
                    if (bed) DialKeyEntry("Bed", tokens.bedWord) { DialKeyBeam(tokens.bedBeam, GooseDialSize.BedWidth) }
                    if (place != null) GooseText(place, GooseType.Detail, Modifier.clearAndSetSemantics {})
                }
            }
            Box(Modifier.alpha(0f).clearAndSetSemantics {}) { GooseDialReading(longest, zone, read) }
            if (!atRest) {
                Box(Modifier.clearAndSetSemantics {}) {
                    if (moment != null) {
                        GooseDialReading(moment, zone, read)
                    } else if (says != null) {
                        GooseText(says, GooseType.Detail.copy(textAlign = TextAlign.Center))
                    }
                }
            }
        },
    ) { measurables, constraints ->
        // The key, the longest reading, and what stands there now. The last two can use the gap below as well.
        val lines = measurables.map { it.measure(Constraints(maxWidth = constraints.maxWidth)) }
        val gap = GooseDialSize.RoomBelow.roundToPx()
        val height = lines.withIndex().maxOf { (index, line) -> if (index == 0) line.height else line.height - gap }
        layout(constraints.maxWidth, height) {
            lines.forEach { it.place((constraints.maxWidth - it.width) / 2, 0) }
        }
    }
}

/** The compound on the ring as a button, and the only part of the key a screen reader meets. */
@Composable
private fun DialKeyChoice(compound: GooseDialCompound?, enabled: Boolean, open: () -> Unit) {
    val name = compound?.name ?: "Choose a compound"
    val source = remember { MutableInteractionSource() }
    Row(
        // The tap area grows and the drawing stays where it is.
        Modifier
            .layout { measurable, constraints ->
                val above = GooseDialSize.TapAbove.roundToPx()
                val below = GooseDialSize.TapBelow.roundToPx()
                val placeable = measurable.measure(constraints.offset(vertical = above + below))
                layout(placeable.width, placeable.height - above - below) { placeable.place(0, -above) }
            }
            .then(
                if (enabled) {
                    Modifier.clickable(source, indication = null, role = Role.Button, onClick = open)
                        .semantics { contentDescription = "On the dial, $name" }
                } else {
                    Modifier.clearAndSetSemantics {}
                },
            )
            .goosePress(source)
            .sizeIn(minWidth = GooseDialSize.Tap, minHeight = GooseDialSize.Tap)
            .padding(top = GooseDialSize.TapAbove, bottom = GooseDialSize.TapBelow)
            .wrapContentHeight(Alignment.Top),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        if (compound != null) GooseCompoundMark(mark = compound.mark)
        Row(
            Modifier.clearAndSetSemantics {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(name, GooseType.Detail, Modifier.weight(1f, fill = false), color = GooseTheme.tokens.textPrimary)
            GooseIconView(GooseIcon.Down, size = 16.dp, color = GooseTheme.tokens.textTertiary)
        }
    }
}

/** The dial's own words say all of this, so a screen reader skips it. */
@Composable
private fun DialKeyEntry(name: String, colour: Color = GooseTheme.tokens.textSecondary, mark: @Composable () -> Unit) {
    Row(Modifier.clearAndSetSemantics {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        mark()
        GooseText(name, GooseType.Detail, color = colour)
    }
}

@Composable
private fun DialKeyBeam(colour: Color, width: Dp = GooseDialSize.BeamWidth) {
    Box(Modifier.size(width = width, height = 12.dp).background(colour, CircleShape))
}

private const val NO_READING = "No reading"

/** The time under the finger, and what was measured or estimated then: all of it, in the order given. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GooseDialReading(moment: Long, zone: ZoneId, read: (Long) -> List<Pair<String, GooseShown>>) {
    val tokens = GooseTheme.tokens
    val values = read(moment)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        GooseText(GooseFormatter.time(moment, zone), GooseType.Detail, color = tokens.textPrimary, digits = true)
        if (values.isEmpty()) GooseText(NO_READING, GooseType.Detail)
        values.forEach { (name, shown) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseText(name, GooseType.Detail)
                when (val drawn = shown.withReason()) {
                    is GooseShown.Value -> GooseText(drawn.readout, GooseType.Detail, color = tokens.textPrimary)
                    is GooseShown.Missing -> {
                        GooseText(GooseFormatter.noValue, GooseType.Detail, color = tokens.textTertiary)
                        GooseText(drawn.reason.text, GooseType.Detail)
                    }
                    GooseShown.Loading -> GoosePlaceholder(width = 40.dp)
                }
            }
        }
    }
}

/** Which of the day's hours reads longest. The room for it is kept at rest. */
private fun longestReading(dayStart: Long, zone: ZoneId, read: (Long) -> List<Pair<String, GooseShown>>): Long =
    (dayStart until GooseDialClock.dayEnd(dayStart, zone) step 3_600).maxByOrNull { readingLength(read(it)) } ?: dayStart

private fun readingLength(values: List<Pair<String, GooseShown>>): Int = values.sumOf { (name, shown) ->
    val words = when (val drawn = shown.withReason()) {
        is GooseShown.Value -> drawn.readout.text
        is GooseShown.Missing -> "${GooseFormatter.noValue} ${drawn.reason.text}"
        GooseShown.Loading -> ""
    }
    // The gaps count as letters, so that more entries are longer than fewer.
    name.length + words.length + 4
}

private fun spokenReading(moment: Long, zone: ZoneId, read: (Long) -> List<Pair<String, GooseShown>>): String {
    val values = read(moment).map { (name, shown) -> "$name, ${shown.aloud()}" }
    return (listOf(GooseFormatter.time(moment, zone)) + values.ifEmpty { listOf(NO_READING) }).joinToString(". ")
}

// ---- Face -------------------------------------------------------------------------------------------------------------

/**
 * An arc on [ring], 0 outermost, in degrees clockwise from the top. [dim] is half strength with no glow: estimated, after
 * now.
 */
@Immutable
internal data class GooseDialArc(val ring: Int, val start: Double, val sweep: Double, val colour: Color, val dim: Boolean = false)

/** A beam across the rings. */
@Immutable
internal data class GooseDialBeam(val angle: Double, val colour: Color, val width: Dp = GooseDialSize.BeamWidth)

/**
 * Ticks, the four hours, the rings with their arcs, and the beams. It knows angles only, so the old Setup dial is drawn by it
 * too. [beams] is read while drawing.
 */
@Composable
internal fun GooseDialFace(
    arcs: List<GooseDialArc>,
    modifier: Modifier = Modifier,
    rings: Int = 2,
    beams: () -> List<GooseDialBeam> = { emptyList() },
) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val glow = remember(density.density) { with(density) { listOf(7.dp.toPx(), 2.dp.toPx()).map(::glowPaint) } }
    Box(modifier.fillMaxSize().clearAndSetSemantics {}) {
        // In a layer of its own: a finger moves only the beam, and the glow under it is not blurred again.
        Canvas(Modifier.fillMaxSize().graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
            val radius = size.minDimension / 2
            for (quarter in 0 until 96) {
                // None beside the four numerals.
                if (min(quarter % 24, 24 - quarter % 24) <= 2) continue
                val angle = GooseDialClock.angle(minutes = quarter * 15.0)
                val isHour = quarter % 4 == 0
                drawLine(
                    color = if (isHour) tokens.textTertiary else tokens.line,
                    start = dialPoint(center, radius, angle),
                    end = dialPoint(center, radius - (if (isHour) 8 else 4).dp.toPx(), angle),
                    strokeWidth = (if (isHour) 1.5f else 1f).dp.toPx(),
                )
            }
            for (ring in 0 until rings) {
                val at = GooseDialSize.ring(ring, radius.toDp()).toPx()
                if (at > 0) drawCircle(tokens.faintLine, at, center, style = Stroke(GooseDialSize.width(ring).toPx()))
            }
            arcs.forEach { drawDialArc(it, radius, glow) }
        }
        Canvas(Modifier.fillMaxSize()) { beams().forEach { drawDialBeam(it, rings, tokens.page) } }
        CompositionLocalProvider(LocalDensity provides Density(density.density, min(density.fontScale, GooseDialSize.NUMERAL_SCALE))) {
            Layout(
                modifier = Modifier.fillMaxSize(),
                content = {
                    DialHours.forEach { hour ->
                        GooseText(GooseFormatter.time(minutesAfterMidnight = hour * 60).take(2), GooseType.Axis, lines = 1)
                    }
                },
            ) { measurables, constraints ->
                val placeables = measurables.map { it.measure(Constraints()) }
                layout(constraints.maxWidth, constraints.maxHeight) {
                    val centre = Offset(constraints.maxWidth / 2f, constraints.maxHeight / 2f)
                    val radius = min(centre.x, centre.y) - GooseDialSize.NumeralInset.toPx()
                    placeables.forEachIndexed { index, numerals ->
                        val at = dialPoint(centre, radius, GooseDialClock.angle(minutes = DialHours[index] * 60.0))
                        numerals.place((at.x - numerals.width / 2f).roundToInt(), (at.y - numerals.height / 2f).roundToInt())
                    }
                }
            }
        }
    }
}

private val DialHours = listOf(0, 6, 12, 18)

private fun glowPaint(blur: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
}

private fun DrawScope.drawDialArc(arc: GooseDialArc, radius: Float, glow: List<Paint>) {
    val at = GooseDialSize.ring(arc.ring, radius.toDp()).toPx()
    if (at <= 0 || arc.sweep <= 0) return
    val width = GooseDialSize.width(arc.ring).toPx()
    val start = (arc.start - 90).toFloat()
    val sweep = arc.sweep.toFloat()
    // Before Android 9 the canvas ignores the blur and would draw a hard band. The arc is right without it.
    if (!arc.dim && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        drawIntoCanvas { canvas ->
            for (paint in glow) {
                paint.color = arc.colour.copy(alpha = 0.6f).toArgb()
                paint.strokeWidth = width
                canvas.nativeCanvas.drawArc(center.x - at, center.y - at, center.x + at, center.y + at, start, sweep, false, paint)
            }
        }
    }
    drawArc(
        color = if (arc.dim) arc.colour.copy(alpha = 0.5f) else arc.colour,
        startAngle = start,
        sweepAngle = sweep,
        useCenter = false,
        topLeft = Offset(center.x - at, center.y - at),
        size = Size(at * 2, at * 2),
        style = Stroke(width, cap = StrokeCap.Round),
    )
}

private fun DrawScope.drawDialBeam(beam: GooseDialBeam, rings: Int, page: Color) {
    val radius = (size.minDimension / 2).toDp()
    val over = GooseDialSize.BeamOver
    val inner = (GooseDialSize.ring(rings - 1, radius) - GooseDialSize.InnerWidth / 2 - over).toPx()
    val outer = (GooseDialSize.ring(0, radius) + GooseDialSize.OuterWidth / 2 + over).toPx()
    if (inner <= 0) return
    val half = (outer - inner) / 2
    val middle = dialPoint(center, inner + half, beam.angle)
    translate(middle.x, middle.y) {
        rotate(beam.angle.toFloat(), pivot = Offset.Zero) {
            // A black rim parts the beam from an arc of nearly its own colour: bed over last night. The halo lies over it and under
            // the core, so the rim is dark and never a black line.
            val width = beam.width.toPx()
            drawLine(page, Offset(0f, -half), Offset(0f, half), width + 2 * GooseDialSize.BeamRim.toPx())
            // The halo reaches 22 to each side and fades to nothing there and at both ends.
            val reach = GooseDialSize.BeamHalo.toPx()
            scale(scaleX = 1f, scaleY = (half + over.toPx()) / reach, pivot = Offset.Zero) {
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(beam.colour.copy(alpha = 0.45f), beam.colour.copy(alpha = 0f)),
                        center = Offset.Zero,
                        radius = reach,
                    ),
                    radius = reach,
                    center = Offset.Zero,
                )
            }
            drawLine(beam.colour, Offset(0f, -half), Offset(0f, half), width, StrokeCap.Round)
        }
    }
}
