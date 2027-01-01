package com.noop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

public enum class TimelinePageIntent { Hour, Timeline, ShortTrend, LongTrend, LatestCaffeine, Behaviours }
public data class TimelineRead(val latest: String, val showBehaviours: Boolean)

@Composable
internal fun TimelineAction(
    label: String, tag: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag(tag)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(6.dp),
        contentAlignment = Alignment.Center,
    ) {
        GooseText(label, GooseType.Body, color = if (enabled) tokens.textPrimary else tokens.textTertiary)
    }
}

@Composable
public fun TimelinePage(read: TimelineRead, send: (TimelinePageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth()) {
            listOf(
                "1h" to TimelinePageIntent.Hour, "36h" to TimelinePageIntent.Timeline,
                "21d" to TimelinePageIntent.ShortTrend, "90d" to TimelinePageIntent.LongTrend,
            ).forEach { (label, intent) ->
                val active = intent == TimelinePageIntent.Timeline
                TimelineAction(label, "timeline.scale.$label", Modifier.weight(1f).semantics { selected = active },
                    enabled = !active) { send(intent) }
            }
        }
        TimelineAction("Latest caffeine   " + read.latest + "   ›", "timeline.latestCaffeine", Modifier.fillMaxWidth()) {
            send(TimelinePageIntent.LatestCaffeine)
        }
        DayClockPage(read) { send(TimelinePageIntent.Behaviours) }
    }
}
