package com.noop.ui.sleep

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

internal const val RULER_TEXT_TAG = "night_ruler_text"
internal const val RULER_TRACK_TAG = "night_ruler_track"

/**
 * One label on the ruler: [anchor] is a fraction of the axis; [center] centres it there, else it starts there. A
 * start-anchored label with leading `·` clauses has a [short] form, its last clause (`bed 9:36 PM`), used when the whole
 * label fits no gap.
 */
internal data class RulerText(val text: String, val anchor: Float, val center: Boolean = false, val color: Color) {
    val short: String? get() = if (center || " · " !in text) null else text.substringAfterLast(" · ")
}

/**
 * Where each label of one lane goes, in px: (x, width it may use), or null when it is dropped. Labels are placed in
 * order and each one placed becomes an obstacle for the next. A start-anchored label slides to the free gap nearest its
 * anchor; if no gap holds it whole it tries its [fallbacks] width (the short form), and is dropped if that fails too. A
 * label is never cut, so a time is never ellipsized. A centred one (an hour) is dropped instead of moved. [obstacles] are
 * px ranges no label may enter (the now line, the smart window), already padded by [gap].
 */
internal fun placeRulerTexts(
    widths: List<Int>,
    anchors: List<Float>,
    centred: List<Boolean>,
    total: Int,
    obstacles: List<ClosedFloatingPointRange<Float>>,
    gap: Float,
    fallbacks: List<Int?> = List(widths.size) { null },
): List<Pair<Int, Int>?> {
    val taken = obstacles.toMutableList()
    return widths.indices.map { i ->
        val w = widths[i].toFloat()
        val free = freeGaps(total.toFloat(), taken)
        val placed = if (centred[i]) {
            val x = (anchors[i] - w / 2f).coerceIn(0f, (total - w).coerceAtLeast(0f))
            free.firstOrNull { (a, b) -> x >= a && x + w <= b }?.let { x to w }
        } else {
            listOfNotNull(w, fallbacks[i]?.toFloat()).firstNotNullOfOrNull { width ->
                free.filter { (a, b) -> b - a >= width }
                    .map { (a, b) -> anchors[i].coerceIn(a, b - width) to width }
                    .minByOrNull { (x, _) -> kotlin.math.abs(x - anchors[i]) }
            }
        }
        placed?.also { (x, used) -> taken += (x - gap)..(x + used + gap) }
            ?.let { (x, used) -> x.toInt() to used.toInt() }
    }
}

/** The stretches of 0..[total] no obstacle covers, left to right. */
private fun freeGaps(total: Float, obstacles: List<ClosedFloatingPointRange<Float>>): List<Pair<Float, Float>> {
    var at = 0f
    val out = mutableListOf<Pair<Float, Float>>()
    for (o in obstacles.sortedBy { it.start }) {
        if (o.start > at) out += at to minOf(o.start, total)
        at = maxOf(at, o.endInclusive)
    }
    if (at < total) out += at to total
    return out
}

/**
 * One lane of labels laid out by [placeRulerTexts]; each text is one line and is tagged for the overlap check. [inset]
 * matches the plot the anchors point into: a [GooseProportionTrack] keeps 4 dp clear at each end, a hypnogram none.
 */
@Composable
internal fun RulerLabels(
    texts: List<RulerText>,
    obstacles: List<ClosedFloatingPointRange<Float>>,
    modifier: Modifier = Modifier,
    inset: Dp = GooseSpacing.S4,
) {
    val style: TextStyle = GooseType.Caption
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            // Each label, then its short form when it has one. Labels are never cut: one is given its whole width or none.
            texts.forEach { t ->
                listOfNotNull(t.text, t.short).forEach {
                    Text(it, Modifier.testTag(RULER_TEXT_TAG), style = style.copy(color = t.color), maxLines = 1, overflow = TextOverflow.Clip)
                }
            }
        },
    ) { measurables, constraints ->
        val total = constraints.maxWidth
        val edge = inset.toPx()
        fun x(f: Float) = edge + f.coerceIn(0f, 1f) * (total - edge * 2f)
        val gap = GooseSpacing.S8.toPx()
        // measurables[full[i]] is label i; measurables[full[i] + 1] its short form when it has one.
        val full = texts.runningFold(0) { at, t -> at + if (t.short != null) 2 else 1 }.dropLast(1)
        val intrinsic = measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) }
        val widths = full.map { intrinsic[it] }
        val spots = placeRulerTexts(
            widths = widths,
            anchors = texts.map { x(it.anchor) },
            centred = texts.map { it.center },
            total = total,
            obstacles = obstacles.map { (x(it.start) - gap)..(x(it.endInclusive) + gap) },
            gap = gap,
            fallbacks = texts.mapIndexed { i, t -> if (t.short != null) intrinsic[full[i] + 1] else null },
        )
        // The form each label shows: full when its spot holds the full width, else the short one.
        val shown = texts.indices.map { i -> spots[i]?.let { (_, w) -> if (w >= widths[i]) full[i] else full[i] + 1 } }
        // A dropped label or unused form is still placed, with no size, so it never keeps a stale position on screen or in tests.
        val placeables = measurables.mapIndexed { m, measurable ->
            val i = shown.indexOf(m)
            measurable.measure(if (i >= 0) Constraints(maxWidth = spots[i]!!.second.coerceAtLeast(0)) else Constraints.fixed(0, 0))
        }
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(total, height) { placeables.forEachIndexed { m, p -> p.place(shown.indexOf(m).takeIf { it >= 0 }?.let { spots[it]!!.first } ?: 0, 0) } }
    }
}

/**
 * The night ruler (DESIGN-SPEC-R5 §1.3): lane 0 holds only `now`, then one tappable row per tier, each with its own
 * label lane above its span, then the axis. The chosen row is 12 dp and lit; the others are 6 dp at half strength.
 * Every share is a [GooseProportionTrack]: wind-down at 0.45, sleep in full, the smart window as a 0.25 tint after the
 * span so it never covers a span’s end, a dashed outline when the phone cannot ring. The now line is each row's pace tick, and
 * a clocks-change tick is a hairline share inside each span and the axis, so neither crosses a label lane.
 */
@Composable
internal fun NightRulerPlot(
    ruler: GooseSleepPlannerLogic.NightRuler,
    selectedPercent: Int,
    windowOutlined: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val nowObstacle = listOfNotNull(ruler.now?.let { it..it })
    val windowObstacle = listOfNotNull(ruler.window)
    Column(modifier, verticalArrangement = Arrangement.SpaceBetween) {
        if (ruler.now != null) RulerLabels(listOf(RulerText(ruler.nowLabel, ruler.now, color = tokens.contentSecondary)), nowObstacle)
        ruler.tiers.forEach { tier ->
            val chosen = tier.percent == selectedPercent
            val strength = if (chosen) 1f else 0.5f
            val sleep = tokens.signalSleep.copy(alpha = strength)
            Column(
                Modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget)
                    .selectable(selected = chosen, role = Role.Tab, onClick = { onSelect(tier.percent) }),
                verticalArrangement = Arrangement.Bottom,
            ) {
                val ink = if (chosen) tokens.contentPrimary else tokens.contentTertiary
                RulerLabels(
                    texts = listOf(
                        RulerText("${tier.percent}%", 1f, color = ink),
                        RulerText(tier.callout, tier.windDown ?: tier.bed, color = ink),
                    ),
                    obstacles = nowObstacle + windowObstacle,
                )
                val segments = buildList {
                    tier.windDown?.let { add(RulerSegment(it, tier.bed, tokens.signalSleep.copy(alpha = 0.45f))) }
                    add(RulerSegment(tier.bed, tier.wake, sleep))
                    ruler.window?.let { add(RulerSegment(it.start, it.endInclusive, tokens.signalSleep.copy(alpha = 0.25f * strength), windowOutlined)) }
                }
                GooseProportionTrack(
                    modifier = Modifier.testTag(RULER_TRACK_TAG),
                    shares = rulerShares(segments, ruler.clockChange, tokens.contentPrimary),
                    band = ruler.now?.let { it..it },
                    thickness = if (chosen) GooseSpacing.S12 else GooseSpacing.TrackThin,
                )
            }
        }
        GooseProportionTrack(
            shares = rulerShares(emptyList(), ruler.clockChange, tokens.contentPrimary),
            band = ruler.window,
        )
        RulerLabels(
            texts = listOf(RulerText(ruler.caption, 1f, color = tokens.contentSecondary)) +
                ruler.hours.map { (f, label) -> RulerText(label, f, center = true, color = tokens.contentTertiary) },
            obstacles = emptyList(),
        )
    }
}

/** A stretch of one ruler row, as axis fractions. */
internal data class RulerSegment(val start: Float, val end: Float, val color: Color, val outlined: Boolean = false)

/** The fraction a clocks-change tick takes: a hairline, not a share anyone reads as time. */
private const val CLOCK_TICK = 0.004f

/**
 * Lays [segments] end to end as track shares with transparent gaps between them. A [clockChange] inside a solid
 * segment splits it with a thin [tickColor] share, so the tick runs only through the span.
 */
internal fun rulerShares(segments: List<RulerSegment>, clockChange: Float?, tickColor: Color): List<GooseProportionShare> {
    val split = segments.sortedBy { it.start }.flatMap { s ->
        if (clockChange != null && !s.outlined && clockChange > s.start && clockChange + CLOCK_TICK < s.end) {
            listOf(s.copy(end = clockChange), RulerSegment(clockChange, clockChange + CLOCK_TICK, tickColor), s.copy(start = clockChange + CLOCK_TICK))
        } else {
            listOf(s)
        }
    }.let { if (it.isEmpty() && clockChange != null) listOf(RulerSegment(clockChange, clockChange + CLOCK_TICK, tickColor)) else it }
    var at = 0f
    return buildList {
        for (s in split) {
            val start = s.start.coerceIn(at, 1f)
            val end = s.end.coerceIn(start, 1f)
            if (start > at) add(GooseProportionShare(start - at, Color.Transparent))
            if (end > start) add(GooseProportionShare(end - start, s.color, outlined = s.outlined, dashed = s.outlined))
            at = end
        }
    }
}
