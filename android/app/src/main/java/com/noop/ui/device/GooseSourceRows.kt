package com.noop.ui.device

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.viewModelScope
import com.noop.ui.LaunchViewModel
import com.noop.ui.syncHealthConnectDay0Impl
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.restoreWithoutDoses
import com.noop.core.CoreBackup
import com.noop.core.runCatchingCancellable
import com.noop.data.DataBackup
import com.noop.data.ImportSummary
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.ImportProgress
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.designsystem.GooseSourceRowMin
import com.noop.data.BackupSync
import com.noop.ui.HealthConnectSyncCoordinator
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The four places Goose can get data from, in the order every surface lists them. */
internal enum class GooseSourceId { HealthConnect, WhoopStrap, ImportArchive, SampleData }

/**
 * One source as its row shows it: the [title], one line of [scope] (what it reads, or a live status the caller
 * supplies) and what a tap does. The caller owns the tap entirely. Nothing here asks for a permission, starts a
 * scan or reads a file, so no system dialog can appear before the row is tapped.
 */
internal data class GooseSource(
    val id: GooseSourceId,
    val title: String,
    val scope: String,
    val onOpen: () -> Unit,
    /** Off when the sample has nothing to open there. The scope line says so. */
    val enabled: Boolean = true,
)

internal const val GOOSE_SOURCE_TAG_PREFIX = "goose_source_"

/**
 * The source rows Setup and More share: Health Connect, the WHOOP strap, an archive import and the sample sandbox,
 * always in that order. Each surface passes its own actions; a source it has no action for is left out, never drawn
 * as a row that goes nowhere. A status line, when given, replaces that source's default scope. Inside the sandbox the
 * sample row is its way out ([onExitSampleData]).
 *
 * Every title and scope is plain display copy. The backup file's extension is a file-handling detail and is never
 * shown: the archive row says "Goose backup".
 */
internal fun gooseSources(
    onOpenHealthConnect: (() -> Unit)?,
    onOpenStrap: (() -> Unit)?,
    onImportArchive: (() -> Unit)?,
    onTrySampleData: (() -> Unit)?,
    healthConnectStatus: String? = null,
    strapStatus: String? = null,
    archiveStatus: String? = null,
    onExitSampleData: (() -> Unit)? = null,
): List<GooseSource> = listOfNotNull(
    onOpenHealthConnect?.let {
        GooseSource(
            GooseSourceId.HealthConnect, "Health Connect",
            healthConnectStatus ?: "Sleep, HRV and heart rate · 30 days", it,
        )
    },
    onOpenStrap?.let {
        GooseSource(GooseSourceId.WhoopStrap, "WHOOP Strap", strapStatus ?: "Bluetooth · scans only after you tap", it)
    },
    onImportArchive?.let {
        GooseSource(GooseSourceId.ImportArchive, "Import archive", archiveStatus ?: "WHOOP or Goose backup", it)
    },
    onExitSampleData?.let {
        GooseSource(GooseSourceId.SampleData, "Exit Sample Data", "Back to your own data · nothing was saved", it)
    } ?: onTrySampleData?.let {
        GooseSource(GooseSourceId.SampleData, "Try Sample Data", "Isolated sandbox · nothing is saved", it)
    },
)

/** The sources on one Core-14 list with hairline dividers. */
@Composable
internal fun GooseSourceList(sources: List<GooseSource>, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        sources.forEachIndexed { idx, source ->
            GooseCoreNavRow(
                title = source.title,
                subtitle = source.scope,
                chevron = source.enabled,
                enabled = source.enabled,
                modifier = Modifier.heightIn(min = GooseSourceRowMin).testTag(GOOSE_SOURCE_TAG_PREFIX + source.id.name),
                onClick = source.onOpen,
            )
        }
    }
}

/**
 * What the live source rows need from the app, so Setup and More run the same flows and a test can stand in for it.
 * Work runs on [scope], which outlives the screen that started it: leaving Setup does not cancel a read in progress.
 */
internal class GooseSourceBackend(
    val scope: CoroutineScope,
    /** The bounded 30-day Health Connect read. */
    val syncHealthConnect: suspend () -> HealthConnectImporter.SyncOutcome,
    /** Whether the picked file is a Goose backup (a restore that replaces the stores) and not a WHOOP export. */
    val isBackup: suspend (Uri) -> Boolean,
    /** Merges a WHOOP export into the stores. */
    val importArchive: suspend (Uri) -> ImportSummary,
    /** Replaces the stores with a Goose backup; the flag lets a backup over the size limit through. */
    val restoreBackup: suspend (Uri, Boolean) -> DataBackup.ImportResult,
    val restart: () -> Unit,
    /** Whether the sample sandbox is on at this instant. Asked again right before anything is put to the system. */
    val sampleActive: () -> Boolean,
    val archive: GooseArchiveOperation = GooseArchiveOperation(),
    /** Why the doses are not in the picked backup, as it says of itself, or null ([CoreBackup.dosesLeftOutOf]). */
    val dosesLeftOutOf: suspend (Uri) -> String? = { null },
    val prepareBackup: (suspend (Uri) -> ChosenRestore)? = null,
    val restorePrepared: (suspend (ChosenRestore, Boolean) -> DataBackup.ImportResult)? = null,
)

private fun pickedFileName(context: Context, uri: Uri): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment.orEmpty()

/** The app's own flows: the bounded Day-0 read, the WHOOP export import and the guarded two-store restore. */
internal fun gooseSourceBackend(viewModel: AppViewModel) =
    gooseSourceBackend(
        viewModel.noopApp, viewModel.viewModelScope, viewModel.gooseArchive,
        syncHealthConnect = { viewModel.syncHealthConnectDay0() },
    )

internal fun gooseSourceBackend(launch: LaunchViewModel) =
    gooseSourceBackend(
        launch.noopApp, launch.viewModelScope, launch.archive,
        syncHealthConnect = { launch.noopApp.syncHealthConnectDay0Impl() },
    )

private fun gooseSourceBackend(
    app: com.noop.NoopApplication,
    scope: CoroutineScope,
    archive: GooseArchiveOperation,
    syncHealthConnect: suspend () -> HealthConnectImporter.SyncOutcome,
): GooseSourceBackend =
    GooseSourceBackend(
        scope = scope,
        syncHealthConnect = syncHealthConnect,
        isBackup = { uri -> withContext(Dispatchers.IO) { BackupSync.isBackupFile(pickedFileName(app, uri)) } },
        importArchive = { uri ->
            try {
                com.noop.ingest.WhoopCsvImporter.importZip(app, uri, app.repository)
            } finally {
                ImportProgress.end(app)
            }
        },
        restoreBackup = { uri, allowOversize ->
            withContext(Dispatchers.IO) { BackupSync.restoreFromSuspending(app, uri, allowOversize) }
        },
        restart = { restartGooseApp(app) },
        sampleActive = { inSample() || app.writerAdmission.isSampleMode },
        prepareBackup = { ChosenRestore.prepare(app, it) },
        restorePrepared = { file, large -> file.restore(app, large) },
        archive = archive,
        dosesLeftOutOf = { uri -> withContext(Dispatchers.IO) { CoreBackup.dosesLeftOutOf(app, uri) } },
    )

/** The system screens still awaiting a result, saved with their Activity Result launchers. */
@Stable
internal class GooseSourceFlows(pickerUp: Boolean = false, dialogUp: Boolean = false) {
    var healthConnect by mutableStateOf(if (dialogUp) GooseHealthConnectRead.Asking else GooseHealthConnectRead.Idle)
    var pickerUp by mutableStateOf(pickerUp)
    var dialogUp = dialogUp

    val inFlight: Boolean get() = healthConnect.inFlight || pickerUp

    companion object {
        val Saver = listSaver<GooseSourceFlows, Boolean>(
            save = { listOf(it.pickerUp, it.dialogUp) },
            restore = { GooseSourceFlows(pickerUp = it[0], dialogUp = it[1]) },
        )
    }
}

/**
 * One row's claim on the work its taps start. Each step takes a new ticket. [end] (the sandbox is starting) and
 * [leave] (the row left the screen) stop the check still waiting and make every answer still on its way a stale one,
 * which is dropped: it changes nothing, and it never opens a system screen.
 */
private class GooseFlowClaim {
    private var mounted = true
    private var ticket = 0
    var waiting: Job? = null

    fun begin(): Int = ++ticket
    fun holds(ticket: Int): Boolean = mounted && ticket == this.ticket
    fun end() {
        ticket++
        waiting?.cancel()
        waiting = null
    }

    fun leave() {
        mounted = false
        end()
    }
}

// ---- Health Connect: the bounded 30-day read ---------------------------------------------------------------------

/** Where the Health Connect row's bounded read stands. */
internal enum class GooseHealthConnectRead(val scope: String?) {
    Idle(null),
    Asking("Waiting for Health Connect access"),
    Reading("Reading the last 30 days"),
    Done("Last 30 days read"),
    Partial("Read in part · Retry"),
    Empty("Nothing in the last 30 days yet"),
    NotGranted("Access not granted · Ask again"),
    NothingSelected("No data types are switched on"),
    NotAvailable("Health Connect is not available on this phone"),
    Failed("Could not read Health Connect · Retry"),
    ;

    /** A tap is still being answered: the row takes no second one, and its screen stays up. */
    val inFlight: Boolean get() = this == Asking || this == Reading
}

/** [start] is the row's tap; [end] drops whatever that tap still has waiting. */
internal class GooseHealthConnectDay0(val read: GooseHealthConnectRead, val start: () -> Unit, val end: () -> Unit)

private suspend fun healthConnectGrants(context: Context): Set<String> =
    HealthConnectSyncCoordinator.grantedPermissionsOverride?.invoke(context) ?: HealthConnectImporter.grantedPermissions(context)

/**
 * The Health Connect row's action. A tap asks only for the selected types this build declares
 * ([HealthConnectImporter.day0RequestPermissions]: never the history permission), and only those not already held,
 * then runs the bounded 30-day read. Nothing is asked and nothing is read until [GooseHealthConnectDay0.start] is
 * called. [onRead] fires once a read finished without failing, with or without rows.
 *
 * The grants are read off the main thread, so the answer can arrive after the row has left the screen or the sandbox
 * has started. Each step carries its ticket and is checked against the row's claim right before it acts: a stale one
 * opens no dialog, starts no read and reports nothing.
 */
@Composable
internal fun rememberGooseHealthConnectDay0(
    backend: GooseSourceBackend,
    flows: GooseSourceFlows,
    onRead: () -> Unit = {},
    declared: (Context, Set<String>) -> Set<String> = HealthConnectImporter::declaredPermissions,
): GooseHealthConnectDay0 {
    val context = LocalContext.current.applicationContext
    val landed by rememberUpdatedState(onRead)
    val claim = remember { GooseFlowClaim() }

    fun request(): Set<String> =
        HealthConnectImporter.day0RequestPermissions(context, HealthConnectImporter.selectedTypes(context), declared)

    /** Still this tap's turn: the row is on screen, nothing newer has started and the sandbox is off. */
    fun current(ticket: Int): Boolean = claim.holds(ticket) && !backend.sampleActive()

    fun readNow(ticket: Int) {
        flows.healthConnect = GooseHealthConnectRead.Reading
        backend.scope.launch {
            val outcome = backend.syncHealthConnect()
            if (!current(ticket)) return@launch
            flows.healthConnect = when (outcome.status) {
                HealthConnectImporter.SyncStatus.COMPLETE -> GooseHealthConnectRead.Done
                HealthConnectImporter.SyncStatus.PARTIAL -> GooseHealthConnectRead.Partial
                HealthConnectImporter.SyncStatus.EMPTY -> GooseHealthConnectRead.Empty
                HealthConnectImporter.SyncStatus.FAILED -> GooseHealthConnectRead.Failed
            }
            if (outcome.status != HealthConnectImporter.SyncStatus.FAILED) landed()
        }
    }

    val launcher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { _ ->
        if (!flows.dialogUp) return@rememberLauncherForActivityResult
        flows.dialogUp = false
        if (backend.sampleActive()) {
            flows.healthConnect = GooseHealthConnectRead.Idle
            return@rememberLauncherForActivityResult
        }
        val ticket = claim.begin()
        flows.healthConnect = GooseHealthConnectRead.Asking
        claim.waiting = backend.scope.launch {
            // Read the grants again rather than trust the dialog's answer, which covers only what it asked about.
            val granted = healthConnectGrants(context)
            if (!current(ticket)) return@launch
            if (request().any { it in granted }) readNow(ticket) else flows.healthConnect = GooseHealthConnectRead.NotGranted
        }
    }

    val start: () -> Unit = start@{
        if (flows.healthConnect.inFlight || backend.sampleActive()) return@start
        val sdkStatus = (HealthConnectSyncCoordinator.sdkStatusOverride ?: HealthConnectImporter::sdkStatus)(context)
        if (sdkStatus != HealthConnectClient.SDK_AVAILABLE) {
            flows.healthConnect = GooseHealthConnectRead.NotAvailable
            return@start
        }
        val wanted = request()
        if (wanted.isEmpty()) {
            flows.healthConnect = GooseHealthConnectRead.NothingSelected
            return@start
        }
        val ticket = claim.begin()
        flows.healthConnect = GooseHealthConnectRead.Asking
        claim.waiting = backend.scope.launch {
            val missing = wanted - healthConnectGrants(context)
            // Checked here, with nothing in between: the launcher is registered only while the row is on screen.
            if (!current(ticket)) return@launch
            if (missing.isEmpty()) {
                readNow(ticket)
            } else {
                try {
                    flows.dialogUp = true
                    launcher.launch(missing)
                } catch (_: RuntimeException) {
                    flows.dialogUp = false
                    flows.healthConnect = GooseHealthConnectRead.NotAvailable
                }
            }
        }
    }
    val end = {
        claim.end()
        flows.healthConnect = GooseHealthConnectRead.Idle
        flows.dialogUp = false
    }
    DisposableEffect(claim) {
        onDispose {
            claim.leave()
            flows.healthConnect = GooseHealthConnectRead.Idle
            flows.dialogUp = false
        }
    }
    return GooseHealthConnectDay0(flows.healthConnect, start, end)
}

// ---- Import archive: a WHOOP export is merged, a Goose backup replaces the stores after a confirmation ------------

/** How a failed restore is put to the wearer, and whether the app has to restart before anything else. */
internal data class GooseRestoreFailure(val copy: String, val restart: Boolean)

/**
 * A restore failure in plain words. The restore's own message names files and internals, so it is read for what
 * happened and never shown: whether a restart is owed, whether the earlier data was put back, or whether nothing was
 * touched.
 */
internal fun gooseRestoreFailure(message: String): GooseRestoreFailure {
    fun says(vararg words: String) = words.any { message.contains(it, ignoreCase = true) }
    return when {
        says("finishing a calculation") -> GooseRestoreFailure(GooseArchiveCopy.BUSY, restart = false)
        says("superseded") -> GooseRestoreFailure("Your data changed. Choose the backup again.", restart = false)
        says("postRestoreRolledBack") -> GooseRestoreFailure("Your previous data was put back. Restart Goose to open it.", restart = true)
        says("recoveryPending", "postRestoreRemoved", "restart") -> GooseRestoreFailure("The restore did not finish. Restart Goose to complete it.", restart = true)
        says("quarantine", "locked") ->
            GooseRestoreFailure("An earlier restore still has to finish. Restart Goose, then try again.", restart = true)
        says("rolled back") -> GooseRestoreFailure("The restore failed and your previous data was put back.", restart = false)
        says("sample mode") -> GooseRestoreFailure("Exit the sample data first, then restore.", restart = false)
        says("damaged", "untouched", "not a", "doesn't contain", "could not read", "could not open", "verified") ->
            GooseRestoreFailure("That file is not a readable Goose backup. Your data is unchanged.", restart = false)
        else -> GooseRestoreFailure("That backup could not be restored.", restart = false)
    }
}

/**
 * Where an archive import stands. Another file can be picked only from [Idle], [Imported] and [ImportFailed]; in every
 * other step the row takes no tap ([inFlight]).
 */
internal sealed interface GooseArchiveStep {
    data object Idle : GooseArchiveStep

    /** The file picker is open. */
    data object Picking : GooseArchiveStep
    data class Classifying(val uri: Uri, val ticket: Int) : GooseArchiveStep

    /** A Goose backup was picked: nothing is replaced until this one question ([ticket]) is confirmed, once. */
    data class ConfirmReplace(val uri: Uri, val ticket: Int, val withoutDoses: String? = null) : GooseArchiveStep
    data class Working(val restoring: Boolean, val uri: Uri? = null) : GooseArchiveStep
    data object Restored : GooseArchiveStep

    /** The backup is over the size limit: a second question, confirmed once like the first. */
    data class TooLarge(val uri: Uri, val ticket: Int) : GooseArchiveStep
    data class RestoreFailed(val failure: GooseRestoreFailure) : GooseArchiveStep
    data object Imported : GooseArchiveStep
    data object ImportFailed : GooseArchiveStep

    val inFlight: Boolean get() = !(this is Idle || this is Imported || this is ImportFailed)
}

/** The archive row's status line; null leaves the row's default scope. */
internal fun GooseArchiveStep.scope(): String? = when (this) {
    is GooseArchiveStep.Working -> if (restoring) "Restoring the backup" else "Importing the WHOOP export"
    GooseArchiveStep.Imported -> "WHOOP export imported"
    GooseArchiveStep.ImportFailed -> "Could not import that file · Choose again"
    else -> null
}

/** Every sentence the archive dialogs can show, so the copy can be checked as shown. */
internal object GooseArchiveCopy {
    const val REPLACE_TITLE = "Replace your data?"
    const val REPLACE_BODY = "Restoring this backup replaces everything Goose holds on this phone with what is in the backup. ${LossQuestion.CANNOT_UNDO}"
    const val REPLACE = "Replace"
    const val CANCEL = "Cancel"
    const val WORKING = "Checking and restoring the backup"
    const val RESTORED_TITLE = "Backup restored"
    const val RESTORED_BODY = "Restart Goose to open it."
    const val RESTART = "Restart"
    const val TOO_LARGE = "This backup is larger than the usual limit. Restore it anyway?"
    const val RESTORE_ANYWAY = "Restore anyway"
    const val OK = "OK"

    // The restart surface over the whole app once a restore replaced the data (CoreStoreRestartSurface).
    const val LATCHED_RESTORED_BODY = "Restart Goose to open it. Nothing can be logged until then."
    const val LATCHED_ROLLED_BACK_TITLE = "Restore failed"
    const val LATCHED_ROLLED_BACK_BODY = "Your previous data was put back. Restart Goose to open it. Nothing can be logged until then."
    const val LATCHED_REPAIRED_TITLE = "Restore repaired"
    const val LATCHED_REPAIRED_BODY = "The restore was finished from its saved copy. Restart Goose to open it. Nothing can be logged until then."
    const val LATCHED_UNFINISHED_TITLE = "Restore did not finish"
    const val LATCHED_UNFINISHED_BODY = "Restart Goose to finish it. Nothing can be logged until then."
    // The notice a tapped notification action posts while a restore is still running (ActivitySuggestionNotifier).
    const val RESTORING_NOTICE_TITLE = "A restore is running"
    const val RESTORING_NOTICE_BODY = "Try again when it finishes."
    /** A restore refused because a core write was still running when it began: nothing was changed. */
    const val BUSY = com.noop.core.CoreBackup.BUSY_REFUSAL

    val all = listOf(REPLACE_TITLE, REPLACE_BODY, REPLACE, CANCEL, WORKING, RESTORED_TITLE, RESTORED_BODY, RESTART, TOO_LARGE, RESTORE_ANYWAY, OK,
        LATCHED_RESTORED_BODY, LATCHED_ROLLED_BACK_TITLE, LATCHED_ROLLED_BACK_BODY, LATCHED_REPAIRED_TITLE, LATCHED_REPAIRED_BODY,
        LATCHED_UNFINISHED_TITLE, LATCHED_UNFINISHED_BODY, BUSY, RESTORING_NOTICE_TITLE, RESTORING_NOTICE_BODY)
}

/** Owns the selected file and its result for the lifetime of the app ViewModel. */
@Stable
internal class GooseArchiveOperation {
    var step by mutableStateOf<GooseArchiveStep>(GooseArchiveStep.Idle)
        private set
    var fromSetup by mutableStateOf(false)
        private set
    private var chosen: ChosenRestore? = null
    private var ticket = 0
    var importLanded by mutableStateOf(false)
        private set

    val holdsSetup: Boolean get() = fromSetup && (step.inFlight || importLanded || step == GooseArchiveStep.ImportFailed)
    val blocksLeaving: Boolean
        get() = (step as? GooseArchiveStep.Working)?.restoring == true ||
            step == GooseArchiveStep.Restored || (step as? GooseArchiveStep.RestoreFailed)?.failure?.restart == true

    fun cancel() {
        if (blocksLeaving) return
        ticket++
        chosen?.discard()
        chosen = null
        importLanded = false
        step = GooseArchiveStep.Idle
    }

    fun close(shown: GooseArchiveStep) {
        if (step == shown) cancel()
    }

    fun reportImport(onImported: () -> Unit) {
        if (!importLanded) return
        onImported()
        importLanded = false
    }

    fun select(backend: GooseSourceBackend, uri: Uri, setup: Boolean) {
        if (step.inFlight || backend.sampleActive()) return
        val selected = ++ticket
        fromSetup = setup
        importLanded = false
        step = GooseArchiveStep.Classifying(uri, selected)
        backend.scope.launch {
            val backup = runCatchingCancellable { backend.isBackup(uri) }.getOrNull()
            if (selected != ticket || backend.sampleActive()) return@launch
            if (backup == true) {
                var file: ChosenRestore? = null
                try {
                    val preview = runCatchingCancellable {
                        file = backend.prepareBackup?.invoke(uri)
                        backend.dosesLeftOutOf(file?.uri ?: uri)
                    }
                    if (selected != ticket || backend.sampleActive()) return@launch
                    if (preview.isFailure) {
                        step = GooseArchiveStep.ImportFailed
                        return@launch
                    }
                    chosen = file
                    file = null
                    step = GooseArchiveStep.ConfirmReplace(uri, selected, preview.getOrNull())
                } finally {
                    file?.discard()
                }
                return@launch
            }
            var imported = false
            if (backup == false) {
                step = GooseArchiveStep.Working(restoring = false, uri = uri)
                imported = runCatchingCancellable { backend.importArchive(uri).totalRows > 0 }.getOrDefault(false)
                if (selected != ticket || backend.sampleActive()) return@launch
            }
            importLanded = imported
            step = if (imported) GooseArchiveStep.Imported else GooseArchiveStep.ImportFailed
        }
    }

    /** Consume the exact confirmation before launching the destructive operation. */
    fun restore(backend: GooseSourceBackend, shown: GooseArchiveStep, uri: Uri, confirmed: Int, allowOversize: Boolean) {
        if (step !== shown || confirmed != ticket || backend.sampleActive()) return
        when (shown) {
            is GooseArchiveStep.ConfirmReplace -> if (allowOversize || uri != shown.uri) return
            is GooseArchiveStep.TooLarge -> if (!allowOversize || uri != shown.uri) return
            else -> return
        }
        step = GooseArchiveStep.Working(restoring = true, uri = uri)
        backend.scope.launch {
            val selected = chosen
            val result = try {
                runCatchingCancellable {
                    when {
                        backend.sampleActive() -> DataBackup.ImportResult.Failed(CoreBackup.RESTORE_IN_SAMPLE)
                        selected != null -> checkNotNull(backend.restorePrepared)(selected, allowOversize)
                        backend.prepareBackup == null -> backend.restoreBackup(uri, allowOversize)
                        else -> DataBackup.ImportResult.Failed("Restore superseded")
                    }
                }.getOrElse { DataBackup.ImportResult.Failed("Restore failed") }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                selected?.discard()
                throw cancelled
            }
            if (result !is DataBackup.ImportResult.TooLarge || com.noop.core.CoreStoreLatch.process.replaced) {
                selected?.discard()
                chosen = null
            }
            // Once the data was replaced the app-wide restart surface (CoreStoreRestartSurface) says what happened.
            step = if (com.noop.core.CoreStoreLatch.process.replaced) GooseArchiveStep.Idle else when (result) {
                is DataBackup.ImportResult.NeedsRestart -> GooseArchiveStep.Restored
                is DataBackup.ImportResult.TooLarge -> GooseArchiveStep.TooLarge(uri, confirmed)
                is DataBackup.ImportResult.Failed -> GooseArchiveStep.RestoreFailed(gooseRestoreFailure(result.message))
            }
        }
    }
}

internal class GooseArchiveImport(val step: GooseArchiveStep, val open: () -> Unit, val end: () -> Unit)

/** Reattaches the picker and dialogs to the retained operation without starting it again. */
@Composable
internal fun rememberGooseArchiveImport(
    backend: GooseSourceBackend,
    flows: GooseSourceFlows,
    fromSetup: Boolean,
    onImported: () -> Unit = {},
): GooseArchiveImport {
    val operation = backend.archive
    val landed by rememberUpdatedState(onImported)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!flows.pickerUp) return@rememberLauncherForActivityResult
        flows.pickerUp = false
        if (uri != null) operation.select(backend, uri, fromSetup)
    }
    val step = if (operation.fromSetup == fromSetup) operation.step else GooseArchiveStep.Idle
    LaunchedEffect(operation, operation.importLanded, fromSetup) {
        if (operation.fromSetup == fromSetup) operation.reportImport(landed)
    }

    when (val shown = step) {
        is GooseArchiveStep.ConfirmReplace -> GooseConfirmModal(
            title = GooseArchiveCopy.REPLACE_TITLE,
            message = listOfNotNull(GooseArchiveCopy.REPLACE_BODY, shown.withoutDoses?.let(GooseFormatter::restoreWithoutDoses)).joinToString(" "),
            confirmLabel = GooseArchiveCopy.REPLACE,
            dismissLabel = GooseArchiveCopy.CANCEL,
            destructive = true,
            onConfirm = { operation.restore(backend, shown, shown.uri, shown.ticket, allowOversize = false) },
            onDismiss = { operation.close(shown) },
        )
        is GooseArchiveStep.Working -> if (shown.restoring) {
            GooseCustomModal(onDismissRequest = {}) {
                CoreText(GooseArchiveCopy.WORKING, size = 14, color = GooseTheme.colors.contentSecondary)
            }
        }
        GooseArchiveStep.Restored -> GooseConfirmModal(
            title = GooseArchiveCopy.RESTORED_TITLE,
            message = GooseArchiveCopy.RESTORED_BODY,
            confirmLabel = GooseArchiveCopy.RESTART,
            dismissLabel = "",
            onConfirm = backend.restart,
            onDismiss = {},
        )
        is GooseArchiveStep.TooLarge -> GooseConfirmModal(
            title = "",
            message = GooseArchiveCopy.TOO_LARGE,
            confirmLabel = GooseArchiveCopy.RESTORE_ANYWAY,
            dismissLabel = GooseArchiveCopy.CANCEL,
            onConfirm = { operation.restore(backend, shown, shown.uri, shown.ticket, allowOversize = true) },
            onDismiss = { operation.close(shown) },
        )
        is GooseArchiveStep.RestoreFailed -> GooseConfirmModal(
            title = "",
            message = shown.failure.copy,
            confirmLabel = if (shown.failure.restart) GooseArchiveCopy.RESTART else GooseArchiveCopy.OK,
            dismissLabel = "",
            onConfirm = {
                if (shown.failure.restart) backend.restart() else operation.close(shown)
            },
            onDismiss = { if (!shown.failure.restart) operation.close(shown) },
        )
        GooseArchiveStep.Idle, GooseArchiveStep.Picking, is GooseArchiveStep.Classifying, GooseArchiveStep.Imported, GooseArchiveStep.ImportFailed -> Unit
    }

    val open: () -> Unit = open@{
        if (flows.pickerUp || operation.step.inFlight || backend.sampleActive()) return@open
        flows.pickerUp = true
        try {
            picker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            flows.pickerUp = false
        }
    }
    return GooseArchiveImport(if (flows.pickerUp) GooseArchiveStep.Picking else step, open) {
        flows.pickerUp = false
        operation.cancel()
    }
}

/**
 * The four rows wired to their live actions, for Setup and for More. [gate] stands in front of the three rows that
 * touch real data (Setup passes its consent check; More passes nothing); the sample row never goes through it, and
 * it first ends whatever the other rows still had waiting, so nothing of theirs can surface inside the sandbox.
 * [onSourceLanded] fires when Health Connect was read or a WHOOP export was imported. A null [onOpenStrap] or
 * [onTrySampleData] leaves that row out. In the sample the last row is the way out ([onExitSampleData]), and the others say
 * that they are not in it. [flows] is the rows' state, passed in by a screen that has to see it.
 */
@Composable
internal fun gooseLiveSources(
    backend: GooseSourceBackend,
    onOpenStrap: (() -> Unit)?,
    onTrySampleData: (() -> Unit)?,
    onExitSampleData: (() -> Unit)? = null,
    gate: (run: () -> Unit) -> Unit = { run -> run() },
    onSourceLanded: () -> Unit = {},
    fromSetup: Boolean = false,
    flows: GooseSourceFlows = rememberSaveable(saver = GooseSourceFlows.Saver) { GooseSourceFlows() },
): List<GooseSource> {
    val healthConnect = rememberGooseHealthConnectDay0(backend, flows, onRead = onSourceLanded)
    val archive = rememberGooseArchiveImport(backend, flows, fromSetup, onImported = onSourceLanded)
    return gooseSources(
        onOpenHealthConnect = { gate(healthConnect.start) },
        onOpenStrap = onOpenStrap?.let { open -> { gate(open) } },
        onImportArchive = { gate(archive.open) },
        onTrySampleData = onTrySampleData?.let { enter ->
            {
                if (!backend.archive.blocksLeaving) {
                    healthConnect.end()
                    archive.end()
                    enter()
                }
            }
        },
        healthConnectStatus = healthConnect.read.scope,
        archiveStatus = archive.step.scope(),
        onExitSampleData = onExitSampleData,
    ).map { if (inSample() && it.id != GooseSourceId.SampleData) it.copy(scope = NOT_IN_SAMPLE, enabled = false) else it }
}
