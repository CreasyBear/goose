package com.noop.ui

import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class CrashRecoveryPageIntent(val generation: Long, val action: Action) {
    enum class Action { Copy, Continue }
}

@Composable
fun CrashRecoveryPage(read: RecoveryRead, send: (CrashRecoveryPageIntent) -> Unit) {
    val crash = read.content as? RecoveryRead.Crash ?: return
    RecoveryCard(crash.title, crash.detail) {
        FoodActionPill(crash.continueLabel, primary = true, enabled = read.enabled) {
            send(CrashRecoveryPageIntent(read.generation, CrashRecoveryPageIntent.Action.Continue))
        }
        FoodActionPill(crash.copy, primary = false, enabled = read.enabled && crash.canCopy) {
            send(CrashRecoveryPageIntent(read.generation, CrashRecoveryPageIntent.Action.Copy))
        }
        // Only the native sharing projection may go to the clipboard.
        GooseText(crash.masked, GooseType.Raw)
    }
}
