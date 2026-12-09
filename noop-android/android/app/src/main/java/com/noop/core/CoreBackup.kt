package com.noop.core

import com.noop.biohack.PendingFoodWrite
import android.content.Context
import com.noop.BuildConfig
import com.noop.ble.ledger.LinkRestoreResult
import com.noop.data.BackupSettingsBridge
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONObject
import org.json.JSONArray
import com.noop.biohack.SqliteBiohackStore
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
        val journalFailure: String? = null,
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
        data class Failed(val why: String, val retryExport: Boolean = false) : Result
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

    fun export(context: Context, out: OutputStream): Result {
        if (!CoreRuntime.available) return Result.Failed("noCore")
        CoreRead.open(context)
        if (!CoreUserInputs.ensure(context)) return Result.Failed("inputMigration")
        return runBlocking {
            CoreUserInputs.withJournalWriteLock {
                exportArchive(context, out) { paths, settings ->
                    parse(CoreRuntime.exportBackup(paths.stagedArchive.path, paths.runScratch.path,
                        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString(), settings))
                }
            }
        }
    }

    private const val EXPORT_FAILURE = "The backup could not be verified. Your data is still on this device."
    /** Retry would fail the same way, so no retryExport: the person has to finish the meal change first. */
    internal val unfinishedFoodExport = Result.Failed("A meal change is half done. Finish or undo it from the bar at the bottom of Today, then back up again.")

    internal fun exportArchive(
        context: Context, out: OutputStream,
        stageSidecars: (Context, File) -> String? = ::stageExportSidecars,
        write: (ExportPaths, String) -> Result,
    ): Result = exportLock.withLock {
        val dir = scratch(context)
        val paths = allocateExportPaths(dir)
        paths.runScratch.mkdirs()
        try {
            val journal = context.getDatabasePath(SqliteBiohackStore.DEFAULT_DB_NAME)
            val core = File(context.filesDir, "core/noop-core.sqlite")
            val (digest, result) = synchronized(CoreFood) {
                val firstCut = if (journal.isFile) journalFoodCut(core, journal) else null
                val digest = stageSidecars(context, paths.extrasDir)
                if (digest != null && hasUnfinishedFoodWrite(File(paths.extrasDir, journal.name))) {
                    return@withLock unfinishedFoodExport
                }
                if (digest != null && firstCut != journalFoodCut(core, File(paths.extrasDir, journal.name))) {
                    throw IOException("Food changed during export. Try again.")
                }
                val settings = JSONObject(BackupSettingsBridge.snapshotJson(context) ?: "{}").apply {
                    digest?.let { put(JOURNAL_DIGEST, it) }
                }.toString()
                digest to write(paths, settings)
            }
            if (result == Result.Done && digest != null) DoseArchive.validate(paths.stagedArchive, File(paths.runScratch, "check"), true, digest)
            // Reclaim staged sidecar & snapshot scratch before streaming the archive to SAF output.
            paths.runScratch.deleteRecursively()
            if (result == Result.Done) paths.stagedArchive.inputStream().use { it.copyTo(out) }
            result
        } catch (failure: Exception) {
            android.util.Log.w("CoreBackup", "export failed", failure)
            Result.Failed(failure.message?.takeIf { it.isNotBlank() } ?: EXPORT_FAILURE, retryExport = true)
        } finally {
            paths.stagedArchive.delete()
            paths.runScratch.deleteRecursively()
        }
    }

    fun import(context: Context, input: InputStream, allowOversize: Boolean = false): Result {
        if (!CoreRuntime.available) return Result.Failed("noCore")
        return restore(context, input, allowOversize)
    }

    /** Retries the archive retained after an oversized restore request. */
    fun importStagedAnyway(context: Context): Result = restore(context, null, true)

    internal fun restore(context: Context, input: InputStream?, allowOversize: Boolean,
                         replaceCore: (String, String, Boolean) -> String? = { path, scratch, large ->
                             CoreRead.open(context)
                             CoreRuntime.importBackup(path, scratch, large)
                         }): Result = runBlocking {
        try {
            val dir = scratch(context)
            val result = CoreUserInputs.withJournalWriteLock { scope ->
                val staged = File(dir, "import.noopbak")
                if (input != null) staged.outputStream().use { input.copyTo(it) }
                if (!staged.isFile) return@withJournalWriteLock Result.Failed("noStagedFile")
                val pending = DoseArchive.pending(context)
                if (File(pending, DoseArchive.PREPARED).exists()) return@withJournalWriteLock Result.Failed("Restart to finish restoring the journal.")
                pending.deleteRecursively()
                val hasJournal = try { DoseArchive.validate(staged, pending, allowOversize) }
                catch (e: DoseArchive.Oversize) { pending.deleteRecursively(); return@withJournalWriteLock Result.TooLarge(e.entry) }
                catch (e: Exception) { pending.deleteRecursively(); return@withJournalWriteLock Result.Failed("The archive could not be verified. Your current data was kept.") }
                val working = if (hasJournal) pending else dir
                if (hasJournal) {
                    val journal = File(restoredExtrasDir(working), SqliteBiohackStore.DEFAULT_DB_NAME)
                    File(working, DoseArchive.SWAP_MARKER).outputStream().use { marker ->
                        marker.write(digest(journal).toByteArray())
                        marker.fd.sync()
                    }
                } else {
                    restoredSettings(dir).delete()
                    restoredExtrasDir(dir).deleteRecursively()
                    pending.deleteRecursively()
                }
                val parsed = parse(replaceCore(staged.path, working.path, allowOversize))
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
                if (failureDescription != null) {
                    if (hasJournal) pending.deleteRecursively()
                    Result.Failed("$failureDescription Restart the app before continuing ($failure).")
                } else if (parsed == Result.Imported) {
                    val finished = finalizeImport(context, working, parsed)
                    if (hasJournal && finished !is Result.Failed) DoseArchive.retire(working)
                    finished
                } else {
                    if (hasJournal) pending.deleteRecursively()
                    parsed
                }
            }
            result
        } catch (e: CoreUserInputs.RestartRequired) {
            Result.Failed(e.message.orEmpty())
        }
    }

    /** Finalizes a parsed SwiftCore import result by applying restored settings/sidecars and surfacing any sidecar refusal. */
    internal fun finalizeImport(context: Context, dir: File, parsed: Result): Result {
        if (parsed != Result.Imported) return parsed
        val sidecarOutcome = afterRestore(context, dir)
        val linkOutcome = sidecarOutcome.linkSidecarRestoreOutcome
        sidecarOutcome.journalFailure?.let {
            val links = if (linkOutcome is LinkRestoreResult.RefusedUnexportedLocalData) " Local link records were also preserved." else ""
            return Result.Failed("The core was restored. $it$links Restart before continuing.")
        }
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

    internal const val FOOD_CUT = "gooseJournalFoodSha256"
    internal const val JOURNAL_DIGEST = "gooseDoseJournalSha256"

    internal fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                hash.update(buffer, 0, n)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hasUnfinishedFoodWrite(journal: File): Boolean =
        android.database.sqlite.SQLiteDatabase.openDatabase(journal.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
            db.version >= 5 && db.rawQuery("SELECT id, payload FROM pk_intake_recovery", null).use { rows ->
                while (rows.moveToNext()) {
                    if (rows.getString(0).startsWith(PendingFoodWrite.PREFIX) || PendingFoodWrite.blocksExport(JSONObject(rows.getString(1)))) return true
                }
                false
            }
        }

    internal fun journalFoodCut(image: File, journal: File): String? {
        val readOnly = android.database.sqlite.SQLiteDatabase.OPEN_READONLY
        val ids = android.database.sqlite.SQLiteDatabase.openDatabase(journal.path, null, readOnly).use { db ->
            db.rawQuery("SELECT payload FROM dose_logs", null).use { rows ->
                buildSet {
                    while (rows.moveToNext()) {
                        val dose = JSONObject(rows.getString(0))
                        if (dose.optString("sourceKind").startsWith("FOOD_LOG_")) {
                            val ref = dose.optString("externalRefId")
                            if (ref.startsWith("food:")) add(ref.removePrefix("food:").substringBeforeLast(":"))
                        }
                    }
                }
            }
        }
        if (ids.isEmpty()) return null
        val facts = JSONArray()
        android.database.sqlite.SQLiteDatabase.openDatabase(image.path, null, readOnly).use { core ->
            for (id in ids.sorted()) {
                val entry = JSONArray().put(id)
                core.rawQuery("SELECT * FROM foodLogEntry WHERE id = ?", arrayOf(id)).use { cursor ->
                    if (cursor.moveToFirst()) {
                        for (name in cursor.columnNames.sorted()) {
                            val column = cursor.getColumnIndexOrThrow(name)
                            entry.put(name).put(if (cursor.isNull(column)) JSONObject.NULL else cursor.getString(column))
                        }
                    }
                }
                facts.put(entry)
            }
        }
        return MessageDigest.getInstance("SHA-256").digest(facts.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    internal fun stageExportSidecars(context: Context, extrasDir: File): String? {
        extrasDir.deleteRecursively()
        extrasDir.mkdirs()
        // 1. Biohack SQLite vault — transactionally consistent `VACUUM INTO` snapshot (never raw copyTo).
        val db = context.getDatabasePath(SqliteBiohackStore.DEFAULT_DB_NAME)
        val journalDigest = if (db.isFile) {
            val staged = File(extrasDir, db.name)
            if (!SqliteBiohackStore(context).use { it.snapshotTo(staged) } &&
                !snapshotSqliteFileViaVacuumInto(db, staged)) throw IOException("The dose journal could not be saved.")
            digest(staged)
        } else null
        // 2. SwiftCore UserDefaults plist.
        runCatching {
            val plist = File(context.filesDir, "core-home/config/defaults.plist")
            if (plist.isFile && plist.length() > 0L) {
                plist.copyTo(File(extrasDir, "defaults.plist"), overwrite = true)
            }
        }
        // 3. Key non-PII NoopPrefs toggles.
        val prefs = BackupSettingsBridge.goosePrefsSnapshotJson(context)
        if (prefs != null || journalDigest != null) {
            val metadata = JSONObject(prefs ?: "{}")
            journalDigest?.let {
                metadata.put(JOURNAL_DIGEST, it)
                journalFoodCut(File(context.filesDir, "core/noop-core.sqlite"), File(extrasDir, db.name))?.let { cut -> metadata.put(FOOD_CUT, cut) }
            }
            File(extrasDir, com.noop.data.GooseBackupPrefsCodec.ENTRY_NAME).writeText(metadata.toString())
        }
        // Link ledger and firmware capabilities share one optional, checkpointed image.
        runCatching {
            com.noop.ble.ledger.SqliteLinkLedger(context).use { it.snapshotTo(File(extrasDir, LINK_LEDGER_ENTRY)) }
        }
        return journalDigest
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
     * header and passes the schema and integrity checks. An absent sidecar leaves the receiver's copy
     * in place. The old WAL and shared memory files belong to the previous main database.
     */
    internal fun restoreSqliteSidecar(restored: File, dest: File): Boolean {
        if (!restored.isFile || restored.length() < 16L) return false
        validateJournal(restored)
        dest.parentFile?.mkdirs()
        val temp = File.createTempFile("dose-restore-", ".sqlite", dest.parentFile)
        try {
            restored.copyTo(temp, overwrite = true)
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            File("${dest.path}-wal").delete()
            File("${dest.path}-shm").delete()
        } finally {
            temp.delete()
        }
        return true
    }

    internal fun validateJournal(restored: File) {
        android.database.sqlite.SQLiteDatabase.openDatabase(restored.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
            check(db.version in 1..SqliteBiohackStore.DB_VERSION && db.isDatabaseIntegrityOk) { "The dose journal could not be read." }
            db.rawQuery("SELECT id, takenAt, payload FROM dose_logs LIMIT 0", null).use { it.count }
        }
    }

    /** The sidecars a restored backup carried, applied from [extras]. Surfaces any link-ledger refusal explicitly. */
    internal fun applyRestoredSidecars(context: Context, extras: File, expected: String? = null): SidecarRestoreOutcome {
        val stagedJournal = File(extras, SqliteBiohackStore.DEFAULT_DB_NAME)
        val journalFailure = runCatching {
            val prefs = File(extras, com.noop.data.GooseBackupPrefsCodec.ENTRY_NAME)
            val metadata = DoseArchive.optionalMetadata(prefs) ?: JSONObject()
            val advertised = metadata.optString(JOURNAL_DIGEST).ifBlank { null }
            val required = expected ?: advertised
            if (required != null) check(stagedJournal.isFile && digest(stagedJournal) == required &&
                advertised == required) { "The archived dose journal is missing or differs from its recorded copy." }
            if (required != null) check(metadata.optString(FOOD_CUT).ifBlank { null } == journalFoodCut(File(context.filesDir, "core/noop-core.sqlite"), stagedJournal)) {
                "The food and dose journal come from different saves."
            }
            if (stagedJournal.isFile) {
                com.noop.biohack.BiohackStoreProvider.replaceMountedDatabase {
                    check(restoreSqliteSidecar(stagedJournal, context.getDatabasePath(stagedJournal.name))) {
                        "The archived dose journal could not be read."
                    }
                }
                com.noop.biohack.BiohackMutationSignal.noteCommitted()
            }
        }.exceptionOrNull()?.let { "The dose journal could not be verified. Its previous copy was kept." }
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
            journalFailure = journalFailure,
        )
    }

    /** The app's own settings and sidecars from the backup, applied once the store swapped; the restart follows. */
    private fun afterRestore(context: Context, dir: File): SidecarRestoreOutcome {
        CoreInputLanes.forgetRepairAfterRestore(context)
        val settings = restoredSettings(dir)
        val settingsText = settings.takeIf { it.isFile }?.readText()
        val expected = DoseArchive.optionalMetadata(settings)?.optString(JOURNAL_DIGEST)?.ifBlank { null }
        if (settingsText != null) {
            runCatching { BackupSettingsBridge.apply(context, settingsText) }
            if (dir != DoseArchive.pending(context)) settings.delete()
        }
        val extras = restoredExtrasDir(dir)
        return if (extras.isDirectory || expected != null) {
            val outcome = applyRestoredSidecars(context, extras, expected)
            if (outcome.journalFailure == null && dir != DoseArchive.pending(context)) extras.deleteRecursively()
            outcome
        } else {
            SidecarRestoreOutcome()
        }
    }
}
