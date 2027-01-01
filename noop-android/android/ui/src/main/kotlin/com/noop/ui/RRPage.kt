package com.noop.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

public data class RRWindowLabel(val window: String, val canStepForward: Boolean)
public enum class RRPageIntent { Earlier, Later }

@Composable
public fun RRPage(read: RRWindowLabel, send: (RRPageIntent) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        TimelineAction("−1h", "rr_hour_prev_v2", Modifier.semantics { contentDescription = "Previous hour" }.widthIn(min = 48.dp)) { send(RRPageIntent.Earlier) }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            GooseText(read.window, GooseType.Detail, color = GooseTheme.tokens.textSecondary)
        }
        TimelineAction("+1h", "rr_hour_next_v2", Modifier.semantics { contentDescription = "Next hour" }.widthIn(min = 48.dp),
            enabled = read.canStepForward) { send(RRPageIntent.Later) }
    }
}
