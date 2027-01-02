package com.noop.ui

import androidx.compose.runtime.Composable

data class UpdatePageIntent(val generation: Long, val action: Action) {
    enum class Action { Retry, Diagnostics, Continue }
}

@Composable
fun UpdatePage(read: RecoveryRead, send: (UpdatePageIntent) -> Unit) {
    val update = read.content as? RecoveryRead.Update ?: return
    val title = when (update.status) {
        RecoveryRead.Status.Working -> "Updating your data"
        RecoveryRead.Status.Paused -> "Update paused"
        RecoveryRead.Status.Failed -> "Couldn’t update your data"
        RecoveryRead.Status.Ready -> "Your data is ready"
    }
    RecoveryCard(title, update.detail) {
        when (update.status) {
            RecoveryRead.Status.Working -> Unit
            RecoveryRead.Status.Paused, RecoveryRead.Status.Failed ->
                FoodActionPill("Try again", primary = true, enabled = read.enabled) {
                    send(UpdatePageIntent(read.generation, UpdatePageIntent.Action.Retry))
                }
            RecoveryRead.Status.Ready ->
                FoodActionPill("Go to Today", primary = true, enabled = read.enabled) {
                    send(UpdatePageIntent(read.generation, UpdatePageIntent.Action.Continue))
                }
        }
        if (update.diagnostics) {
            FoodActionPill("Diagnostics", primary = false, enabled = read.enabled) {
                send(UpdatePageIntent(read.generation, UpdatePageIntent.Action.Diagnostics))
            }
        }
    }
}
