package com.noop.ui

import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class SafeModePageIntent(val generation: Long, val action: Action) {
    enum class Action { Exit, Backup, Log, Diagnostics }
}

@Composable
fun SafeModePage(read: RecoveryRead, send: (SafeModePageIntent) -> Unit) {
    val mode = read.content as? RecoveryRead.SafeMode ?: return
    fun press(action: SafeModePageIntent.Action) = send(SafeModePageIntent(read.generation, action))
    RecoveryCard("Safe mode", "Goose stopped without warning. Optional background work is paused.") {
        FoodActionPill("Leave safe mode", primary = true, enabled = read.enabled) { press(SafeModePageIntent.Action.Exit) }
        if (mode.backup) {
            FoodActionPill("Back up", primary = false, enabled = read.enabled) { press(SafeModePageIntent.Action.Backup) }
        } else {
            GooseText("Back up · Not in sample data", GooseType.Detail)
        }
        if (mode.logs) {
            FoodActionPill("Crash log", primary = false, enabled = read.enabled) { press(SafeModePageIntent.Action.Log) }
        }
        if (mode.diagnostics) {
            FoodActionPill("Diagnostics", primary = false, enabled = read.enabled) { press(SafeModePageIntent.Action.Diagnostics) }
        }
    }
}
