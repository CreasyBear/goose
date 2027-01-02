package com.noop.ui

import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

enum class LiveHRPageIntent { Stress, Breathe, Strap }

@Composable
fun LiveHRPage(read: StressRead, send: (LiveHRPageIntent) -> Unit) {
    GooseText(read.source, GooseType.Body, color = GooseTheme.tokens.textSecondary)
    VitalFigure(read.bpm?.toString(), "bpm", "live.hr")
    if (read.timeZone != null && read.heart.any { it.isNotEmpty() }) {
        VitalTrace(read.heart, VitalTimeAxis(read.heart.flatten(), read.timeZone))
    }
    VitalRow(VitalLine("HRV", read.hrv ?: "—", read.note))
    GooseText("Related", GooseType.SectionTitle)
    VitalLink("Stress") { send(LiveHRPageIntent.Stress) }
    VitalLink("Breathing") { send(LiveHRPageIntent.Breathe) }
    if (!read.sample) VitalLink("Strap") { send(LiveHRPageIntent.Strap) }
}
