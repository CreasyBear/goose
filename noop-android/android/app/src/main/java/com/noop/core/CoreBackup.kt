package com.noop.core

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.fullerBackupStays
import com.noop.biohack.format.noJournalInIt
import com.noop.biohack.saidWhy
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import com.noop.BuildConfig
import com.noop.ble.ledger.LinkRestoreResult
import com.noop.data.BackupSettingsBridge
import com.noop.data.DataBackup
import com.noop.data.GooseBackupPrefsCodec
import com.noop.data.StoreFile
import com.noop.data.export.ChosenDocument
import com.noop.data.export.exportFailed
import com.noop.prefs.NoopPrefs
import com.noop.sample.inSample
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
import com.noop.biohack.BiohackStoreProvider
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock

/**
 * Fork (DX23876), Android plan E-3e: `.noopbak` export and import of the core's store, through the same Swift
 * `BackupArchive` the Apple apps use. The archive is staged in the cache and copied to or from the file the wearer
 * picked. Blocking; call off the main thread.
 */
object CoreBackup {
    /**
     * Debug builds only, set by the debug source set's `RestoreFaultReceiver` (adb) and cleared by its own first use: maps the
     * core's restore answer before the app reads it, so the gate can fail a restore after the core's real swap. Never set in
     * a release build (no receiver), and ignored there (`BuildConfig.DEBUG`).
     */
    @Volatile
    internal var afterCoreRestoreForTest: ((String?) -> String?)? = null

    /**
     * The sample is in no backup, and no backup goes into it. Every way out to a file and in from one passes here: the archive
     * ([export], [restore]) and the JSON vault. [com.noop.data.BackupSync], which finds a folder first, asks for itself. The
     * file that the user chose is not opened either: [openChosen] for one to read, `ExportTarget` for one to write.
     */
    internal const val EXPORT_IN_SAMPLE = "Export is unavailable in Sample mode."
    internal const val RESTORE_IN_SAMPLE = "Restore is unavailable while in Sample mode."

    /**
     * The dose journal as a vault, which the core has read back whole, and what the page says once the file is written. It asks the
     * journal's door first, as every reader does, and throws when that is shut.
     */
    suspend fun exportVaultViaCore(context: Context, nowMs: Long = System.currentTimeMillis()): CoreBiohack.VaultExportResponse {
        check(!inSample()) { EXPORT_IN_SAMPLE }
        BiohackStoreProvider.openOrShut(context)
        val dbPath = CoreBiohack.defaultDbPath(context)
        val zone = CoreGooseWire.ZoneRecord.of(java.time.ZoneId.systemDefault(), java.time.Instant.ofEpochMilli(nowMs))
        return CoreBiohack.vaultExport(dbPath, zone, nowMs)
    }

    /** What is asked before a vault is added. It reads the file whole and opens no store, and a file that is no vault throws. */
    suspend fun vaultOffer(vaultJson: String, nowMs: Long = System.currentTimeMillis()): CoreBiohack.VaultOffer {
        val zone = CoreGooseWire.ZoneRecord.of(java.time.ZoneId.systemDefault(), java.time.Instant.ofEpochMilli(nowMs))
        return CoreBiohack.vaultOffer(vaultJson, zone, nowMs)
    }

    /** Adds a vault to the dose journal (Swift `biohack.vaultImport`), under `SCOPED_RESTORE_EXCLUSIVE`. */
    suspend fun importVaultViaCore(
        context: Context,
        vaultJson: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1_000L,
    ): CoreBiohack.VaultImportResponse {
        check(!inSample()) { RESTORE_IN_SAMPLE }
        val admission = com.noop.NoopApplication.writerAdmissionOrNull(context)
            ?: error("Writer admission unavailable for SCOPED_RESTORE_EXCLUSIVE vault import.")
        val result = admission.admit(com.noop.ProcessWriterAdmission.Kind.RESTORE) {
            val dbPath = CoreBiohack.defaultDbPath(context)
            val zone = CoreGooseWire.ZoneRecord.of(java.time.ZoneId.systemDefault(), java.time.Instant.ofEpochSecond(nowEpochSec))
            admission.closeStartupBarrier()
            val opId = "vault-import:${UUID.randomUUID()}"
            val scoped = admission.beginScopedRestore(opId)
            try {
                val ticket = CoreRuntime.BiohackAdmission.Ticket(
                    dbPath = dbPath,
                    openMode = CoreRuntime.BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                    operationId = scoped.operationId,
                    expectedGeneration = scoped.expectedGeneration,
                    scopedRestoreToken = scoped.token,
                )
                // Core runs vaultImport in a single SQLite transaction on its own connection without swapping
                // the database file, so avoid wrapping with replaceMountedDatabase (which deadlocks the gate).
                val res = CoreBiohack.vaultImport(dbPath, zone, nowEpochSec, vaultJson, ticket)
                admission.publishStoreGeneration(scoped.nextGeneration)
                res
            } finally {
                admission.endScopedRestore(scoped)
                if (!DoseArchive.isRecoveryQuarantined(context)) admission.openStartupBarrier()
            }
        }
        return when (result) {
            is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> result.value
            else -> error("Vault import refused by writer admission: $result")
        }
    }

    /** Explicit outcome of restoring optional local sidecars during a `.noopbak` import. */
    data class SidecarRestoreOutcome(
        val linkSidecarRestoreOutcome: LinkRestoreResult? = null,
        val preservedStagedLinkSidecar: File? = null,
        val journalFailure: String? = null,
    )

    sealed interface Result {
        /** Non-null when the link-ledger sidecar restore produced an explicit outcome (e.g. refusal). */
        val linkSidecarRestoreOutcome: LinkRestoreResult? get() = null

        /** The backup is there, whole and checked. */
        val isWritten: Boolean get() = this == Done || this is DoneWithoutDoses

        data object Done : Result
        /** Written and checked like [Done], without the doses. [why] is the core's sentence for that, without its full stop. */
        data class DoneWithoutDoses(val why: String) : Result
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

    /**
     * The backup in the document that the user chose. [exportArchive] writes nothing to it before the archive is whole and checked.
     *
     * [Result.Failed.why] is what the page prints. What stopped it goes to the log ([DataBackup.exportFailure]).
     */
    fun export(context: Context, chosen: android.net.Uri): Result {
        if (inSample()) return Result.Failed(EXPORT_IN_SAMPLE)
        return try {
            when (val result = exportInto(context, chosen)) {
                is Result.Failed -> {
                    android.util.Log.w("CoreBackup", "export failed: ${result.why}")
                    result.copy(why = exportFailed(DataBackup.exportFailure(result.why)))
                }
                else -> result
            }
        } catch (failure: Exception) {
            android.util.Log.w("CoreBackup", "export failed", failure)
            Result.Failed(exportFailed(EXPORT_FAILURE, failure), retryExport = true)
        }
    }

    /**
     * The same with the result as it came. A backup that turns out to be without the doses does not take the place of one that has them, or
     * of one that cannot be read.
     */
    internal fun exportInto(context: Context, chosen: android.net.Uri): Result = ChosenDocument(context, chosen).write<Result>({ it.isWritten }) {
        export(context, it, hasDosesThere = { dosesLeftOutOf(context, chosen) == null })
    }

    fun export(
        context: Context,
        out: OutputStream,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        hasDosesThere: () -> Boolean = { false },
    ): Result {
        if (inSample()) return Result.Failed(EXPORT_IN_SAMPLE)
        if (!CoreRuntime.available) return Result.Failed("noCore")
        CoreRead.open(context)
        if (!CoreUserInputs.ensure(context)) return Result.Failed("inputMigration")
        return runBlocking {
            suspend fun runExport(): Result = CoreUserInputs.withJournalWriteLock {
                exportArchive(context, out, BiohackStoreProvider.leftOutOfBackup(context), hasDosesThere) { paths, settings ->
                    parse(CoreRuntime.exportBackup(paths.stagedArchive.path, paths.runScratch.path,
                        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString(), settings))
                }
            }
            if (writerAdmission == null) {
                runExport()
            } else {
                val inheritedLease = writerAdmission.currentThreadLeaseOrNull()
                when (val admitted = writerAdmission.admit(
                    kind = com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION,
                    lease = inheritedLease,
                ) { runExport() }) {
                    is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
                    is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedSampleMode ->
                        Result.Failed(EXPORT_IN_SAMPLE)
                    is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration ->
                        Result.Failed("Export was superseded by a newer session.")
                    is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry ->
                        Result.Failed("Export cannot run inside another active write.")
                }
            }
        }
    }

    /**
     * How long a restore waits to acquire the start-up barrier and writer admission together, and again the journal write
     * lock, before it refuses with [BUSY_REFUSAL]. Only acquisitions are bounded; a restore that holds its locks runs on.
     */
    internal const val ACQUIRE_BOUND_NANOS = 30_000_000_000L

    /** One warning line for a restore that gave up waiting: which wait, the writer holding admission, how long. */
    private fun logAcquireTimeout(wait: String, activeWriter: com.noop.ProcessWriterAdmission.Kind?, startedNanos: Long) {
        val waitedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        android.util.Log.w("CoreBackup", "restore wait timed out: wait=$wait activeWriter=${activeWriter ?: "none"} waitedMs=$waitedMs")
    }

    /**
     * A restore that found a core write still running after the latch's bound, or could not acquire the start-up barrier,
     * writer admission or the journal write lock within [ACQUIRE_BOUND_NANOS]: nothing was touched (`CoreStoreLatch`).
     */
    internal const val BUSY_REFUSAL = "Goose is finishing a calculation. Nothing was changed. Try the restore again in a minute."

    internal const val EXPORT_FAILURE = "The backup could not be verified. Your data is still on this device."
    /** Retry would fail the same way, so no retryExport: the person has to finish the meal change first. */
    internal val unfinishedFoodExport = Result.Failed("A meal change is half done. Finish or undo it from the bar at the bottom of Today, then back up again.")

    /**
     * [leftOut] is why the doses stay out of this backup, or null when the journal may be copied ([BiohackStoreProvider.leftOutOfBackup]).
     * A journal that turns out to be damaged while it is copied stays out as well. The other stores are saved either way, but not over a
     * backup that has doses ([hasDosesThere], asked while that one is still whole).
     */
    internal fun exportArchive(
        context: Context, out: OutputStream,
        leftOut: String? = null,
        hasDosesThere: () -> Boolean = { false },
        stageSidecars: (Context, File) -> String? = ::stageExportSidecars,
        write: (ExportPaths, String) -> Result,
    ): Result = exportLock.withLock {
        val dir = scratch(context)
        val paths = allocateExportPaths(dir)
        paths.runScratch.mkdirs()
        try {
            val journal = context.getDatabasePath(BiohackStoreProvider.DEFAULT_DB_NAME)
            var without = leftOut
            val (digest, result) = synchronized(CoreFood) {
                var digest: String? = null
                if (without == null) try {
                    // The live journal is opened with Android's SQLite: no `biohack.*` op may have it open meanwhile. The live
                    // core store's rows come through the core (`liveFoodCut`).
                    val firstCut = if (journal.isFile) com.noop.biohack.BiohackFileGate.journal.kotlinSide { liveFoodCut(context, journal) } else null
                    digest = stageSidecars(context, paths.extrasDir)
                    if (digest != null && CoreBiohack.unfinishedMealWrite(File(paths.extrasDir, journal.name).absolutePath)) {
                        return@withLock unfinishedFoodExport
                    }
                    if (digest != null && firstCut != liveFoodCut(context, File(paths.extrasDir, journal.name))) {
                        return@withLock Result.Failed("Food changed during export. Try again.", retryExport = true)
                    }
                } catch (damaged: SQLiteDatabaseCorruptException) {
                    android.util.Log.w("CoreBackup", "the dose journal cannot be copied, so this backup is without it", damaged)
                    digest = null
                    without = BiohackStoreProvider.leftOutAsDamaged(context)
                }
                without?.let { stageSidecarsWithout(context, paths.extrasDir, it) }
                // Only read journal-backed behaviours when the journal was actually staged.
                val snapshot = BackupSettingsBridge.snapshotJson(context, includeJournal = digest != null)
                val settings = JSONObject(snapshot ?: "{}").apply {
                    digest?.let { put(JOURNAL_DIGEST, it) }
                }.toString()
                digest to write(paths, settings)
            }
            if (result == Result.Done && digest != null) DoseArchive.validate(paths.stagedArchive, File(paths.runScratch, "check"), true, digest)
            // Reclaim staged sidecar & snapshot scratch before streaming the archive to SAF output.
            paths.runScratch.deleteRecursively()
            without?.takeIf { result == Result.Done && hasDosesThere() }?.let { return@withLock Result.Failed(GooseFormatter.fullerBackupStays(it)) }
            if (result == Result.Done) paths.stagedArchive.inputStream().use { it.copyTo(out) }
            without?.takeIf { result == Result.Done }?.let(Result::DoneWithoutDoses) ?: result
        } catch (failure: Exception) {
            android.util.Log.w("CoreBackup", "export failed", failure)
            // The core's words when it has some for the wearer, and else the one sentence. The error itself is for the log.
            Result.Failed((failure as? CoreBiohackException)?.let(::saidWhy) ?: EXPORT_FAILURE, retryExport = true)
        } finally {
            paths.stagedArchive.delete()
            paths.runScratch.deleteRecursively()
        }
    }

    /** The backup or vault that the user chose, to read. Null when the phone does not open it. Every restore opens its file here. */
    internal fun openChosen(context: Context, chosen: android.net.Uri): InputStream? {
        if (inSample()) throw java.io.IOException(RESTORE_IN_SAMPLE)
        return context.contentResolver.openInputStream(chosen)
    }

    /** Restores the backup that the user chose. "openInput" says that the phone did not open it. */
    fun import(
        context: Context,
        chosen: android.net.Uri,
        allowOversize: Boolean = false,
        lease: com.noop.ProcessWriterAdmission.Lease? = null,
    ): Result {
        if (inSample()) return Result.Failed(RESTORE_IN_SAMPLE)
        val input = runCatching { openChosen(context, chosen) }.getOrNull() ?: return Result.Failed("openInput")
        return input.use { import(context, it, allowOversize, lease) }
    }

    fun import(
        context: Context,
        input: InputStream,
        allowOversize: Boolean = false,
        lease: com.noop.ProcessWriterAdmission.Lease? = null,
    ): Result {
        if (!CoreRuntime.available) return Result.Failed("noCore")
        return restore(context, input, allowOversize, lease = lease).also(::logIfFailed)
    }

    /** Retries the archive retained after an oversized restore request. */
    fun importStagedAnyway(context: Context): Result = restore(context, null, true).also(::logIfFailed)

    /** The text of a restore that failed names files and internals. No page prints it: `gooseRestoreFailure` reads what happened. */
    private fun logIfFailed(result: Result) {
        if (result is Result.Failed) android.util.Log.w("CoreBackup", "restore failed: ${result.why}")
    }

    internal fun restore(
        context: Context,
        input: InputStream?,
        allowOversize: Boolean,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        lease: com.noop.ProcessWriterAdmission.Lease? = null,
        finalize: (Context, File, Result) -> Result = ::finalizePairBeforeCommit,
        rollback: (Context) -> Boolean = { ctx -> DoseArchive.rollbackToAllOld(ctx) },
        captureRollback: (Context) -> File = { ctx -> DoseArchive.captureRollbackSnapshot(ctx) },
        writesBoundNanos: Long = CoreStoreLatch.WRITES_BOUND_NANOS,
        admissionBoundNanos: Long = ACQUIRE_BOUND_NANOS,
        journalBoundNanos: Long = ACQUIRE_BOUND_NANOS,
        replaceCore: (String, String, Boolean) -> String? = { path, scratch, large ->
            CoreRead.open(context)
            CoreRuntime.importBackup(path, scratch, large)
        },
    ): Result = runBlocking {
        if (inSample()) return@runBlocking Result.Failed(RESTORE_IN_SAMPLE)
        suspend fun runRestore(): Result {
            return try {
                val dir = scratch(context)
                // The core's session opens before the store latch closes (opening it is a write route); replaceCore's own
                // open is then a no-op.
                CoreRead.open(context)
                // Nothing is staged before this lock is held, so a lock not acquired within the bound is the busy refusal.
                val journalWaitStarted = System.nanoTime()
                val result = CoreUserInputs.withJournalWriteLockWithin(journalBoundNanos) { scope ->
                    // DC-DUR-008: Check durable unfinished operation under the journal lock BEFORE overwriting scratch
                    // (`import.noopbak`) or touching `pending`, returning recovery pending with its operation ID.
                    val unfinishedId = DoseArchive.unfinishedOperationId(context)
                    if (unfinishedId != null) {
                        return@withJournalWriteLockWithin Result.Failed(
                            "recoveryPending:$unfinishedId A previous restore ($unfinishedId) is still pending recovery. Reconcile recovery before restoring again.",
                        )
                    }
                    if (DoseArchive.isRecoveryQuarantined(context)) {
                        return@withJournalWriteLockWithin Result.Failed(
                            "recoveryPending:quarantined A previous restore is still quarantined. Reconcile recovery before restoring again.",
                        )
                    }
                    // The core's store was replaced earlier in this process: only a restart opens it (CoreStoreLatch).
                    if (CoreStoreFile.latch.replaced) {
                        return@withJournalWriteLockWithin Result.Failed("An earlier restore replaced the data. Restart Goose before restoring again.")
                    }
                    val staged = File(dir, "import.noopbak")
                    if (input != null) staged.outputStream().use { input.copyTo(it) }
                    if (!staged.isFile) return@withJournalWriteLockWithin Result.Failed("noStagedFile")
                    val pending = DoseArchive.pending(context)
                    pending.deleteRecursively()
                    val hasJournal = try { DoseArchive.validate(staged, pending, allowOversize) }
                    catch (e: DoseArchive.Oversize) { pending.deleteRecursively(); return@withJournalWriteLockWithin Result.TooLarge(e.entry) }
                    catch (e: Exception) { pending.deleteRecursively(); return@withJournalWriteLockWithin Result.Failed("The archive could not be verified. Your current data was kept.") }
                    val working = if (hasJournal) pending else dir
                    if (hasJournal) {
                        val journal = File(restoredExtrasDir(working), BiohackStoreProvider.DEFAULT_DB_NAME)
                        File(working, DoseArchive.SWAP_MARKER).outputStream().use { marker ->
                            marker.write(digest(journal).toByteArray())
                            marker.fd.sync()
                        }
                    } else {
                        restoredSettings(dir).delete()
                        restoredExtrasDir(dir).deleteRecursively()
                        pending.deleteRecursively()
                    }
                    // Writes into the core stop here, and those already running finish, before the rollback image is
                    // taken: nothing accepted after the image can be lost by a rollback (CoreStoreLatch). The finally below,
                    // still inside the journal write lock, reopens the latch if this call closed it and the restore never
                    // reached the core's swap; a latch another restore closed is that restore's to reopen.
                    val begin = CoreStoreFile.latch.beginRestore(writesBoundNanos)
                    if (begin == CoreStoreLatch.Begin.BUSY) {
                        // A write already running did not finish within the bound: the latch is open again, nothing was
                        // imaged or replaced, and the restore stops as a pre-swap refusal does (the data is unchanged).
                        pending.deleteRecursively()
                        staged.delete()
                        restoredSettings(dir).delete()
                        restoredExtrasDir(dir).deleteRecursively()
                        com.noop.notif.ActivitySuggestionNotifier.cancelRestartNotice(context)
                        return@withJournalWriteLockWithin Result.Failed(BUSY_REFUSAL)
                    }
                    val closedHere = begin == CoreStoreLatch.Begin.CLOSED
                    try {
                    // Finding #2 + #1a: capture a consistent rollback copy of BOTH live stores + prior
                    // scoring debt BEFORE touching either store, bound to this operation's token.
                    val priorArmedOpId = DoseArchive.armedOperationId(context)
                    val armedOpId: String?
                    try {
                        val admission = com.noop.NoopApplication.writerAdmissionOrNull(context)
                        val scoped = admission?.beginScopedRestore("restore-rollback:${UUID.randomUUID()}")
                        try {
                            captureRollback(context)
                            if (!hasJournal && scoped != null) forgetMealDoses(context, scoped)
                        } finally {
                            if (scoped != null) admission.endScopedRestore(scoped)
                        }
                        armedOpId = DoseArchive.armedOperationId(context)
                        check(armedOpId != null && armedOpId != priorArmedOpId) { "Restore did not arm its own rollback record." }
                        if (hasJournal) DoseArchive.bindPreparedPair(context, armedOpId)
                    } catch (e: Exception) {
                        if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                        if (DoseArchive.hasArmedRollback(context)) {
                            // Nothing was replaced yet: retire the record instead of rolling back, which would replace the
                            // core's live store under its open connection with a copy of itself.
                            val unswapped = DoseArchive.armedOperationId(context)?.let { DoseArchive.finishUnswappedRestore(context, it) }
                            if (unswapped != true) DoseArchive.markRecoveryQuarantined()
                        } else if (hasJournal) pending.deleteRecursively()
                        staged.delete()
                        return@withJournalWriteLockWithin Result.Failed("Could not prepare existing stores safely for restore: ${e.message}")
                    }

                    // Finding #1: ONE atomic recover-or-commit protocol covering EVERY post-arm exit
                    // (replacement throw, parse/remount error, finalize failure, or coroutine cancellation).
                    // A rollback replaces the core's live store with a plain file copy while the core's session still has
                    // the old file open: in a running app (the core's library loaded) its later writes reach only that old
                    // file, so the app must restart before anything else is logged, as after a successful restore.
                    val reopenAfterRollback = if (CoreRuntime.available) " Restart Goose before logging anything else." else ""
                    suspend fun abortAndRecover(reason: String, cleanupStaged: Boolean): Result.Failed =
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            if (cleanupStaged) staged.delete()
                            val phase = DoseArchive.commitPhase(context)
                            val committed = phase == DoseArchive.RestoreCommitPhase.COMMITTED ||
                                phase == DoseArchive.RestoreCommitPhase.SETTLED
                            if (committed) scope.storeRestored()
                            val recovered = runCatchingCancellable { rollback(context) }.getOrDefault(false)
                            if (committed) {
                                if (!recovered) DoseArchive.markRecoveryQuarantined()
                                Result.Failed("$reason Restore is committed. Restart to finish opening the stores.")
                            } else if (recovered) {
                                Result.Failed("$reason Both stores were rolled back to your previous data.$reopenAfterRollback")
                            } else {
                                DoseArchive.markRecoveryQuarantined()
                                // Keep pending & rollbackDir durable and quarantine live writers until repaired.
                                Result.Failed("$reason Rollback did not complete cleanly; recovery remains locked until repaired.")
                            }
                        }

                    var committedAllNew = false
                    try {
                        val coreAnswer = replaceCore(staged.path, working.path, allowOversize)
                        // Debug builds: a device check can turn the next answer after a real swap into a failure, to reach
                        // the rollback that follows a swap (RestoreFaultReceiver, debug source set).
                        val rawReplace = afterCoreRestoreForTest?.takeIf { BuildConfig.DEBUG }?.invoke(coreAnswer) ?: coreAnswer
                        val parsed = parse(rawReplace)
                        if (parsed !is Result.TooLarge) staged.delete()
                        val failure = (parsed as? Result.Failed)?.why
                        val failureDescription = when (failure) {
                            "copyFailedKept" -> "The replacement database could not be copied."
                            "postRestoreRolledBack" -> "The replacement database failed verification and rollback was attempted."
                            "postRestoreRemoved" -> "The replacement database failed verification and was removed."
                            else -> null
                        }
                        if (failureDescription != null) {
                            abortAndRecover("$failureDescription ($failure).", cleanupStaged = false)
                        } else if (parsed == Result.Imported) {
                            CoreStoreFile.verify(context)
                            // DC-DUR-009: Pre-commit finalize is strictly restricted to journal digest, food-cut
                            // verification, and journal database replacement — no link, prefs, or settings mutations yet.
                            val finished = finalize(context, working, parsed)
                            if (finished is Result.Failed) {
                                abortAndRecover(finished.why, cleanupStaged = false)
                            } else {
                                val liveJournal = DoseArchive.journalFile(context)
                                // A phone without a journal, and a backup without one: the next start makes it.
                                if (hasJournal || liveJournal.exists()) {
                                    com.noop.biohack.BiohackFileGate.journal.kotlinSide { CoreBackup.validateJournal(liveJournal) }
                                }
                                DoseArchive.markRestoreCommitted(
                                    context,
                                    expectedOperationId = armedOpId,
                                    stagingDir = working,
                                )
                                scope.storeRestored()
                                committedAllNew = true
                                if (working != pending) {
                                    restoredSettings(working).delete()
                                    restoredExtrasDir(working).deleteRecursively()
                                }
                                if (!DoseArchive.finishCommittedRestore(context)) {
                                    return@withJournalWriteLockWithin Result.Failed("Restore is committed. Restart to finish verifying the stores.")
                                }
                                CoreStoreFile.latch.settle(CoreStoreLatch.Outcome.RESTORED)
                                takeCommittedSidecarResult(armedOpId, finished)
                            }
                        } else {
                            val why = (parsed as? Result.Failed)?.why
                            if (parsed is Result.TooLarge || (why != null && CoreStoreLatch.isRefusalBeforeSwap(why))) {
                                // The core refused before it touched its live store (BackupArchive.restore), and the journal
                                // is replaced only after an import: nothing changed, so nothing is rolled back. A rollback
                                // would replace the core's store under its open connection.
                                val unchanged = if (parsed is Result.TooLarge) parsed else Result.Failed("$why Your current data is untouched.")
                                if (DoseArchive.finishUnswappedRestore(context, checkNotNull(armedOpId))) unchanged
                                else Result.Failed("Could not finish restore cleanup. Restart before retrying.")
                            } else {
                                abortAndRecover(why ?: "Restore failed.", cleanupStaged = false)
                            }
                        }
                    } catch (cancel: kotlin.coroutines.cancellation.CancellationException) {
                        if (!committedAllNew) {
                            abortAndRecover("Restore was cancelled.", cleanupStaged = true)
                        }
                        throw cancel
                    } catch (failure: Throwable) {
                        if (!committedAllNew) {
                            abortAndRecover(failure.message ?: failure.javaClass.simpleName, cleanupStaged = true)
                        } else {
                            throw failure
                        }
                    }
                    } finally {
                        if (closedHere) {
                            CoreStoreFile.latch.endRestore()
                            // Reopened: a notice a tapped action posted during this restore no longer says what is true.
                            if (!CoreStoreFile.latch.refusesWrites) com.noop.notif.ActivitySuggestionNotifier.cancelRestartNotice(context)
                        }
                    }
                } ?: run {
                    logAcquireTimeout("journal", writerAdmission?.activeWriter?.value, journalWaitStarted)
                    return Result.Failed(BUSY_REFUSAL)
                }
                result
            } catch (e: CoreUserInputs.RestartRequired) {
                Result.Failed(e.message.orEmpty())
            }
        }

        if (writerAdmission == null) return@runBlocking runRestore()
        val inheritedLease = lease ?: writerAdmission.currentThreadLeaseOrNull()
        val admissionWaitStarted = System.nanoTime()
        when (val admitted = writerAdmission.admitWithin(
            kind = com.noop.ProcessWriterAdmission.Kind.RESTORE,
            lease = inheritedLease,
            boundNanos = admissionBoundNanos,
        ) { runRestore() }) {
            // The start-up barrier or the admission lock was not passed within the bound: runRestore never ran.
            null -> {
                logAcquireTimeout("admission", writerAdmission.activeWriter.value, admissionWaitStarted)
                Result.Failed(BUSY_REFUSAL)
            }
            is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedSampleMode ->
                Result.Failed(RESTORE_IN_SAMPLE)
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration ->
                Result.Failed("Restore was rejected by writer admission or recovery quarantine.")
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry ->
                Result.Failed("Restore cannot run inside another active write.")
        }
    }

    /**
     * The journal stays, and the meals beside it are the backup's from now on. So the next start works out again what meals give. Before the
     * stores are replaced: the image for a way back is taken, and after it the core takes no write. A journal that does not open has nothing
     * to work out from, and its own card.
     */
    private suspend fun forgetMealDoses(context: Context, scoped: com.noop.ProcessWriterAdmission.ScopedRestoreToken) {
        val journal = DoseArchive.journalFile(context)
        if (!journal.isFile || !CoreBiohack.available) return
        runCatchingCancellable { CoreBiohack.forgetMealDoses(journal.absolutePath, DoseArchive.ticket(journal, scoped)) }
            .onFailure { android.util.Log.w("CoreBackup", "what meals give is not worked out again in the journal that stays", it) }
    }

    /**
     * Pre-commit pair-only finalizer (`DC-DUR-009`, `DC-DUR-014`): verifies journal digest and food cut against
     * the live swapped core and atomically replaces `goose_biohack.sqlite`. Never mutates link ledger, settings,
     * `defaults.plist`, or Goose prefs before `COMMITTED`.
     */
    internal fun finalizePairBeforeCommit(context: Context, dir: File, parsed: Result): Result {
        if (parsed != Result.Imported) return parsed
        CoreInputLanes.forgetRepairAfterRestore(context)
        val settings = restoredSettings(dir)
        val expected = DoseArchive.optionalMetadata(settings)?.optString(JOURNAL_DIGEST)?.ifBlank { null }
            ?: File(dir, DoseArchive.SWAP_MARKER).takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }
        val extras = restoredExtrasDir(dir)
        if (extras.isDirectory || expected != null) {
            val journalFailure = verifyAndReplaceJournalOnly(context, extras, expected)
            if (journalFailure != null) {
                return Result.Failed("The core was restored. $journalFailure Restart before continuing.")
            }
        }
        return Result.Imported
    }

    /**
     * Finalizes a parsed SwiftCore import result. While an uncommitted (`ARMED`) restore operation is active,
     * runs strictly pair-only (`finalizePairBeforeCommit`, `DC-DUR-009`); standalone sidecar callers run
     * journal verification plus sidecar application.
     */
    internal fun finalizeImport(context: Context, dir: File, parsed: Result): Result {
        if (parsed != Result.Imported) return parsed
        val phase = DoseArchive.commitPhase(context)
        if (phase != null && phase != DoseArchive.RestoreCommitPhase.COMMITTED && phase != DoseArchive.RestoreCommitPhase.SETTLED) {
            return finalizePairBeforeCommit(context, dir, parsed)
        }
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
    /** Durable preserved staged link sidecar directory under `filesDir` (`DC-DUR-011`). */
    internal fun pendingLinkSidecarFile(context: Context): File =
        File(File(context.filesDir, "pending-link-sidecar"), LINK_LEDGER_ENTRY)
    private fun pendingLinkSidecarMetaFile(context: Context): File =
        File(File(context.filesDir, "pending-link-sidecar"), "pending-link-sidecar.json")

    private val committedSidecarOutcomes = java.util.concurrent.ConcurrentHashMap<String, SidecarRestoreOutcome>()

    private fun takeCommittedSidecarResult(operationId: String?, fallback: Result): Result {
        if (operationId == null) return fallback
        val outcome = committedSidecarOutcomes.remove(operationId) ?: return fallback
        val linkOutcome = outcome.linkSidecarRestoreOutcome
        return if (linkOutcome is LinkRestoreResult.RefusedUnexportedLocalData) {
            Result.ImportedWithLinkSidecarPreserved(
                linkSidecarRestoreOutcome = linkOutcome,
                preservedStagedLinkSidecar = outcome.preservedStagedLinkSidecar,
            )
        } else {
            fallback
        }
    }

    /** The link ledger sidecar's entry name: the database file's own name. */
    internal const val LINK_LEDGER_ENTRY = com.noop.ble.ledger.SqliteLinkLedger.DEFAULT_DB_NAME

    internal const val FOOD_CUT = "gooseJournalFoodSha256"
    internal const val JOURNAL_DIGEST = "gooseDoseJournalSha256"

    /** In a backup without the doses: why, in the core's words ([Result.DoneWithoutDoses]). In the same entry as the two above. */
    internal const val JOURNAL_LEFT_OUT = "gooseDoseJournalLeftOut"

    /**
     * Why the doses are not in the backup at [chosen], as the backup says of itself, or that it has no journal, or none with an entry. Null
     * when they are in it.
     * A restore leaves the doses of this phone then ([restore]), and the question before it says so.
     */
    internal fun dosesLeftOutOf(context: Context, chosen: android.net.Uri): String? = try {
        openChosen(context, chosen)?.use { input ->
            val zip = ZipInputStream(input.buffered())
            var said: String? = null
            for (entry in generateSequence { zip.nextEntry }) {
                val name = entry.name.substringAfterLast('/')
                if (name == BiohackStoreProvider.DEFAULT_DB_NAME) {
                    val journal = File.createTempFile("look-", ".sqlite", scratch(context))
                    return@use try {
                        journal.outputStream().use { zip.copyTo(it) }
                        if (DoseArchive.hasEntries(journal)) null else GooseFormatter.noJournalInIt
                    } finally {
                        journal.delete()
                    }
                }
                if (name == GooseBackupPrefsCodec.ENTRY_NAME) {
                    said = JSONObject(zip.readBytes().decodeToString()).optString(JOURNAL_LEFT_OUT).ifBlank { null }
                }
            }
            said ?: GooseFormatter.noJournalInIt
        }
    } catch (unread: Exception) {
        // What is wrong with the file is for the restore to say. It changes nothing before it has checked the whole of it.
        android.util.Log.w("CoreBackup", "the backup does not say what is in it", unread)
        null
    }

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

    /** The food cut of a copy of the core store ([image], a file only this code has open) against [journal]. */
    internal fun journalFoodCut(image: File, journal: File): String? =
        foodCut(journalFoodIds(journal)) { ids -> imageFoodRows(image, ids) }

    /**
     * The food cut of the live core store against [journal]. The core has that store open, so its rows come through the
     * core's own SQLite ([CoreStoreFile.foodRows]); the digest is the same as [journalFoodCut] of a copy taken at that moment.
     */
    internal fun liveFoodCut(context: Context, journal: File): String? =
        foodCut(journalFoodIds(journal)) { ids -> CoreStoreFile.foodRows(context, ids) }

    private fun journalFoodIds(journal: File): Set<String> {
        return StoreFile.open(journal.path, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT payload FROM dose_logs", null).use { rows ->
                buildSet {
                    while (rows.moveToNext()) {
                        // One that cannot be read names no food. Its row is in the backup as it is.
                        val dose = try { JSONObject(rows.getString(0)) } catch (_: org.json.JSONException) { continue }
                        if (dose.optString("sourceKind").startsWith("FOOD_LOG_")) {
                            val ref = dose.optString("externalRefId")
                            if (ref.startsWith("food:")) add(ref.removePrefix("food:").substringBeforeLast(":"))
                        }
                    }
                }
            }
        }
    }

    /** Each `foodLogEntry` row of [image] named in [ids] that exists, as (column, `Cursor.getString` text or null) pairs. */
    internal fun imageFoodRows(image: File, ids: List<String>): Map<String, List<Pair<String, String?>>> {
        val found = LinkedHashMap<String, List<Pair<String, String?>>>()
        StoreFile.open(image.path, SQLiteDatabase.OPEN_READONLY).use { core ->
            for (id in ids) {
                core.rawQuery("SELECT * FROM foodLogEntry WHERE id = ?", arrayOf(id)).use { cursor ->
                    if (cursor.moveToFirst()) {
                        found[id] = cursor.columnNames.map { name ->
                            val column = cursor.getColumnIndexOrThrow(name)
                            name to (if (cursor.isNull(column)) null else cursor.getString(column))
                        }
                    }
                }
            }
        }
        return found
    }

    /**
     * SHA-256 of the food rows the journal's food-derived doses point at: per id in order, the id, then each column name
     * and its text in name order (null as JSON null). [rows] is asked once, only when there is an id.
     */
    internal fun foodCut(ids: Set<String>, rows: (List<String>) -> Map<String, List<Pair<String, String?>>>): String? {
        if (ids.isEmpty()) return null
        val sorted = ids.sorted()
        val found = rows(sorted)
        val facts = JSONArray()
        for (id in sorted) {
            val entry = JSONArray().put(id)
            found[id]?.sortedBy { it.first }?.forEach { (name, value) -> entry.put(name).put(value ?: JSONObject.NULL) }
            facts.put(entry)
        }
        return MessageDigest.getInstance("SHA-256").digest(facts.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    internal fun stageExportSidecars(context: Context, extrasDir: File): String? = stageExtras(context, extrasDir, leftOut = null)

    /** All but the journal, and why it is not there. The journal's file is not opened. */
    private fun stageSidecarsWithout(context: Context, extrasDir: File, leftOut: String) {
        stageExtras(context, extrasDir, leftOut)
    }

    private fun stageExtras(context: Context, extrasDir: File, leftOut: String?): String? {
        extrasDir.deleteRecursively()
        extrasDir.mkdirs()
        // 1. Biohack SQLite vault — transactionally consistent snapshot via Swift `biohack.backupSnapshot` when available
        //    (checking `walBusy == 0 && integrityOk` + SHA-256), else `VACUUM INTO`.
        val db = context.getDatabasePath(BiohackStoreProvider.DEFAULT_DB_NAME)
        val journalDigest = if (db.isFile && leftOut == null) {
            val staged = File(extrasDir, db.name)
            val saved = if (CoreBiohack.available && !DoseArchive.isRecoveryQuarantined(context)) {
                try {
                    val admission = com.noop.NoopApplication.writerAdmissionOrNull(context)
                    val opId = "export-snap:${UUID.randomUUID()}"
                    val scoped = admission?.beginScopedRestore(opId)
                    if (scoped != null) {
                        try {
                            val ticket = CoreRuntime.BiohackAdmission.Ticket(
                                dbPath = db.absolutePath,
                                openMode = CoreRuntime.BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                                operationId = scoped.operationId,
                                expectedGeneration = scoped.expectedGeneration,
                                scopedRestoreToken = scoped.token,
                            )
                            val res = runBlocking { CoreBiohack.backupSnapshot(db.absolutePath, staged.absolutePath, ticket) }
                            res.created && res.walBusy == 0 && res.integrityOk &&
                                (res.sha256Hex.isNullOrBlank() || digest(staged).equals(res.sha256Hex, ignoreCase = true))
                        } finally {
                            admission.endScopedRestore(scoped)
                        }
                    } else {
                        false
                    }
                } catch (e: kotlinx.serialization.SerializationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            } || com.noop.biohack.BiohackFileGate.journal.kotlinSide {
                snapshotSqliteFileViaVacuumInto(db, staged)
            }
            if (!saved) throw IOException("The dose journal could not be saved.")
            digest(staged)
        } else null
        // 2. The core's own settings: goals, rest days and training. They are nowhere else, so a backup without them is no backup.
        val plist = DoseArchive.coreDefaults(context)
        if (plist.isFile && plist.length() > 0L) plist.copyTo(File(extrasDir, "defaults.plist"), overwrite = true)
        // 3. Key non-PII NoopPrefs toggles.
        val prefs = BackupSettingsBridge.goosePrefsSnapshotJson(context)
        if (prefs != null || journalDigest != null || leftOut != null) {
            val metadata = JSONObject(prefs ?: "{}")
            leftOut?.let { metadata.put(JOURNAL_LEFT_OUT, it) }
            journalDigest?.let {
                metadata.put(JOURNAL_DIGEST, it)
                liveFoodCut(context, File(extrasDir, db.name))?.let { cut -> metadata.put(FOOD_CUT, cut) }
            }
            File(extrasDir, com.noop.data.GooseBackupPrefsCodec.ENTRY_NAME).writeText(metadata.toString())
        }
        // Link ledger and firmware capabilities share one checkpointed image. It says how the strap was reached and holds nothing of the
        // user, so the backup is made without it.
        runCatching {
            com.noop.ble.ledger.SqliteLinkLedger(context).use { it.snapshotTo(File(extrasDir, LINK_LEDGER_ENTRY)) }
        }.onFailure { android.util.Log.w("CoreBackup", "the backup is without the link ledger", it) }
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
                StoreFile.open(sourceDb.absolutePath, SQLiteDatabase.OPEN_READONLY).use { db ->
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
            StoreFile.open(sourceDb.absolutePath, SQLiteDatabase.OPEN_READWRITE).use { db ->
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
        StoreFile.open(restored.path, SQLiteDatabase.OPEN_READONLY).use { db ->
            check(db.version in 1..BiohackStoreProvider.DB_VERSION && db.isDatabaseIntegrityOk) { "The dose journal could not be read." }
            db.rawQuery("SELECT id, takenAt, payload FROM dose_logs LIMIT 0", null).use { it.count }
        }
    }

    private fun verifyAndReplaceJournalOnly(context: Context, extras: File, expected: String? = null): String? {
        val stagedJournal = File(extras, BiohackStoreProvider.DEFAULT_DB_NAME)
        return runCatching {
            val prefs = File(extras, com.noop.data.GooseBackupPrefsCodec.ENTRY_NAME)
            val metadata = DoseArchive.optionalMetadata(prefs) ?: JSONObject()
            val advertised = metadata.optString(JOURNAL_DIGEST).ifBlank { null }
            val required = expected ?: advertised
            if (required != null) {
                check(stagedJournal.isFile && digest(stagedJournal) == required && advertised == required) {
                    "The archived dose journal is missing or differs from its recorded copy."
                }
                check(metadata.optString(FOOD_CUT).ifBlank { null } == liveFoodCut(context, stagedJournal)) {
                    "The food and dose journal come from different saves."
                }
            }
            if (stagedJournal.isFile && DoseArchive.hasEntries(stagedJournal)) {
                com.noop.biohack.BiohackStoreProvider.replaceMountedDatabase {
                    check(restoreSqliteSidecar(stagedJournal, context.getDatabasePath(stagedJournal.name))) {
                        "The archived dose journal could not be read."
                    }
                }
                com.noop.biohack.BiohackMutationSignal.noteCommitted()
            }
        }.exceptionOrNull()?.let { "The dose journal could not be verified. Its previous copy was kept." }
    }

    /**
     * Drains post-commit sidecar debt (`link_ledger`, `settings`, `defaults_plist`, `goose_prefs`) for a
     * `COMMITTED` restore operation (`DC-DUR-011`, `DC-DUR-012`, `DC-DUR-013`).
     *
     * Each sidecar is verified from reopened durable storage before its receipt is journaled per operation
     * into `ROLLBACK_META`, so an interrupted or failing step replays idempotently without losing staged files.
     */
    internal fun drainCommittedSidecars(
        context: Context,
        stagingDir: File,
        operationId: String,
        meta: JSONObject,
    ): SidecarRestoreOutcome {
        val owedArr = meta.optJSONArray("owedSidecars") ?: return SidecarRestoreOutcome()
        val stagedMembers = meta.optJSONObject("stagedMembers") ?: JSONObject()
        var receipts = meta.optJSONObject("sidecarReceipts") ?: JSONObject()
        val extras = restoredExtrasDir(stagingDir)

        var linkOutcome: LinkRestoreResult? = null
        var preservedStagedLink: File? = null

        for (i in 0 until owedArr.length()) {
            val kind = owedArr.optString(i)
            when (kind) {
                "link_ledger" -> {
                    val stagedLink = File(extras, LINK_LEDGER_ENTRY)
                    val expectedSha = stagedMembers.optJSONObject(LINK_LEDGER_ENTRY)?.optString("sha256")
                        ?.takeIf { it.isNotBlank() } ?: stagedLink.takeIf { it.isFile }?.let(::digest)
                    val existingReceipt = receipts.optJSONObject("link_ledger")
                    if (existingReceipt != null &&
                        existingReceipt.optString("operationId") == operationId &&
                        expectedSha != null &&
                        existingReceipt.optString("sha256") == expectedSha &&
                        isLinkReceiptDurableOnDisk(context, existingReceipt, expectedSha)
                    ) {
                        val hydrated = hydrateLinkOutcomeFromReceipt(context, existingReceipt)
                        linkOutcome = hydrated.first
                        preservedStagedLink = hydrated.second
                        continue
                    }

                    check(stagedLink.isFile) { "Committed restore missing owed link ledger sidecar." }
                    val actualSha = digest(stagedLink)
                    check(expectedSha == null || actualSha == expectedSha) { "Staged link ledger digest changed." }

                    val applied = applyCommittedLinkSidecar(context, stagedLink, operationId, actualSha)
                    linkOutcome = applied.first
                    preservedStagedLink = applied.second

                    val receipt = encodeLinkReceipt(context, operationId, actualSha, linkOutcome)
                    DoseArchive.recordSidecarReceipt(context, operationId, "link_ledger", receipt)
                    receipts = DoseArchive.optionalMetadata(File(DoseArchive.rollbackDir(context), "rollback-meta.json"))
                        ?.optJSONObject("sidecarReceipts") ?: receipts
                }

                "settings" -> {
                    val settingsFile = restoredSettings(stagingDir)
                    val expectedSha = stagedMembers.optJSONObject("restored-settings.json")?.optString("sha256")
                        ?.takeIf { it.isNotBlank() } ?: settingsFile.takeIf { it.isFile }?.let(::digest)
                    val existingReceipt = receipts.optJSONObject("settings")
                    if (existingReceipt != null &&
                        existingReceipt.optString("operationId") == operationId &&
                        expectedSha != null &&
                        existingReceipt.optString("sha256") == expectedSha &&
                        settingsFile.isFile &&
                        verifySettingsProjectionOnReopenedDisk(context, settingsFile.readText(Charsets.UTF_8), preSnapshots = null)
                    ) {
                        continue
                    }
                    check(settingsFile.isFile) { "Committed restore missing owed settings.json sidecar." }
                    val actualSha = digest(settingsFile)
                    check(expectedSha == null || actualSha == expectedSha) { "Staged settings.json digest changed." }

                    val settingsText = settingsFile.readText(Charsets.UTF_8)
                    val preSnapshots = captureAllDurableSettingsFiles(context)
                    val report = BackupSettingsBridge.apply(context, settingsText)
                    check(verifySettingsProjectionOnReopenedDisk(context, settingsText, preSnapshots)) {
                        "Restored settings.json did not verify against reopened durable storage."
                    }
                    val receipt = JSONObject()
                        .put("operationId", operationId)
                        .put("sha256", actualSha)
                        .put("appliedCount", report.applied.size)
                        .put("skippedCount", report.skipped.size)
                    DoseArchive.recordSidecarReceipt(context, operationId, "settings", receipt)
                    receipts = DoseArchive.optionalMetadata(File(DoseArchive.rollbackDir(context), "rollback-meta.json"))
                        ?.optJSONObject("sidecarReceipts") ?: receipts
                }

                "defaults_plist" -> {
                    val stagedPlist = File(extras, "defaults.plist")
                    val expectedSha = stagedMembers.optJSONObject("defaults.plist")?.optString("sha256")
                        ?.takeIf { it.isNotBlank() } ?: stagedPlist.takeIf { it.isFile }?.let(::digest)
                    val destPlist = DoseArchive.coreDefaults(context)
                    val existingReceipt = receipts.optJSONObject("defaults_plist")
                    if (existingReceipt != null &&
                        existingReceipt.optString("operationId") == operationId &&
                        expectedSha != null &&
                        existingReceipt.optString("sha256") == expectedSha &&
                        destPlist.isFile &&
                        digest(destPlist) == expectedSha
                    ) {
                        continue
                    }
                    check(stagedPlist.isFile && stagedPlist.length() > 0L) {
                        "Committed restore missing owed defaults.plist sidecar."
                    }
                    val actualSha = digest(stagedPlist)
                    check(expectedSha == null || actualSha == expectedSha) { "Staged defaults.plist digest changed." }

                    DoseArchive.copyFileWithSync(stagedPlist, destPlist)
                    // Reopen from disk and verify exact digest (`DC-DUR-012`).
                    check(destPlist.isFile && digest(destPlist) == actualSha) {
                        "Restored defaults.plist failed reopened disk digest verification."
                    }
                    val receipt = JSONObject()
                        .put("operationId", operationId)
                        .put("sha256", actualSha)
                    DoseArchive.recordSidecarReceipt(context, operationId, "defaults_plist", receipt)
                    receipts = DoseArchive.optionalMetadata(File(DoseArchive.rollbackDir(context), "rollback-meta.json"))
                        ?.optJSONObject("sidecarReceipts") ?: receipts
                }

                "goose_prefs" -> {
                    val stagedPrefs = File(extras, GooseBackupPrefsCodec.ENTRY_NAME)
                    val expectedSha = stagedMembers.optJSONObject(GooseBackupPrefsCodec.ENTRY_NAME)?.optString("sha256")
                        ?.takeIf { it.isNotBlank() } ?: stagedPrefs.takeIf { it.isFile }?.let(::digest)
                    val existingReceipt = receipts.optJSONObject("goose_prefs")
                    if (existingReceipt != null &&
                        existingReceipt.optString("operationId") == operationId &&
                        expectedSha != null &&
                        existingReceipt.optString("sha256") == expectedSha &&
                        stagedPrefs.isFile &&
                        verifyGoosePrefsProjectionOnReopenedDisk(context, stagedPrefs.readText(Charsets.UTF_8), preNoopMap = null)
                    ) {
                        continue
                    }
                    check(stagedPrefs.isFile) { "Committed restore missing owed goose_prefs.json sidecar." }
                    val actualSha = digest(stagedPrefs)
                    check(expectedSha == null || actualSha == expectedSha) { "Staged goose_prefs.json digest changed." }

                    val prefsText = stagedPrefs.readText(Charsets.UTF_8)
                    val preNoopMap = readDurableSharedPrefsMap(context, NoopPrefs.NAME)
                    BackupSettingsBridge.applyGoosePrefs(context, prefsText)
                    check(verifyGoosePrefsProjectionOnReopenedDisk(context, prefsText, preNoopMap)) {
                        "Restored goose_prefs.json did not verify against reopened durable storage."
                    }
                    val receipt = JSONObject()
                        .put("operationId", operationId)
                        .put("sha256", actualSha)
                    DoseArchive.recordSidecarReceipt(context, operationId, "goose_prefs", receipt)
                    receipts = DoseArchive.optionalMetadata(File(DoseArchive.rollbackDir(context), "rollback-meta.json"))
                        ?.optJSONObject("sidecarReceipts") ?: receipts
                }
            }
        }

        val outcome = SidecarRestoreOutcome(
            linkSidecarRestoreOutcome = linkOutcome,
            preservedStagedLinkSidecar = preservedStagedLink,
        )
        if (operationId.isNotBlank()) {
            committedSidecarOutcomes[operationId] = outcome
        }
        return outcome
    }

    /**
     * Merges [stagedLink] behind `COMMITTED`, keying the effect by [operationId] and [stagedSha256],
     * distinguishing invalid input from I/O failure, and durably preserving a refused staged link with
     * its outcome (`DC-DUR-011`).
     */
    private fun applyCommittedLinkSidecar(
        context: Context,
        stagedLink: File,
        operationId: String,
        stagedSha256: String,
    ): Pair<LinkRestoreResult, File?> {
        val linkKey = "restore:$operationId:$stagedSha256"
        val outcome: LinkRestoreResult = try {
            com.noop.ble.ledger.SqliteLinkLedger(context).use { ledger ->
                ledger.restoreFrom(stagedLink, operationId = linkKey)
            }
        } catch (corrupt: SQLiteDatabaseCorruptException) {
            android.util.Log.w("CoreBackup", "Ignoring corrupt staged link ledger sidecar", corrupt)
            LinkRestoreResult.IgnoredInvalid
        } catch (mismatch: android.database.sqlite.SQLiteDatatypeMismatchException) {
            android.util.Log.w("CoreBackup", "Ignoring malformed staged link ledger sidecar", mismatch)
            LinkRestoreResult.IgnoredInvalid
        } catch (io: IOException) {
            throw io
        } catch (sqliteIo: android.database.sqlite.SQLiteException) {
            throw IOException("I/O or lock failure merging link ledger sidecar: ${sqliteIo.message}", sqliteIo)
        }

        if (outcome is LinkRestoreResult.RefusedUnexportedLocalData) {
            val dest = pendingLinkSidecarFile(context)
            DoseArchive.copyFileWithSync(stagedLink, dest)
            if (!dest.isFile || digest(dest) != stagedSha256) {
                throw IOException("Preserved staged link sidecar failed post-copy digest verification.")
            }
            val metaFile = pendingLinkSidecarMetaFile(context)
            val metaJson = JSONObject()
                .put("operationId", operationId)
                .put("sha256", stagedSha256)
                .put("unexportedRowCount", outcome.unexportedRowCount)
                .put("oldestUnexportedTsMs", outcome.oldestUnexportedTsMs ?: JSONObject.NULL)
            val tempMeta = File.createTempFile("link-meta-", ".json", dest.parentFile)
            try {
                tempMeta.outputStream().use { out ->
                    out.write(metaJson.toString().toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                Files.move(tempMeta.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                tempMeta.delete()
            }
            return outcome to dest
        }
        return outcome to null
    }

    private fun liveLinkLedgerIdentity(context: Context): String {
        val dbFile = context.getDatabasePath(LINK_LEDGER_ENTRY)
        return if (dbFile.isFile) "${dbFile.length()}:${dbFile.lastModified()}" else "absent"
    }

    private fun encodeLinkReceipt(
        context: Context,
        operationId: String,
        sha256: String,
        outcome: LinkRestoreResult?,
    ): JSONObject {
        val obj = JSONObject()
            .put("operationId", operationId)
            .put("sha256", sha256)
            .put("ledgerIdentity", liveLinkLedgerIdentity(context))
        when (outcome) {
            is LinkRestoreResult.RefusedUnexportedLocalData -> {
                obj.put("outcome", "refused")
                    .put("unexportedRowCount", outcome.unexportedRowCount)
                    .put("oldestUnexportedTsMs", outcome.oldestUnexportedTsMs ?: JSONObject.NULL)
            }
            is LinkRestoreResult.IgnoredInvalid -> obj.put("outcome", "ignored_invalid")
            else -> obj.put("outcome", "applied")
        }
        return obj
    }

    private fun isLinkReceiptDurableOnDisk(
        context: Context,
        receipt: JSONObject,
        expectedSha: String,
    ): Boolean {
        if (receipt.optString("outcome") == "refused") {
            val preserved = pendingLinkSidecarFile(context)
            val metaFile = pendingLinkSidecarMetaFile(context)
            if (!preserved.isFile || !metaFile.isFile) return false
            return runCatching { digest(preserved) == expectedSha }.getOrDefault(false)
        }
        val recordedIdentity = receipt.optString("ledgerIdentity")
        return recordedIdentity.isNotBlank() && recordedIdentity == liveLinkLedgerIdentity(context)
    }

    private fun hydrateLinkOutcomeFromReceipt(
        context: Context,
        receipt: JSONObject,
    ): Pair<LinkRestoreResult?, File?> = when (receipt.optString("outcome")) {
        "refused" -> {
            val count = receipt.optInt("unexportedRowCount", 1)
            val oldest = receipt.getLong("oldestUnexportedTsMs")
            LinkRestoreResult.RefusedUnexportedLocalData(
                unexportedRowCount = count,
                oldestUnexportedTsMs = oldest,
            ) to pendingLinkSidecarFile(context)
        }
        "ignored_invalid" -> LinkRestoreResult.IgnoredInvalid to null
        else -> null to null
    }

    // ── Reopened Durable SharedPreferences XML Verification (`DC-DUR-012`) ──────────────────────

    private data class PrefFileSpec(val storageContext: Context, val name: String)

    private fun allSettingsFileSpecs(context: Context): List<PrefFileSpec> {
        val appCtx = context.applicationContext ?: context
        val deviceCtx = context.createDeviceProtectedStorageContext()
        return listOf(
            PrefFileSpec(context, NoopPrefs.NAME),
            PrefFileSpec(context, com.noop.prefs.ProfileStore.PREFS),
            PrefFileSpec(context, com.noop.ble.PuffinExperiment.PREFS),
            PrefFileSpec(deviceCtx, "noop_smart_alarm"),
            PrefFileSpec(context, "noop_wind_down"),
            PrefFileSpec(appCtx, "noop_dose_loop"),
        )
    }

    private fun captureAllDurableSettingsFiles(context: Context): Map<String, Map<String, Any?>> =
        allSettingsFileSpecs(context).associate { spec ->
            spec.name to readDurableSharedPrefsMap(spec.storageContext, spec.name)
        }

    /**
     * Parses `shared_prefs/<name>.xml` freshly from disk so in-memory-only mutations or false
     * `commit()` implementations cannot pass verification (`DC-DUR-012`).
     */
    internal fun readDurableSharedPrefsMap(storageContext: Context, name: String): Map<String, Any?> {
        val xmlFile = File(File(storageContext.dataDir, "shared_prefs"), "$name.xml")
        if (!xmlFile.isFile) return emptyMap()
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = xmlFile.inputStream().use { factory.newDocumentBuilder().parse(it) }
        val root = doc.documentElement ?: return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != org.w3c.dom.Node.ELEMENT_NODE) continue
            val elem = node as org.w3c.dom.Element
            val key = elem.getAttribute("name")
            if (key.isEmpty()) continue
            when (elem.tagName) {
                "string" -> out[key] = elem.textContent
                "boolean" -> out[key] = elem.getAttribute("value").toBooleanStrictOrNull()
                    ?: throw IOException("Corrupt boolean in $name.xml for $key")
                "int" -> out[key] = elem.getAttribute("value").toIntOrNull()
                    ?: throw IOException("Corrupt int in $name.xml for $key")
                "long" -> out[key] = elem.getAttribute("value").toLongOrNull()
                    ?: throw IOException("Corrupt long in $name.xml for $key")
                "float" -> out[key] = elem.getAttribute("value").toFloatOrNull()
                    ?: throw IOException("Corrupt float in $name.xml for $key")
                "set" -> {
                    val set = LinkedHashSet<String>()
                    val setNodes = elem.childNodes
                    for (j in 0 until setNodes.length) {
                        val child = setNodes.item(j)
                        if (child.nodeType == org.w3c.dom.Node.ELEMENT_NODE && child.nodeName == "string") {
                            set.add(child.textContent)
                        }
                    }
                    out[key] = set
                }
            }
        }
        return out
    }

    private fun prefValuesEqual(a: Any?, b: Any?): Boolean = when {
        a === b -> true
        a is Float && b is Float -> java.lang.Float.compare(a, b) == 0
        a is Set<*> && b is Set<*> -> a == b
        else -> a == b
    }

    private fun verifyMemoryMatchesReopenedXml(spec: PrefFileSpec): Map<String, Any?> {
        val inMemory = spec.storageContext.getSharedPreferences(spec.name, Context.MODE_PRIVATE).all
        val xmlFile = File(File(spec.storageContext.dataDir, "shared_prefs"), "${spec.name}.xml")
        if (inMemory.isEmpty() && !xmlFile.isFile) return emptyMap()
        if (!xmlFile.isFile) {
            throw IOException("Durable preferences file ${spec.name}.xml is missing on disk.")
        }
        val onDisk = readDurableSharedPrefsMap(spec.storageContext, spec.name)
        if (inMemory.size != onDisk.size) {
            throw IOException("Durable preferences ${spec.name}.xml key count (${onDisk.size}) differs from memory (${inMemory.size}).")
        }
        for ((k, memVal) in inMemory) {
            if (!onDisk.containsKey(k) || !prefValuesEqual(memVal, onDisk[k])) {
                throw IOException("Durable preferences ${spec.name}.xml mismatch for key '$k'.")
            }
        }
        return onDisk
    }

    private fun verifyGoosePrefsProjectionOnReopenedDisk(
        context: Context,
        prefsJson: String,
        preNoopMap: Map<String, Any?>?,
    ): Boolean = runCatching {
        val decoded = GooseBackupPrefsCodec.decode(prefsJson)
        val onDisk = verifyMemoryMatchesReopenedXml(PrefFileSpec(context, NoopPrefs.NAME))
        for ((key, expected) in decoded) {
            if (!onDisk.containsKey(key) || !prefValuesEqual(onDisk[key], expected)) {
                throw IOException("Restored Goose pref '$key' missing or mismatched on disk.")
            }
        }
        if (preNoopMap != null) {
            for ((existingKey, priorVal) in preNoopMap) {
                if (existingKey in decoded) continue
                if (!onDisk.containsKey(existingKey) || !prefValuesEqual(onDisk[existingKey], priorVal)) {
                    throw IOException("Unchanged NoopPrefs key '$existingKey' drifted during Goose prefs apply.")
                }
            }
        }
        true
    }.getOrDefault(false)

    private fun verifySettingsProjectionOnReopenedDisk(
        context: Context,
        settingsJson: String,
        preSnapshots: Map<String, Map<String, Any?>>?,
    ): Boolean = runCatching {
        val decoded = com.noop.data.BackupSettingsCodec.decodeWithReport(settingsJson).values
        val onDiskByFile = allSettingsFileSpecs(context).associate { spec ->
            spec.name to verifyMemoryMatchesReopenedXml(spec)
        }
        val noopDisk = onDiskByFile[NoopPrefs.NAME].orEmpty()
        val alarmDisk = onDiskByFile["noop_smart_alarm"].orEmpty()
        val windDisk = onDiskByFile["noop_wind_down"].orEmpty()
        val doseDisk = onDiskByFile["noop_dose_loop"].orEmpty()

        // Verify direct typed projections on reopened XML maps.
        (decoded["units.system"] as? String)?.let { check(noopDisk[NoopPrefs.KEY_UNIT_SYSTEM] == it) }
        (decoded["units.distance"] as? String)?.let { check(noopDisk[NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM] == it) }
        (decoded["energy.bmrFormulaLog"] as? String)?.let { check(noopDisk["energy.bmrFormulaLog"] == it) }
        (decoded["food.plan"] as? String)?.let { check(noopDisk[CoreDietPlan.KEY] == it) }
        (decoded["goose.food.planBurnKcal"] as? Double)?.let {
            check(noopDisk["goose.food.planBurnKcal.bits"] == it.toRawBits())
        }
        (decoded["goose.prefs.phase_output_mode"] as? String)?.let {
            check(noopDisk["goose.prefs.phase_output_mode"] == it)
        }
        (decoded["goose.prefs.pure_oled"] as? Boolean)?.let { check(noopDisk[NoopPrefs.KEY_PURE_OLED] == it) }
        (decoded["goose.prefs.high_contrast"] as? Boolean)?.let { check(noopDisk[NoopPrefs.KEY_HIGH_CONTRAST] == it) }
        (decoded["goose.prefs.mono_tint"] as? Boolean)?.let { check(noopDisk[NoopPrefs.KEY_GOOSE_TWIN_MONO_1BIT] == it) }
        (decoded["goose.prefs.piezo_sound"] as? Boolean)?.let { check(noopDisk[NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED] == it) }
        (decoded["goose.prefs.piezo_haptics"] as? Boolean)?.let { check(noopDisk["goose.vibration"] == it) }
        (decoded["goose.prefs.tabular_numerals"] as? Boolean)?.let { tabular ->
            val expected = if (tabular) NoopPrefs.NUMERAL_STYLE_TABULAR else NoopPrefs.NUMERAL_STYLE_DOT_MATRIX
            check(noopDisk[NoopPrefs.KEY_NUMERAL_STYLE] == expected)
        }
        (decoded["goose.sleepPlanner.wakeMinutes"] as? Int)?.let { check(alarmDisk["alarm.targetMinutes"] == it) }
        (decoded["goose.sleepPlanner.targetPercent"] as? Int)?.let { check(windDisk["windDown.tierPercent"] == it) }
        (decoded["goose.prefs.hide_dose_names"] as? Boolean)?.let { check(doseDisk["hideNamesOnLockScreen"] == it) }

        // Verify unchanged keys across all preference files (`DC-DUR-012`), including alarm `enabled` never turning on!
        if (preSnapshots != null) {
            val preAlarm = preSnapshots["noop_smart_alarm"].orEmpty()
            check(alarmDisk["alarm.enabled"] == preAlarm["alarm.enabled"]) {
                "Restore must never mutate alarm.enabled."
            }
            val preWind = preSnapshots["noop_wind_down"].orEmpty()
            check(windDisk["windDown.enabled"] == preWind["windDown.enabled"]) {
                "Restore must never mutate windDown.enabled."
            }
            val mutableNoopKeys = setOf(
                NoopPrefs.KEY_UNIT_SYSTEM,
                NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM,
                NoopPrefs.KEY_TEMPERATURE_UNIT,
                NoopPrefs.KEY_SKIN_TEMP_DISPLAY,
                com.noop.prefs.UnitPrefs.KEY_EFFORT_SCALE,
                NoopPrefs.KEY_DAY_CYCLE_MODE,
                "today.hostedCards",
                "energy.bmrFormulaLog",
                "goose.portable.retained.base.v2",
                CoreDietPlan.KEY,
                "goose.food.planBurnKcal.bits",
                "goose.prefs.phase_output_mode",
                NoopPrefs.KEY_PURE_OLED,
                NoopPrefs.KEY_HIGH_CONTRAST,
                NoopPrefs.KEY_GOOSE_TWIN_MONO_1BIT,
                NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED,
                "goose.vibration",
                NoopPrefs.KEY_NUMERAL_STYLE,
                "noop.journalCatalogV2",
                "noop.journalCustomQuestions",
                "noop.journalHiddenQuestions",
            )
            val preNoop = preSnapshots[NoopPrefs.NAME].orEmpty()
            for ((k, priorVal) in preNoop) {
                if (k in mutableNoopKeys) continue
                check(noopDisk.containsKey(k) && prefValuesEqual(noopDisk[k], priorVal)) {
                    "Unchanged NoopPrefs key '$k' drifted during settings apply."
                }
            }
        }
        true
    }.getOrDefault(false)

    /** The sidecars a restored backup carried, applied from [extras]. Surfaces any link-ledger refusal explicitly. */
    internal fun applyRestoredSidecars(context: Context, extras: File, expected: String? = null, settings: () -> Unit = {}): SidecarRestoreOutcome {
        val phase = DoseArchive.commitPhase(context)
        check(phase == null || phase == DoseArchive.RestoreCommitPhase.COMMITTED || phase == DoseArchive.RestoreCommitPhase.SETTLED) {
            "Post-commit sidecars cannot be applied while restore phase is $phase."
        }
        val journalFailure = verifyAndReplaceJournalOnly(context, extras, expected)
        if (journalFailure != null) {
            return SidecarRestoreOutcome(null, null, journalFailure)
        }

        val stagedLink = File(extras, LINK_LEDGER_ENTRY)
        var linkOutcome: LinkRestoreResult? = null
        var preservedStagedLink: File? = null
        if (stagedLink.isFile) {
            val sha = digest(stagedLink)
            val opId = DoseArchive.armedOperationId(context) ?: "standalone-${UUID.randomUUID()}"
            val applied = applyCommittedLinkSidecar(context, stagedLink, opId, sha)
            linkOutcome = applied.first
            preservedStagedLink = applied.second
        }

        settings()
        val restoredPlist = File(extras, "defaults.plist")
        if (restoredPlist.isFile && restoredPlist.length() > 0L) {
            val expectedSha = digest(restoredPlist)
            val destPlist = DoseArchive.coreDefaults(context)
            DoseArchive.copyFileWithSync(restoredPlist, destPlist)
            check(destPlist.isFile && digest(destPlist) == expectedSha) {
                "Restored defaults.plist failed reopened disk digest verification."
            }
        }
        val restoredPrefs = File(extras, com.noop.data.GooseBackupPrefsCodec.ENTRY_NAME)
        if (restoredPrefs.isFile) {
            val prefsText = restoredPrefs.readText(Charsets.UTF_8)
            val preNoopMap = readDurableSharedPrefsMap(context, NoopPrefs.NAME)
            BackupSettingsBridge.applyGoosePrefs(context, prefsText)
            check(verifyGoosePrefsProjectionOnReopenedDisk(context, prefsText, preNoopMap)) {
                "Restored goose_prefs.json failed reopened durable storage verification."
            }
        }
        return SidecarRestoreOutcome(
            linkSidecarRestoreOutcome = linkOutcome,
            preservedStagedLinkSidecar = preservedStagedLink,
        )
    }

    /**
     * The app's own settings and sidecars from the backup, applied once the store swapped; the restart follows. One that cannot be put in
     * place throws, and the caller takes the whole restore back. The user's own settings are not touched before the journal is in.
     */
    private fun afterRestore(context: Context, dir: File): SidecarRestoreOutcome {
        CoreInputLanes.forgetRepairAfterRestore(context)
        val settings = restoredSettings(dir)
        val settingsText = settings.takeIf { it.isFile }?.readText()
        val expected = DoseArchive.optionalMetadata(settings)?.optString(JOURNAL_DIGEST)?.ifBlank { null }
        val extras = restoredExtrasDir(dir)
        val applySettings = {
            if (settingsText != null) {
                val preSnapshots = captureAllDurableSettingsFiles(context)
                BackupSettingsBridge.apply(context, settingsText)
                check(verifySettingsProjectionOnReopenedDisk(context, settingsText, preSnapshots)) {
                    "Restored settings.json failed reopened durable storage verification."
                }
            }
        }
        val outcome = if (extras.isDirectory || expected != null) {
            applyRestoredSidecars(context, extras, expected, applySettings)
        } else {
            applySettings()
            SidecarRestoreOutcome()
        }
        if (outcome.journalFailure == null && dir != DoseArchive.pending(context)) {
            settings.delete()
            extras.deleteRecursively()
        }
        return outcome
    }
}
