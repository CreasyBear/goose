package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class ECGRead(
    val sample: Boolean,
    val count: Int? = null,
    val selected: Strip? = null,
    val refusal: String? = null,
    val canStop: Boolean = false,
    val unreadable: Boolean = false,
) {
    data class Strip(val id: String, val seconds: Int, val bpm: Int?)
}

enum class ECGArchivePageIntent { Record, Backup }

@Composable
internal fun ECGAction(label: String, tag: String, enabled: Boolean = true, action: () -> Unit) {
    val colors = GooseTheme.tokens
    GooseText(label, GooseType.RowTitle, Modifier.fillMaxWidth().testTag(tag)
        .background(colors.raised, CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = action)
        .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16),
        color = if (enabled) colors.textPrimary else colors.textSecondary)
}

/** The native host owns the lazy list of recordings, comparison instruments and store. */
@Composable
fun ECGArchivePage(read: ECGRead, send: (ECGArchivePageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageMargin).testTag("ecg.archive"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        when {
            read.sample -> GooseText("Recording and export are unavailable in Sample.", GooseType.RowTitle)
            read.unreadable -> GooseText("Could not read recordings. Trying again.", GooseType.RowTitle)
            read.count == null -> GooseText("Reading ECG archive…", GooseType.RowTitle)
            read.count == 0 -> GooseText("No recordings yet", GooseType.RowTitle)
            else -> GooseText(if (read.count == 1) "1 recording" else "${read.count} recordings", GooseType.RowTitle)
        }
        if (!read.sample) {
            GooseText("Rest a finger on the clasp of a connected MG strap. The trace is saved on this phone.",
                GooseType.Detail, color = GooseTheme.tokens.textSecondary)
        }
        ECGAction("Record ECG", "ecg.record", !read.sample && read.refusal == null) { send(ECGArchivePageIntent.Record) }
        if (!read.sample && read.refusal == null && read.count == 0 && !read.unreadable) {
            ECGAction("Local backup", "ecg.backup") { send(ECGArchivePageIntent.Backup) }
        }
        GooseText("One lead · Goose shows the trace. It does not look for a heart condition.",
            GooseType.Detail, color = GooseTheme.tokens.textSecondary)
    }
}
