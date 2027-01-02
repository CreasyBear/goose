package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class BreathRead(
    val pattern: String, val elapsed: String, val running: Boolean,
    val phase: String, val expansion: Float, val minutes: Int, val vibration: Boolean,
)
enum class BreathePageIntent { Pattern, Length, Vibration, Start, Stop }

@Composable
fun BreathePage(read: StressRead, send: (BreathePageIntent) -> Unit) {
    val pacer = read.pacer ?: return
    val tokens = GooseTheme.tokens
    GooseText(read.source, GooseType.Body, color = tokens.textSecondary)
    Box(Modifier.fillMaxWidth().height(218.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(210.dp)) {
            drawCircle(tokens.line, style = Stroke(1.dp.toPx()))
            drawCircle(tokens.textPrimary, radius = size.minDimension * (0.3f + pacer.expansion * 0.18f), style = Stroke(3.dp.toPx()))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            GooseText(pacer.phase, GooseType.RowTitle)
            GooseText(pacer.elapsed, GooseType.Detail, digits = true)
        }
    }
    val toggle = if (pacer.running) BreathePageIntent.Stop else BreathePageIntent.Start
    Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).background(tokens.textPrimary, CircleShape)
        .testTag("stress.breathe.toggle").clickable(role = Role.Button) { send(toggle) }, contentAlignment = Alignment.Center) {
        GooseText(if (pacer.running) "Stop breathing" else "Start breathing", GooseType.Button, color = tokens.textOnMain)
    }
    if (!pacer.running) {
        VitalRow(VitalLine("Pattern", pacer.pattern, "")) { send(BreathePageIntent.Pattern) }
        VitalRow(VitalLine("Length", "${pacer.minutes} min", "")) { send(BreathePageIntent.Length) }
    }
    VitalRow(VitalLine("Vibration", if (pacer.vibration) "On" else "Off", "At each change of breath")) { send(BreathePageIntent.Vibration) }
    VitalRow(VitalLine("Heart rate", read.bpm?.let { "$it bpm" } ?: "—", read.note))
    VitalRow(VitalLine("HRV", read.hrv ?: "—", ""))
}
