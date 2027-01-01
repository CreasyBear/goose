package com.noop.ui

import androidx.compose.runtime.Composable

public enum class DayClockPageIntent { Behaviours }

@Composable
public fun DayClockPage(read: TimelineRead, send: (DayClockPageIntent) -> Unit) {
    if (read.showBehaviours) TimelineAction("Behaviours   ›", "timeline.behaviours") { send(DayClockPageIntent.Behaviours) }
}
