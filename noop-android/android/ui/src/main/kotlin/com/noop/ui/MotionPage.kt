package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

sealed interface MotionPageIntent {
    data class Allow(val enabled: Boolean) : MotionPageIntent
    data object Start : MotionPageIntent
    data object Stop : MotionPageIntent
    data object Options : MotionPageIntent
}

@Composable
fun MotionPage(read: DiagnosticsRead, send: (MotionPageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        if (read.sample) {
            GooseText("Motion recording is unavailable in Sample.", GooseType.Body)
            return@Column
        }
        FoodSectionHeader("Record", null, "Controls") { send(MotionPageIntent.Options) }
        FoodToggleRow("Allow motion recording", "The strap sends much more, and its battery lasts less.", read.motionAllowed) {
            send(MotionPageIntent.Allow(it))
        }
        if (read.canStop) {
            FoodActionPill("Stop", primary = true, testTag = "motion.stop") { send(MotionPageIntent.Stop) }
        } else {
            FoodActionPill(read.motionRefusal ?: "Record", primary = true, enabled = read.motionRefusal == null,
                testTag = "motion.record") { send(MotionPageIntent.Start) }
        }
        read.note?.let { GooseText(it, GooseType.Body) }
        GooseText("Arrival rate · " + (read.rateHz?.let { "$it Hz" } ?: "Not measured"), GooseType.Detail)
    }
}
