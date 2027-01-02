package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One heart rate reading. */
@Immutable
data class GooseBeat(val at: Long, val bpm: Double)

/** A stretch without readings, and why. */
@Immutable
data class GooseNightGap(val from: Long, val until: Long, val reason: GooseMissing)

/** From the lightest to the deepest, which is also from the top to the bottom. */
enum class GooseNightStageKind(val text: String) { Awake("Awake"), Rem("REM"), Light("Light"), Deep("Deep") }

private fun GooseNightStageKind.colour(tokens: GooseTokens): Color = when (this) {
    GooseNightStageKind.Awake -> tokens.nightAwake
    GooseNightStageKind.Rem -> tokens.nightRem
    GooseNightStageKind.Light -> tokens.nightLight
    GooseNightStageKind.Deep -> tokens.nightDeep
}

@Immutable
data class GooseNightStage(val kind: GooseNightStageKind, val from: Long, val until: Long)

enum class GooseNightHeartForm {
    /** One line in order of time, with a key. On Recovery. */
    Strip,

    /** Four named levels, so that depth can be compared. On Sleep and Timeline. */
    Levels,
}

/** The readings of a night as the lines that may be drawn. */
internal object GooseNightLines {
    /** Readings further apart than this are not joined: the strap was off or silent. */
    const val LONGEST_SILENCE = 15L * 60L

    /**
     * The readings between [start] and [end] in runs. A run ends at a gap and at a long silence, so nothing is ever drawn
     * across either.
     */
    fun runs(beats: List<GooseBeat>, gaps: List<GooseNightGap>, start: Long, end: Long): List<List<GooseBeat>> {
        val runs = mutableListOf<MutableList<GooseBeat>>()
        beats.filter { it.at in start..end && it.bpm.isFinite() && it.bpm > 0 }.sortedBy { it.at }.forEach { beat ->
            val last = runs.lastOrNull()?.last()
            if (last != null && beat.at - last.at <= LONGEST_SILENCE && gaps.none { it.from < beat.at && it.until > last.at }) {
                runs.last().add(beat)
            } else {
                runs.add(mutableListOf(beat))
            }
        }
        return runs
    }
}

private val HeartHeight = 136.dp

/** A stage in the strip, and in the levels. */
private val StripHeight = 8.dp
private val BarHeight = 12.dp

/**
 * The corners of a stage. In the strip each is a piece of its own: [OffEachEnd] off each end, and never narrower than [LeastPiece],
 * so that a short waking can be seen.
 */
private val StageCorner = 2.dp
private val OffEachEnd = 0.75.dp
private val LeastPiece = 2.dp

/** One line of `Axis` at the standard text size. */
private val Line = 16.dp

/**
 * Heart rate from sleep to wake, then the sleep stages, then the times. The twin of `GooseNightHeart.swift`: same name,
 * same parameters.
 *
 * [beats] are this night's own readings, never another's, and [lowest] is one of them. [stages] is empty while the night
 * is settling: then the line is drawn, and `Settling` stands where the stages will be. With no beats and no stages the
 * frame is empty and says why: the reason of the first gap, else `Settling`. [zone] is where the user slept.
 *
 * The plot says no unit. The line over it does, "Heart rate, beats per minute", which is the page's.
 */
@Composable
fun GooseNightHeart(
    beats: List<GooseBeat>,
    stages: List<GooseNightStage>,
    form: GooseNightHeartForm,
    start: Long,
    end: Long,
    zone: ZoneId,
    modifier: Modifier = Modifier,
    gaps: List<GooseNightGap> = emptyList(),
    lowest: GooseBeat? = null,
) {
    val until = max(end, start + 1)
    val shownStages = remember(stages, start, until) { coalesceNightStages(stages, start, until) }
    val runs = remember(beats, gaps, start, until) { GooseNightLines.runs(beats, gaps, start, until) }
    val scale = remember(runs, lowest) { GooseHeartScale(runs.flatten().map { it.bpm } + listOfNotNull(lowest?.bpm)) }
    val fontScale = LocalDensity.current.fontScale
    val line = Line * fontScale
    // The pitch of the levels: a name, the bar under it, and the space to the next name.
    val pitch = line + GooseSpacing.S4 + BarHeight + GooseSpacing.S8
    val stageRoom = when (form) {
        GooseNightHeartForm.Strip -> GooseSpacing.S12 + (if (shownStages.isEmpty()) maxOf(StripHeight, line) else StripHeight) + GooseSpacing.S8
        GooseNightHeartForm.Levels -> GooseSpacing.S24 + pitch * GooseNightStageKind.entries.size
    }
    val height = HeartHeight + stageRoom
    val floor = stageRoom / height
    val times = remember(start, until, zone, fontScale) {
        // The two ends and the whole hours between them, five at most and in large text three.
        (listOf(start) + wholeHours(start, until, zone, most = if (fontScale > 1.3f) 1 else 3) + until).map {
            GooseTick(GoosePlotPosition.Moment(it), GooseFormatter.time(it, zone))
        }
    }
    val words = remember(runs, shownStages, gaps, lowest, zone) { spokenNight(runs, shownStages, gaps, lowest, start, until, zone) }
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseChartFrame(
            // The page's line over it says it: "Heart rate, beats per minute".
            unit = "",
            // The times stand in it too.
            height = height + GooseFrameLine,
            axis = GooseChartAxis.Clock(start, until, zone),
            guides = if (runs.isEmpty()) emptyList() else scale.guides.map { GooseGuide(floor + scale.share(it) * (1f - floor), bpm(it).number) },
            ticks = times,
            read = { reading(it, runs, shownStages, gaps, zone) },
            emptyReason = if (runs.isEmpty() && shownStages.isEmpty()) gaps.firstOrNull()?.reason ?: GooseMissing.Settling else null,
            spoken = bpm(0.0).unit,
        ) { area ->
            NightPlotArea(area, runs, gaps, shownStages, form, lowest, start, until, zone, scale, floor, line, pitch, words)
        }
        // Without a beat there is no line that a gap could break.
        val hasHatching = runs.isNotEmpty() && gaps.any { it.reason == GooseMissing.NotWorn && it.until > start && it.from < until }
        val hasStages = form == GooseNightHeartForm.Strip && shownStages.isNotEmpty()
        if (hasStages || hasHatching) NightKey(if (hasStages) GooseNightStageKind.entries else emptyList(), hasHatching)
    }
}

@Composable
private fun NightPlotArea(
    area: GoosePlotArea,
    runs: List<List<GooseBeat>>,
    gaps: List<GooseNightGap>,
    stages: List<GooseNightStage>,
    form: GooseNightHeartForm,
    lowest: GooseBeat?,
    start: Long,
    end: Long,
    zone: ZoneId,
    scale: GooseHeartScale,
    floor: Float,
    line: Dp,
    pitch: Dp,
    words: String,
) {
    val tokens = GooseTheme.tokens
    val ground = LocalGoosePlotGround.current ?: tokens.page
    val glow = rememberGooseGlow()
    val density = LocalDensity.current
    val heartBase = area.y(floor)
    fun x(moment: Long) = area.x(GoosePlotPosition.Moment(moment.coerceIn(start, end)))
    fun y(bpm: Double) = area.y(floor + scale.share(bpm) * (1f - floor))

    // The frame keeps a little room at the top for itself, so the levels share what is really under the heart rate.
    fun levelTop(kind: GooseNightStageKind) = with(density) {
        val room = area.y(0f) - heartBase - GooseSpacing.S16.toPx()
        val step = min(pitch.toPx(), room / GooseNightStageKind.entries.size)
        heartBase + GooseSpacing.S16.toPx() + step * kind.ordinal + (line + GooseSpacing.S4).toPx()
    }
    val paths = remember(runs, scale, floor, area.size, start, end) {
        runs.filter { it.size > 1 }.map { run ->
            Path().apply { run.forEachIndexed { index, beat -> if (index == 0) moveTo(x(beat.at), y(beat.bpm)) else lineTo(x(beat.at), y(beat.bpm)) } }
        }
    }
    val hatches = remember(gaps, runs, area.size, start, end) {
        if (runs.isEmpty()) emptyList() else gaps.filter { it.reason == GooseMissing.NotWorn }.map { x(it.from) to x(it.until) }
    }
    Box(Modifier.fillMaxSize().clearAndSetSemantics { contentDescription = words }) {
        Canvas(Modifier.fillMaxSize()) {
            hatches.forEach { (from, until) -> drawGooseNotWorn(Offset(from, 0f), Size(until - from, heartBase), tokens.textTertiary) }
            paths.forEach { drawGlowingCurve(path = it, colour = tokens.textPrimary, glow = glow, baseY = heartBase) }
            runs.forEach { run ->
                if (run.size == 1) drawCircle(tokens.textPrimary, 1.dp.toPx(), Offset(x(run[0].at), y(run[0].bpm)))
            }
            if (form == GooseNightHeartForm.Levels && stages.isNotEmpty()) {
                GooseNightStageKind.entries.forEach { kind ->
                    val middle = levelTop(kind) + BarHeight.toPx() / 2f
                    drawLine(tokens.faintLine, Offset(0f, middle), Offset(size.width, middle), 1.dp.toPx())
                }
            }
            // Both forms draw each stage from its start to its end, so both add up to the time in bed. The strip takes the gap
            // between two from both of them.
            var previousEnd = Float.NEGATIVE_INFINITY
            val gapPx = 2f * OffEachEnd.toPx()
            stages.forEach { stage ->
                val from = x(stage.from)
                val to = x(stage.until)
                val isStrip = form == GooseNightHeartForm.Strip
                val top = if (isStrip) heartBase + GooseSpacing.S12.toPx() else levelTop(stage.kind)
                val tall = (if (isStrip) StripHeight else BarHeight).toPx()
                val wide = if (isStrip) max(LeastPiece.toPx(), to - from - gapPx) else to - from
                val idealLeft = (from + to - wide) / 2f
                val left = if (isStrip && previousEnd.isFinite()) {
                    val minLeft = previousEnd + gapPx
                    idealLeft.coerceAtLeast(minLeft).coerceAtMost(max(minLeft, size.width - wide))
                } else {
                    idealLeft
                }
                if (isStrip) previousEnd = left + wide
                drawRoundRect(
                    stage.kind.colour(tokens), Offset(left, top), Size(wide, tall),
                    CornerRadius(min(StageCorner.toPx(), wide / 2f)),
                )
            }
            if (lowest != null && runs.isNotEmpty()) {
                val at = Offset(x(lowest.at), y(lowest.bpm))
                // Down through the stages, so the stage it fell in can be read.
                if (stages.isNotEmpty()) drawLine(tokens.line, at, Offset(at.x, area.y(0f)), 1.dp.toPx())
                drawCircle(tokens.textPrimary, 4.dp.toPx(), at)
                drawCircle(ground, 4.dp.toPx(), at, style = Stroke(2.dp.toPx()))
            }
        }
        hatches.forEach { (from, until) ->
            if (until - from > with(density) { line.toPx() } * 4f) {
                GoosePlotLabel((from + until) / 2f, heartBase / 2f) {
                    GooseText(GooseMissing.NotWorn.text, GooseType.Axis, color = tokens.textSecondary)
                }
            }
        }
        if (lowest != null && runs.isNotEmpty()) {
            GoosePlotLabel(x(lowest.at), y(lowest.bpm) + with(density) { GooseSpacing.S8.toPx() }, GoosePlotLabelEdge.Top) {
                GooseText(lowestWords(lowest, zone), GooseType.Axis, color = tokens.textPrimary)
            }
        }
        if (runs.isEmpty()) {
            GoosePlotLabel(area.size.width / 2f, heartBase / 2f) {
                GooseText((gaps.firstOrNull()?.reason ?: GooseMissing.NotEnoughHeartRate).text, GooseType.Axis)
            }
        }
        if (stages.isEmpty()) {
            GoosePlotLabel(area.size.width / 2f, (heartBase + area.y(0f)) / 2f) { GooseText(GooseMissing.Settling.text, GooseType.Axis) }
        } else if (form == GooseNightHeartForm.Levels) {
            GooseNightStageKind.entries.forEach { kind ->
                GooseText(
                    kind.text,
                    GooseType.Axis,
                    Modifier.offset { IntOffset(GooseSpacing.PageMargin.roundToPx(), (levelTop(kind) - (GooseSpacing.S4 + line).toPx()).roundToInt()) },
                    color = tokens.textSecondary,
                )
            }
        }
    }
}

/** The pieces of the strip, 12 wide, one after the other and on in the next line. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NightKey(stages: List<GooseNightStageKind>, hasHatching: Boolean) {
    val tokens = GooseTheme.tokens
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageMargin),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        stages.forEach { kind ->
            Row(
                // The plot says each stage with its length.
                Modifier.clearAndSetSemantics {},
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(12.dp, StripHeight).background(kind.colour(tokens), RoundedCornerShape(StageCorner)))
                GooseText(kind.text, GooseType.Detail)
            }
        }
        if (hasHatching) GooseNotWornKey(GooseType.Detail)
    }
}

private fun coalesceNightStages(stages: List<GooseNightStage>, start: Long, end: Long): List<GooseNightStage> {
    val out = mutableListOf<GooseNightStage>()
    for (stage in stages) {
        if (stage.until <= start || stage.from >= end || stage.until <= stage.from) continue
        val clamped = GooseNightStage(stage.kind, max(stage.from, start), min(stage.until, end))
        val last = out.lastOrNull()
        if (last != null && last.kind == clamped.kind && clamped.from <= last.until) {
            out[out.lastIndex] = GooseNightStage(last.kind, last.from, max(last.until, clamped.until))
        } else {
            out.add(clamped)
        }
    }
    return out
}

private fun bpm(number: Double): GooseReadoutPart = GooseFormatter.heartRate(number).parts.first()

/** `51 bpm at 02:43` */
private fun lowestWords(beat: GooseBeat, zone: ZoneId): String =
    "${GooseFormatter.heartRate(beat.bpm).text} at ${GooseFormatter.time(beat.at, zone)}"

/** Whole hours on the clock of [zone], evenly apart, that keep clear of the times at both ends. */
internal fun wholeHours(start: Long, end: Long, zone: ZoneId, most: Int): List<Long> {
    val offset = zone.rules.getOffset(Instant.ofEpochSecond(start)).totalSeconds.toLong()
    val clear = (end - start) * 18 / 100
    for (step in listOf(1, 2, 3, 4, 6, 12).map { it * 3_600L }) {
        val first = ((start + offset) / step + 1) * step - offset
        val inside = (first until end step step).filter { it >= start + clear && it <= end - clear }
        if (inside.size <= most) return inside
    }
    return emptyList()
}

private fun reading(
    position: GoosePlotPosition,
    runs: List<List<GooseBeat>>,
    stages: List<GooseNightStage>,
    gaps: List<GooseNightGap>,
    zone: ZoneId,
): GoosePlotReading? {
    val moment = (position as? GoosePlotPosition.Moment)?.sec ?: return null
    if (gaps.any { it.from < moment && it.until > moment }) return null
    val beat = runs.flatten().minByOrNull { abs(it.at - moment) } ?: return null
    if (abs(beat.at - moment) > GooseNightLines.LONGEST_SILENCE / 2) return null
    val stage = stages.firstOrNull { it.from <= moment && it.until > moment }
    return GoosePlotReading(
        GooseFormatter.time(moment, zone),
        listOfNotNull(
            "" to GooseShown.Value(GooseFormatter.heartRate(beat.bpm)),
            stage?.let { "" to GooseShown.Value(GooseReadout(listOf(GooseReadoutPart(it.kind.text)))) },
        ),
    )
}

private fun spokenNight(
    runs: List<List<GooseBeat>>,
    stages: List<GooseNightStage>,
    gaps: List<GooseNightGap>,
    lowest: GooseBeat?,
    start: Long,
    end: Long,
    zone: ZoneId,
): String = buildList {
    add(GooseFormatter.timeRange(start, end, zone))
    if (runs.isEmpty()) {
        add((gaps.firstOrNull()?.reason ?: if (stages.isEmpty()) GooseMissing.Settling else GooseMissing.NotEnoughHeartRate).text)
    } else if (lowest != null) {
        add(GooseReadout(listOf(GooseReadoutPart(lowestWords(lowest, zone)))).spoken)
    }
    if (stages.isEmpty()) {
        if (runs.isNotEmpty()) add(GooseMissing.Settling.text)
    } else {
        val kinds = GooseNightStageKind.entries
        val seconds = kinds.map { kind -> stages.filter { it.kind == kind }.sumOf { (min(it.until, end) - max(it.from, start)).toInt() } }
        kinds.zip(GooseFormatter.minutesOfWhole(seconds)).forEach { (kind, length) -> add("${kind.text} ${length.spoken}") }
    }
}.joinToString(", ")

/** The scale of a night's heart rate, in round numbers, with room under the lowest reading for its name. */
@Immutable
internal class GooseHeartScale(bpm: List<Double>) {
    val low: Double
    val high: Double

    /** [low], at the base of the curve, and two at most over it: 40, 50 and 60. */
    val guides: List<Double>

    init {
        val least = bpm.minOrNull() ?: 50.0
        val most = bpm.maxOrNull() ?: 60.0
        val span = max(most - least, 10.0)
        fun bottom(step: Double) = max(0.0, floor((least - span * 0.3) / step) * step)
        high = most + span * 0.1
        val step = listOf(10.0, 20.0, 50.0).firstOrNull { (high - bottom(it)) / it <= 4.0 } ?: 100.0
        low = bottom(step)
        guides = listOf(low, low + step, low + step * 2).filter { it <= high }
    }

    fun share(bpm: Double): Float = ((bpm - low) / (high - low)).toFloat()
}

/** What the hatching means. It stands with every plot that has any, because a short gap has no room for its words. */
@Composable
internal fun GooseNotWornKey(role: TextStyle, modifier: Modifier = Modifier) {
    val colour = GooseTheme.tokens.textTertiary
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(16.dp, 10.dp)) { drawGooseNotWorn(Offset.Zero, size, colour) }
        GooseText(GooseMissing.NotWorn.text, role)
    }
}

/** Fills a stretch in which the strap was not worn. [GooseNotWornKey] explains it. */
internal fun DrawScope.drawGooseNotWorn(topLeft: Offset, area: Size, colour: Color) {
    if (area.width <= 0f || area.height <= 0f) return
    val right = topLeft.x + area.width
    val bottom = topLeft.y + area.height
    drawRect(colour.copy(alpha = 0.07f), topLeft, area)
    clipRect(topLeft.x, topLeft.y, right, bottom) {
        var x = topLeft.x - area.height
        while (x < right) {
            drawLine(colour.copy(alpha = 0.4f), Offset(x, bottom), Offset(x + area.height, topLeft.y), 1.dp.toPx())
            x += 6.dp.toPx()
        }
    }
}
