package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

enum class ECGDetailPageIntent { Controls, RequestDeletion }

@Composable
fun ECGDetailPage(read: ECGRead, send: (ECGDetailPageIntent) -> Unit) {
    Column(Modifier.padding(GooseSpacing.PageMargin).testTag("ecg.detail"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        if (read.sample) {
            GooseText("Export is unavailable in Sample.", GooseType.RowTitle)
        } else if (read.selected != null) {
            val strip = read.selected
            val rate = strip.bpm?.let { "$it bpm" } ?: "Heart rate unavailable"
            GooseText("One lead · ${strip.seconds} s · $rate", GooseType.RowTitle)
            ECGAction("Controls and export", "ecg.controls") { send(ECGDetailPageIntent.Controls) }
            ECGAction("Delete recording", "ecg.delete") { send(ECGDetailPageIntent.RequestDeletion) }
        }
    }
}
