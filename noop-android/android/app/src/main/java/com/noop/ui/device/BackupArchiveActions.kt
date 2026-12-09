package com.noop.ui.device

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.core.CoreBackup
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseType
import com.noop.ui.LOCAL_BACKUP_FILE_SUFFIX
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Export and restore of the full local backup, with the dialogs that report how each went. */
internal class GooseBackupActions(
    val export: () -> Unit,
    val import: () -> Unit,
)

private sealed interface GooseBackupNotice {
    data class Working(val importing: Boolean = false) : GooseBackupNotice
    data object Exported : GooseBackupNotice
    data class Imported(val preservedUnexportedLinkCount: Int = 0) : GooseBackupNotice
    data object TooLarge : GooseBackupNotice
    data class Failed(val why: String, val retryExport: Boolean) : GooseBackupNotice
}

@Composable
internal fun rememberGooseBackupActions(): GooseBackupActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<GooseBackupNotice?>(null) }

    fun finish(result: CoreBackup.Result) {
        notice = when (result) {
            CoreBackup.Result.Done -> GooseBackupNotice.Exported
            CoreBackup.Result.Imported -> GooseBackupNotice.Imported()
            is CoreBackup.Result.ImportedWithLinkSidecarPreserved ->
                GooseBackupNotice.Imported(
                    preservedUnexportedLinkCount = result.linkSidecarRestoreOutcome.unexportedRowCount,
                )
            is CoreBackup.Result.TooLarge -> GooseBackupNotice.TooLarge
            is CoreBackup.Result.Failed -> GooseBackupNotice.Failed(result.why, result.retryExport)
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        notice = GooseBackupNotice.Working(importing = false)
        scope.launch {
            finish(
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { CoreBackup.export(context, it) }
                        ?: CoreBackup.Result.Failed("openOutput")
                },
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        notice = GooseBackupNotice.Working(importing = true)
        scope.launch {
            finish(
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { CoreBackup.import(context, it) }
                        ?: CoreBackup.Result.Failed("openInput")
                },
            )
        }
    }

    fun launchExport() = exportLauncher.launch("Goose-${LocalDate.now()}$LOCAL_BACKUP_FILE_SUFFIX")
    notice?.let { current ->
        when (current) {
            is GooseBackupNotice.Working -> GooseConfirmDialog(
                onDismissRequest = {},
                confirmButton = {},
                text = { Text(if (current.importing) "Verifying and restoring the backup…" else "Writing and verifying the backup…", style = GooseType.Body) },
            )
            GooseBackupNotice.Exported -> GooseConfirmDialog(
                onDismissRequest = { notice = null },
                text = { Text("Local backup exported.", style = GooseType.Body) },
                confirmButton = { GooseTextDoor(text = "OK", onClick = { notice = null }) },
            )
            is GooseBackupNotice.Imported -> GooseConfirmDialog(
                onDismissRequest = {},
                title = { Text("Backup restored") },
                text = {
                    Text(
                        if (current.preservedUnexportedLinkCount > 0) {
                            "Restart Goose to open the restored store. Your local link ledger " +
                                "(${current.preservedUnexportedLinkCount} unexported record(s)) was preserved and not overwritten."
                        } else {
                            "Restart Goose to open the restored store."
                        },
                        style = GooseType.Body,
                    )
                },
                confirmButton = { GooseTextDoor(text = "Restart", onClick = { restartGooseApp(context) }) },
            )
            GooseBackupNotice.TooLarge -> GooseConfirmDialog(
                onDismissRequest = { notice = null },
                text = { Text("This backup archive exceeds the standard size check. Import anyway?", style = GooseType.Body) },
                confirmButton = {
                    GooseTextDoor(text = "Import anyway", onClick = {
                        notice = GooseBackupNotice.Working(importing = true)
                        scope.launch { finish(withContext(Dispatchers.IO) { CoreBackup.importStagedAnyway(context) }) }
                    })
                },
                dismissButton = { GooseTextDoor(text = "Cancel", onClick = { notice = null }) },
            )
            is GooseBackupNotice.Failed -> GooseConfirmDialog(
                onDismissRequest = { notice = null },
                text = { Text(if (current.retryExport || ' ' in current.why) current.why else "Backup operation failed (${current.why}).", style = GooseType.Body) },
                confirmButton = {
                    GooseTextDoor(text = if (current.retryExport) "Retry" else "OK", onClick = {
                        notice = null
                        if (current.retryExport) launchExport()
                    })
                },
            )
        }
    }
    return remember(exportLauncher, importLauncher) {
        GooseBackupActions(export = { launchExport() }, import = { importLauncher.launch(arrayOf("*/*")) })
    }
}
