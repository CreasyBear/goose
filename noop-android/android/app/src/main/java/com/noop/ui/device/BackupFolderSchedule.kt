package com.noop.ui.device

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.data.DataBackup
import com.noop.ui.BackupSync
import com.noop.ui.BackupSyncPrefs
import com.noop.ui.ClockPrefs
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.sleep.GooseSleepPlannerLogic
import com.noop.ui.sleep.GooseTimePickerDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A folder the app writes a dated full backup into every day: pick the folder, turn the daily backup on, choose how
 * many to keep and when it runs, back up now, or restore one of the snapshots in the folder. The files are not encrypted.
 */
@Composable
internal fun ScheduledFolderBackup() {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val use24Hour = remember(context) { ClockPrefs.uses24Hour(context) }
    var treeUri by remember { mutableStateOf(BackupSyncPrefs.treeUri(context)) }
    var autoEnabled by remember { mutableStateOf(BackupSyncPrefs.autoEnabled(context)) }
    var keepCount by remember { mutableIntStateOf(BackupSyncPrefs.keepCount(context)) }
    var backupMinute by remember { mutableIntStateOf(BackupSyncPrefs.backupMinute(context)) }
    var lastMs by remember { mutableStateOf(BackupSyncPrefs.lastBackupMs(context)) }
    var busy by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var snapshots by remember { mutableStateOf<List<BackupSync.SnapshotDoc>>(emptyList()) }
    var showSnapshotPicker by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<Pair<String, Uri>?>(null) }
    var restoreFailure by remember { mutableStateOf<String?>(null) }

    fun runFolderRestore(uri: Uri) {
        busy = true
        scope.launch {
            try {
                when (val result = withContext(Dispatchers.IO) { DataBackup.importFrom(context, uri) }) {
                    is DataBackup.ImportResult.NeedsRestart -> {
                        Toast.makeText(context, "Backup restored — restarting Goose…", Toast.LENGTH_LONG).show()
                        withContext(NonCancellable) {
                            delay(600)
                            restartGooseApp(context.applicationContext)
                        }
                    }
                    is DataBackup.ImportResult.Failed -> restoreFailure = result.message
                    is DataBackup.ImportResult.TooLarge -> restoreFailure = result.message
                }
            } finally {
                busy = false
            }
        }
    }

    val pickFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        BackupSyncPrefs.setTreeUri(context, uri)
        treeUri = uri
        runCatching { BackupSync.reschedule(context) }
    }
    val pickRestoreFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        pendingRestore = "selected backup file" to uri
    }

    val stale = autoEnabled && treeUri != null && lastMs > 0L && BackupSync.isBackupStale(lastMs, System.currentTimeMillis())
    val canEdit = treeUri != null && !busy
    val keepIndex = GOOSE_FOLDER_KEEP_OPTIONS.indexOf(keepCount)
    fun setKeep(count: Int) {
        keepCount = count
        BackupSyncPrefs.setKeepCount(context, count)
    }

    GooseSection(
        title = "Scheduled folder backup",
        trailingDoor = when {
            busy -> "Busy"
            stale -> "Out of date"
            autoEnabled && treeUri != null -> "Daily on"
            treeUri != null -> "Ready"
            else -> "No folder"
        },
        showBottomRule = false,
    ) {
        GooseRecordRow(
            title = if (treeUri == null) "Choose backup folder" else "Change backup folder",
            subtitle = gooseFolderLabel(treeUri),
            trailingText = if (treeUri == null) "Pick" else "Change",
            showChevron = false,
            onClick = { if (!busy) pickFolderLauncher.launch(null) },
        )
        Text("Backups in this folder are not encrypted.", style = GooseType.Caption.copy(color = tokens.contentTertiary))
        GooseHairlineDivider()
        GooseSwitchRow(
            title = "Daily auto-backup",
            subtitle = "Keeps the newest $keepCount dated backups",
            checked = autoEnabled,
            enabled = canEdit,
            onCheckedChange = { want ->
                autoEnabled = want
                BackupSyncPrefs.setAutoEnabled(context, want)
                runCatching { BackupSync.reschedule(context) }
            },
        )
        GooseHairlineDivider()
        GooseStepperRow(
            title = "Backups to keep",
            subtitle = null,
            valueText = "$keepCount",
            onDecrement = { GOOSE_FOLDER_KEEP_OPTIONS.getOrNull(keepIndex - 1)?.let(::setKeep) },
            onIncrement = { GOOSE_FOLDER_KEEP_OPTIONS.getOrNull(keepIndex + 1)?.let(::setKeep) },
            canDecrement = canEdit && keepIndex > 0,
            canIncrement = canEdit && keepIndex in 0 until GOOSE_FOLDER_KEEP_OPTIONS.lastIndex,
        )
        GooseKeyValueRow(
            key = "Daily backup time",
            value = GooseSleepPlannerLogic.formatClockMinutes(backupMinute, use24Hour),
            delta = if (lastMs > 0L) "Last backup ${DateUtils.getRelativeTimeSpanString(lastMs)}" else "No backup written yet",
            onClick = if (canEdit) ({ showTimePicker = true }) else null,
            expanded = false.takeIf { canEdit },
            showRule = false,
        )
        if (stale) {
            GooseStatusStrip(
                title = "The daily backup has not succeeded in over 3 days",
                detail = "Pick the folder again or back up now.",
                dotColor = tokens.signalWarning,
                detailMaxLines = 2,
            )
        }
        GoosePrimaryButton(
            text = if (busy) "Working…" else "Back up now",
            enabled = canEdit,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true
                scope.launch {
                    try {
                        val ok = withContext(Dispatchers.IO) { BackupSync.backupNow(context) }
                        lastMs = BackupSyncPrefs.lastBackupMs(context)
                        Toast.makeText(context, if (ok) "Snapshot written to folder." else "Folder backup failed. Re-pick folder.", Toast.LENGTH_LONG).show()
                    } finally {
                        busy = false
                    }
                }
            },
        )
        GooseGhostButton(
            text = "Restore snapshot",
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val tree = treeUri
                if (tree == null) {
                    pickRestoreFileLauncher.launch(GOOSE_RESTORE_MIME_TYPES)
                } else {
                    busy = true
                    scope.launch {
                        val found = try {
                            withContext(Dispatchers.IO) { runCatching { BackupSync.listSnapshotDocs(context, tree) }.getOrDefault(emptyList()) }
                        } finally {
                            busy = false
                        }
                        if (found.isEmpty()) {
                            pickRestoreFileLauncher.launch(GOOSE_RESTORE_MIME_TYPES)
                        } else {
                            snapshots = found
                            showSnapshotPicker = true
                        }
                    }
                }
            },
        )
    }

    if (showTimePicker) {
        GooseTimePickerDialog(
            title = "Daily backup time",
            initialMinutes = backupMinute,
            is24Hour = use24Hour,
            onConfirm = { picked ->
                showTimePicker = false
                backupMinute = picked
                BackupSyncPrefs.setBackupMinute(context, picked)
                runCatching { BackupSync.applyTimeChange(context) }
            },
            onDismiss = { showTimePicker = false },
        )
    }
    if (showSnapshotPicker) {
        GooseConfirmDialog(
            onDismissRequest = { showSnapshotPicker = false },
            title = { Text("Restore folder snapshot") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Newest first. Restoring replaces all current local data.", style = GooseType.Caption)
                    snapshots.forEach { snap ->
                        val whenLabel = if (snap.timeMs > 0L) DateUtils.getRelativeTimeSpanString(snap.timeMs).toString() else snap.name
                        GooseRecordRow(
                            title = whenLabel, subtitle = snap.name, showChevron = false,
                            onClick = {
                                showSnapshotPicker = false
                                pendingRestore = (if (snap.timeMs > 0L) "backup from $whenLabel" else snap.name) to snap.uri
                            },
                        )
                    }
                }
            },
            confirmButton = { GooseTextDoor(text = "Cancel", onClick = { showSnapshotPicker = false }) },
        )
    }
    pendingRestore?.let { (label, uri) ->
        GooseConfirmDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Replace current data?") },
            text = { Text("Replace all current local data with $label? Goose will restart after restoring.", style = GooseType.Body) },
            confirmButton = {
                GooseTextDoor(text = "Replace", onClick = {
                    pendingRestore = null
                    runFolderRestore(uri)
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { pendingRestore = null }) },
        )
    }
    restoreFailure?.let { msg ->
        GooseConfirmDialog(
            onDismissRequest = { restoreFailure = null },
            title = { Text("Restore failed") },
            text = { Text(msg, style = GooseType.Body) },
            confirmButton = { GooseTextDoor(text = "OK", onClick = { restoreFailure = null }) },
        )
    }
}
