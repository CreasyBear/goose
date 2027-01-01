package com.noop.data

import android.content.Context
import android.net.Uri
import com.noop.ble.ledger.LinkRestoreResult
import com.noop.core.CoreBackup
import com.noop.data.export.ChosenDocument
import java.io.File
import java.io.IOException

/**
 * Whole-store EXPORT / IMPORT for device migration, for the classic Settings card and the scheduled folder backup
 * ([com.noop.data.BackupSync]).
 *
 * Fork (DX23876), Android without Room: the store is the shared core's, so both directions go through
 * [CoreBackup] and the Swift `BackupArchive` the Apple apps use (verified write, integrity checks, the previous
 * store kept beside a restore, rollback). A Room `.noopbak` from ryanbr's app or an older Forge build is converted
 * into a core store on the way in (`RoomStoreAdoption`). This object only keeps the classic screens' result types
 * and their sentences.
 */
object DataBackup {

    /** The restore ceiling (`BackupArchive.maxSQLiteBytes`, 5 GiB); larger needs the wearer's go-ahead. */
    internal const val MAX_BACKUP_SQLITE_BYTES = 5_368_709_120L

    /** Outcome of an [importFrom] call. On success the app must be restarted. */
    sealed interface ImportResult {
        /**
         * The new database is in place; tell the user to relaunch NOOP.
         *
         * When [linkSidecarRefused] is non-null, the receiver's local link-ledger sidecar was
         * preserved instead of overwritten because it held unexported local link records.
         */
        data class NeedsRestart(
            val linkSidecarRefused: LinkRestoreResult.RefusedUnexportedLocalData? = null,
            val preservedStagedLinkSidecar: File? = null,
            val refusalReason: String? = linkSidecarRefused?.let { linkSidecarRefusalMessage(it.unexportedRowCount) },
        ) : ImportResult

        /** The restore failed. The message includes any required restart. */
        data class Failed(val message: String) : ImportResult

        /** The restore stopped ONLY because the database exceeds the ceiling; the caller can offer to go ahead. */
        data class TooLarge(val message: String, val limitBytes: Long) : ImportResult
    }

    /**
     * What an export produced. [overRestoreCeiling] is true when restoring it will ask the wearer to confirm. [withoutDoses] is why the
     * doses are not in it, and null when they are.
     */
    data class ExportOutcome(val bytes: Long, val overRestoreCeiling: Boolean, val limitBytes: Long, val withoutDoses: String? = null)

    /** Export the core's store to [uri] as a `.noopbak`, by [ChosenDocument]. Throws on failure with the sentence to show. */
    @Throws(IOException::class)
    fun exportTo(context: Context, uri: Uri): ExportOutcome {
        val appContext = context.applicationContext
        val result = CoreBackup.exportInto(appContext, uri)
        if (!result.isWritten) {
            throw IOException(exportFailure((result as? CoreBackup.Result.Failed)?.why ?: result.toString()))
        }
        val bytes = runCatching { appContext.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: 0L
        val store = File(appContext.filesDir, "core/noop-core.sqlite").length()
        return ExportOutcome(bytes, store > MAX_BACKUP_SQLITE_BYTES, MAX_BACKUP_SQLITE_BYTES,
            withoutDoses = (result as? CoreBackup.Result.DoneWithoutDoses)?.why)
    }

    /**
     * Restore the backup at [uri] over the core's store. Restart after success or when a failure message
     * reports that replacement had already begun.
     */
    fun importFrom(
        context: Context,
        uri: Uri,
        allowOversize: Boolean = false,
        lease: com.noop.ProcessWriterAdmission.Lease? = null,
    ): ImportResult {
        return mapImportResult(CoreBackup.import(context.applicationContext, uri, allowOversize, lease))
    }

    internal fun mapImportResult(result: CoreBackup.Result): ImportResult = when (result) {
        CoreBackup.Result.Imported -> ImportResult.NeedsRestart()
        is CoreBackup.Result.ImportedWithLinkSidecarPreserved -> ImportResult.NeedsRestart(
            linkSidecarRefused = result.linkSidecarRestoreOutcome,
            preservedStagedLinkSidecar = result.preservedStagedLinkSidecar,
            refusalReason = linkSidecarRefusalMessage(result.linkSidecarRestoreOutcome.unexportedRowCount),
        )
        is CoreBackup.Result.TooLarge ->
            ImportResult.TooLarge("The backup archive is too large to restore safely.", MAX_BACKUP_SQLITE_BYTES)
        is CoreBackup.Result.Failed -> ImportResult.Failed(importFailure(result.why))
        CoreBackup.Result.Done, is CoreBackup.Result.DoneWithoutDoses -> ImportResult.Failed(importFailure("done"))
    }

    internal fun linkSidecarRefusalMessage(unexportedRowCount: Int): String {
        val noun = if (unexportedRowCount == 1) "record" else "records"
        return "Your local link ledger was kept ($unexportedRowCount unexported $noun). " +
            "Export local data before retrying the link-ledger sidecar restore."
    }

    /**
     * What a page says of a failed export. [why] is a sentence of Goose's own, or a code of the core with SQLite's or the phone's text
     * behind a colon, and that text is for the log.
     */
    internal fun exportFailure(why: String): String = when {
        ' ' in why.substringBefore(':') -> why
        why.startsWith("integrity") ->
            "Couldn't export: the NOOP database failed its integrity check, so a backup of it would not restore. " +
                "Export the WHOOP-format CSV instead to save what's still readable."
        why == "noCore" || why == "noSession" -> "No database to export yet."
        why == "storeReplaced" -> "An earlier restore replaced the data. Restart Goose before backing up again."
        else -> CoreBackup.EXPORT_FAILURE
    }

    /** For `gooseRestoreFailure`, which reads what happened in it. No page prints this one. */
    internal fun importFailure(why: String): String = when {
        why == CoreBackup.RESTORE_IN_SAMPLE -> why
        why == "openInput" -> "Could not open the chosen file."
        why == "notSQLite" || why == "foreignBackup" ->
            "That file is not a NOOP backup - it doesn't look like a .noopbak archive or a SQLite database."
        why == "noDatabaseEntry" -> "The backup archive doesn't contain a database file."
        why.startsWith("archiveUnreadable") -> "Could not read the chosen file: ${why.substringAfter(':', why)}"
        why.startsWith("damaged") ->
            "This backup file is damaged, so nothing was restored. Your current data is untouched. " +
                "Try an earlier backup file."
        else -> "Import failed: $why"
    }
}
