package com.noop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/** Speak the operator explicitly even when TalkBack skips punctuation. */
fun spokenMarkerLimit(result: String): String? {
    val label = result.trim()
    val words = when {
        label.startsWith("<=") || label.startsWith("≤") -> "Less than or equal to"
        label.startsWith(">=") || label.startsWith("≥") -> "Greater than or equal to"
        label.startsWith("<") -> "Less than"
        label.startsWith(">") -> "Greater than"
        else -> return null
    }
    return "$words ${label.drop(1).removePrefix("=").trimStart()}"
}

data class MarkerRead(val histories: Map<String, List<Draw>>, val selected: String?, val inspectable: Set<String> = emptySet()) {
    data class Draw(val name: String, val day: String, val value: String, val unit: String, val delta: String?) {
        val result: String get() = listOf(value, unit).filter { it.isNotBlank() }.joinToString(" ")
    }
}

sealed interface MarkerLibraryIntent {
    data class Select(val key: String) : MarkerLibraryIntent
    data class Inspect(val key: String) : MarkerLibraryIntent
}

@Composable
fun MarkerLibrary(read: MarkerRead, send: (MarkerLibraryIntent) -> Unit) {
    val colors = GooseTheme.tokens
    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageMargin)) {
        if (read.histories.isEmpty()) {
            GooseText("No results yet", GooseType.RowTitle, Modifier.testTag("markers.empty"))
            GooseText("Import a lab file to see each marker over time, with the unit and date from your report.",
                GooseType.Detail, color = colors.textSecondary)
        }
        for ((key, draws) in read.histories) {
            val latest = draws.firstOrNull() ?: continue
            val selected = read.selected == key
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("marker.$key")
                .clickable(role = Role.Button) { send(MarkerLibraryIntent.Select(key)) },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseText(latest.name, GooseType.RowTitle, Modifier.weight(1f))
                GooseText(latest.result, GooseType.RowTitle, digits = true, spoken = spokenMarkerLimit(latest.result))
                GooseText(if (selected) "⌄" else "›", GooseType.RowTitle, color = colors.textSecondary)
            }
            if (selected) {
                for (draw in draws) {
                    Row(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4)) {
                        GooseText(draw.day, GooseType.Detail, Modifier.weight(1f), color = colors.textSecondary, digits = true)
                        GooseText(draw.result, GooseType.Detail, color = colors.textSecondary, digits = true,
                            spoken = spokenMarkerLimit(draw.result))
                    }
                    draw.delta?.let {
                        GooseText(it, GooseType.Detail, Modifier.testTag("marker.delta.$key.${draw.day}"), digits = true)
                    }
                }
                if (key in read.inspectable) GooseText("Reference range and strap averages", GooseType.Detail,
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { send(MarkerLibraryIntent.Inspect(key)) }
                        .padding(vertical = GooseSpacing.S16))
            }
        }
    }
}
