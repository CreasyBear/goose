package com.noop.ui.device

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.withoutDoses
import com.noop.data.BackupSync
import com.noop.data.BackupSyncPrefs
import com.noop.data.DataBackup
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStepperRow
import com.noop.ui.designsystem.GooseCoreSwitchRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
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
    var treeUri by remember { mutableStateOf(BackupSyncPrefs.treeUri(context)) }
    var autoEnabled by remember { mutableStateOf(BackupSyncPrefs.autoEnabled(context)) }
    var keepCount by remember { mutableIntStateOf(BackupSyncPrefs.keepCount(context)) }
    var backupMinute by remember { mutableIntStateOf(BackupSyncPrefs.backupMinute(context)) }
    var lastMs by remember { mutableStateOf(BackupSyncPrefs.lastBackupMs(context)) }
    var lastWithoutDoses by remember { mutableStateOf(BackupSyncPrefs.lastWithoutDoses(context)) }
    var busy by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var snapshots by remember { mutableStateOf<List<BackupSync.SnapshotDoc>>(emptyList()) }
    var showSnapshotPicker by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<Pair<String, Uri>?>(null) }
    var restoreFailure by remember { mutableStateOf<String?>(null) }

    fun hasGrant(uri: Uri?): Boolean = uri != null && runCatching {
        context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    }.getOrDefault(false)
    var folderGranted by remember(treeUri) { mutableStateOf(hasGrant(treeUri)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, treeUri) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            folderGranted = hasGrant(treeUri)
            lastMs = BackupSyncPrefs.lastBackupMs(context)
            lastWithoutDoses = BackupSyncPrefs.lastWithoutDoses(context)
        }
    }

    fun runFolderRestore(selected: ChosenRestore) {
        busy = true
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                when (val result = selected.restore(context, false)) {
                    is DataBackup.ImportResult.NeedsRestart -> {
                        Toast.makeText(context, "Backup restored — restarting Goose…", Toast.LENGTH_LONG).show()
                        withContext(NonCancellable) {
                            delay(600)
                            restartGooseApp(context.applicationContext)
                        }
                    }
                    // Once the data was replaced the app-wide restart surface (CoreStoreRestartSurface) says what
                    // happened; a second dialog would stack over it with other words.
                    is DataBackup.ImportResult.Failed ->
                        if (!com.noop.core.CoreStoreLatch.process.replaced) restoreFailure = gooseRestoreFailure(result.message).copy
                    is DataBackup.ImportResult.TooLarge -> restoreFailure = result.message
                }
            } finally {
                selected.discard()
                busy = false
            }
        }
    }

    val pickFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        if (!hasGrant(uri)) {
            Toast.makeText(context, "Folder access was not granted. Choose a writable folder.", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        folderGranted = true
        if (uri != treeUri) {
            // The last success and the omitted-dose warning belong to the old destination.
            lastMs = 0L
            lastWithoutDoses = null
            BackupSyncPrefs.setLastBackupMs(context, 0L)
            BackupSyncPrefs.setLastWithoutDoses(context, null)
        }
        BackupSyncPrefs.setTreeUri(context, uri)
        treeUri = uri
        runCatching { BackupSync.reschedule(context) }
    }
    val pickRestoreFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        pendingRestore = "selected backup file" to uri
    }

    val stale = autoEnabled && treeUri != null && lastMs > 0L && BackupSync.isBackupStale(lastMs, System.currentTimeMillis())
    val canEdit = folderGranted && !busy
    val keepIndex = GOOSE_FOLDER_KEEP_OPTIONS.indexOf(keepCount)
    fun setKeep(count: Int) {
        keepCount = count
        BackupSyncPrefs.setKeepCount(context, count)
    }

    val statusLabel = when {
        busy -> "Busy"
        treeUri != null && !folderGranted -> "Choose folder again"
        stale -> "Out of date"
        autoEnabled && treeUri != null -> "Daily on"
        treeUri != null -> "Ready"
        else -> "No folder"
    }
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.None,
        cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoreText(
                    "Scheduled folder backup",
                    role = GooseType.TabularSmall,
                    color = tokens.contentSecondary,
                    modifier = Modifier.weight(1f),
                )
                CoreText(statusLabel, role = GooseType.Caption, color = tokens.coreMeta)
            }
        GooseCoreNavRow(
            title = if (treeUri == null) "Choose backup folder" else "Change backup folder",
            subtitle = gooseFolderLabel(treeUri),
            valueText = if (treeUri == null) "Pick" else "Change",
            onClick = { if (!busy) pickFolderLauncher.launch(null) },
        )
        CoreText(
            "Backups in this folder are not encrypted.",
            size = 12,
            color = tokens.contentTertiary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
        GooseCoreSwitchRow(
            title = "Daily auto-backup",
            subtitle = if (treeUri != null && !folderGranted) "Folder access lost. Choose the folder again." else "Keeps the newest $keepCount dated backups",
            checked = autoEnabled,
            enabled = canEdit || (autoEnabled && !busy),
            onCheckedChange = { want ->
                autoEnabled = want
                BackupSyncPrefs.setAutoEnabled(context, want)
                runCatching { BackupSync.reschedule(context) }
            },
        )
        GooseCoreStepperRow(
            title = "Backups to keep",
            subtitle = null,
            valueText = "$keepCount",
            onDecrement = { GOOSE_FOLDER_KEEP_OPTIONS.getOrNull(keepIndex - 1)?.let(::setKeep) },
            onIncrement = { GOOSE_FOLDER_KEEP_OPTIONS.getOrNull(keepIndex + 1)?.let(::setKeep) },
            canDecrement = canEdit && keepIndex > 0,
            canIncrement = canEdit && keepIndex in 0 until GOOSE_FOLDER_KEEP_OPTIONS.lastIndex,
        )
        GooseCoreNavRow(
            title = "Daily backup time",
            subtitle = if (lastMs > 0L) "Last backup ${DateUtils.getRelativeTimeSpanString(lastMs)}" else "No backup written yet",
            valueText = GooseSleepPlannerLogic.formatClockMinutes(backupMinute),
            enabled = canEdit,
            onClick = if (canEdit) ({ showTimePicker = true }) else null,
        )
        lastWithoutDoses?.takeIf { lastMs > 0L }?.let { why ->
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                GooseState(
                    StateSpec(
                        StateSpec.Kind.StatusBanner,
                        GooseFormatter.withoutDoses(why, last = true),
                        status = StateSpec.Status.Warning,
                    ),
                ) {}
            }
        }
        if (stale) {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                GooseState(
                    StateSpec(
                        StateSpec.Kind.StatusBanner,
                        "The daily backup has not succeeded in over 3 days. Pick the folder again or back up now.",
                        status = StateSpec.Status.Warning,
                    ),
                ) {}
            }
        }
        Column(
            Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseCoreActionPill(
                label = if (busy) "Working…" else "Back up now",
                solid = true,
                enabled = canEdit,
                modifier = Modifier.fillMaxWidth(),
            ) {
                busy = true
                scope.launch {
                    try {
                        val ok = withContext(Dispatchers.IO) { BackupSync.backupNow(context) }
                        lastMs = BackupSyncPrefs.lastBackupMs(context)
                        lastWithoutDoses = BackupSyncPrefs.lastWithoutDoses(context)
                        Toast.makeText(context, if (ok) "Snapshot written to folder." else "Folder backup failed. Re-pick folder.", Toast.LENGTH_LONG).show()
                    } finally {
                        busy = false
                    }
                }
            }
            GooseCoreActionPill(
                label = "Restore snapshot",
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val tree = treeUri
                if (tree == null || !folderGranted) {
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
            }
        }
    }}

    if (showTimePicker) {
        GooseTimePickerDialog(
            title = "Daily backup time",
            initialMinutes = backupMinute,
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
        GooseCustomModal(onDismissRequest = { showSnapshotPicker = false }) {
            CoreText("Restore folder snapshot", size = 18, color = tokens.contentPrimary)
            CoreText("Newest first. Restoring replaces all current local data.", size = 12, color = tokens.contentSecondary)
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                snapshots.forEach { snap ->
                    val whenLabel = if (snap.timeMs > 0L) DateUtils.getRelativeTimeSpanString(snap.timeMs).toString() else snap.name
                    GooseCoreNavRow(
                        title = whenLabel,
                        subtitle = snap.name,
                        onClick = {
                            showSnapshotPicker = false
                            pendingRestore = (if (snap.timeMs > 0L) "backup from $whenLabel" else snap.name) to snap.uri
                        },
                    )
                }
            }
            GooseCoreActionPill("Cancel", modifier = Modifier.fillMaxWidth()) { showSnapshotPicker = false }
        }
    }
    pendingRestore?.let { (label, uri) ->
        RestoreQuestion(
            uri = uri,
            title = "Replace current data?",
            message = "Replace all current local data with $label? Goose will restart after restoring. ${LossQuestion.CANNOT_UNDO}",
            confirmLabel = "Replace",
            onConfirm = { selected ->
                if (pendingRestore?.second != uri || busy) selected.discard()
                else {
                    pendingRestore = null
                    runFolderRestore(selected)
                }
            },
            onDismiss = { pendingRestore = null },
        )
    }
    restoreFailure?.let { msg ->
        GooseConfirmModal(
            title = "Restore failed",
            message = msg,
            confirmLabel = "OK",
            dismissLabel = "",
            onConfirm = { restoreFailure = null },
            onDismiss = { restoreFailure = null },
        )
    }
}
