package com.noop.ui.device

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.anyoneCanRead
import com.noop.biohack.format.stepDidNotWork
import com.noop.biohack.format.withoutDoses
import com.noop.core.CoreBackup
import com.noop.core.CoreBiohack
import com.noop.core.CoreStoreLatch
import com.noop.core.DoseArchive
import com.noop.core.RestoreWayOut
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.DataAndRecoveryAdapter
import com.noop.corebridge.DataSettingsQuery
import com.noop.data.DataBackup
import com.noop.data.GooseStoreGateway
import com.noop.domain.LOCAL_BACKUP_FILE_SUFFIX
import com.noop.ingest.DoseCsvSnapshot
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.BackupPage
import com.noop.ui.BackupPageIntent
import com.noop.ui.DataSettingsRead
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreSwitchRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUtilityScreen
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.glossary.GooseGlossary
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Observe launch facts before constructing a store-backed screen. Recheck them at picker return. */
internal fun transferAccess(context: Context, sample: Boolean = inSample()): com.noop.corebridge.DataSettingsRead {
    val admission = com.noop.NoopApplication.writerAdmissionOrNull(context)
    val restricted = sample || admission?.isSampleMode == true
    val held = !restricted && (CoreStoreLatch.process.refusesWrites || RestoreWayOut.hold.value != null ||
        GooseStoreGateway.journalHoldFlow().value != null || admission?.isQuarantined == true ||
        DoseArchive.isRecoveryQuarantined(context))
    return DataAndRecoveryAdapter.dataSettings(DataSettingsQuery(sample = restricted, held = held))
}

@Composable
internal fun transferRestriction(sample: Boolean): String? {
    val context = LocalContext.current
    val latch by CoreStoreLatch.process.state.collectAsState()
    val restore by RestoreWayOut.hold.collectAsState()
    val journal by GooseStoreGateway.journalHoldFlow().collectAsState()
    return remember(latch, restore, journal, context, sample) { transferAccess(context, sample).restriction }
}

/** Export and restore of the full local backup, with the dialogs that report how each went. */
internal class GooseBackupActions(
    val export: () -> Unit,
    val import: () -> Unit,
)

private sealed interface GooseBackupNotice {
    data class Working(val importing: Boolean = false) : GooseBackupNotice
    data class ConfirmRestore(val uri: Uri) : GooseBackupNotice
    /** [withoutDoses] is why the doses are not in it, or null when they are. */
    data class Exported(val withoutDoses: String? = null) : GooseBackupNotice
    data class Imported(val preservedUnexportedLinkCount: Int = 0) : GooseBackupNotice
    data class TooLarge(val selected: ChosenRestore) : GooseBackupNotice
    data class ExportFailed(val why: String, val retry: Boolean) : GooseBackupNotice
    data class RestoreFailed(val failure: GooseRestoreFailure) : GooseBackupNotice
}

@Composable
internal fun rememberGooseBackupActions(
    initialPendingImportUri: Uri? = null,
    runImport: (suspend (Context, Uri) -> CoreBackup.Result)? = null,
): GooseBackupActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember(initialPendingImportUri) {
        mutableStateOf<GooseBackupNotice?>(initialPendingImportUri?.let(GooseBackupNotice::ConfirmRestore))
    }

    DisposableEffect(initialPendingImportUri) {
        onDispose { (notice as? GooseBackupNotice.TooLarge)?.selected?.discard() }
    }

    fun restore(selected: ChosenRestore, large: Boolean) {
        notice = GooseBackupNotice.Working(importing = true)
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                val result = if (runImport == null) selected.restore(context, large)
                    else DataBackup.mapImportResult(runImport(context, selected.uri))
                notice = if (CoreStoreLatch.process.replaced) null else when (result) {
                    is DataBackup.ImportResult.NeedsRestart ->
                        GooseBackupNotice.Imported(result.linkSidecarRefused?.unexportedRowCount ?: 0)
                    is DataBackup.ImportResult.TooLarge -> GooseBackupNotice.TooLarge(selected)
                    is DataBackup.ImportResult.Failed -> GooseBackupNotice.RestoreFailed(gooseRestoreFailure(result.message))
                }
            } finally {
                if ((notice as? GooseBackupNotice.TooLarge)?.selected !== selected) selected.discard()
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri == null || notice != null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        notice = GooseBackupNotice.Working(importing = false)
        scope.launch {
            val result = runCatchingCancellable { withContext(Dispatchers.IO) { CoreBackup.export(context, uri) } }
                .getOrElse { CoreBackup.Result.Failed(CoreBackup.EXPORT_FAILURE) }
            notice = when (result) {
                CoreBackup.Result.Done -> GooseBackupNotice.Exported()
                is CoreBackup.Result.DoneWithoutDoses -> GooseBackupNotice.Exported(result.why)
                is CoreBackup.Result.Failed -> GooseBackupNotice.ExportFailed(result.why, result.retryExport)
                else -> GooseBackupNotice.ExportFailed(CoreBackup.EXPORT_FAILURE, false)
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || notice != null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        notice = GooseBackupNotice.ConfirmRestore(uri)
    }

    fun launchExport() {
        if (notice != null || !transferAccess(context).canTransfer) return
        runCatchingCancellable { exportLauncher.launch("Goose-${LocalDate.now()}$LOCAL_BACKUP_FILE_SUFFIX") }
            .onFailure { notice = GooseBackupNotice.ExportFailed("Could not open the file picker.", true) }
    }
    notice?.let { current ->
        when (current) {
            is GooseBackupNotice.Working -> GooseConfirmModal(
                title = "",
                message = if (current.importing) "Verifying and restoring the backup…" else "Writing and verifying the backup…",
                confirmLabel = "",
                dismissLabel = "",
                onConfirm = {},
                onDismiss = {},
            )
            is GooseBackupNotice.ConfirmRestore -> RestoreQuestion(
                uri = current.uri,
                title = "Replace local data?",
                message = "Restoring this backup archive replaces local Goose data on this device. Export a fresh backup first if you want to keep your current records. ${LossQuestion.CANNOT_UNDO}",
                confirmLabel = "Replace & Restore",
                onConfirm = { selected ->
                    if (notice === current) restore(selected, false) else selected.discard()
                },
                onDismiss = { if (notice === current) notice = null },
            )
            is GooseBackupNotice.Exported -> GooseConfirmModal(
                title = "Backup exported",
                message = listOfNotNull("Local backup exported.", current.withoutDoses?.let { GooseFormatter.withoutDoses(it) }).joinToString(" "),
                confirmLabel = "OK",
                dismissLabel = "",
                onConfirm = { notice = null },
                onDismiss = { notice = null },
            )
            is GooseBackupNotice.Imported -> GooseConfirmModal(
                title = "Backup restored",
                message = if (current.preservedUnexportedLinkCount > 0) {
                    "Restart Goose to open the restored store. Your local link ledger " +
                        "(${current.preservedUnexportedLinkCount} unexported record(s)) was preserved and not overwritten."
                } else {
                    "Restart Goose to open the restored store."
                },
                confirmLabel = "Restart",
                dismissLabel = "",
                onConfirm = { restartGooseApp(context) },
                onDismiss = {},
            )
            is GooseBackupNotice.TooLarge -> GooseConfirmModal(
                title = "Large archive",
                message = "This backup archive exceeds the standard size check. Import anyway?",
                confirmLabel = "Import anyway",
                destructive = true,
                onConfirm = { if (notice === current) restore(current.selected, true) },
                onDismiss = {
                    if (notice === current) {
                        current.selected.discard()
                        notice = null
                    }
                },
            )
            is GooseBackupNotice.ExportFailed -> GooseConfirmModal(
                title = "Backup failed",
                message = current.why,
                confirmLabel = if (current.retry) "Retry" else "OK",
                dismissLabel = if (current.retry) "Cancel" else "",
                onConfirm = {
                    notice = null
                    if (current.retry) launchExport()
                },
                onDismiss = { notice = null },
            )
            is GooseBackupNotice.RestoreFailed -> GooseConfirmModal(
                title = "Restore failed",
                message = current.failure.copy,
                confirmLabel = if (current.failure.restart) GooseArchiveCopy.RESTART else GooseArchiveCopy.OK,
                dismissLabel = "",
                onConfirm = { if (current.failure.restart) restartGooseApp(context) else notice = null },
                onDismiss = { if (!current.failure.restart) notice = null },
            )
        }
    }
    return GooseBackupActions(
        export = ::launchExport,
        import = {
            if (notice == null && transferAccess(context).canTransfer) {
                runCatchingCancellable { importLauncher.launch(arrayOf("*/*")) }
                    .onFailure { notice = GooseBackupNotice.RestoreFailed(gooseRestoreFailure("Could not open the chosen file.")) }
            }
        },
    )
}

/** What the restart surface says for a state of the store latch; null while nothing is latched. */
internal data class CoreStoreRestartCopy(val title: String, val body: String, val restart: Boolean)

internal fun coreStoreRestartCopy(state: CoreStoreLatch.State): CoreStoreRestartCopy? = when (state) {
    CoreStoreLatch.State.Open -> null
    CoreStoreLatch.State.Restoring -> CoreStoreRestartCopy("", GooseArchiveCopy.WORKING, restart = false)
    is CoreStoreLatch.State.Replaced -> when (state.outcome) {
        CoreStoreLatch.Outcome.RESTORED ->
            CoreStoreRestartCopy(GooseArchiveCopy.RESTORED_TITLE, GooseArchiveCopy.LATCHED_RESTORED_BODY, restart = true)
        CoreStoreLatch.Outcome.ROLLED_BACK ->
            CoreStoreRestartCopy(GooseArchiveCopy.LATCHED_ROLLED_BACK_TITLE, GooseArchiveCopy.LATCHED_ROLLED_BACK_BODY, restart = true)
        CoreStoreLatch.Outcome.REPAIRED ->
            CoreStoreRestartCopy(GooseArchiveCopy.LATCHED_REPAIRED_TITLE, GooseArchiveCopy.LATCHED_REPAIRED_BODY, restart = true)
        null -> CoreStoreRestartCopy(GooseArchiveCopy.LATCHED_UNFINISHED_TITLE, GooseArchiveCopy.LATCHED_UNFINISHED_BODY, restart = true)
    }
}

/**
 * Over the whole app (MainActivity draws it above every screen) from the moment a restore may replace the core's data until
 * the process ends ([CoreStoreLatch]): while the core restores, a modal with no way out; once the data was replaced, one
 * modal whose only action restarts Goose. Back, a tap outside and every screen underneath do nothing. The latch is
 * process-wide, so the surface is back whenever the app comes to the front again.
 */
@Composable
internal fun CoreStoreRestartSurface(
    latch: CoreStoreLatch = CoreStoreLatch.process,
    restart: (Context) -> Unit = ::restartGooseApp,
) {
    val state by latch.state.collectAsState()
    val copy = coreStoreRestartCopy(state) ?: return
    val context = LocalContext.current
    // The screens under the surface never see back while it is up.
    BackHandler(enabled = true) {}
    if (copy.restart) {
        val replacement = state
        GooseCustomModal(onDismissRequest = {}) {
            androidx.compose.runtime.key(replacement) {
                RestartContent(copy.title, copy.body, GooseArchiveCopy.RESTART,
                    stillRequired = { latch.state.value === replacement },
                    restart = { restart(context) })
            }
        }
    } else {
        GooseCustomModal(onDismissRequest = {}) {
            CoreText(copy.body, size = 14, color = GooseTheme.colors.contentSecondary)
        }
    }
}

/**
 * Backup & export, all on this phone: the full local backup and its restore, the biohack vault, the acquisition
 * record, the CSV exports, and the scheduled folder backup. Nothing here leaves the device unless the person picks
 * where the file goes.
 */
@Composable
fun GooseLocalBackupScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    // Keep the operation alive across a transient restoring latch. Never start a read while shut.
    val backup = rememberGooseBackupActions()
    val restriction = transferRestriction(inSample() || viewModel.sampleSandbox.isActive)
    if (restriction != null) {
        GooseUtilityScreen(title = "Backup & Restore", subtitle = restriction, onBack = onBack) {
            item { BackupPage(DataSettingsRead(restriction = restriction)) {} }
        }
        return
    }
    val state = rememberBackupExportState(viewModel)

    // Read again after each step: one whose 30 days have ended meanwhile is not offered any more, and words that were missing can be
    // there now. The steps are counted, because the page need not be drawn between the start and the end of a short one.
    val kept by produceState<CoreBiohack.KeptJournals?>(null, state.keptJournalSteps) { value = GooseStoreGateway.keptJournals(context) }

    GooseUtilityScreen(title = "Backup & Restore", subtitle = "Backup file · JSON vault", onBack = onBack) {
        item(key = "full_backup") {
            BackupPage(DataSettingsRead(
                detail = "Save your days, settings and dose journal when available. ${GooseFormatter.anyoneCanRead}",
                enabled = !state.vaultBusy && !state.savingKeptJournal && !state.acquisitionExporting &&
                    !state.csvExporting && !state.provenanceCsvExporting && !state.stagedNightCsvExporting,
            )) { intent ->
                when (intent) {
                    BackupPageIntent.Export -> backup.export()
                    BackupPageIntent.Restore -> backup.import()
                }
            }
        }
        kept?.takeIf { it.rows.isNotEmpty() }?.let { journals ->
            item(key = "kept_journals") {
                GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText(journals.title, role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                    // Nothing is saved before the page has said who can read it. When the core did not say, a tap asks it again.
                    val isExplained = journals.whoCanRead.isNotEmpty()
                    CoreText(if (isExplained) journals.whoCanRead else GooseFormatter.stepDidNotWork, role = GooseType.Caption, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge))
                    // Every word is the core's. The row about the journal in use has no kept file, so it offers nothing.
                    journals.rows.forEach { row ->
                        val goBack = row.goBack
                        GooseCoreNavRow(
                            title = row.title,
                            subtitle = row.message,
                            valueText = if (goBack != null) journals.save else null,
                            enabled = !state.savingKeptJournal,
                            onClick = if (goBack != null) ({ state.saveKeptJournal(row.copy.path, isExplained) }) else null,
                        )
                        if (goBack != null) {
                            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                                GooseCoreActionPill(goBack, enabled = !state.savingKeptJournal, onClick = { state.goBackToKeptJournal(row.copy.path) })
                            }
                        }
                    }
                }}
            }
        }
        item(key = "whoop_import") {
            val bridge by viewModel.whoopBridgeState.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) { viewModel.refreshWhoopBridgeStats() }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null && transferAccess(context).canTransfer) viewModel.importWhoopHistory(uri)
            }
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("WHOOP archive", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                GooseCoreNavRow(
                    title = if (bridge.importing) "Importing history…" else "Import WHOOP archive",
                    subtitle = when {
                        bridge.importing -> "Importing your WHOOP export on this phone…"
                        bridge.importedWhoopCsvDays > 0 -> listOfNotNull(
                            "${bridge.importedWhoopCsvDays} imported days · ${bridge.storedWhoopWorkouts} workouts",
                            if (bridge.earliestDay != null && bridge.latestDay != null) "${bridge.earliestDay} – ${bridge.latestDay}" else null,
                        ).joinToString(" · ")
                        bridge.storedWhoopDays > 0 -> "${bridge.storedWhoopDays} days from the strap · no archive imported yet"
                        else -> "Your WHOOP .zip or .csv export, imported on this phone"
                    },
                    valueText = if (bridge.importing) "Busy" else "Import",
                    enabled = !bridge.importing,
                    onClick = if (!bridge.importing) ({ picker.launch(arrayOf("*/*")) }) else null,
                )
                // What came of it, with what could not be read of the file.
                bridge.lastSummary?.takeIf { !bridge.importing }?.let {
                    CoreText(it.message, role = GooseType.Caption, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                }
            }}
        }
        item(key = "vault") {
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("JSON vault", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                GooseCoreNavRow(
                    title = if (state.vaultBusy) "Working on the vault…" else "Export a vault",
                    subtitle = "The dose journal, trials and labs in one file. ${GooseFormatter.anyoneCanRead}",
                    valueText = if (state.vaultBusy) "Busy" else "JSON",
                    onClick = state.exportVault,
                )
                GooseCoreNavRow(
                    title = "Add a vault",
                    subtitle = "Adds what is not on this phone. Nothing that is here is replaced",
                    valueText = "Add",
                    enabled = !state.vaultBusy,
                    onClick = state.restoreVault,
                )
            }}
        }
        item(key = "acquisition") {
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("Acquisition record", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                GooseCoreNavRow(
                    title = if (state.acquisitionExporting) "Exporting acquisition record…" else "Export acquisition record",
                    subtitle = "Link ledger and 24 hours of heart rate and R-R, redacted",
                    valueText = if (state.acquisitionExporting) "Busy" else "ZIP",
                    onClick = state.exportAcquisition,
                )
            }}
        }
        item(key = "csv") {
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("CSV exports", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                CsvSummaryExport(
                    exporting = state.csvExporting,
                    includeDoses = state.includeDoses,
                    preview = state.dosePreview,
                    dosesAvailable = state.doseAvailability?.getOrNull(),
                    onIncludeDoses = state.onIncludeDoses,
                    onExport = state.exportCsv,
                )
                if (state.doseAvailability?.isFailure == true) {
                    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                        GooseCoreActionPill("Retry export options", onClick = state.retryDoseOptions)
                    }
                }
                GooseCoreNavRow(
                    title = if (state.provenanceCsvExporting) "Exporting ${GooseGlossary.RECOVERY} provenance CSV…" else "${GooseGlossary.RECOVERY} provenance CSV",
                    subtitle = "Inputs, baselines and sensitivities behind each night's score",
                    valueText = if (state.provenanceCsvExporting) "Busy" else "CSV",
                    onClick = state.exportProvenanceCsv,
                )
                GooseCoreNavRow(
                    title = if (state.stagedNightCsvExporting) "Exporting staged night CSV…" else "Staged night CSV",
                    subtitle = "Each night's stages, confidence, coverage and features",
                    valueText = if (state.stagedNightCsvExporting) "Busy" else "CSV",
                    onClick = state.exportStagedNightCsv,
                )
            }}
        }
        item(key = "folder_backup") {
            ScheduledFolderBackup()
        }
    }
}

@Composable
internal fun CsvSummaryExport(
    exporting: Boolean,
    includeDoses: Boolean,
    preview: Result<DoseCsvSnapshot>?,
    onIncludeDoses: (Boolean) -> Unit,
    onExport: (String?) -> Unit,
    dosesAvailable: Boolean? = preview?.getOrNull()?.hasEntries,
) {
    val snapshot = preview?.getOrNull()
    val selected = includeDoses && dosesAvailable != false
    val showOptions = dosesAvailable == true || (selected && preview?.isFailure == true)
    val canExport = !exporting && (!selected || snapshot?.hasEntries == true)
    GooseCoreNavRow(
        title = if (exporting) "Exporting CSV summary…" else "Export CSV summary",
        subtitle = if (selected && showOptions) "A zip of CSV files: cycles, sleeps and doses" else "A zip of CSV files: cycles and sleeps",
        valueText = if (exporting) "Busy" else "ZIP",
        enabled = canExport,
        onClick = if (canExport) ({ onExport(if (selected) snapshot?.digest else null) }) else null,
    )
    if (!showOptions) return
    var optionsOpen by rememberSaveable { mutableStateOf(false) }
    if (!optionsOpen && !selected) {
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
            GooseCoreActionPill("Export options", enabled = !exporting, onClick = { optionsOpen = true })
        }
    } else {
        GooseCoreSwitchRow(
            title = "Include doses",
            subtitle = when {
                !selected -> null
                snapshot != null -> snapshot.summary(Locale.getDefault())
                preview?.isFailure == true -> "Couldn’t read doses"
                else -> "Reading doses…"
            },
            checked = selected,
            enabled = !exporting,
            onCheckedChange = onIncludeDoses,
        )
    }
}
