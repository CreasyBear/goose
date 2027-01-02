package com.noop.ui.device

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.isOffInSample

/** The row that opens Backup & Restore, on every page that has one. In the sample it says that this is off, and has no tap. */
@Composable
internal fun BackupDoorRow(title: String, subtitle: String, onOpen: () -> Unit) {
    if (GooseRoute.LocalBackupExport.isOffInSample()) {
        GooseListRow(title, GooseRowKind.NotYet(NOT_IN_SAMPLE), Modifier.padding(horizontal = GooseSpacing.PageEdge))
    } else {
        GooseCoreNavRow(title = title, subtitle = subtitle, chevron = true, onClick = onOpen)
    }
}
