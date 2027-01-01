package com.noop.ui.device

import com.noop.core.runCatchingCancellable
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.BuildConfig
import com.noop.ble.ledger.LinkLedgerDb
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkLedgerStore
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.offload.HistoryOffloadLedger
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.data.ExportPublicationDestination
import com.noop.data.ExportPublicationResult
import com.noop.data.ExportPublicationTarget
import com.noop.data.PruningCoverageRecord
import com.noop.data.SqliteStorageLifecycle
import com.noop.data.ToolsAndMoreStore
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionExportResult
import com.noop.data.export.AcquisitionExportSnapshot
import com.noop.data.export.AcquisitionRows
import com.noop.data.export.ChosenDocument
import com.noop.export.EarlierDocumentLost
import java.io.File
import java.io.OutputStream
import java.util.UUID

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
 * The document of an export that gets a receipt: the raw record and a motion session. It is written by the one writer of all
 * exports ([ChosenDocument]). The receipt comes after [ExportPublicationTarget.commitDurable], which throws unless the document
 * is on the disk of the phone and whole. To be closed once the receipt is written or the export has failed.
 */
internal class SafExportPublicationDestination(document: ChosenDocument) : ExportPublicationDestination, java.io.Closeable {
    constructor(context: Context, uri: Uri) : this(ChosenDocument(context, uri))

    private val steps = document.Steps()

    /** Set when the export failed and the user's earlier file could not be put back. */
    val lost: EarlierDocumentLost? get() = steps.lost

    override fun openTarget(): ExportPublicationTarget = object : ExportPublicationTarget {
        override val outputStream: OutputStream get() = steps.content

        override fun commitDurable() = steps.finish()

        override fun close() = steps.content.close()
    }

    override fun deletePartialOnFailure() {
        runCatching { undo() }
    }

    /** After a failed export: the document is as it was, or this throws [EarlierDocumentLost]. */
    fun undo() = steps.undo()

    override fun close() = steps.close()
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
    if (com.noop.sample.inSample()) return ExportPublicationResult.Failed("sample", partialCleanupAttempted = false)
    val tmpDir = File(context.noBackupFilesDir, "acquisition_export_tmp").apply { mkdirs() }
    val staleCutoffMs = exportedAtMs - 3_600_000L
    tmpDir.listFiles()?.forEach { stale ->
        if (stale.isFile && stale.name.startsWith("acq-") && stale.name.endsWith(".zip.tmp") &&
            stale.lastModified() < staleCutoffMs
        ) {
            runCatchingCancellable { stale.delete() }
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

private fun hasCurrentAcquisitionLedger(context: Context, name: String, expectedVersion: Int): Boolean =
    ToolsAndMoreStore.hasCurrentAcquisitionLedger(context, name, expectedVersion)

internal fun restartGooseApp(context: android.content.Context) {
    val app = context.applicationContext
    app.packageManager.getLaunchIntentForPackage(app.packageName)
        ?.addFlags(
            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK,
        )
        ?.let { app.startActivity(it) }
    Runtime.getRuntime().exit(0)
}
