package com.noop.ui.device

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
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
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.runCatchingCancellable
import com.noop.data.ExportPublicationResult
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionRows
import com.noop.ingest.DoseCsvSnapshot
import com.noop.ingest.WhoopCsvExporter
import com.noop.ui.AppViewModel
import com.noop.ui.glossary.GooseGlossary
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
        if (uri == null) {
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
            try {
                val (id, toS) = checkNotNull(request)
                val pubResult = withContext(Dispatchers.IO) {
                    val rows = object : AcquisitionRows {
                        override suspend fun hr(from: Long, to: Long, limit: Int) =
                            viewModel.repo.hrTimed(id, from, to, limit)
                        override suspend fun rr(from: Long, to: Long, limit: Int) =
                            viewModel.repo.rrTimed(id, from, to, limit)
                    }
                    runProductionAcquisitionExport(
                        context = context,
                        rows = rows,
                        toS = toS,
                        destination = SafExportPublicationDestination(context, uri),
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
                            "Exported · HR ${result.csv.hr} · ALT ${result.csv.hrAlt} · R-R ${result.csv.rr}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    ExportPublicationResult.PickerCancelled -> Unit
                    is ExportPublicationResult.Failed -> {
                        Toast.makeText(context, "Export failed", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, "Export failed", Toast.LENGTH_LONG).show()
            } finally {
                try {
                    if (!linearized.get()) withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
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
        if (uri == null) return@rememberLauncherForActivityResult
        csvExporting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    val csv = digest?.let { DoseCsvSnapshot.read(context).confirmedCsv(it) }
                    WhoopCsvExporter.exportZip(context, uri, viewModel.repo, viewModel.activeStrapId, csv)
                }
            }
            csvExporting = false
            result.fold(
                onSuccess = { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() },
                onFailure = { e ->
                    if (digest != null) refreshDosePreview++
                    Toast.makeText(context, "CSV export failed: ${e.message}", Toast.LENGTH_LONG).show()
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
        if (uri == null) return@rememberLauncherForActivityResult
        provenanceCsvExporting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val today = LocalDate.now()
                    val from = today.minusDays(399).toString()
                    val to = today.toString()
                    com.noop.core.CoreRead.open(context)
                    val rows = checkNotNull(com.noop.core.CoreChargeProvenance.forRange(from, to))
                    val csv = com.noop.analytics.ChargeProvenanceCsv.format(rows)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(csv.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Unable to open destination file")
                    rows.size
                }
            }
            provenanceCsvExporting = false
            result.fold(
                onSuccess = { count ->
                    Toast.makeText(context, "${GooseGlossary.RECOVERY} provenance CSV exported ($count nights)", Toast.LENGTH_LONG).show()
                },
                onFailure = {
                    scope.launch(Dispatchers.IO) {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                    }
                    Toast.makeText(context, "${GooseGlossary.RECOVERY} provenance CSV export failed", Toast.LENGTH_LONG).show()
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
        if (uri == null) return@rememberLauncherForActivityResult
        stagedNightCsvExporting = true
        scope.launch {
            var exported = false
            try {
                val count = withContext(Dispatchers.IO) {
                    val today = LocalDate.now()
                    val zone = java.time.ZoneId.systemDefault()
                    com.noop.core.CoreRead.open(context)
                    val nights = ArrayList<Pair<String, com.noop.core.CoreSleepEpochs.Night>>()
                    for (back in 0L until 30L) {
                        val dayKey = today.minusDays(back).toString()
                        val resp = com.noop.core.CoreSleepProvenance.epochsForDay(dayKey, includeFeatures = true)
                            ?: error("Unable to read staged nights")
                        resp.nights.forEach { nights.add(dayKey to it) }
                    }
                    require(nights.isNotEmpty()) { "No staged nights available" }
                    val csv = com.noop.analytics.SleepStagedCsv.format(nights, zone)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(csv.toByteArray(Charsets.UTF_8))
                    } ?: error("Unable to open destination file")
                    nights.size
                }
                exported = true
                Toast.makeText(context, "Staged Night CSV exported ($count nights)", Toast.LENGTH_LONG).show()
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, "Staged Night CSV export failed", Toast.LENGTH_LONG).show()
            } finally {
                if (!exported) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
                stagedNightCsvExporting = false
            }
        }
    }

    val biohackExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        vaultBusy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = BiohackStoreProvider.get(context).exportBackupJson()
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Unable to open destination file")
                    json.length
                }
            }
            vaultBusy = false
            result.fold(
                onSuccess = { bytes ->
                    Toast.makeText(context, "Biohack vault exported (${bytes / 1024 + 1} KB)", Toast.LENGTH_LONG).show()
                },
                onFailure = { e ->
                    Toast.makeText(context, "Biohack vault export failed: ${e.message}", Toast.LENGTH_LONG).show()
                },
            )
        }
    }

    val biohackRestoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        vaultBusy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = context.contentResolver.openInputStream(uri)?.use { input ->
                        input.bufferedReader(Charsets.UTF_8).readText()
                    } ?: error("Unable to read selected file")
                    BiohackStoreProvider.get(context).importBackupJson(json)
                }
            }
            vaultBusy = false
            result.fold(
                onSuccess = { summary ->
                    Toast.makeText(
                        context,
                        "Restored Biohack vault: ${summary.protocolCount} trials, ${summary.evidenceCount} evidence, " +
                            "${summary.biomarkerPanelCount} lab panels, ${summary.sailingCount} sailing sessions",
                        Toast.LENGTH_LONG,
                    ).show()
                },
                onFailure = { e ->
                    Toast.makeText(context, "Biohack vault restore rejected: ${e.message}", Toast.LENGTH_LONG).show()
                },
            )
        }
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
    )
}
