package com.noop.ui.device

import com.noop.biohack.journalNotReadWords
import com.noop.biohack.journalNotWrittenWords
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.JournalOutcome
import com.noop.biohack.JournalStep
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.stepDidNotWork
import com.noop.core.CoreBackup
import com.noop.core.CoreBiohack
import com.noop.core.runCatchingCancellable
import com.noop.data.ExportPublicationResult
import com.noop.data.GooseStoreGateway
import com.noop.data.ToolsAndMoreStore
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionRows
import com.noop.data.export.ChosenDocument
import com.noop.data.export.exportFailed
import com.noop.ingest.DoseCsvSnapshot
import com.noop.ingest.WhoopCsvExporter
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.glossary.GooseGlossary
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The export and restore actions of the Backup page with their busy flags; the page below only lays them out. */
internal class BackupExportState(
    val csvExporting: Boolean,
    val provenanceCsvExporting: Boolean,
    val stagedNightCsvExporting: Boolean,
    val vaultBusy: Boolean,
    val acquisitionExporting: Boolean,
    val includeDoses: Boolean,
    val onIncludeDoses: (Boolean) -> Unit,
    val dosePreview: Result<DoseCsvSnapshot>?,
    val doseAvailability: Result<Boolean>?,
    val retryDoseOptions: () -> Unit,
    val exportCsv: (doseDigest: String?) -> Unit,
    val exportProvenanceCsv: () -> Unit,
    val exportStagedNightCsv: () -> Unit,
    val exportVault: () -> Unit,
    val restoreVault: () -> Unit,
    val exportAcquisition: () -> Unit,
    val savingKeptJournal: Boolean,
    /** How many steps on a kept journal have ended, well or not. The page reads its list again after each of them. */
    val keptJournalSteps: Int,
    /**
     * Hands the user one of the kept journals ([com.noop.core.CoreBiohack.JournalCopy.path]), whole. When the page could not say yet who
     * can read it ([isExplained] is false), it saves nothing and only asks for the words again.
     */
    val saveKeptJournal: (path: String, isExplained: Boolean) -> Unit,
    /** Puts one of them in the place of the journal in use, once the user has said yes to what the core asks. */
    val goBackToKeptJournal: (path: String) -> Unit,
)

@Composable
internal fun rememberBackupExportState(viewModel: AppViewModel): BackupExportState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var csvExporting by remember { mutableStateOf(false) }
    var provenanceCsvExporting by remember { mutableStateOf(false) }
    var stagedNightCsvExporting by remember { mutableStateOf(false) }
    var vaultBusy by remember { mutableStateOf(false) }
    var acquisitionExporting by remember { mutableStateOf(false) }
    var pendingAcquisition by remember { mutableStateOf<Pair<String, Long>?>(null) }
    val acquisitionContract = remember { LocalCreateDocument("application/zip") }
    val acquisitionLauncher = rememberLauncherForActivityResult(acquisitionContract) { uri ->
        val request = pendingAcquisition
        pendingAcquisition = null
        if (uri == null || request == null || !transferAccess(context).canTransfer) {
            acquisitionExporting = false
            return@rememberLauncherForActivityResult
        }
        if (!runCatching { isLocalAcquisitionDocument(context, uri) }.getOrDefault(false)) {
            acquisitionExporting = false
            Toast.makeText(context, "Choose device storage to export", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        acquisitionExporting = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val linearized = AtomicBoolean(false)
            val destination = SafExportPublicationDestination(context, uri)
            try {
                val (id, toS) = request
                val pubResult = withContext(Dispatchers.IO) {
                    val rows = object : AcquisitionRows {
                        override suspend fun hr(from: Long, to: Long, limit: Int) =
                            ToolsAndMoreStore.readRepoHrTimed(viewModel.repoHandle, id, from, to, limit)
                        override suspend fun rr(from: Long, to: Long, limit: Int) =
                            ToolsAndMoreStore.readRepoRrTimed(viewModel.repoHandle, id, from, to, limit)
                    }
                    runProductionAcquisitionExport(
                        context = context,
                        rows = rows,
                        toS = toS,
                        destination = destination,
                        linkLedger = viewModel.ble.diagnosticLinkLedger,
                        offloadLedger = viewModel.ble.historyOffloadLedger,
                        awaitLinkWrites = { viewModel.ble.awaitDiagnosticWrites() },
                        activeLinkSnapshot = { viewModel.ble.activeLinkLedgerSnapshot() },
                        afterLinearizationHook = { linearized.set(true) },
                    )
                }
                when (pubResult) {
                    is ExportPublicationResult.Published -> {
                        linearized.set(true)
                        val result = pubResult.artifactResult
                        Toast.makeText(
                            context,
                            "Exported · HR ${result.csv.hr} · ALT ${result.csv.hrAlt} · R-R ${result.csv.rr}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    is ExportPublicationResult.PublishedWithIncompleteReceipts -> {
                        linearized.set(true)
                        val result = pubResult.artifactResult
                        Toast.makeText(
                            context,
                            "Exported · HR ${result.csv.hr} · ALT ${result.csv.hrAlt} · R-R ${result.csv.rr}. Some local export receipts were not saved.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    ExportPublicationResult.PickerCancelled -> Unit
                    is ExportPublicationResult.Failed -> {
                        Toast.makeText(context, exportFailed("Export failed", destination.lost), Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, exportFailed("Export failed", destination.lost), Toast.LENGTH_LONG).show()
            } finally {
                try {
                    withContext(NonCancellable + Dispatchers.IO) {
                        if (!linearized.get()) destination.deletePartialOnFailure()
                        destination.close()
                    }
                } finally {
                    acquisitionExporting = false
                }
            }
        }
    }

    var includeDoses by rememberSaveable { mutableStateOf(false) }
    var requestedDoseDigest by rememberSaveable { mutableStateOf<String?>(null) }
    var refreshDosePreview by remember { mutableIntStateOf(0) }
    val journalGeneration by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var doseAvailability by remember(journalGeneration) { mutableStateOf<Result<Boolean>?>(null) }
    var dosePreview by remember(includeDoses, journalGeneration, refreshDosePreview) {
        mutableStateOf<Result<DoseCsvSnapshot>?>(null)
    }
    LaunchedEffect(includeDoses, journalGeneration, refreshDosePreview) {
        val availability = if (includeDoses) {
            val preview = runCatchingCancellable { DoseCsvSnapshot.read(context) }
            dosePreview = preview
            preview.map { it.hasEntries }
        } else {
            runCatchingCancellable { DoseCsvSnapshot.hasDoses(context) }
        }
        doseAvailability = availability
        if (availability.getOrNull() == false) includeDoses = false
    }
    val csvExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val digest = requestedDoseDigest
        requestedDoseDigest = null
        if (uri == null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        csvExporting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    ChosenDocument(context, uri).make {
                        val csv = digest?.let { DoseCsvSnapshot.read(context).confirmedCsv(it) }
                        val made = ToolsAndMoreStore.exportWhoopCsvZip(viewModel.repoHandle, viewModel.activeStrapId, csv)
                        made.zip to made.summary
                    }
                }
            }
            csvExporting = false
            result.fold(
                onSuccess = { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() },
                onFailure = { e ->
                    if (digest != null) refreshDosePreview++
                    Toast.makeText(context, exportFailed(listOfNotNull("CSV export failed", journalNotReadWords(e)).joinToString(". "), e), Toast.LENGTH_LONG).show()
                },
            )
        }
    }

    val provenanceCsvContract = remember {
        object : ActivityResultContracts.CreateDocument("text/csv") {
            override fun createIntent(context: Context, input: String): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val provenanceCsvLauncher = rememberLauncherForActivityResult(provenanceCsvContract) { uri ->
        if (uri == null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        provenanceCsvExporting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    val today = LocalDate.now()
                    val from = today.minusDays(399).toString()
                    val to = today.toString()
                    ChosenDocument(context, uri).make {
                        val (rowCount, csv) = ToolsAndMoreStore.exportChargeProvenanceCsv(context, from, to)
                        csv.toByteArray(Charsets.UTF_8) to rowCount
                    }
                }
            }
            provenanceCsvExporting = false
            result.fold(
                onSuccess = { count ->
                    Toast.makeText(context, "${GooseGlossary.RECOVERY} provenance CSV exported ($count nights)", Toast.LENGTH_LONG).show()
                },
                onFailure = { e ->
                    Toast.makeText(context, exportFailed("${GooseGlossary.RECOVERY} provenance CSV export failed", e), Toast.LENGTH_LONG).show()
                },
            )
        }
    }

    val stagedNightCsvContract = remember {
        object : ActivityResultContracts.CreateDocument("text/csv") {
            override fun createIntent(context: Context, input: String): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val stagedNightCsvLauncher = rememberLauncherForActivityResult(stagedNightCsvContract) { uri ->
        if (uri == null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        stagedNightCsvExporting = true
        scope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    val zone = ZoneId.systemDefault()
                    val today = LocalDate.now(zone)
                    ChosenDocument(context, uri).make {
                        val (nightCount, csv) = ToolsAndMoreStore.exportStagedNightsCsv(context, today, zone)
                        csv.toByteArray(Charsets.UTF_8) to nightCount
                    }
                }
                Toast.makeText(context, "Staged Night CSV exported ($count nights)", Toast.LENGTH_LONG).show()
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, exportFailed("Staged Night CSV export failed", e), Toast.LENGTH_LONG).show()
            } finally {
                stagedNightCsvExporting = false
            }
        }
    }

    val biohackExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        vaultBusy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    ChosenDocument(context, uri).make {
                        CoreBackup.exportVaultViaCore(context).let { it.json.toByteArray(Charsets.UTF_8) to it.said }
                    }
                }
            }
            vaultBusy = false
            result.fold(
                onSuccess = { said -> Toast.makeText(context, said, Toast.LENGTH_LONG).show() },
                onFailure = { e ->
                    Toast.makeText(context, exportFailed(listOfNotNull("Vault not saved", journalNotReadWords(e)).joinToString(". "), e), Toast.LENGTH_LONG).show()
                },
            )
        }
    }

    // The vault that was picked, and what the core asks before it is added.
    var pendingVault by remember { mutableStateOf<Pair<String, CoreBiohack.VaultOffer>?>(null) }

    val biohackRestoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || !transferAccess(context).canTransfer) return@rememberLauncherForActivityResult
        vaultBusy = true
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    val json = CoreBackup.openChosen(context, uri)?.use { input ->
                        input.bufferedReader(Charsets.UTF_8).readText()
                    } ?: error("Unable to read selected file")
                    json to CoreBackup.vaultOffer(json)
                }
            }
            vaultBusy = false
            loaded.fold(
                onSuccess = { pendingVault = it },
                onFailure = { e ->
                    Toast.makeText(context, "Vault not opened. ${journalNotReadWords(e) ?: "This file could not be read as a vault"}", Toast.LENGTH_LONG).show()
                },
            )
        }
    }

    pendingVault?.let { (json, offer) ->
        GooseConfirmModal(
            title = offer.title,
            message = offer.message,
            confirmLabel = offer.confirm,
            dismissLabel = offer.cancel,
            onConfirm = {
                if (pendingVault?.second !== offer || !transferAccess(context).canTransfer) return@GooseConfirmModal
                pendingVault = null
                vaultBusy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            CoreBackup.importVaultViaCore(context, json).also {
                                com.noop.biohack.BiohackMutationSignal.noteCommitted()
                                com.noop.data.JournalStore.noteDoseJournalChanged()
                            }
                        }
                    }
                    vaultBusy = false
                    result.fold(
                        onSuccess = { summary -> Toast.makeText(context, summary.said, Toast.LENGTH_LONG).show() },
                        onFailure = { e ->
                            Toast.makeText(context, "Vault not added. " +
                                if (e is com.noop.biohack.BiohackBackupException) "This file is not a whole vault" else journalNotWrittenWords(e), Toast.LENGTH_LONG).show()
                        },
                    )
                }
            },
            onDismiss = { pendingVault = null },
        )
    }

    // A kept journal goes out by the same way as one that does not open, and with the core's words for it ([JournalStep.Save]).
    var savingKeptJournal by remember { mutableStateOf(false) }
    var keptJournalSteps by remember { mutableIntStateOf(0) }
    var keptJournalToSave by rememberSaveable { mutableStateOf<String?>(null) }
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    fun keptJournalStep(step: JournalStep, next: (JournalOutcome) -> Unit) {
        if (savingKeptJournal || !transferAccess(context).canTransfer) return
        savingKeptJournal = true
        scope.launch {
            try {
                next(GooseStoreGateway.journalWayOut(context, step))
            } finally {
                savingKeptJournal = false
                keptJournalSteps++
            }
        }
    }
    val keptJournalLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val path = keptJournalToSave
        keptJournalToSave = null
        if (uri != null && path != null) {
            keptJournalStep(JournalStep.Save(uri, kept = path)) { (it as? JournalOutcome.Said)?.let { said -> say(said.text) } }
        }
    }

    var goBackOffer by remember { mutableStateOf<JournalOutcome.Offer?>(null) }
    var wentBack by remember { mutableStateOf<CoreBiohack.JournalRestoreDone?>(null) }
    goBackOffer?.let { checked ->
        val offer = checked.offer
        fun answer(step: JournalStep) {
            if (goBackOffer !== checked) return
            goBackOffer = null
            keptJournalStep(step) { outcome ->
                // Neither: no was said, or the journal that is there now does not open, and its card stands in place of the app.
                (outcome as? JournalOutcome.Said)?.let { say(it.text) }
                wentBack = (outcome as? JournalOutcome.Restored)?.done
            }
        }
        GooseConfirmModal(
            title = offer.title, message = offer.message, confirmLabel = offer.confirm, dismissLabel = offer.cancel,
            onConfirm = { answer(JournalStep.Restore(checked)) }, onDismiss = { answer(JournalStep.Cancel(checked)) },
        )
    }
    wentBack?.let { done ->
        GooseConfirmModal(
            title = done.title, message = done.message, confirmLabel = done.goOn, dismissLabel = "",
            onConfirm = { wentBack = null }, onDismiss = { wentBack = null },
        )
    }

    return BackupExportState(
        csvExporting = csvExporting, provenanceCsvExporting = provenanceCsvExporting, stagedNightCsvExporting = stagedNightCsvExporting,
        vaultBusy = vaultBusy, acquisitionExporting = acquisitionExporting, includeDoses = includeDoses, onIncludeDoses = { includeDoses = it },
        dosePreview = dosePreview, doseAvailability = doseAvailability, retryDoseOptions = { refreshDosePreview++ },
        exportCsv = { digest ->
            requestedDoseDigest = digest
            csvExportLauncher.launch("goose-export-${LocalDate.now()}.zip")
        },
        exportProvenanceCsv = { if (!provenanceCsvExporting) provenanceCsvLauncher.launch("goose-charge-provenance-${LocalDate.now()}.csv") },
        exportStagedNightCsv = { if (!stagedNightCsvExporting) stagedNightCsvLauncher.launch("goose-staged-nights-${LocalDate.now()}.csv") },
        exportVault = { if (!vaultBusy) biohackExportLauncher.launch("goose-biohack-vault-${LocalDate.now()}.json") },
        restoreVault = { if (!vaultBusy) biohackRestoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
        exportAcquisition = {
            if (!acquisitionExporting) {
                val id = viewModel.activeStrapIdFlow.value
                if (id.isNullOrBlank()) {
                    Toast.makeText(context, "Select a strap before exporting", Toast.LENGTH_LONG).show()
                } else {
                    val nowMs = System.currentTimeMillis()
                    pendingAcquisition = id to Math.floorDiv(nowMs, 1_000L)
                    acquisitionExporting = true
                    try {
                        acquisitionLauncher.launch(AcquisitionExport.fileName(nowMs))
                    } catch (_: Exception) {
                        pendingAcquisition = null
                        acquisitionExporting = false
                        Toast.makeText(context, "Export failed", Toast.LENGTH_LONG).show()
                    }
                }
            }
        },
        savingKeptJournal = savingKeptJournal, keptJournalSteps = keptJournalSteps,
        goBackToKeptJournal = { path ->
            keptJournalStep(JournalStep.CheckKept(path)) { answer ->
                goBackOffer = answer as? JournalOutcome.Offer
                (answer as? JournalOutcome.Said)?.let { say(it.text) }
            }
        },
        saveKeptJournal = { path, isExplained ->
            keptJournalStep(JournalStep.AskAboutKept(path)) { answer ->
                when {
                    answer is JournalOutcome.Said -> say(answer.text)
                    answer !is JournalOutcome.ToSave || !isExplained -> Unit // the page reads its list again now, with the words
                    // Its 30 days ended while the page was open. Nobody is asked where to save it, and the list goes on without it.
                    !answer.files.has(File(path)) -> say(GooseFormatter.stepDidNotWork)
                    else -> try {
                        keptJournalToSave = path
                        keptJournalLauncher.launch(answer.files.archiveName)
                    } catch (_: ActivityNotFoundException) {
                        // A phone without the system's file screen.
                        keptJournalToSave = null
                        say(answer.files.notSaved)
                    }
                }
            }
        },
    )
}
