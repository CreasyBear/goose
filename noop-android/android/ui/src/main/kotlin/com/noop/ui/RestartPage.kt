package com.noop.ui

import androidx.compose.runtime.Composable

data class RestartPageIntent(val generation: Long)

@Composable
fun RestartPage(read: RecoveryRead, send: (RestartPageIntent) -> Unit) {
    val restart = read.content as? RecoveryRead.Restart ?: return
    RecoveryCard(restart.title, restart.detail) {
        FoodActionPill(restart.label, primary = true, enabled = read.enabled) {
            send(RestartPageIntent(read.generation))
        }
    }
}
