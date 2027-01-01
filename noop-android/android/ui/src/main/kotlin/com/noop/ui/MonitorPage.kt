package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class VitalTrack(val low: Float, val high: Float, val pin: Float)
data class VitalLine(
    val label: String, val value: String, val detail: String,
    val metric: String? = null, val track: VitalTrack? = null,
)
data class VitalCount(val inside: Int, val assessed: Int, val better: List<String>) {
    val qualifier: String get() = if (better.isEmpty()) "" else " or better"
}
data class HealthMonitorRead(
    val source: String, val lines: List<VitalLine>, val sample: Boolean,
    val count: VitalCount,
    val stressLink: Boolean = true,
)

sealed interface MonitorPageIntent {
    data class Metric(val key: String) : MonitorPageIntent
    enum class Link : MonitorPageIntent { Live, Stress, Ecg, Backup, Blood, Levels, Strap }
}

@Composable
fun VitalsScaffold(
    title: String,
    onBack: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
    content: @Composable () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxSize().background(tokens.page).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageMargin), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clickable(role = Role.Button, onClick = onBack), contentAlignment = Alignment.CenterStart) {
                GooseText("‹", GooseType.PageTitle, spoken = "Back")
            }
            GooseText(title, GooseType.PageTitle, Modifier.weight(1f))
        }
        LazyColumn(state = listState, contentPadding = PaddingValues(horizontal = GooseSpacing.PageMargin, vertical = 24.dp)) {
            item { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } }
        }
    }
}

@Composable
internal fun VitalFigure(text: String?, unit: String, tag: String) {
    val tokens = GooseTheme.tokens
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (text == null) GooseText("—", GooseType.HeroNight, Modifier.testTag(tag), color = tokens.textTertiary)
        else GooseDotMatrixText(text = text, style = GooseType.HeroNight, color = tokens.textPrimary, unitForSemantics = unit, testTag = tag)
        GooseText(unit, GooseType.FigureUnit, color = tokens.textSecondary)
    }
}

@Composable
internal fun VitalRow(line: VitalLine, open: (() -> Unit)? = null) {
    val tokens = GooseTheme.tokens
    val modifier = if (open == null) Modifier else Modifier.clickable(role = Role.Button, onClick = open)
    Column(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            GooseText(line.label, GooseType.RowTitle, Modifier.weight(1f))
            if (line.value.isNotEmpty()) GooseText(line.value, GooseType.Value, digits = true)
            if (open != null) GooseText("  ›", GooseType.Value, color = tokens.textTertiary)
        }
        line.track?.let { track ->
            Canvas(Modifier.fillMaxWidth().height(18.dp)) {
                drawLine(tokens.line, Offset(0f, center.y), Offset(size.width, center.y), 2.dp.toPx())
                drawLine(tokens.good.copy(alpha = 0.55f), Offset(track.low * size.width, center.y),
                    Offset(track.high * size.width, center.y), 6.dp.toPx(), cap = StrokeCap.Round)
                val x = track.pin * size.width
                drawLine(tokens.textPrimary, Offset(x, 0f), Offset(x, size.height), 3.dp.toPx(), cap = StrokeCap.Round)
            }
        }
        if (line.detail.isNotBlank()) GooseText(line.detail, GooseType.Detail, color = tokens.textSecondary)
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(tokens.faintLine))
    }
}

@Composable
internal fun VitalLink(label: String, open: () -> Unit) = VitalRow(VitalLine(label, "", ""), open)

@Composable
fun MonitorPage(read: HealthMonitorRead, send: (MonitorPageIntent) -> Unit) {
    val count = read.count
    GooseText(read.source, GooseType.Body, color = GooseTheme.tokens.textSecondary)
    GooseText("In range" + count.qualifier, GooseType.Body)
    if (count.assessed == 0) GooseText("No measurements with a range yet", GooseType.RowTitle)
    else VitalFigure(count.inside.toString(), "of ${count.assessed} assessed", "monitor.count")
    if (count.better.isNotEmpty()) GooseText("Better than usual · " + count.better.joinToString(), GooseType.Detail)
    GooseText("Vitals", GooseType.SectionTitle)
    if (read.lines.any { it.track != null }) {
        GooseText("Bar = range · Marker = reading", GooseType.Detail, color = GooseTheme.tokens.textSecondary)
    }
    read.lines.forEach { line ->
        VitalRow(line, line.metric?.let { key -> { send(MonitorPageIntent.Metric(key)) } })
    }
    GooseText("Your heart", GooseType.SectionTitle)
    VitalLink("Live heart rate") { send(MonitorPageIntent.Link.Live) }
    if (read.stressLink) VitalLink("Stress") { send(MonitorPageIntent.Link.Stress) }
    VitalLink("ECG recordings") { send(MonitorPageIntent.Link.Ecg) }
    GooseText("Related", GooseType.SectionTitle)
    VitalLink("Blood markers") { send(MonitorPageIntent.Link.Blood) }
    VitalLink("Levels against measurements") { send(MonitorPageIntent.Link.Levels) }
    if (read.sample) GooseText("Live capture and export are unavailable in Sample.", GooseType.Detail)
    else {
        VitalLink("Backup") { send(MonitorPageIntent.Link.Backup) }
        VitalLink("Strap") { send(MonitorPageIntent.Link.Strap) }
    }
}
