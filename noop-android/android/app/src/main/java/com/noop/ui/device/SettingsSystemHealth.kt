package com.noop.ui.device

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.core.content.FileProvider
import com.noop.CrashCapture
import com.noop.CrashLog
import com.noop.SharePreview
import com.noop.ble.BackgroundHealth
import com.noop.ble.redactStrapLogPii
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.DataAndRecoveryAdapter
import com.noop.corebridge.RecoveryKind
import com.noop.corebridge.RecoverySnapshot
import com.noop.corebridge.admits
import com.noop.domain.GooseLogic
import com.noop.notif.StaleBatteryWorker
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.stability.GooseMaintenanceWorker
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthCheckItem
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthProbe
import com.noop.stability.SystemHealthReport
import com.noop.stability.SystemHealthSnapshot
import com.noop.ui.AppViewModel
import com.noop.ui.CrashRecoveryPage
import com.noop.ui.CrashRecoveryPageIntent
import com.noop.ui.LogExport
import com.noop.ui.RecoveryRead
import com.noop.ui.SafeModePage
import com.noop.ui.SafeModePageIntent
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.widget.StressWidgetRefresh
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The one fix for every background limit `BackgroundHealth.restrictions` reports (R5-06 B2/B3): the battery
 * exemption prompt while not exempt, else this app's battery settings, where restriction and rationing are lifted.
 * Settings and Today's banner both call it, so a banner never offers an action that cannot clear it.
 */
internal fun openOsReadinessFix(context: Context) {
    if (inSample()) return
    val exempt = runCatching { BackgroundHealth.isBatteryExempt(context) }.getOrDefault(true)
    val target = if (!exempt) BackgroundHealth.batteryExemptionIntent(context) else BackgroundHealth.appBatterySettingsIntent(context)
    runCatching { context.startActivity(target) }.onFailure {
        runCatching { context.startActivity(BackgroundHealth.appBatterySettingsIntent(context)) }
    }
}

/** Leaves safe mode and puts the background workers it paused back on their schedules. */
internal fun exitGooseSafeMode(context: Context) {
    CrashCapture.clearSafeMode(context)
    GooseMaintenanceWorker.ensureScheduled(context)
    StaleBatteryWorker.ensureScheduled(context)
    StressWidgetRefresh.reconcileSchedule(context)
}

/** No raw reports or clipboard data cross into the renderer. */
@Composable
internal fun CrashRecoveryContent(crash: RecoveryRead.Crash, onCopy: () -> Unit, onContinue: () -> Unit) {
    val session = rememberEntrySession()
    var sent by remember(session) { mutableStateOf(false) }
    val read = DataAndRecoveryAdapter.recoveryState(RecoverySnapshot(session.generation, RecoveryKind.Crash, sent))
    com.noop.ui.designsystem.components.GooseSettingsPage(
        header = com.noop.ui.designsystem.components.GooseHeader(title = "Goose"),
        sections = emptyList(),
        card = {
            CrashRecoveryPage(RecoveryRead(read.generation, crash, read.canRestart)) { intent ->
                if (!session.current() || intent.generation != read.generation ||
                    !read.admits(RecoverySnapshot(session.generation, RecoveryKind.Crash, sent))) return@CrashRecoveryPage
                when (intent.action) {
                    CrashRecoveryPageIntent.Action.Copy -> if (crash.canCopy) onCopy()
                    CrashRecoveryPageIntent.Action.Continue -> {
                        sent = true
                        onContinue()
                    }
                }
            }
        },
    )
}

@Composable
internal fun GooseSafeModeStatus(
    onOpenBackup: () -> Unit,
    onViewCrashLog: () -> Unit,
    onExitSafeMode: () -> Unit,
    onDiagnostics: (() -> Unit)? = null,
) {
    val session = rememberEntrySession()
    val sample = inSample()
    val context = LocalContext.current
    val read = DataAndRecoveryAdapter.recoveryState(RecoverySnapshot(session.generation, RecoveryKind.SafeMode, sample))
    val content = RecoveryRead.SafeMode(!sample, !sample, !sample && onDiagnostics != null)
    SafeModePage(RecoveryRead(read.generation, content, read.canRestart)) { intent ->
        if (!session.live() || sample || intent.generation != read.generation ||
            !read.admits(RecoverySnapshot(session.generation, RecoveryKind.SafeMode)) ||
            !CrashCapture.isSafeMode(context)) return@SafeModePage
        when (intent.action) {
            SafeModePageIntent.Action.Backup -> onOpenBackup()
            SafeModePageIntent.Action.Exit -> onExitSafeMode()
            SafeModePageIntent.Action.Log -> onViewCrashLog()
            SafeModePageIntent.Action.Diagnostics -> onDiagnostics?.invoke()
        }
    }
}

/** What `CrashCapture` lets leave the phone, or null when it has nothing for that. */
private class Leaving(val text: String?)

/**
 * The last crash. This page shows it with what the error said, and that text cannot be selected. Copy and Share take what
 * `CrashCapture` lets leave the phone, which is without those words. [dismiss] also comes after Clear, so whoever opened the sheet
 * reads again what there is.
 */
@Composable
internal fun GooseCrashLogSheet(log: CrashLog, dismiss: () -> Unit) {
    if (inSample()) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    // Null while it is read.
    val leaving by produceState<Leaving?>(null, log) {
        value = Leaving(withContext(Dispatchers.IO) { CrashCapture.forSharing(context) })
    }
    var asks by rememberSaveable { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun clear() = scope.launch {
        asks = false
        val isGone = withContext(Dispatchers.IO) { CrashCapture.clear(context) }
        if (isGone) dismiss() else problem = "Not cleared. The crash log is still here."
    }

    val question = GooseSheetQuestion(
        title = "Clear the crash log?",
        sentences = listOf("Goose forgets when and why it stopped. This cannot be undone."),
        buttons = listOf(
            GooseSheetButton(GooseAction("Clear crash log") { clear() }, GooseButtonKind.Destructive),
            GooseSheetButton(GooseAction("Keep it") { asks = false }, GooseButtonKind.Main),
        ),
    )
    GooseSheet(
        title = "Crash log",
        dismiss = dismiss,
        footer = {
            val text = leaving?.text
            GooseSheetFooter(
                lines = when {
                    text != null -> listOf("Copy and Share leave out what the error said")
                    leaving != null && log is CrashLog.Text -> listOf("An older version of Goose wrote this, so it stays on this phone")
                    else -> emptyList()
                },
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction("Copy", enabled = text != null) { text?.let { clipboard.setText(AnnotatedString(it)) } },
                        GooseButtonKind.Secondary,
                    ),
                    GooseSheetButton(
                        GooseAction("Share crash log", enabled = text != null) {
                            text?.let {
                                scope.launch { problem = if (shareCrashLog(context, it)) null else "Not shared. It did not work on this phone." }
                            }
                        },
                        GooseButtonKind.Main,
                    ),
                ),
                problem = problem,
            )
        },
        question = if (asks) question else null,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S40)) {
            when (log) {
                is CrashLog.Text -> GooseText(remember(log) { redactStrapLogPii(log.text) }, GooseType.Raw)
                CrashLog.Unreadable -> GooseText("Goose stopped, and what it wrote about that cannot be read.", GooseType.Body)
                CrashLog.None -> GooseText("There is no crash log.", GooseType.Body)
            }
            if (log != CrashLog.None) GooseButton(GooseAction("Clear crash log") { asks = true }, GooseButtonKind.Destructive)
        }
    }
}

/** Shares [text] as a file, the way the strap log goes. False when the file could not be written or nothing could take it. */
private suspend fun shareCrashLog(context: Context, text: String): Boolean = runCatchingCancellable {
    val file = withContext(Dispatchers.IO) {
        // The one folder for logs that other apps may be given a file from (`file_paths.xml`).
        val folder = File(context.cacheDir, "logs").apply { mkdirs() }
        File(folder, "goose-crash-log-${LogExport.timestamp()}.txt").also { it.writeText(text) }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    context.startActivity(
        SharePreview.buildChooserIntent(context, uri, mimeType = "text/plain", title = file.name, chooserTitle = "Share crash log"),
    )
}.isSuccess

/**
 * The row of Diagnostics that opens the check of this phone: the strap's sync, the database file, backups, crashes and the
 * phone's own limits. It stood on Settings before. All of it is about the phone and the user's own files, so the sample has none.
 */
@Composable
internal fun SystemHealthRow(viewModel: AppViewModel, openStrap: () -> Unit, openBackup: () -> Unit) {
    if (inSample()) {
        return GooseListRow(
            title = "System health", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE), modifier = Modifier.padding(horizontal = GooseSpacing.PageMargin),
        )
    }
    var isOpen by rememberSaveable { mutableStateOf(false) }
    GooseListRow(
        title = "System health",
        kind = GooseRowKind.Link(),
        modifier = Modifier.padding(horizontal = GooseSpacing.PageMargin),
        detail = "Checks the database file, storage and the phone's limits",
        open = { isOpen = true },
    )
    if (isOpen) SystemHealthSheet(viewModel, openStrap, openBackup) { isOpen = false }
}

/** Each check with what it found. A check that is not fine opens the page where it is put right, or is put right here. */
@Composable
private fun SystemHealthSheet(viewModel: AppViewModel, openStrap: () -> Unit, openBackup: () -> Unit, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<SystemHealthReport?>(null) }
    var failed by remember { mutableStateOf(false) }
    var runFailed by remember { mutableStateOf(false) }
    // What the last run from this sheet returned. What it wrote down can be missing: the phone may have no room left.
    var ran by remember { mutableStateOf<SystemHealthSnapshot?>(null) }
    var checking by remember { mutableStateOf(false) }
    // The number of the newest read. What an older one finds comes too late.
    var newest by remember { mutableIntStateOf(0) }
    var crash by remember { mutableStateOf<CrashLog?>(null) }

    suspend fun read() {
        val mine = ++newest
        val live = viewModel.live.value
        val found = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                SystemHealthProbe.collect(
                    context, live.lastSyncAt, viewModel.strapStatusChrome.value.paired, lastHistoryPeekAtSec = live.lastPeekAt,
                    snapshot = ran,
                )
            }.getOrNull()
        }
        if (mine != newest) return
        // What was found before stays in view: the line above the button says that it is not from now.
        if (found != null) report = found
        failed = found == null
    }
    LaunchedEffect(Unit) { read() }

    fun runCheck() {
        if (checking) return
        checking = true
        scope.launch {
            try {
                // The database file is checked in here. Without it a read finds only what the last run wrote.
                val run = withContext(Dispatchers.IO) { runCatchingCancellable { GooseMaintenanceWorker.runNow(context) } }
                run.onSuccess { ran = it }
                runFailed = run.isFailure
                read()
            } finally {
                checking = false
            }
        }
    }

    /** Another page. The sheet closes first, so Back leads to Diagnostics. */
    fun page(open: () -> Unit): () -> Unit = {
        dismiss()
        open()
    }

    /** The way out of what [check] found, or null when it is fine. */
    fun wayOut(check: HealthCheckItem): (() -> Unit)? = if (check.status == HealthStatus.OK) null else when (check.id) {
        HealthCheckId.SYNC_FRESHNESS -> page(openStrap)
        HealthCheckId.DB_INTEGRITY_STORAGE, HealthCheckId.BACKUP_FRESHNESS -> page(openBackup)
        HealthCheckId.OS_READINESS -> ({ openOsReadinessFix(context) })
        HealthCheckId.CRASH_SAFE_MODE -> ({
            scope.launch { crash = withContext(Dispatchers.IO) { CrashCapture.read(context) } }
            Unit
        })
    }

    GooseSheet(
        title = "System health",
        dismiss = dismiss,
        footer = {
            GooseSheetFooter(
                lines = emptyList(),
                buttons = listOf(GooseSheetButton(GooseAction("Run check") { runCheck() }, GooseButtonKind.Main)),
                problem = when {
                    checking -> null
                    failed -> "Not checked. Goose could not read this phone."
                    runFailed -> "The check did not run. This is what the last one found."
                    else -> null
                },
                working = checking,
            )
        },
    ) {
        val found = report
        if (found == null) {
            if (!failed || checking) {
                GooseListRow(title = "Checking this phone", kind = GooseRowKind.Reading(GooseShown.Loading), inSheet = true)
            }
        } else {
            GooseText(
                when (found.overall) {
                    HealthStatus.OK -> "Everything is fine"
                    HealthStatus.WARN -> "Something needs a look"
                    HealthStatus.CRITICAL -> "Something is not working"
                },
                GooseType.Body,
            )
            val safe = found.checks.firstOrNull {
                it.id == HealthCheckId.CRASH_SAFE_MODE && it.status == HealthStatus.CRITICAL
            }
            if (safe != null) {
                GooseSafeModeStatus(
                    onOpenBackup = page(openBackup),
                    onViewCrashLog = { wayOut(safe)?.invoke() },
                    onExitSafeMode = {
                        exitGooseSafeMode(context)
                        scope.launch { read() }
                    },
                )
            }
            GooseRows(inSheet = true) {
                found.checks.filterNot { it == safe }.forEach { check ->
                    val open = wayOut(check)
                    val word = when (check.status) {
                        HealthStatus.OK -> "Fine"
                        HealthStatus.WARN -> "Needs a look"
                        HealthStatus.CRITICAL -> "Not working"
                    }
                    GooseListRow(
                        title = check.title,
                        kind = if (open == null) GooseRowKind.Fact(word) else GooseRowKind.Link(word),
                        detail = GooseLogic.formatDbStorageSummary(check, found.combinedDbMb, found.freeDiskMb),
                        // What a tap does. Only a warning about storage comes without its own words, and that one opens Backup.
                        note = if (open == null) null else check.actionHint ?: "Open backup",
                        inSheet = true,
                        open = open,
                    )
                }
            }
        }
    }
    crash?.let { log ->
        GooseCrashLogSheet(log) {
            crash = null
            // It may have been cleared.
            scope.launch { read() }
        }
    }
}
