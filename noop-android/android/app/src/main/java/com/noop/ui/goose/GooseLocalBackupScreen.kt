package com.noop.ui.goose

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.BuildConfig
import com.noop.biohack.BiohackStoreProvider
import com.noop.ble.ledger.LinkLedgerDb
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkLedgerStore
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.offload.HistoryOffloadLedger
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.core.CoreBackup
import com.noop.data.DataBackup
import com.noop.data.ExportPublicationDestination
import com.noop.data.ExportPublicationResult
import com.noop.data.ExportPublicationTarget
import com.noop.data.PruningCoverageRecord
import com.noop.data.SqliteStorageLifecycle
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionExportResult
import com.noop.data.export.AcquisitionExportSnapshot
import com.noop.data.export.AcquisitionRows
import com.noop.ingest.WhoopCsvExporter
import com.noop.ui.AppViewModel
import com.noop.ui.BackupSync
import com.noop.ui.BackupSyncPrefs
import com.noop.ui.ClockPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

// =============================================================================
// 4. LOCAL BACKUP & EXPORT — HAIRLINE INSTRUMENT SECTIONS (ALL 4 VAULTS INTACT)
// =============================================================================

@Composable
fun GooseLocalBackupScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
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

    val csvExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        csvExporting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { WhoopCsvExporter.exportZip(context, uri, viewModel.repo, viewModel.activeStrapId) }
            }
            csvExporting = false
            result.fold(
                onSuccess = { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() },
                onFailure = { e -> Toast.makeText(context, "CSV export failed: ${e.message}", Toast.LENGTH_LONG).show() },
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
                    Toast.makeText(context, "Charge Provenance CSV exported ($count nights)", Toast.LENGTH_LONG).show()
                },
                onFailure = {
                    scope.launch(Dispatchers.IO) {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                    }
                    Toast.makeText(context, "Charge Provenance CSV export failed", Toast.LENGTH_LONG).show()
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

    val backup = rememberGooseBackupActions()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(GooseTheme.tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Local Backup & Export",
            subtitle = "100% OFFLINE · LOCAL STORAGE",
            onBack = onBack,
            instrumentMode = true,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                val tokens = GooseTheme.tokens
                GooseInstrumentPanel(
                    title = "WHOLE-STORE ARCHIVE (.NOOPBAK)",
                    trailing = "FULL SNAPSHOT",
                ) {
                    GooseHairlineRow(
                        icon = Icons.Rounded.Download,
                        iconTint = tokens.contentPrimary,
                        title = "Export Local Backup (.noopbak)",
                        subtitle = "Core SQLite, Biohack Vault & Goose preferences",
                        trailingText = "EXPORT",
                        trailingColor = tokens.contentSecondary,
                        onClick = backup.export,
                    )
                    GooseHairlineDivider()
                    GooseHairlineRow(
                        icon = Icons.Rounded.Restore,
                        iconTint = tokens.contentSecondary,
                        title = "Restore from Local Backup (.noopbak)",
                        subtitle = "Verify & restore a saved .noopbak archive (restarts app)",
                        trailingText = "RESTORE",
                        trailingColor = tokens.contentTertiary,
                        onClick = backup.import,
                    )
                }

                Spacer(Modifier.height(10.dp))

                GooseInstrumentPanel(
                    title = "BIOHACK VAULT (.JSON)",
                    trailing = "SHA-256 VERIFIED",
                ) {
                    GooseHairlineRow(
                        icon = Icons.Rounded.Science,
                        iconTint = tokens.contentSecondary,
                        title = if (vaultBusy) "Working on Biohack Vault…" else "Export Biohack Vault (.json)",
                        subtitle = "Verified snapshot of trials, logs & labs",
                        trailingText = if (vaultBusy) "BUSY" else ".JSON",
                        trailingColor = if (vaultBusy) tokens.signalStrain else tokens.contentSecondary,
                        onClick = {
                            if (!vaultBusy) {
                                biohackExportLauncher.launch("goose-biohack-vault-${LocalDate.now()}.json")
                            }
                        },
                    )
                    GooseHairlineDivider()
                    GooseHairlineRow(
                        icon = Icons.Rounded.Restore,
                        iconTint = tokens.contentSecondary,
                        title = "Restore Biohack Vault (.json)",
                        subtitle = "Checksum-verified offline restore",
                        trailingText = "RESTORE",
                        trailingColor = tokens.contentTertiary,
                        onClick = {
                            if (!vaultBusy) {
                                biohackRestoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                            }
                        },
                    )
                }

                Spacer(Modifier.height(10.dp))

                GooseInstrumentPanel(
                    title = "ACQUISITION RECORD (.ZIP)",
                    trailing = "REDACTED",
                ) {
                    GooseHairlineRow(
                        icon = Icons.Rounded.Download,
                        iconTint = tokens.contentSecondary,
                        title = if (acquisitionExporting) "Exporting Acquisition Record…" else "Export Acquisition Record (.zip)",
                        subtitle = "Ledger JSON · 24 h HR & R-R CSV · ts_source",
                        trailingText = if (acquisitionExporting) "BUSY" else ".ZIP",
                        trailingColor = if (acquisitionExporting) tokens.signalStrain else tokens.contentSecondary,
                        onClick = {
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

                Spacer(Modifier.height(10.dp))

                GooseInstrumentPanel(
                    title = "PORTABLE CSV EXPORTS",
                    trailing = "OFFLINE",
                ) {
                    GooseHairlineRow(
                        icon = Icons.Rounded.Storage,
                        iconTint = tokens.contentSecondary,
                        title = if (csvExporting) "Exporting WHOOP-Format CSV…" else "Export WHOOP-Format CSV (.zip)",
                        subtitle = "Portable CSV archive of cycles & sleeps",
                        trailingText = if (csvExporting) "BUSY" else ".ZIP",
                        trailingColor = if (csvExporting) tokens.signalStrain else tokens.contentSecondary,
                        onClick = {
                            if (!csvExporting) {
                                csvExportLauncher.launch("goose-export-${LocalDate.now()}.zip")
                            }
                        },
                    )
                    GooseHairlineDivider()
                    GooseHairlineRow(
                        icon = Icons.Rounded.Download,
                        iconTint = tokens.contentSecondary,
                        title = if (provenanceCsvExporting) "Exporting Charge Provenance CSV…" else "Charge Provenance CSV",
                        subtitle = "Versioned inputs, baselines, ±1σ sensitivities & shadow σ",
                        trailingText = if (provenanceCsvExporting) "BUSY" else ".CSV",
                        trailingColor = if (provenanceCsvExporting) tokens.signalStrain else tokens.contentSecondary,
                        onClick = {
                            if (!provenanceCsvExporting) {
                                provenanceCsvLauncher.launch("goose-charge-provenance-${LocalDate.now()}.csv")
                            }
                        },
                    )
                    GooseHairlineDivider()
                    GooseHairlineRow(
                        icon = Icons.Rounded.Download,
                        iconTint = tokens.contentSecondary,
                        title = if (stagedNightCsvExporting) "Exporting Staged Night CSV…" else "Staged Night CSV",
                        subtitle = "Epoch stage, confidence, coverage state & features",
                        trailingText = if (stagedNightCsvExporting) "BUSY" else ".CSV",
                        trailingColor = if (stagedNightCsvExporting) tokens.signalStrain else tokens.contentSecondary,
                        onClick = {
                            if (!stagedNightCsvExporting) {
                                stagedNightCsvLauncher.launch("goose-staged-nights-${LocalDate.now()}.csv")
                            }
                        },
                    )
                }

                Spacer(Modifier.height(10.dp))

                GooseScheduledFolderBackupPanel()

                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

internal val GOOSE_FOLDER_KEEP_OPTIONS = listOf(1, 3, 5, 7, 10, 14)

internal val GOOSE_RESTORE_MIME_TYPES = arrayOf(
    "application/octet-stream",
    "application/zip",
    "application/x-sqlite3",
)

internal fun gooseFolderLabel(treeUri: Uri?): String {
    val seg = treeUri?.lastPathSegment ?: return "No folder selected"
    return seg.substringAfterLast(':').ifBlank { seg }
}

@Composable
private fun GooseScheduledFolderBackupPanel() {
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
                val result = withContext(Dispatchers.IO) { DataBackup.importFrom(context, uri) }
                when (result) {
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

    val pickFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        BackupSyncPrefs.setTreeUri(context, uri)
        treeUri = uri
        runCatching { BackupSync.reschedule(context) }
    }

    val pickRestoreFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        pendingRestore = "selected backup file" to uri
    }

    val stale = autoEnabled && treeUri != null && lastMs > 0L &&
        BackupSync.isBackupStale(lastMs, System.currentTimeMillis())

    val panelBadge = when {
        busy -> "BUSY"
        stale -> "STALE"
        autoEnabled && treeUri != null -> "DAILY ON"
        treeUri != null -> "READY"
        else -> "UNSET"
    }
    val panelBadgeColor = when {
        busy -> tokens.signalStrain
        stale -> tokens.signalWarning
        autoEnabled && treeUri != null -> tokens.signalRecoveryHigh
        else -> tokens.contentTertiary
    }

    GooseInstrumentPanel(
        title = "SCHEDULED FOLDER BACKUP",
        trailing = panelBadge,
        trailingColor = panelBadgeColor,
    ) {
        GooseHairlineRow(
            icon = Icons.Rounded.FolderOpen,
            iconTint = if (treeUri != null) tokens.contentPrimary else tokens.contentSecondary,
            title = if (treeUri == null) "Choose Backup Folder" else "Change Backup Folder",
            subtitle = gooseFolderLabel(treeUri),
            trailingText = if (treeUri == null) "PICK" else "CHANGE",
            trailingColor = tokens.contentSecondary,
            onClick = { if (!busy) pickFolderLauncher.launch(null) },
        )
        Text(
            text = "Writes unencrypted .noopbak archives into the selected folder.",
            style = GooseType.Caption.copy(color = tokens.contentTertiary),
        )
        Spacer(Modifier.height(8.dp))
        GooseHairlineDivider()

        // Daily auto-backup switch
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Daily auto-backup",
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary, fontSize = 14.sp),
                )
                Text(
                    text = "Keeps the newest $keepCount dated .noopbak snapshots",
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = autoEnabled,
                enabled = treeUri != null && !busy,
                onCheckedChange = { want ->
                    autoEnabled = want
                    BackupSyncPrefs.setAutoEnabled(context, want)
                    runCatching { BackupSync.reschedule(context) }
                },
                colors = gooseSwitchColors(),
            )
        }
        GooseHairlineDivider()

        // Keep-count retention chips
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "RETENTION",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = "Keep last $keepCount",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                GOOSE_FOLDER_KEEP_OPTIONS.forEach { count ->
                    val selected = count == keepCount
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .clip(GooseShapes.Card)
                            .background(if (selected) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                            .goosePressable(enabled = treeUri != null && !busy, pressedScale = 0.95f) {
                                keepCount = count
                                BackupSyncPrefs.setKeepCount(context, count)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = count.toString(),
                            style = GooseType.MonoLabel.copy(
                                color = if (selected) tokens.contentOnActionPrimary else tokens.contentSecondary,
                                fontSize = 11.sp,
                            ),
                        )
                    }
                }
            }
        }
        GooseHairlineDivider()

        // Daily schedule time
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .goosePressable(enabled = treeUri != null && !busy, pressedScale = 0.985f) {
                    showTimePicker = true
                }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Daily schedule time",
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary, fontSize = 14.sp),
                )
                Text(
                    text = if (lastMs > 0L) {
                        "Last backup: ${DateUtils.getRelativeTimeSpanString(lastMs)}"
                    } else {
                        "No folder snapshot written yet"
                    },
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                )
            }
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = GooseSleepPlannerLogic.formatClockMinutes(backupMinute, use24Hour),
                    style = GooseType.MonoValue.copy(
                        color = if (treeUri != null) tokens.contentPrimary else tokens.contentTertiary,
                    ),
                )
            }
        }

        if (stale) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Auto-backup has not succeeded in over 3 days. Re-select folder or run a manual backup.",
                style = GooseType.Caption.copy(color = tokens.signalWarning),
            )
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GoosePrimaryButton(
                text = if (busy) "Working…" else "Back Up Now",
                enabled = treeUri != null && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            val ok = withContext(Dispatchers.IO) { BackupSync.backupNow(context) }
                            lastMs = BackupSyncPrefs.lastBackupMs(context)
                            Toast.makeText(
                                context,
                                if (ok) "Snapshot written to folder." else "Folder backup failed. Re-pick folder.",
                                Toast.LENGTH_LONG,
                            ).show()
                        } finally {
                            busy = false
                        }
                    }
                },
                modifier = Modifier.weight(1f),
            )
            GooseGhostButton(
                text = "Restore Snapshot",
                enabled = !busy,
                onClick = {
                    val tree = treeUri
                    if (tree == null) {
                        pickRestoreFileLauncher.launch(GOOSE_RESTORE_MIME_TYPES)
                    } else {
                        busy = true
                        scope.launch {
                            val found = try {
                                withContext(Dispatchers.IO) {
                                    runCatching { BackupSync.listSnapshotDocs(context, tree) }
                                        .getOrDefault(emptyList())
                                }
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
                modifier = Modifier.weight(1f),
            )
        }
    }

    if (showTimePicker) {
        GooseTimePickerDialog(
            title = "Daily Backup Time",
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
        AlertDialog(
            onDismissRequest = { showSnapshotPicker = false },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Restore Folder Snapshot", style = GooseType.CardTitle) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Newest first. Restoring replaces all current local data.",
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                    Spacer(Modifier.height(6.dp))
                    snapshots.forEach { snap ->
                        val whenLabel = if (snap.timeMs > 0L) {
                            DateUtils.getRelativeTimeSpanString(snap.timeMs).toString()
                        } else {
                            snap.name
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(GooseShapes.Card)
                                .goosePressable(pressedScale = 0.985f) {
                                    showSnapshotPicker = false
                                    val label = if (snap.timeMs > 0L) "backup from $whenLabel" else snap.name
                                    pendingRestore = label to snap.uri
                                }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = whenLabel,
                                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                            )
                            Text(
                                text = snap.name,
                                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSnapshotPicker = false }) {
                    Text("Cancel", color = tokens.contentTertiary)
                }
            },
        )
    }

    pendingRestore?.let { (label, uri) ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Replace Current Data?", style = GooseType.CardTitle) },
            text = {
                Text(
                    text = "Replace all current local data with $label? Goose will restart after restoring.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRestore = null
                        runFolderRestore(uri)
                    },
                ) {
                    Text("Replace", color = tokens.signalRecoveryLow, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) {
                    Text("Cancel", color = tokens.contentTertiary)
                }
            },
        )
    }

    restoreFailure?.let { msg ->
        AlertDialog(
            onDismissRequest = { restoreFailure = null },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Restore Failed", style = GooseType.CardTitle) },
            text = { Text(msg, style = GooseType.Body) },
            confirmButton = {
                TextButton(onClick = { restoreFailure = null }) {
                    Text("OK", color = tokens.contentPrimary)
                }
            },
        )
    }
}

internal fun isLocalAcquisitionDocument(context: Context, uri: Uri): Boolean {
    val packageName = when (uri.authority) {
        "com.android.externalstorage.documents" -> "com.android.externalstorage"
        "com.android.providers.downloads.documents" -> "com.android.providers.downloads"
        else -> return false
    }
    if (uri.scheme != "content" || !DocumentsContract.isDocumentUri(context, uri)) return false
    val provider = context.packageManager.resolveContentProvider(uri.authority.orEmpty(), 0) ?: return false
    return provider.packageName == packageName &&
        (provider.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
}

internal const val ACQUISITION_EXPORT_OFFLOAD_LIMIT: Int = 200

/**
 * Production Android SAF destination implementing mandatory durable file-descriptor sync
 * (`ParcelFileDescriptor.fileDescriptor.sync()`) prior to receipt linearization.
 */
internal class SafExportPublicationDestination(
    private val context: Context,
    private val uri: Uri,
) : ExportPublicationDestination {
    override fun openTarget(): ExportPublicationTarget {
        val pfd = context.contentResolver.openFileDescriptor(uri, "wt")
            ?: error("Acquisition export destination unavailable")
        val fos = FileOutputStream(pfd.fileDescriptor)
        return object : ExportPublicationTarget {
            override val outputStream: OutputStream = fos

            override fun commitDurable() {
                fos.flush()
                pfd.fileDescriptor.sync()
            }

            override fun close() {
                var firstErr: Throwable? = null
                try {
                    fos.close()
                } catch (t: Throwable) {
                    firstErr = t
                }
                try {
                    pfd.close()
                } catch (t: Throwable) {
                    if (firstErr == null) firstErr = t else firstErr.addSuppressed(t)
                }
                if (firstErr != null) throw firstErr
            }
        }
    }

    override fun deletePartialOnFailure() {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
    }
}

/**
 * Extractable, JVM-testable production acquisition export helper wired into [GooseLocalBackupScreen].
 *
 * - Reads real durable pruning coverage from all three Kotlin-owned sidecars via
 *   [SqliteStorageLifecycle.readAllSidecarCoverage] (never silently defaulting to empty).
 * - Captures ONE immutable snapshot of link rows and up to [offloadLimit] offload attempts.
 * - Serializes those exact lists and builds [com.noop.data.ExportSnapshotDescriptor] from them.
 * - Publishes via [com.noop.data.ExportPublicationSeam] so receipts commit ONLY after durable
 *   destination commit + close succeed.
 */
internal suspend fun runProductionAcquisitionExport(
    context: Context,
    rows: AcquisitionRows,
    toS: Long,
    destination: ExportPublicationDestination,
    linkLedger: LinkLedgerStore,
    offloadLedger: HistoryOffloadLedger,
    awaitLinkWrites: () -> Unit = {},
    activeLinkSnapshot: () -> LinkLedgerRecord? = { null },
    hasCurrentLinkLedger: () -> Boolean = {
        hasCurrentAcquisitionLedger(context, SqliteLinkLedger.DEFAULT_DB_NAME, LinkLedgerDb.DB_VERSION)
    },
    hasCurrentOffloadLedger: () -> Boolean = {
        hasCurrentAcquisitionLedger(
            context,
            SqliteHistoryOffloadLedger.DEFAULT_DB_NAME,
            SqliteHistoryOffloadLedger.DB_VERSION,
        )
    },
    coverage: () -> List<PruningCoverageRecord> = {
        SqliteStorageLifecycle.readAllSidecarCoverage(context)
    },
    appVersion: String = BuildConfig.VERSION_NAME,
    exportedAtMs: Long = System.currentTimeMillis(),
    exportId: String = "acq-$exportedAtMs-${UUID.randomUUID()}",
    offloadLimit: Int = ACQUISITION_EXPORT_OFFLOAD_LIMIT,
    afterSnapshotHook: (() -> Unit)? = null,
    afterLinearizationHook: (() -> Unit)? = null,
): ExportPublicationResult<AcquisitionExportResult> {
    val tmpDir = File(context.noBackupFilesDir, "acquisition_export_tmp").apply { mkdirs() }
    val staleCutoffMs = exportedAtMs - 3_600_000L
    tmpDir.listFiles()?.forEach { stale ->
        if (stale.isFile && stale.name.startsWith("acq-") && stale.name.endsWith(".zip.tmp") &&
            stale.lastModified() < staleCutoffMs
        ) {
            runCatching { stale.delete() }
        }
    }
    val tmpFile = File.createTempFile("acq-", ".zip.tmp", tmpDir)
    return AcquisitionExport.publishSnapshot(
        tempFile = tmpFile,
        rows = rows,
        toS = toS,
        appVersion = appVersion,
        exportId = exportId,
        exportedAtMs = exportedAtMs,
        snapshotProvider = {
            val linkPresent = hasCurrentLinkLedger()
            val offloadPresent = hasCurrentOffloadLedger()
            val linkRecords = if (linkPresent) {
                awaitLinkWrites()
                val live = activeLinkSnapshot()
                val stored = linkLedger.all()
                if (live == null) stored else stored.filter { it.linkId != live.linkId } + live
            } else {
                emptyList()
            }
            val offloadAttempts = if (offloadPresent) {
                offloadLedger.recentAttempts(limit = offloadLimit)
                    .map { offloadLedger.attemptWithChunks(it.id) ?: it }
            } else {
                null
            }
            val offloadLatches = if (offloadPresent) offloadLedger.allLatches() else emptyList()
            afterSnapshotHook?.invoke()
            AcquisitionExportSnapshot(
                linkRecords = linkRecords,
                offloadAttempts = offloadAttempts,
                offloadLatches = offloadLatches,
            )
        },
        coverage = coverage,
        destination = destination,
        receiptSinks = listOf(linkLedger, offloadLedger),
        afterLinearizationHook = afterLinearizationHook,
    )
}

private fun hasCurrentAcquisitionLedger(context: Context, name: String, expectedVersion: Int): Boolean {
    val file = context.getDatabasePath(name)
    if (!file.exists()) return false
    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use {
        check(it.version == expectedVersion)
    }
    return true
}

private data class GooseBackupActions(
    val export: () -> Unit,
    val import: () -> Unit,
)

private sealed interface GooseBackupNotice {
    data class Working(val importing: Boolean = false) : GooseBackupNotice
    data object Exported : GooseBackupNotice
    data class Imported(val preservedUnexportedLinkCount: Int = 0) : GooseBackupNotice
    data object TooLarge : GooseBackupNotice
    data class Failed(val why: String) : GooseBackupNotice
}

@Composable
private fun rememberGooseBackupActions(): GooseBackupActions {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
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
            is CoreBackup.Result.Failed -> GooseBackupNotice.Failed(result.why)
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

    notice?.let { current ->
        when (current) {
            is GooseBackupNotice.Working -> AlertDialog(
                onDismissRequest = {},
                containerColor = tokens.surfaceSlab,
                textContentColor = tokens.contentPrimary,
                confirmButton = {},
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = tokens.contentPrimary,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(14.dp))
                        Text(
                            text = if (current.importing) "Verifying & restoring backup…" else "Writing verified .noopbak…",
                            style = GooseType.Body,
                        )
                    }
                },
            )
            GooseBackupNotice.Exported -> AlertDialog(
                onDismissRequest = { notice = null },
                containerColor = tokens.surfaceSlab,
                textContentColor = tokens.contentPrimary,
                text = { Text("Local backup exported.", style = GooseType.Body) },
                confirmButton = {
                    TextButton(onClick = { notice = null }) {
                        Text("OK", color = tokens.contentPrimary)
                    }
                },
            )
            is GooseBackupNotice.Imported -> AlertDialog(
                onDismissRequest = {},
                containerColor = tokens.surfaceSlab,
                titleContentColor = tokens.contentPrimary,
                textContentColor = tokens.contentSecondary,
                title = { Text("Backup restored", style = GooseType.CardTitle) },
                text = {
                    val body = if (current.preservedUnexportedLinkCount > 0) {
                        "Restart Goose to open the restored store. Your local link ledger " +
                            "(${current.preservedUnexportedLinkCount} unexported record(s)) was preserved and not overwritten."
                    } else {
                        "Restart Goose to open the restored store."
                    }
                    Text(body, style = GooseType.Body)
                },
                confirmButton = {
                    TextButton(onClick = { restartGooseApp(context) }) {
                        Text("Restart", color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold)
                    }
                },
            )
            GooseBackupNotice.TooLarge -> AlertDialog(
                onDismissRequest = { notice = null },
                containerColor = tokens.surfaceSlab,
                textContentColor = tokens.contentSecondary,
                text = { Text("This backup archive exceeds the standard size check. Import anyway?", style = GooseType.Body) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            notice = GooseBackupNotice.Working(importing = true)
                            scope.launch {
                                finish(withContext(Dispatchers.IO) { CoreBackup.importStagedAnyway(context) })
                            }
                        },
                    ) {
                        Text("Import anyway", color = tokens.signalWarning, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { notice = null }) {
                        Text("Cancel", color = tokens.contentTertiary)
                    }
                },
            )
            is GooseBackupNotice.Failed -> AlertDialog(
                onDismissRequest = { notice = null },
                containerColor = tokens.surfaceSlab,
                textContentColor = tokens.contentSecondary,
                text = { Text("Backup operation failed (${current.why}).", style = GooseType.Body) },
                confirmButton = {
                    TextButton(onClick = { notice = null }) {
                        Text("OK", color = tokens.contentPrimary)
                    }
                },
            )
        }
    }

    return remember(exportLauncher, importLauncher) {
        GooseBackupActions(
            export = { exportLauncher.launch("Goose-${LocalDate.now()}.noopbak") },
            import = { importLauncher.launch(arrayOf("*/*")) },
        )
    }
}


private fun restartGooseApp(context: android.content.Context) {
    val app = context.applicationContext
    app.packageManager.getLaunchIntentForPackage(app.packageName)
        ?.addFlags(
            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK,
        )
        ?.let { app.startActivity(it) }
    Runtime.getRuntime().exit(0)
}
