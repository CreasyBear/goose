package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/** Native holds never cross this boundary. Crash details must already be masked by the host. */
data class RecoveryRead(
    val generation: Long,
    val content: Content,
    val enabled: Boolean,
) {
    sealed interface Content
    data class Locked(val title: String, val detail: String, val restart: String, val retry: Boolean,
                      val failedAt: String? = null) : Content
    data class Restart(val title: String, val detail: String, val label: String) : Content
    data class SafeMode(val backup: Boolean, val logs: Boolean, val diagnostics: Boolean) : Content
    data class Update(val status: Status, val detail: String, val diagnostics: Boolean = false) : Content
    enum class Status { Working, Paused, Failed, Ready }
    data class Crash(val title: String, val detail: String, val masked: String, val copy: String,
                     val canCopy: Boolean, val continueLabel: String) : Content
}

@Composable
internal fun RecoveryCard(title: String, detail: String, actions: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(GooseTheme.tokens.raised, RoundedCornerShape(20.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GooseText(title, GooseType.RowTitle, Modifier.semantics { heading() })
        GooseText(detail, GooseType.Body, color = GooseTheme.tokens.textSecondary)
        actions()
    }
}

sealed interface LockedPageIntent {
    data class Retry(val generation: Long) : LockedPageIntent
    data class Restart(val generation: Long) : LockedPageIntent
}

@Composable
fun LockedPage(read: RecoveryRead, send: (LockedPageIntent) -> Unit) {
    val lock = read.content as? RecoveryRead.Locked ?: return
    RecoveryCard(lock.title, lock.detail) {
        lock.failedAt?.let {
            GooseText("Not opened at $it. Your data is still locked.", GooseType.Body,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = GooseTheme.tokens.signalDestructive)
        }
        if (lock.retry) {
            FoodActionPill("Try again", primary = true, enabled = read.enabled) {
                send(LockedPageIntent.Retry(read.generation))
            }
        }
        FoodActionPill(lock.restart, primary = !lock.retry, enabled = read.enabled) {
            send(LockedPageIntent.Restart(read.generation))
        }
    }
}
