package com.noop.ui.sleep

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import com.noop.readmodel.SleepEditorRead

sealed interface SleepControlIntent {
    data class Time(val bedtime: Boolean) : SleepControlIntent
    data class Stretch(val index: Int) : SleepControlIntent
    data object Undo : SleepControlIntent
    data object Delete : SleepControlIntent
    data object Save : SleepControlIntent
}

/** Design B rows and the capture shell are supplied by the host. No store or clock in this module. */
@Composable
fun SleepEditPage(
    read: SleepEditorRead,
    working: Boolean,
    send: (SleepControlIntent) -> Unit,
    time: @Composable (bedtime: Boolean, enabled: Boolean, open: () -> Unit) -> Unit,
    undo: @Composable (enabled: Boolean, apply: () -> Unit) -> Unit,
    locked: @Composable () -> Unit,
    stretch: @Composable (index: Int, enabled: Boolean, open: () -> Unit) -> Unit,
) {
    for (bedtime in listOf(true, false)) {
        val enabled = !working && read.changedStretches == 0
        time(bedtime, enabled) { if (enabled) send(SleepControlIntent.Time(bedtime)) }
    }
    if (read.canUndo) undo(!working) { if (!working) send(SleepControlIntent.Undo) }
    if (read.hasNewTimes) locked()
    else read.stages.forEachIndexed { index, span ->
        key(span.start, span.end) {
            val enabled = !working && index !in read.gaps
            stretch(index, enabled) { if (enabled) send(SleepControlIntent.Stretch(index)) }
        }
    }
}
