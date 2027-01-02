package com.noop.ui.device

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.NoopApplication
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.restoreWithoutDoses
import com.noop.core.CoreBackup
import com.noop.core.runCatchingCancellable
import com.noop.data.BackupSync
import com.noop.data.DataBackup
import com.noop.ui.designsystem.GooseConfirmModal
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A private copy binds both questions and the final import to the exact bytes inspected.
 * Neither a mutable provider URI nor another operation's shared import.noopbak can replace it. */
internal class ChosenRestore private constructor(private val file: File, private var generation: Long?) {
    val uri: Uri = Uri.fromFile(file)
    fun current(context: Context) = generation == NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() &&
        transferAccess(context).canTransfer && file.isFile
    fun discard() { file.delete() }

    /** BackupSync takes writer admission and the folder lock. RESTORE increments the
     * generation once under that lock before calling the importer. Check again there
     * so a second restore queued behind the first cannot replace a newer session. */
    suspend fun restore(context: Context, large: Boolean): DataBackup.ImportResult = withContext(Dispatchers.IO) {
        val stale = DataBackup.ImportResult.Failed("Restore superseded. Choose the backup again.")
        if (!current(context)) return@withContext stale
        runCatchingCancellable {
            BackupSync.restoreFromSuspending(context, uri, large) { app, selected, allow ->
                val admitted = NoopApplication.writerAdmissionOrNull(app)?.currentGeneration()
                if (admitted != generation?.plus(1) || !transferAccess(app).canTransfer) stale
                else DataBackup.importFrom(app, selected, allow).also {
                    if (it is DataBackup.ImportResult.TooLarge) generation = admitted
                }
            }
        }.getOrElse { DataBackup.ImportResult.Failed("Restore failed") }
    }

    companion object {
        suspend fun prepare(context: Context, source: Uri): ChosenRestore {
            val generation = NoopApplication.writerAdmissionOrNull(context)?.currentGeneration()
            var scratch: File? = null
            try {
                return withContext(Dispatchers.IO) {
                    check(transferAccess(context).canTransfer)
                    val file = File.createTempFile("chosen-", ".noopbak", context.cacheDir)
                    scratch = file
                    checkNotNull(CoreBackup.openChosen(context, source)).use { input ->
                        file.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    ChosenRestore(file, generation).also { check(it.current(context)) }
                }
            } catch (failure: Throwable) {
                scratch?.delete()
                throw failure
            }
        }
    }
}

@Composable
internal fun RestoreQuestion(
    uri: Uri,
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: (ChosenRestore) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var chosen by remember(uri) { mutableStateOf<ChosenRestore?>(null) }
    var ready by remember(uri) { mutableStateOf(false) }
    var closed by remember(uri) { mutableStateOf(false) }
    var detail by remember(uri) { mutableStateOf<String?>(null) }

    fun dismiss() {
        if (closed) return
        closed = true
        chosen?.discard()
        chosen = null
        onDismiss()
    }

    DisposableEffect(uri) { onDispose { closed = true; chosen?.discard() } }
    LaunchedEffect(uri) {
        val selected = runCatchingCancellable { ChosenRestore.prepare(context, uri) }.getOrNull()
        if (closed) { selected?.discard(); return@LaunchedEffect }
        chosen = selected
        if (selected != null) {
            val disclosure = runCatchingCancellable {
                withContext(Dispatchers.IO) { CoreBackup.dosesLeftOutOf(context, selected.uri) }
            }
            if (closed) return@LaunchedEffect
            if (disclosure.isFailure || !selected.current(context)) {
                selected.discard()
                chosen = null
            } else {
                detail = disclosure.getOrNull()?.let(GooseFormatter::restoreWithoutDoses)
            }
        }
        ready = true
    }
    if (!ready) {
        GooseConfirmModal(
            title = "Preparing backup",
            message = "Copying and checking this file…",
            confirmLabel = "",
            onConfirm = {},
            onDismiss = ::dismiss,
        )
        return
    }
    val selected = chosen
    GooseConfirmModal(
        title = if (selected == null) "Backup not opened" else title,
        message = if (selected == null) "Could not prepare this file. Check access and free space, then choose it again."
            else listOfNotNull(message, detail).joinToString(" "),
        confirmLabel = if (selected == null) "OK" else confirmLabel,
        destructive = selected != null,
        onConfirm = {
            if (!closed) {
                if (selected == null || !selected.current(context)) dismiss()
                else {
                    closed = true
                    chosen = null // the caller owns this exact copy from here on
                    onConfirm(selected)
                }
            }
        },
        onDismiss = ::dismiss,
    )
}
