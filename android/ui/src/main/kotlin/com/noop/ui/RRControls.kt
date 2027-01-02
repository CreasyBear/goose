package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme

public enum class RRControlsIntent { PlayPause, Output, Compare, Transport }

public data class RRTransportRead(
    val playing: Boolean,
    val unavailable: String?,
    val output: String,
    val comparison: String?,
    val comparing: Boolean,
)

@Composable
public fun RRControls(read: RRTransportRead, send: (RRControlsIntent) -> Unit) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        TimelineAction(read.unavailable ?: if (read.playing) "Stop R-R Rhythm" else "Play R-R Rhythm",
            "rr_play", Modifier.fillMaxWidth().semantics { stateDescription = read.unavailable ?: if (read.playing) "Playing" else "Stopped" }.heightIn(min = 52.dp).background(tokens.sheet, CircleShape),
            enabled = read.unavailable == null) { send(RRControlsIntent.PlayPause) }
        Row(Modifier.fillMaxWidth()) {
            TimelineAction(read.output, "rr_output_mode", Modifier.weight(1f)) { send(RRControlsIntent.Output) }
            TimelineAction(read.comparison?.let { (if (read.comparing) "Comparing " else "Compare ") + it }
                ?: if (read.unavailable == null) "No prior night" else "Compare", "rr_compare_toggle", Modifier.weight(1f).semantics { stateDescription = if (read.comparing) "On" else "Off" }, enabled = read.comparison != null) {
                send(RRControlsIntent.Compare)
            }
            TimelineAction("More", "rr_transport_expand") { send(RRControlsIntent.Transport) }
        }
    }
}
