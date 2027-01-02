package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.readmodel.MetricId
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.isLargerThanTwoSteps
import java.time.LocalDate

/** One slot per day. Only chart geometry uses the raw magnitude. */
data class MetricHistoryRead(
    val metric: MetricId,
    val title: String,
    val unit: String,
    val date: String,
    val through: LocalDate,
    val canAdvance: Boolean,
    val days: Int,
    val ranges: List<Int>,
    val state: State,
    val slots: List<Slot> = emptyList(),
    val source: String? = null,
    val mean: String? = null,
    val delta: String? = null,
    val band: Pair<Double, Double>? = null,
    val bandText: String? = null,
    val highest: LocalDate? = null,
    val lowest: LocalDate? = null,
    val median: String? = null,
    val percentile: String? = null,
    val recovery: String? = null,
) {
    enum class State { Loading, Failed, Missing, Ready }
    data class Slot(
        val day: LocalDate, val date: String, val value: Double?, val number: String?,
        val formatted: String?, val note: String, val dose: Boolean,
    )
}

sealed interface MetricPageIntent {
    data object Back : MetricPageIntent
    data object Retry : MetricPageIntent
    data class Range(val days: Int) : MetricPageIntent
    data class Step(val offset: Long) : MetricPageIntent
    data class Day(val day: LocalDate) : MetricPageIntent
    data class Related(val metric: MetricId) : MetricPageIntent
}

@Composable
fun MetricPage(read: MetricHistoryRead, send: (MetricPageIntent) -> Unit) {
    val tokens = GooseTheme.tokens
    var showRange by rememberSaveable { mutableStateOf(true) }
    var showDoses by rememberSaveable { mutableStateOf(false) }
    var all by rememberSaveable(read.metric) { mutableStateOf(false) }
    var cursor by remember(read) { mutableStateOf<Int?>(null) }
    val recorded = remember(read) { read.slots.filter { it.value != null }.asReversed() }
    val anchor = read.slots.lastOrNull()
    LazyColumn(
        Modifier.fillMaxSize().background(tokens.page).safeDrawingPadding().testTag("screen.metricHistory"),
        contentPadding = PaddingValues(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MetricButton("‹", "Back") { send(MetricPageIntent.Back) }
                GooseText(read.title, GooseType.PageTitle, color = tokens.textPrimary)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                GooseText(read.date, GooseType.Body, Modifier.weight(1f), color = tokens.textSecondary)
                MetricButton("‹", "Previous day") { send(MetricPageIntent.Step(-1)) }
                MetricButton("›", "Next day", read.canAdvance) { send(MetricPageIntent.Step(1)) }
            }
        }
        item {
            Column(Modifier.fillMaxWidth().testTag("metric_history_major"), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                when (read.state) {
                    MetricHistoryRead.State.Loading -> GooseText("Loading readings", GooseType.Body)
                    MetricHistoryRead.State.Failed -> MetricButton("Couldn’t load readings. Retry", "Retry") { send(MetricPageIntent.Retry) }
                    else -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            Column(Modifier.weight(1f).testTag("metricHistory.value")) {
                                if (anchor?.number != null) {
                                    GooseDotMatrixText(text = anchor.number, style = GooseType.Headline,
                                        color = tokens.textPrimary, semanticText = anchor.formatted ?: anchor.number)
                                    GooseText(read.unit, GooseType.FigureUnit, color = tokens.textSecondary)
                                } else GooseText("No reading", GooseType.Body)
                            }
                            if (read.delta != null || read.bandText != null) {
                                Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                                    read.delta?.let {
                                        GooseText("vs 7 days", GooseType.Detail)
                                        GooseText(it, GooseType.Value)
                                    }
                                    read.bandText?.let { GooseText("Usual $it", GooseType.Detail) }
                                }
                            }
                        }
                        anchor?.note?.takeIf { it.isNotBlank() }?.let { GooseText(it, GooseType.Detail) }
                    }
                }
                MetricPlot(read.slots, read.band.takeIf { showRange }, showDoses,
                    read.metric == MetricId.Stress, cursor) { cursor = it }
                cursor?.let { read.slots.getOrNull(it) }?.let { slot ->
                    MetricButton(slot.date + "   " + (slot.formatted ?: "No reading"), "Open " + slot.date) {
                        send(MetricPageIntent.Day(slot.day))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    GooseText(read.slots.firstOrNull()?.date.orEmpty(), GooseType.Detail)
                    GooseText(read.date, GooseType.Detail)
                }
            }
        }
        item {
            MetricIntervals(read.ranges, read.days) { send(MetricPageIntent.Range(it)) }
            if (read.slots.isNotEmpty()) {
                GooseText("${recorded.size} recorded" + (read.mean?.let { ", average $it" } ?: ""), GooseType.Detail)
            }
        }
        item {
            GooseText("In these ${read.days} days", GooseType.SectionTitle)
            recorded.firstOrNull { it.day == read.highest }?.let { MetricDay(it, "Highest", send) }
            recorded.firstOrNull { it.day == read.lowest }?.let { MetricDay(it, "Lowest", send) }
            val gaps = read.slots.size - recorded.size
            if (gaps > 0) GooseText("No reading on $gaps days", GooseType.Detail)
            MetricStat("Median", read.median)
            MetricStat("Percentile", read.percentile)
        }
        if (recorded.isNotEmpty()) {
            item { GooseText("Readings", GooseType.SectionTitle) }
            items(if (all) recorded else recorded.take(3), key = { it.day.toEpochDay() }) { MetricDay(it, null, send) }
            if (recorded.size > 3) item {
                MetricButton(if (all) "Show fewer" else "All readings (${recorded.size})", "Toggle all readings") { all = !all }
            }
            item {
                GooseText("Show in the plot", GooseType.SectionTitle)
                if (read.band != null) MetricToggle("Usual range", showRange) { showRange = it }
                MetricToggle("Doses", showDoses) { showDoses = it }
            }
            item {
                GooseText("Related", GooseType.SectionTitle)
                read.recovery?.let {
                    MetricButton("Recovery   $it", "Recovery $it") { send(MetricPageIntent.Related(MetricId.Charge)) }
                }
                read.source?.let {
                    GooseText("Where this came from", GooseType.RowTitle)
                    GooseText(it, GooseType.Detail, Modifier.testTag("metricHistory.source"))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MetricIntervals(ranges: List<Int>, days: Int, choose: (Int) -> Unit) {
    val tokens = GooseTheme.tokens
    // Measure each complete label before placing it. Keep the underline out of the width calculation.
    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.SpaceAround,
        maxItemsInEachRow = if (isLargerThanTwoSteps) 2 else Int.MAX_VALUE,
    ) {
        for (range in ranges) {
            val selected = range == days
            Box(
                Modifier.sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
                    .selectable(selected, role = Role.Tab) { choose(range) }
                    .drawBehind {
                        if (selected) {
                            val line = 2.dp.toPx()
                            val y = size.height - line / 2
                            drawLine(tokens.textPrimary, Offset(0f, y), Offset(size.width, y), line)
                        }
                    }
                    .padding(GooseSpacing.S8),
                contentAlignment = Alignment.Center,
            ) {
                GooseText("$range days", GooseType.Choice, color = if (selected) tokens.textPrimary else tokens.textSecondary)
            }
        }
    }
}

@Composable
private fun MetricButton(label: String, spoken: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(Modifier.sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget).semantics { contentDescription = spoken }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        GooseText(label, GooseType.RowTitle, color = if (enabled) GooseTheme.tokens.textPrimary else GooseTheme.tokens.textTertiary)
    }
}

@Composable
private fun MetricToggle(title: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        GooseText(title, GooseType.RowTitle, Modifier.weight(1f))
        GooseText(if (checked) "On" else "Off", GooseType.Choice,
            color = if (checked) GooseTheme.tokens.good else GooseTheme.tokens.textSecondary)
    }
}

@Composable
private fun MetricStat(name: String, text: String?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        GooseText(name, GooseType.RowTitle, Modifier.weight(1f))
        Box(Modifier.semantics { contentDescription = "$name ${text ?: "unavailable"}" }) {
            GooseText(text ?: "—", GooseType.Value.copy(fontSize = 18.sp, lineHeight = 24.sp), digits = true)
        }
    }
}

@Composable
private fun MetricDay(slot: MetricHistoryRead.Slot, title: String?, send: (MetricPageIntent) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { send(MetricPageIntent.Day(slot.day)) },
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            GooseText(title ?: slot.date, GooseType.RowTitle)
            GooseText(if (title == null) slot.note else slot.date, GooseType.Detail)
        }
        GooseText(slot.formatted.orEmpty() + "  ›", GooseType.Value, digits = true)
    }
}

@Composable
private fun MetricPlot(
    slots: List<MetricHistoryRead.Slot>, band: Pair<Double, Double>?, doses: Boolean,
    stress: Boolean, selected: Int?, select: (Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    fun pick(x: Float, width: Int) {
        if (width > 0 && slots.isNotEmpty()) select((x / width * slots.size).toInt().coerceIn(slots.indices))
    }
    Canvas(Modifier.fillMaxWidth().height(216.dp)
        .pointerInput(slots) { detectTapGestures { pick(it.x, size.width) } }
        .pointerInput(slots) { detectHorizontalDragGestures { change, _ -> pick(change.position.x, size.width) } }
    ) {
        if (slots.isEmpty()) return@Canvas
        val values = slots.mapNotNull { it.value }
        val low = if (stress) 0.0 else minOf(0.0, values.minOrNull() ?: 0.0, band?.first ?: 0.0)
        val high = if (stress) 3.0 else maxOf(0.0, values.maxOrNull() ?: 0.0, band?.second ?: 0.0)
        val pitch = size.width / slots.size
        fun y(v: Double) = size.height - 3.dp.toPx() -
            (size.height - 6.dp.toPx()) * ((v - low) / (high - low).coerceAtLeast(0.001)).toFloat()
        band?.let {
            for (edge in listOf(it.first, it.second)) drawLine(tokens.line, Offset(0f, y(edge)), Offset(size.width, y(edge)))
        }
        slots.forEachIndexed { i, slot ->
            val x = (i + 0.5f) * pitch
            if (slot.value != null) {
                val width = minOf(9.dp.toPx(), pitch * 0.64f)
                drawLine(tokens.textPrimary.copy(alpha = if (i == (selected ?: slots.lastIndex)) 1f else 0.48f),
                    Offset(x, y(0.0)), Offset(x, y(slot.value)), width, StrokeCap.Round)
                if (slot.value == 0.0) drawCircle(tokens.textPrimary, width / 2, Offset(x, y(0.0)))
            } else {
                var top = 0f
                while (top < size.height) {
                    drawLine(tokens.line, Offset(x - pitch / 2, top + 6.dp.toPx()), Offset(x + pitch / 2, top))
                    top += 9.dp.toPx()
                }
            }
            if (doses && slot.dose) drawCircle(tokens.good, 2.dp.toPx(), Offset(x, 3.dp.toPx()))
        }
    }
}
