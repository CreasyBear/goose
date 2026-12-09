package com.noop.ui.device

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import com.noop.ingest.DoseCsvSnapshot
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.glossary.GooseGlossary
import java.util.Locale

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
    val tokens = GooseTheme.tokens
    val state = rememberBackupExportState(viewModel)
    val backup = rememberGooseBackupActions()
    var failedRestore by remember { mutableStateOf(com.noop.core.DoseArchive.failedRestoreNote(context)) }

    GoosePageShell(title = "Backup & export", subtitle = "Everything stays on this phone", onBack = onBack) {
        failedRestore?.let { note ->
            item(key = "failed_restore") {
                GooseStatusStrip(
                    title = "Restore did not finish", detail = note, detailMaxLines = 3, dotColor = tokens.signalWarning,
                    actionLabel = "Dismiss",
                    onAction = {
                        com.noop.core.DoseArchive.clearFailedRestoreNote(context)
                        failedRestore = null
                    },
                )
            }
        }
        item(key = "full_backup") {
            GooseSection(title = "Encrypted local backup") {
                GooseRecordRow(
                    title = "Export encrypted local backup", subtitle = "All your data, the biohack vault and your settings in one file",
                    subtitleMaxLines = 2, trailingText = "Export", showChevron = false, onClick = backup.export,
                )
                GooseHairlineDivider()
                GooseRecordRow(
                    title = "Restore encrypted local backup", subtitle = "Checks a saved backup, restores it, then restarts the app",
                    subtitleMaxLines = 2, trailingText = "Restore", showChevron = false, onClick = backup.import,
                )
            }
        }
        item(key = "whoop_import") {
            // H27: the WHOOP archive import sits beside the backup it complements, not in Settings.
            val bridge by viewModel.whoopBridgeState.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) { viewModel.refreshWhoopBridgeStats() }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) viewModel.importWhoopHistory(uri)
            }
            GooseSection(title = "WHOOP archive") {
                GooseRecordRow(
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
                    subtitleMaxLines = 2,
                    trailingText = if (bridge.importing) "Busy" else "Import",
                    showChevron = false,
                    onClick = if (!bridge.importing) ({ picker.launch(arrayOf("*/*")) }) else null,
                )
            }
        }
        item(key = "vault") {
            GooseSection(title = "Biohack vault") {
                GooseRecordRow(
                    title = if (state.vaultBusy) "Working on the biohack vault…" else "Export biohack vault",
                    subtitle = "A checksum-verified file of trials, logs and labs",
                    trailingText = if (state.vaultBusy) "Busy" else "JSON", showChevron = false, onClick = state.exportVault,
                )
                GooseHairlineDivider()
                GooseRecordRow(
                    title = "Restore biohack vault", subtitle = "Checksum-verified restore from a file",
                    trailingText = "Restore", showChevron = false, onClick = state.restoreVault,
                )
            }
        }
        item(key = "acquisition") {
            GooseSection(title = "Acquisition record") {
                GooseRecordRow(
                    title = if (state.acquisitionExporting) "Exporting acquisition record…" else "Export acquisition record",
                    subtitle = "Link ledger and 24 hours of heart rate and R-R, redacted",
                    subtitleMaxLines = 2,
                    trailingText = if (state.acquisitionExporting) "Busy" else "ZIP", showChevron = false, onClick = state.exportAcquisition,
                )
            }
        }
        item(key = "csv") {
            GooseSection(title = "CSV exports") {
                CsvSummaryExport(
                    exporting = state.csvExporting,
                    includeDoses = state.includeDoses,
                    preview = state.dosePreview,
                    dosesAvailable = state.doseAvailability?.getOrNull(),
                    onIncludeDoses = state.onIncludeDoses,
                    onExport = state.exportCsv,
                )
                if (state.doseAvailability?.isFailure == true) GooseGhostButton(text = "Retry export options", onClick = state.retryDoseOptions)
                GooseHairlineDivider()
                GooseRecordRow(
                    title = if (state.provenanceCsvExporting) "Exporting ${GooseGlossary.RECOVERY} provenance CSV…" else "${GooseGlossary.RECOVERY} provenance CSV",
                    subtitle = "Inputs, baselines and sensitivities behind each night's score",
                    subtitleMaxLines = 2,
                    trailingText = if (state.provenanceCsvExporting) "Busy" else "CSV", showChevron = false, onClick = state.exportProvenanceCsv,
                )
                GooseHairlineDivider()
                GooseRecordRow(
                    title = if (state.stagedNightCsvExporting) "Exporting staged night CSV…" else "Staged night CSV",
                    subtitle = "Each night's stages, confidence, coverage and features",
                    subtitleMaxLines = 2,
                    trailingText = if (state.stagedNightCsvExporting) "Busy" else "CSV", showChevron = false, onClick = state.exportStagedNightCsv,
                )
            }
        }
        item(key = "folder_backup") { ScheduledFolderBackup() }
    }
}

/**
 * The CSV summary export, with the option to include doses once there are doses to include. With doses selected the
 * export waits for the dose preview, so the file never silently omits them.
 */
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
    GooseRecordRow(
        title = if (exporting) "Exporting CSV summary…" else "Export CSV summary",
        subtitle = if (selected && showOptions) "A zip of CSV files: cycles, sleeps and doses" else "A zip of CSV files: cycles and sleeps",
        trailingText = if (exporting) "Busy" else "ZIP",
        showChevron = false,
        onClick = if (canExport) ({ onExport(if (selected) snapshot?.digest else null) }) else null,
    )
    if (!showOptions) return
    var optionsOpen by rememberSaveable { mutableStateOf(false) }
    if (!optionsOpen && !selected) {
        GooseGhostButton(text = "Export options", enabled = !exporting, onClick = { optionsOpen = true })
    } else {
        GooseSwitchRow(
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
            modifier = Modifier.toggleable(value = selected, enabled = !exporting, role = Role.Switch, onValueChange = onIncludeDoses),
        )
    }
}
