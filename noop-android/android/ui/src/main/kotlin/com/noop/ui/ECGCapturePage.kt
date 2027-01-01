package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

enum class ECGCapturePageIntent { Start, Stop, Close }

@Composable
fun ECGCapturePage(read: ECGRead, send: (ECGCapturePageIntent) -> Unit) {
    Column(Modifier.testTag("ecg.capture"), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        val refusal = if (read.sample) "Recording is unavailable in Sample." else read.refusal
        if (read.canStop && !read.sample) {
            ECGAction("Stop", "ecg.stop") { send(ECGCapturePageIntent.Stop) }
        } else {
            refusal?.let { GooseText(it, GooseType.Detail) }
            ECGAction("Record", "ecg.start", refusal == null) { send(ECGCapturePageIntent.Start) }
        }
        ECGAction("Close", "ecg.close") { send(ECGCapturePageIntent.Close) }
    }
}
