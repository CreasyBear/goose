package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import kotlin.math.roundToInt

/** An annotation in the original, gap-preserving series, independent of the interactive cursor. */
data class TrendGuide(val index: Int, val label: String)

data class TrendPlot(
    val title: String,
    val unit: String,
    val values: List<Double?>,
    val line: List<Double?>,
    val labels: List<String>,
    val color: Color,
    val note: String,
    val guides: List<TrendGuide> = emptyList(),
)

data class TrendFact(val title: String, val value: String, val note: String = "")
data class TrendChoice(val id: String, val title: String)


@Composable
internal fun TrendButton(title: String, click: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = click).padding(vertical = 8.dp),
        contentAlignment = Alignment.CenterStart) {
        GooseText(title, GooseType.Body)
    }
}

@Composable
internal fun TrendFacts(rows: List<TrendFact>) {
    for (row in rows) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(GooseTheme.tokens.contentSecondary.copy(alpha = .18f)))
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                GooseText(row.title, GooseType.Body)
                if (row.note.isNotEmpty()) GooseText(row.note, GooseType.Caption, color = GooseTheme.tokens.contentSecondary)
            }
            GooseText(row.value, GooseType.Body, digits = true)
        }
    }
}

@Composable
internal fun TrendOptions(options: List<Int>, current: Int, choose: (Int) -> Unit) {
    Row(Modifier.testTag("trends.window"), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        for (days in options) {
            val selected = current == days
            Column(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).selectable(selected) { choose(days) }
                .testTag("door3_window_" + days), verticalArrangement = Arrangement.Center) {
                GooseText(days.toString() + " days", GooseType.Body, Modifier.padding(vertical = 12.dp),
                    color = if (selected) GooseTheme.tokens.contentPrimary else GooseTheme.tokens.contentSecondary)
                if (selected) Box(Modifier.height(2.dp).width(48.dp).background(GooseTheme.tokens.contentPrimary))
            }
        }
    }
}

@Composable
internal fun TrendCompounds(options: List<TrendChoice>, current: String?, modifier: Modifier = Modifier, choose: (String) -> Unit) {
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (item in options) {
            val active = item.id == current
            Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .testTag("door3_compound_" + item.id).selectable(active) { choose(item.id) },
                contentAlignment = Alignment.Center) {
                GooseText(item.title, GooseType.Body,
                    color = if (active) GooseTheme.tokens.contentPrimary else GooseTheme.tokens.contentSecondary)
            }
        }
    }
}

@Composable
internal fun TrendStrip(plot: TrendPlot, index: Int? = null, scrub: ((Int?) -> Unit)? = null) {
    val value = plot.labels.getOrNull(index ?: plot.values.lastIndex) ?: "—"
    val pin by rememberUpdatedState(index)
    val select by rememberUpdatedState(scrub)
    if (plot.values.none { it?.isFinite() == true }) {
        GooseText(plot.title + " · " + plot.note, GooseType.Caption, color = GooseTheme.tokens.contentSecondary)
        return
    }
    if (plot.guides.isNotEmpty() && scrub == null) {
        // Give comparison dates the full chart width, including on narrow screens at large type.
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                GooseText(plot.title, GooseType.Caption, modifier = Modifier.weight(1f))
                GooseText(value, GooseType.Body, digits = true)
            }
            TrendCanvas(plot, index, Modifier.fillMaxWidth())
        }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(.4f)) {
            GooseText(plot.title, GooseType.Caption)
            GooseText(value, GooseType.Body, digits = true)
        }
        val last = plot.values.lastIndex.coerceAtLeast(0)
        fun slot(x: Float, width: Int) = (x / width.coerceAtLeast(1) * last).roundToInt().coerceIn(0, last)
        val gestures = if (scrub == null) Modifier else Modifier.pointerInput(last) {
            detectTapGestures {
                val next = slot(it.x, size.width)
                select?.invoke(next.takeUnless { it == pin })
            }
        }.pointerInput(last) {
            detectHorizontalDragGestures { change, _ -> select?.invoke(slot(change.position.x, size.width)) }
        }
        TrendCanvas(plot, index, Modifier.weight(.6f), gestures)
    }
}

@Composable
private fun TrendCanvas(plot: TrendPlot, index: Int?, modifier: Modifier, gestures: Modifier = Modifier) {
    val guides = plot.guides.filter { it.index in plot.values.indices }
    val intervals = plot.values.lastIndex.coerceAtLeast(1)
    Column(modifier) {
        guides.forEach { guide ->
            // A separate line per change lets adjacent dates wrap independently at large font scales.
            GooseText(guide.label, GooseType.Caption, color = GooseTheme.tokens.contentSecondary,
                modifier = Modifier.layout { measurable, constraints ->
                    val label = measurable.measure(constraints.copy(minWidth = 0))
                    val width = constraints.maxWidth
                    val x = width.toFloat() / intervals * guide.index
                    layout(width, label.height) {
                        label.place((x - label.width / 2f).roundToInt().coerceIn(0, width - label.width), 0)
                    }
                })
        }
        Canvas(Modifier.fillMaxWidth().height(46.dp).then(gestures).semantics { contentDescription = plot.note }) {
            val finite = (plot.values + plot.line).filterNotNull().filter(Double::isFinite)
            val lo = finite.minOrNull() ?: return@Canvas
            val hi = finite.max()
            val step = size.width / intervals
            guides.forEach { guide ->
                val x = guide.index * step
                drawLine(plot.color.copy(alpha = .7f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())))
            }
            fun point(i: Int, v: Double): Offset {
                val y = if (hi == lo) .5f else ((hi - v) / (hi - lo)).toFloat()
                return Offset(i * step, 4.dp.toPx() + y * (size.height - 8.dp.toPx()))
            }
            var previous: Offset? = null
            plot.values.forEachIndexed { i, v ->
                val raw = v?.takeIf(Double::isFinite)
                if (raw != null) drawCircle(plot.color.copy(alpha = .7f), 1.7.dp.toPx(), point(i, raw))
                val next = plot.line.getOrNull(i)?.takeIf { raw != null && it.isFinite() }?.let { point(i, it) }
                previous?.let { from ->
                    if (next != null) {
                        drawLine(plot.color.copy(alpha = .17f), from, next, 7.dp.toPx())
                        drawLine(plot.color, from, next, 1.8.dp.toPx())
                    }
                }
                previous = next
            }
            if (index != null) drawLine(Color.White, Offset(step * index, 0f), Offset(step * index, size.height))
        }
    }
}

data class TrendsRead(
    val days: Int, val axis: List<String>, val plots: List<TrendPlot>,
    val options: List<TrendChoice>, val compound: String?, val changes: String, val canOpenChanges: Boolean, val canOpenWeek: Boolean, val canOpenLevels: Boolean, val canOpenMonth: Boolean,
    val collapseNote: String? = null,
)

sealed interface TrendsPageIntent {
    data class Window(val days: Int) : TrendsPageIntent
    data class Compound(val id: String) : TrendsPageIntent
    data object Changes : TrendsPageIntent
    data object Week : TrendsPageIntent
    data object Month : TrendsPageIntent
    data object Levels : TrendsPageIntent
}

@Composable
fun TrendsPage(read: TrendsRead, send: (TrendsPageIntent) -> Unit) {
    var cursor by remember(read.axis) { mutableStateOf<Int?>(null) }
    val title = "Exposure × physiology · last ${read.days} days"
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val style = GooseType.RowTitle.copy(lineBreak = LineBreak.Heading)
            Box(Modifier.weight(1f).padding(end = 6.dp)) {
                if (cursor == null) GooseText(title, style) else {
                    // Reserve the wrapped title's height while the selected day is shorter.
                    GooseText(title, style, Modifier.alpha(0f).clearAndSetSemantics {})
                    GooseText(read.axis.getOrNull(cursor ?: 0).orEmpty(), style, Modifier.align(Alignment.CenterStart))
                }
            }
            Row(Modifier.testTag("trends.window")) {
                for (days in listOf(21, 90)) {
                    val active = days == read.days
                    Box(Modifier.widthIn(min = 48.dp).heightIn(min = 48.dp)
                        .testTag("goose_compact_switch.door3_window_$days")
                        .selectable(active) { send(TrendsPageIntent.Window(days)) }, contentAlignment = Alignment.Center) {
                        GooseText("${days}d", GooseType.Body, color = if (active) tokens.contentPrimary else tokens.contentSecondary)
                        if (active) Box(Modifier.align(Alignment.BottomCenter).width(32.dp).height(2.dp).background(tokens.contentPrimary))
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().semantics {
            contentDescription = "Exposure and physiology, last ${read.days} days"
            stateDescription = read.axis.getOrNull(cursor ?: read.axis.lastIndex).orEmpty()
            customActions = listOf(
                CustomAccessibilityAction("Previous time") {
                    cursor = ((cursor ?: read.axis.lastIndex) - 1).coerceAtLeast(0)
                    true
                },
                CustomAccessibilityAction("Next time") {
                    cursor = ((cursor ?: 0) + 1).coerceAtMost(read.axis.lastIndex)
                    true
                },
            )
        }) {
            read.plots.forEach { TrendStrip(it, cursor) { next -> cursor = next } }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            GooseText(read.axis.firstOrNull().orEmpty(), GooseType.Caption)
            GooseText(read.axis.lastOrNull().orEmpty(), GooseType.Caption)
        }
        GooseText("Daily readings · 7-day average · Gaps have no reading", GooseType.Caption)
        read.collapseNote?.let { GooseText(it, GooseType.Caption, color = tokens.contentTertiary) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TrendCompounds(read.options, read.compound, Modifier.weight(1f)) { send(TrendsPageIntent.Compound(it)) }
            if (read.canOpenWeek) {
                Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clickable { send(TrendsPageIntent.Week) }.padding(start = 8.dp),
                    contentAlignment = Alignment.Center) {
                    GooseText("7d deltas", GooseType.Body)
                }
            }
        }
        if (read.canOpenLevels) TrendButton("Levels against measurements  ›") { send(TrendsPageIntent.Levels) }
        if (read.canOpenChanges) TrendButton(read.changes) { send(TrendsPageIntent.Changes) }
        if (read.canOpenMonth) TrendButton("30-day changes  ›") { send(TrendsPageIntent.Month) }
    }
}
