package com.noop.core

import android.content.Context
import com.noop.BuildConfig
import com.noop.ble.ledger.LinkRestoreResult
import com.noop.data.BackupSettingsBridge
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Fork (DX23876), Android plan E-3e: `.noopbak` export and import of the core's store, through the same Swift
 * `BackupArchive` the Apple apps use. The archive is staged in the cache and copied to or from the file the wearer
 * picked. Blocking; call off the main thread.
 */
object CoreBackup {
    /** Explicit outcome of restoring optional local sidecars during a `.noopbak` import. */
    data class SidecarRestoreOutcome(
        val linkSidecarRestoreOutcome: LinkRestoreResult? = null,
        val preservedStagedLinkSidecar: File? = null,
    )

    sealed interface Result {
        /** Non-null when the link-ledger sidecar restore produced an explicit outcome (e.g. refusal). */
        val linkSidecarRestoreOutcome: LinkRestoreResult? get() = null

        data object Done : Result
        /** The restored store is read only after the app restarts. */
        data object Imported : Result
        /**
         * The core store was restored (restart required), but the receiver's local link-ledger
         * sidecar was preserved (NOT overwritten) because it holds unexported local link records.
         * When available, [preservedStagedLinkSidecar] retains the staged sidecar image so the
         * wearer can export local links and retry without losing the staged sidecar context.
         */
        data class ImportedWithLinkSidecarPreserved(
            override val linkSidecarRestoreOutcome: LinkRestoreResult.RefusedUnexportedLocalData,
            val preservedStagedLinkSidecar: File? = null,
        ) : Result
        data class TooLarge(val entry: String) : Result
        data class Failed(val why: String) : Result
    }

    /** The core's result line as a [Result]; anything unreadable is a failure carrying the line. */
    internal fun parse(line: String?): Result = when {
        line == null -> Result.Failed("noCore")
        line == "done" -> Result.Done
        line == "imported" -> Result.Imported
        line.startsWith("tooLarge:") -> Result.TooLarge(line.removePrefix("tooLarge:"))
        line.startsWith("failed:") -> Result.Failed(line.removePrefix("failed:"))
        else -> Result.Failed(line)
    }

    private val exportLock = ReentrantLock()

    internal data class ExportPaths(
        val runScratch: File,
        val stagedArchive: File,
        val extrasDir: File,
    )

    internal fun <T> withExportLock(block: () -> T): T = exportLock.withLock(block)

    internal fun allocateExportPaths(
        scratchRoot: File,
        runId: String = UUID.randomUUID().toString(),
    ): ExportPaths {
        val runScratch = File(scratchRoot, "export-extras-$runId")
        return ExportPaths(
            runScratch = runScratch,
            stagedArchive = File(scratchRoot, "export-$runId.noopbak"),
            extrasDir = File(runScratch, "export-extras"),
        )
    }

    private fun scratch(context: Context) = File(context.cacheDir, "core-backup").apply { mkdirs() }

    fun export(context: Context, out: OutputStream): Result = exportLock.withLock {
        if (!CoreRuntime.available) return@withLock Result.Failed("noCore")
        CoreRead.open(context)
        if (!CoreUserInputs.ensure(context)) return@withLock Result.Failed("inputMigration")
        val dir = scratch(context)
        val paths = allocateExportPaths(dir)
        paths.runScratch.mkdirs()
        try {
            stageExportSidecars(context, paths.extrasDir)
            val settings = runCatching { BackupSettingsBridge.snapshotJson(context) }.getOrNull()
            val result = parse(
                CoreRuntime.exportBackup(
                    paths.stagedArchive.path,
                    paths.runScratch.path,
                    BuildConfig.VERSION_NAME,
                    BuildConfig.VERSION_CODE.toString(),
                    settings,
                ),
            )
            // Reclaim staged sidecar & snapshot scratch before streaming the archive to SAF output.
            paths.runScratch.deleteRecursively()
            if (result == Result.Done) paths.stagedArchive.inputStream().use { it.copyTo(out) }
            result
        } finally {
            paths.stagedArchive.delete()
            paths.runScratch.deleteRecursively()
        }
    }

    fun import(context: Context, input: InputStream, allowOversize: Boolean = false): Result {
        if (!CoreRuntime.available) return Result.Failed("noCore")
        CoreRead.open(context)
        return restore(context, input, allowOversize)
    }

    /** Retries the archive retained after an oversized restore request. */
    fun importStagedAnyway(context: Context): Result = restore(context, null, true)

    private fun restore(context: Context, input: InputStream?, allowOversize: Boolean): Result = runBlocking {
        try {
            val dir = scratch(context)
            val result = CoreUserInputs.withJournalWriteLock { scope ->
                val staged = File(dir, "import.noopbak")
                if (input != null) staged.outputStream().use { input.copyTo(it) }
                if (!staged.isFile) return@withJournalWriteLock Result.Failed("noStagedFile")
                restoredSettings(dir).delete()
                restoredExtrasDir(dir).deleteRecursively()
                val parsed = parse(CoreRuntime.importBackup(staged.path, dir.path, allowOversize))
                // These Swift failure reasons occur after unlinking the live database, even on rollback.
                val failure = (parsed as? Result.Failed)?.why
                val failureDescription = when (failure) {
                    "copyFailedKept" -> "The replacement database could not be copied."
                    "postRestoreRolledBack" -> "The replacement database failed verification and rollback was attempted."
                    "postRestoreRemoved" -> "The replacement database failed verification and was removed."
                    else -> null
                }
                if (parsed == Result.Imported || failureDescription != null) scope.storeRestored()
                if (parsed !is Result.TooLarge) staged.delete()
                if (failureDescription != null) Result.Failed("$failureDescription Restart the app before continuing ($failure).")
                else parsed
            }
            finalizeImport(context, dir, result)
        } catch (e: CoreUserInputs.RestartRequired) {
            Result.Failed(e.message.orEmpty())
        }
    }

    /** Finalizes a parsed SwiftCore import result by applying restored settings/sidecars and surfacing any sidecar refusal. */
    internal fun finalizeImport(context: Context, dir: File, parsed: Result): Result {
        if (parsed != Result.Imported) return parsed
        val sidecarOutcome = afterRestore(context, dir)
        val linkOutcome = sidecarOutcome.linkSidecarRestoreOutcome
        return if (linkOutcome is LinkRestoreResult.RefusedUnexportedLocalData) {
            Result.ImportedWithLinkSidecarPreserved(
                linkSidecarRestoreOutcome = linkOutcome,
                preservedStagedLinkSidecar = sidecarOutcome.preservedStagedLinkSidecar,
            )
        } else {
            Result.Imported
        }
    }

    /** Where the core leaves the restored backup's `settings.json` (`CoreBackup.restoredSettingsURL`). */
    private fun restoredSettings(dir: File) = File(dir, "restored-settings.json")
    private fun restoredExtrasDir(dir: File) = File(dir, "restored-extras")
    internal fun pendingLinkSidecarFile(context: Context): File =
        File(File(scratch(context), "pending-link-sidecar"), LINK_LEDGER_ENTRY)

    /** The link ledger sidecar's entry name: the database file's own name. */
    internal const val LINK_LEDGER_ENTRY = com.noop.ble.ledger.SqliteLinkLedger.DEFAULT_DB_NAME

    internal fun stageExportSidecars(context: Context, extrasDir: File) {
        extrasDir.deleteRecursively()
        extrasDir.mkdirs()
        // 1. Biohack SQLite vault — transactionally consistent `VACUUM INTO` snapshot (never raw copyTo).
        runCatching {
            val biohackDb = context.getDatabasePath(com.noop.biohack.SqliteBiohackStore.DEFAULT_DB_NAME)
            if (biohackDb.isFile && biohackDb.length() > 0L) {
                val staged = File(extrasDir, com.noop.biohack.SqliteBiohackStore.DEFAULT_DB_NAME)
                val snapshotted = runCatching {
                    com.noop.biohack.BiohackStoreProvider.get(context).snapshotTo(staged)
                }.getOrDefault(false)
                if (!snapshotted) {
                    snapshotSqliteFileViaVacuumInto(biohackDb, staged)
                }
            }
        }
        // 2. SwiftCore UserDefaults plist.
        runCatching {
            val plist = File(context.filesDir, "core-home/config/defaults.plist")
            if (plist.isFile && plist.length() > 0L) {
                plist.copyTo(File(extrasDir, "defaults.plist"), overwrite = true)
            }
        }
        // 3. Key non-PII NoopPrefs toggles.
        runCatching {
            BackupSettingsBridge.goosePrefsSnapshotJson(context)?.let { json ->
                File(extrasDir, com.noop.data.GooseBackupPrefsCodec.ENTRY_NAME).writeText(json, Charsets.UTF_8)
            }
        }
        // Link ledger and firmware capabilities share one optional, checkpointed image.
        runCatching {
            com.noop.ble.ledger.SqliteLinkLedger(context).use { it.snapshotTo(File(extrasDir, LINK_LEDGER_ENTRY)) }
        }
    }

    /**
     * Produces a transactionally consistent standalone SQLite snapshot of [sourceDb] at [staged]
     * using SQLite's `VACUUM INTO` on Android API 30+ (SQLite >= 3.27), falling back cleanly on
     * API 26–29 (or when `VACUUM INTO` is unsupported) to `PRAGMA wal_checkpoint(TRUNCATE)` +
     * file copy so sidecars are never silently dropped on older Android releases.
     */
    internal fun snapshotSqliteFileViaVacuumInto(
        sourceDb: File,
        staged: File,
        forceLegacyFallback: Boolean = false,
    ): Boolean {
        if (!sourceDb.isFile || sourceDb.length() == 0L) return false
        staged.parentFile?.mkdirs()
        if (staged.exists()) staged.delete()
        val useVacuumInto = !forceLegacyFallback && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        if (useVacuumInto) {
            try {
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    sourceDb.absolutePath,
                    null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                ).use { db ->
                    db.execSQL("VACUUM INTO ?", arrayOf(staged.absolutePath))
                }
                return staged.isFile && staged.length() >= 16L
            } catch (e: android.database.sqlite.SQLiteException) {
                staged.delete()
                val msg = e.message.orEmpty().lowercase(java.util.Locale.US)
                val unsupported = msg.contains("near \"into\"") || msg.contains("syntax error") || msg.contains("not supported")
                if (!unsupported) throw e
            } catch (e: Exception) {
                staged.delete()
                throw e
            }
        }
        return try {
            android.database.sqlite.SQLiteDatabase.openDatabase(
                sourceDb.absolutePath,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            ).use { db ->
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                    check(c.moveToFirst() && c.getInt(0) == 0) { "SQLite sidecar WAL checkpoint busy" }
                }
            }
            sourceDb.copyTo(staged, overwrite = true)
            staged.isFile && staged.length() >= 16L
        } catch (e: Exception) {
            staged.delete()
            throw e
        }
    }

    /**
     * Put a restored SQLite sidecar in place of the live one: only a file that starts with the SQLite
     * header, and with the old `-wal`/`-shm` removed so they are not replayed over it. An absent or
     * unreadable sidecar is skipped without a word; it is optional, and the receiver's own file stays.
     */
    internal fun restoreSqliteSidecar(restored: File, dest: File): Boolean {
        if (!restored.isFile || restored.length() < 16L) return false
        val header = restored.inputStream().use { inp ->
            ByteArray(16).also { buf -> inp.read(buf) }.toString(Charsets.US_ASCII)
        }
        if (!header.startsWith("SQLite format 3")) return false
        dest.parentFile?.mkdirs()
        File("${dest.path}-wal").delete()
        File("${dest.path}-shm").delete()
        restored.copyTo(dest, overwrite = true)
        return true
    }

    /** The sidecars a restored backup carried, applied from [extras]. Surfaces any link-ledger refusal explicitly. */
    internal fun applyRestoredSidecars(context: Context, extras: File): SidecarRestoreOutcome {
        runCatching {
            restoreSqliteSidecar(File(extras, "goose_biohack.sqlite"), context.getDatabasePath("goose_biohack.sqlite"))
        }
        val stagedLink = File(extras, LINK_LEDGER_ENTRY)
        val linkOutcome: LinkRestoreResult? = if (stagedLink.isFile) {
            runCatching {
                com.noop.ble.ledger.SqliteLinkLedger(context).use { it.restoreFrom(stagedLink) }
            }.getOrElse {
                LinkRestoreResult.IgnoredInvalid
            }
        } else {
            null
        }
        val preservedStagedLink: File? = if (linkOutcome is LinkRestoreResult.RefusedUnexportedLocalData) {
            runCatching {
                val dest = pendingLinkSidecarFile(context)
                dest.parentFile?.mkdirs()
                stagedLink.copyTo(dest, overwrite = true)
                dest
            }.getOrNull()
        } else {
            null
        }
        runCatching {
            val restoredPlist = File(extras, "defaults.plist")
            if (restoredPlist.isFile && restoredPlist.length() > 0L) {
                val dest = File(context.filesDir, "core-home/config/defaults.plist")
                dest.parentFile?.mkdirs()
                restoredPlist.copyTo(dest, overwrite = true)
            }
        }
        runCatching {
            val restoredPrefs = File(extras, com.noop.data.GooseBackupPrefsCodec.ENTRY_NAME)
            if (restoredPrefs.isFile) {
                BackupSettingsBridge.applyGoosePrefs(context, restoredPrefs.readText(Charsets.UTF_8))
            }
        }
        return SidecarRestoreOutcome(
            linkSidecarRestoreOutcome = linkOutcome,
            preservedStagedLinkSidecar = preservedStagedLink,
        )
    }

    /** The app's own settings and sidecars from the backup, applied once the store swapped; the restart follows. */
    private fun afterRestore(context: Context, dir: File): SidecarRestoreOutcome {
        CoreInputLanes.forgetRepairAfterRestore(context)
        val settings = restoredSettings(dir)
        if (settings.isFile) {
            runCatching { BackupSettingsBridge.apply(context, settings.readText()) }
            settings.delete()
        }
        val extras = restoredExtrasDir(dir)
        return if (extras.isDirectory) {
            val outcome = applyRestoredSidecars(context, extras)
            extras.deleteRecursively()
            outcome
        } else {
            SidecarRestoreOutcome()
        }
    }
}
