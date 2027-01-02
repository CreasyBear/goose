package com.noop.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import com.noop.data.DataBackup
import com.noop.sample.inSample
import com.noop.stability.WorkManagerAccess
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.Calendar
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Backup & Sync (Phase 1 - folder destination). Writes the full `.noopbak` snapshot (the existing
 * [DataBackup] whole-DB format) into a user-chosen folder (a SAF tree), on demand and on an opt-in
 * daily schedule. Point that folder at a desktop Google Drive / Dropbox sync client (or a phone sync
 * app) and you get off-device backup with NO in-app cloud account, no OAuth, no secrets - NOOP only
 * ever writes a local file; the user's own sync client does any upload.
 *
 * DESIGN
 * - Snapshots are timestamped and immutable. "Restore" REPLACES the live DB (whole-DB snapshot,
 *   newest-wins), exactly as [DataBackup.importFrom] already does - we add nothing to the restore
 *   safety path (magic-byte + Room/GRDB-origin validation, sidecar snapshot, rollback-on-failure).
 * - The pure filename/selection helpers are unit-tested byte-for-byte against the Apple twin so a
 *   `.noopbak` produced on either platform is named + selected identically.
 * - The daily schedule is opt-in (default OFF) and runs off the main thread (a whole-DB zip can be
 *   100MB+). The periodic write goes through WorkManager (survives reboot/app-kill, never the
 *   launch-critical path); the on-launch CATCH-UP is a deferred IO coroutine (see [catchUpIfDue]).
 */
object BackupSync {

    /** The two backup destinations Phase 1 is built to support (Drive lands in a later phase). */
    enum class Destination { FOLDER /* , GOOGLE_DRIVE */ }

    private const val PREFIX = "noop-backup-"
    private const val MERGE_PREFIX = "noop-before-merge-"
    private const val SUFFIX = ".noopbak"

    /** Generic binary MIME for the SAF createDocument call (the bytes are a ZIP container). */
    const val MIME = "application/octet-stream"

    /** Default snapshots kept by prune: 7, i.e. a week of daily rollback points. (The Apple twin still
     *  defaults to 10; this fork lowered it — parity dropdown on iOS is a follow-up.) */
    const val DEFAULT_KEEP = 7

    /** A day in ms - the catch-up cadence (mirrors the Apple `dayMs`). */
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /** DEFAULT time-of-day the daily snapshot fires: 01:00 (minutes since midnight). A quiet hour; the
     *  user can change it (BackupSyncPrefs.backupMinute). WorkManager isn't exact and may slide it into
     *  a maintenance window, which is fine for a backup. */
    const val BACKUP_MINUTE_OF_DAY = 60

    /** Ms from [nowMs] to the next occurrence of [minuteOfDay] (minutes since midnight) wall-clock —
     *  today if still ahead, else tomorrow. Pure + injectable so the arithmetic is unit-testable without
     *  a real clock. Mirrors DebugExportScheduler. */
    fun delayToNextBackupMs(nowMs: Long = System.currentTimeMillis(), minuteOfDay: Int = BACKUP_MINUTE_OF_DAY): Long {
        val next = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
            set(Calendar.MINUTE, minuteOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs) add(Calendar.DAY_OF_YEAR, 1)
        }
        return next.timeInMillis - nowMs
    }

    // ── Pure helpers (unit-tested; mirror the Apple BackupSync) ─────────────────

    private fun fmt() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
        isLenient = false
    }

    /** Canonical snapshot filename for an instant: `noop-backup-YYYYMMDD-HHMMSS.noopbak` (UTC). */
    fun snapshotName(epochMs: Long): String = PREFIX + fmt().format(Date(epochMs)) + SUFFIX

    /** The safety copy written before WHOOP entries are merged (one WHOOP entry; the Apple apps name
     *  theirs the same way). Deliberately NOT a canonical snapshot name: [snapshotsToPrune] then never
     *  takes it away, while [isBackupFile] still offers it for a restore. */
    fun mergeBackupName(epochMs: Long): String = MERGE_PREFIX + fmt().format(Date(epochMs)) + SUFFIX

    /** The UTC instant (ms) encoded in a snapshot filename, or null if [name] is not one of ours. */
    fun snapshotTimeMs(name: String): Long? {
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) return null
        val stamp = name.substring(PREFIX.length, name.length - SUFFIX.length)
        return runCatching { fmt().parse(stamp)?.time }.getOrNull()
    }

    fun isSnapshot(name: String): Boolean = snapshotTimeMs(name) != null

    /**
     * Any `.noopbak` file, whatever it's named. The RESTORE list uses this (not [isSnapshot]) so a
     * hand-named backup like `noop-backup-2026-06-30.noopbak` still shows (#852). Case-insensitive on
     * the extension. Prune/latest stay strict on [isSnapshot], so a non-canonical name is listed for
     * restore but never auto-deleted.
     */
    fun isBackupFile(name: String): Boolean = name.lowercase().endsWith(SUFFIX)

    /** Newest snapshot by encoded time among [names] (non-snapshots ignored), or null if none. */
    fun latestSnapshot(names: List<String>): String? =
        names.filter(::isSnapshot).maxByOrNull { snapshotTimeMs(it)!! }

    /**
     * Snapshots to DELETE to keep only the [keep] newest (oldest-first). Empty when within budget.
     * Strict on purpose: only canonical snapshots are prune candidates, so a hand-named `.noopbak`
     * in the folder is never auto-deleted.
     */
    fun snapshotsToPrune(names: List<String>, keep: Int): List<String> {
        val snaps = names.filter(::isSnapshot).sortedByDescending { snapshotTimeMs(it)!! }
        return if (snaps.size <= keep) emptyList() else snaps.drop(keep)
    }

    /** One restorable `.noopbak` for the folder picker: its filename and the ms used to order/label it. */
    data class Restorable(val name: String, val timeMs: Long)

    /**
     * One `.noopbak` document as the SAF cursor sees it: display name, its Uri, and the raw last-modified
     * ms the provider reported (0 when the column is null). Two docs can share [name] (Drive duplicates,
     * a sync client dropping the same date-only file twice); the [uri] is what keeps them distinct.
     */
    data class BackupDoc(val name: String, val uri: Uri, val modifiedMs: Long)

    /**
     * ALL `.noopbak` files (any name) ordered newest-first for the restore picker (#852). Canonical
     * names use their embedded UTC stamp; the rest fall back to the file date [fileDateMs] gives for
     * that name (0 when unknown). Non-`.noopbak` files are dropped. Pure, so it's unit-tested; the I/O
     * layer supplies [fileDateMs] from the SAF cursor's last-modified column.
     */
    fun restorablesNewestFirst(names: List<String>, fileDateMs: (String) -> Long): List<Restorable> =
        names.filter(::isBackupFile)
            .map { Restorable(it, snapshotTimeMs(it) ?: fileDateMs(it)) }
            // Newest-first, with a name tie-break so equal-time entries (two files sharing a date-only
            // name, or a provider that reports the same modified date) order deterministically and
            // identically to Swift's `timeMs desc then name asc`.
            .sortedWith(compareByDescending<Restorable> { it.timeMs }.thenBy { it.name })

    /**
     * Newest-first ordering of raw docs, PRESERVING DUPLICATES (#852). Unlike [restorablesNewestFirst]
     * (which keys off a bare name list), this keeps every distinct document even when two share a display
     * name - Drive duplicates, or a sync client / second device dropping `noop-backup-2026-06-30.noopbak`
     * twice - so no real backup silently vanishes. Date-only names are the most collision-prone, and they
     * are exactly the files #852 rescues. Non-`.noopbak` docs are dropped. Canonical names order by their
     * embedded stamp; the rest by the provider's last-modified ms.
     *
     * Generic over the doc type via [name]/[modifiedMs] accessors so the pure ordering is unit-testable
     * WITHOUT constructing an Android [Uri] (this project has no Robolectric). The I/O layer feeds it
     * [BackupDoc]s straight from the cursor.
     */
    fun <T> restorableDocsNewestFirst(
        docs: List<T>,
        name: (T) -> String,
        modifiedMs: (T) -> Long,
    ): List<T> =
        docs.filter { isBackupFile(name(it)) }
            // Same key as [restorablesNewestFirst]: the embedded stamp when present, else the file date.
            // Same newest-first + name tie-break so a doc list and a name list order identically.
            .sortedWith(
                compareByDescending<T> { snapshotTimeMs(name(it)) ?: modifiedMs(it) }
                    .thenBy { name(it) },
            )

    /** True when [nowMs] is at least a day past [lastBackupMs] (pure, so the catch-up gate is testable). */
    fun isCatchUpDue(lastBackupMs: Long, nowMs: Long): Boolean = nowMs - lastBackupMs >= DAY_MS

    /** Staleness threshold (3 days). Auto-backup runs a DAILY catch-up, so a *successful* backup older than
     *  this means the catch-up isn't landing — a lost folder grant, or the app hasn't been opened in a
     *  while. Twin of Apple `BackupSync.staleThresholdMs`. */
    const val STALE_MS = 3L * DAY_MS

    /** True when auto-backup should be flagged STALE: the last SUCCESSFUL backup is older than [thresholdMs]
     *  ([lastBackupMs] == 0, i.e. never backed up while auto is on, also counts). Pure so it's testable with
     *  literal ms; the caller gates on auto being ON + a chosen folder. Twin of Apple `BackupSync.isBackupStale`. */
    fun isBackupStale(lastBackupMs: Long, nowMs: Long, thresholdMs: Long = STALE_MS): Boolean =
        nowMs - lastBackupMs >= thresholdMs

    // ── Folder destination I/O (SAF tree via DocumentsContract - no extra dep) ──

    /** Create + write one snapshot into the chosen [treeUri]; returns the new file Uri, or null on failure. */
    fun writeSnapshot(context: Context, treeUri: Uri, nowMs: Long = System.currentTimeMillis()): Uri? =
        writeNamed(context, treeUri, snapshotName(nowMs))

    /**
     * Create + write ONE `.noopbak` called [name] into [treeUri]; the new file Uri, or null on failure. Null from the sample:
     * the folder is the user's own, and a file of the sample would count as their latest backup.
     */
    fun writeNamed(context: Context, treeUri: Uri, name: String): Uri? {
        if (inSample()) return null
        val resolver = context.contentResolver
        val parentDoc = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val fileUri = runCatching {
            DocumentsContract.createDocument(resolver, parentDoc, MIME, name)
        }.getOrNull() ?: return null
        return runCatching {
            // It reads back what it wrote, and throws if that is not the same.
            BackupSyncPrefs.setLastWithoutDoses(context, DataBackup.exportTo(context, fileUri).withoutDoses)
            fileUri
        }.getOrElse {
            // This document was made a moment ago for this backup, so it never holds an earlier one. Half a file here would
            // become the latest of the folder, with nobody watching. The next run writes another.
            runCatching { DocumentsContract.deleteDocument(resolver, fileUri) }
            null
        }
    }

    private val syncLock = ReentrantLock()

    /** Run one backup into the persisted folder, prune to [BackupSyncPrefs.keepCount], stamp last-backup. */
    fun backupNow(
        context: Context,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
    ): Boolean = kotlinx.coroutines.runBlocking {
        backupNowSuspending(context, writerAdmission)
    }

    /**
     * Suspending folder backup holding a [com.noop.ProcessWriterAdmission] generation lease across the
     * ENTIRE snapshot export + last-backup stamp + retention prune sequence so a concurrent Sample mode
     * flip or restore can never land between export and pref/prune side effects.
     */
    suspend fun backupNowSuspending(
        context: Context,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        expectedGeneration: Long? = null,
        snapshotWriter: (Context, Uri) -> Uri? = { ctx, tree -> writeSnapshot(ctx, tree) },
        pruner: (Context, Uri) -> Unit = ::prune,
    ): Boolean {
        if (writerAdmission == null) {
            return syncLock.withLock { backupNowLocked(context, snapshotWriter, pruner) }
        }
        val gen = expectedGeneration ?: writerAdmission.currentGeneration()
        val admitted = writerAdmission.admitWithLease(
            kind = com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION,
            expectedGeneration = gen,
        ) { lease ->
            syncLock.withLock {
                writerAdmission.withBlockingLease(lease) {
                    backupNowLocked(context, snapshotWriter, pruner)
                }
            }
        }
        return admitted is com.noop.ProcessWriterAdmission.AdmissionResult.Executed && admitted.value
    }

    /**
     * Guarded `.noopbak` restore entry (`R1-05` / `M1` #14 / Finding #10a):
     * Enforces the global lock hierarchy (**ProcessWriterAdmission BEFORE syncLock**) so concurrent
     * `backupNow` and `restoreFrom` can NEVER deadlock, and hands the active `RESTORE` lease down
     * via `withBlockingLease` so `CoreBackup.restore` validates the lease instead of re-entering admission.
     */
    fun restoreFrom(
        context: Context,
        uri: Uri,
        allowOversize: Boolean = false,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        importer: (Context, Uri, Boolean) -> DataBackup.ImportResult = { ctx, u, large ->
            DataBackup.importFrom(ctx, u, large)
        },
    ): DataBackup.ImportResult = kotlinx.coroutines.runBlocking {
        restoreFromSuspending(
            context = context,
            uri = uri,
            allowOversize = allowOversize,
            writerAdmission = writerAdmission,
            importer = importer,
        )
    }

    /**
     * Suspending counterpart to [restoreFrom] preserving global `writerAdmission -> syncLock` lock order.
     *
     * Both acquisitions are bounded, never the restore itself: the start-up barrier and writer admission together
     * within [admissionBoundNanos] ([com.noop.ProcessWriterAdmission.admitWithin], whose block receives the RESTORE lease
     * as [com.noop.ProcessWriterAdmission.admitWithLease]'s does), then [syncLock] within [syncLockBoundNanos]. On either
     * timeout it answers [com.noop.core.CoreBackup.BUSY_REFUSAL] with what it acquired released, and [importer] never
     * ran: the importer is the first step that opens, stages or changes anything.
     */
    suspend fun restoreFromSuspending(
        context: Context,
        uri: Uri,
        allowOversize: Boolean = false,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        admissionBoundNanos: Long = com.noop.core.CoreBackup.ACQUIRE_BOUND_NANOS,
        syncLockBoundNanos: Long = com.noop.core.CoreBackup.ACQUIRE_BOUND_NANOS,
        importer: (Context, Uri, Boolean) -> DataBackup.ImportResult = { ctx, u, large ->
            DataBackup.importFrom(ctx, u, large)
        },
    ): DataBackup.ImportResult {
        if (inSample()) {
            return DataBackup.ImportResult.Failed(com.noop.core.CoreBackup.RESTORE_IN_SAMPLE)
        }
        if (writerAdmission == null) {
            val syncWaitStarted = System.nanoTime()
            return withSyncLockWithin(syncLockBoundNanos) { importer(context, uri, allowOversize) }
                ?: busyRestore("syncLock", null, syncWaitStarted)
        }
        val admissionWaitStarted = System.nanoTime()
        return when (val admitted = writerAdmission.admitWithin(
            kind = com.noop.ProcessWriterAdmission.Kind.RESTORE,
            lease = null,
            boundNanos = admissionBoundNanos,
        ) { lease ->
            val syncWaitStarted = System.nanoTime()
            withSyncLockWithin(syncLockBoundNanos) {
                writerAdmission.withBlockingLease(lease) {
                    importer(context, uri, allowOversize)
                }
            } ?: busyRestore("syncLock", writerAdmission.activeWriter.value, syncWaitStarted)
        }) {
            // The start-up barrier or writer admission was not acquired within the bound: nothing ran.
            null -> busyRestore("admission", writerAdmission.activeWriter.value, admissionWaitStarted)
            is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedSampleMode ->
                DataBackup.ImportResult.Failed(com.noop.core.CoreBackup.RESTORE_IN_SAMPLE)
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration ->
                DataBackup.ImportResult.Failed("Restore was rejected by writer admission or recovery quarantine.")
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry ->
                DataBackup.ImportResult.Failed("Restore cannot run inside another active write.")
        }
    }

    /**
     * Runs [block] holding [syncLock] when the lock is acquired within [boundNanos]; `null` otherwise, and [block] never
     * ran (also when the wait is interrupted). [syncLock] is a blocking [ReentrantLock]: the wait parks this thread for at
     * most the bound, and the lock is taken and released on this thread with no suspension between (as `withLock` did).
     */
    private fun <T : Any> withSyncLockWithin(boundNanos: Long, block: () -> T): T? {
        val acquired = try {
            syncLock.tryLock(boundNanos.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
        } catch (interrupted: InterruptedException) {
            // `withLock` could not be interrupted; this wait can. An interrupted wait acquired nothing and answers as a
            // timeout does; the thread's interrupt flag is set again for whoever owns the thread.
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) return null
        try {
            return block()
        } finally {
            syncLock.unlock()
        }
    }

    /** The restore gave up waiting: one warning line (which wait, the writer holding admission, how long) and the busy words. */
    private fun busyRestore(
        wait: String,
        activeWriter: com.noop.ProcessWriterAdmission.Kind?,
        startedNanos: Long,
    ): DataBackup.ImportResult.Failed {
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        android.util.Log.w("BackupSync", "restore wait timed out: wait=$wait activeWriter=${activeWriter ?: "none"} waitedMs=$waitedMs")
        return DataBackup.ImportResult.Failed(com.noop.core.CoreBackup.BUSY_REFUSAL)
    }

    private fun backupNowLocked(
        context: Context,
        snapshotWriter: (Context, Uri) -> Uri? = { ctx, tree -> writeSnapshot(ctx, tree) },
        pruner: (Context, Uri) -> Unit = ::prune,
    ): Boolean {
        val treeUri = BackupSyncPrefs.treeUri(context) ?: return false
        snapshotWriter(context, treeUri) ?: return false
        BackupSyncPrefs.setLastBackupMs(context, System.currentTimeMillis())
        // A backup without the doses takes the place of none. While the journal stays shut there is one a night, and after a week the
        // last backup that has the doses would be gone, which is the one that the card of a shut journal asks for.
        if (BackupSyncPrefs.lastWithoutDoses(context) == null) pruner(context, treeUri)
        return true
    }

    /** Best-effort retention: delete snapshots beyond keepCount. Listing failures are ignored. */
    private fun prune(context: Context, treeUri: Uri) {
        val keep = BackupSyncPrefs.keepCount(context)
        val children = runCatching { listSnapshotDocs(context, treeUri) }.getOrDefault(emptyList())
        val toDelete = snapshotsToPrune(children.map { it.name }, keep).toSet()
        for (doc in children) {
            if (doc.name in toDelete) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, doc.uri) }
            }
        }
    }

    /** One row of the restore picker: display name, its Uri, and the resolved ms used to order + label it. */
    data class SnapshotDoc(val name: String, val uri: Uri, val timeMs: Long)

    /**
     * Every `.noopbak` in the tree, newest-first, as (name, Uri, resolved-ms) rows. Drives
     * restore-from-folder. Lists ANY `.noopbak`, not just canonically-named ones (#852): a hand-named
     * backup like `noop-backup-2026-06-30.noopbak` still shows. DUPLICATES ARE PRESERVED - two docs
     * sharing a display name (Drive duplicates, a sync client dropping the same file twice) both survive,
     * distinguished by their Uri, so no real backup silently vanishes. Canonical names order + label by
     * their embedded stamp; the rest by the SAF last-modified date, so the picker shows a friendly date
     * even for a hand-named file (parity with Swift). Content is validated on restore, so a bad file here
     * is caught then.
     */
    fun listSnapshotDocs(context: Context, treeUri: Uri): List<SnapshotDoc> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val docs = ArrayList<BackupDoc>()
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val name = c.getString(1) ?: continue
                if (isBackupFile(name)) {
                    // COLUMN_LAST_MODIFIED can be null for some providers; fall back to 0.
                    val modifiedMs = if (c.isNull(2)) 0L else c.getLong(2)
                    docs.add(BackupDoc(name, DocumentsContract.buildDocumentUriUsingTree(treeUri, id), modifiedMs))
                }
            }
        }
        // Order + preserve duplicates in the pure helper, then resolve each row's display ms the same way
        // (embedded stamp when present, else the file date) so the screen can label from timeMs directly.
        return restorableDocsNewestFirst(docs, { it.name }, { it.modifiedMs }).map {
            SnapshotDoc(it.name, it.uri, snapshotTimeMs(it.name) ?: it.modifiedMs)
        }
    }

    // ── Scheduling (WorkManager - survives reboot/app-kill, mirrors DebugExportScheduler) ──

    private const val WORK = "noop_backup_sync_daily"
    private const val CATCH_UP_WORK = "noop_backup_sync_catchup"

    internal fun backupConstraints(): Constraints = Constraints.Builder()
        .setRequiresStorageNotLow(true)
        .setRequiresBatteryNotLow(true)
        .build()

    /**
     * (Re)schedule (or cancel) the daily auto-backup from the persisted state. No-op + cancels when the
     * feature is off or no folder is chosen, so toggling off stops the writes. KEEP so re-enabling or a
     * reboot doesn't stack duplicate daily jobs. Wrap call sites so a WorkManager hiccup never throws.
     */
    fun reschedule(context: Context) {
        val wm = WorkManagerAccess.orNull(context, "backup schedule") ?: return
        if (!BackupSyncPrefs.autoEnabled(context) || BackupSyncPrefs.treeUri(context) == null) {
            wm.cancelUniqueWork(WORK)
            wm.cancelUniqueWork(CATCH_UP_WORK)
            return
        }
        // Anchor the first run to the next chosen time-of-day, then repeat daily. KEEP so an already-
        // scheduled job keeps its anchor rather than resetting on every app-start (matches
        // DebugExportScheduler); toggling auto off/on OR changing the time via [applyTimeChange]
        // re-anchors. On-launch [enqueueCatchUpIfDue] still covers any missed day regardless of timing.
        val req = PeriodicWorkRequestBuilder<BackupSyncWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(delayToNextBackupMs(minuteOfDay = BackupSyncPrefs.backupMinute(context)), TimeUnit.MILLISECONDS)
            .setConstraints(backupConstraints())
            .build()
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** Re-anchor the daily backup to the (just-changed) [BackupSyncPrefs.backupMinute] immediately —
     *  cancel then reschedule, since KEEP would otherwise leave the old time in place. */
    fun applyTimeChange(context: Context) {
        WorkManagerAccess.orNull(context, "backup time change")?.cancelUniqueWork(WORK)
        reschedule(context)
    }

    /**
     * Enqueues a single-flight WorkManager catch-up backup when auto-backup is enabled, a folder is
     * configured, and at least one day has elapsed since the last backup. Cheap no-op (two prefs
     * reads, zero WorkManager enqueue) when off or not due.
     */
    fun enqueueCatchUpIfDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (com.noop.NoopApplication.writerAdmissionOrNull(context)?.isSampleMode == true) return false
        if (!BackupSyncPrefs.autoEnabled(context)) return false
        if (BackupSyncPrefs.treeUri(context) == null) return false
        if (!isCatchUpDue(BackupSyncPrefs.lastBackupMs(context), nowMs)) return false
        val req = OneTimeWorkRequestBuilder<BackupSyncCatchUpWorker>()
            .setConstraints(backupConstraints())
            .build()
        val wm = WorkManagerAccess.orNull(context, "backup catch-up") ?: return false
        wm.enqueueUniqueWork(CATCH_UP_WORK, ExistingWorkPolicy.KEEP, req)
        return true
    }

    /**
     * On-launch CATCH-UP backup, serialized with [backupNow] under [syncLock] and
     * [com.noop.ProcessWriterAdmission]. Gated on the toggle being ON, a folder being set, and it
     * being at least a day since the last backup. Returns true if it actually wrote a backup.
     */
    fun catchUpIfDue(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
    ): Boolean = kotlinx.coroutines.runBlocking {
        catchUpIfDueSuspending(context, nowMs, writerAdmission)
    }

    suspend fun catchUpIfDueSuspending(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        expectedGeneration: Long? = null,
        snapshotWriter: (Context, Uri) -> Uri? = { ctx, tree -> writeSnapshot(ctx, tree) },
        pruner: (Context, Uri) -> Unit = ::prune,
    ): Boolean {
        if (writerAdmission?.isSampleMode == true) return false
        if (!BackupSyncPrefs.autoEnabled(context)) return false
        if (BackupSyncPrefs.treeUri(context) == null) return false
        if (!isCatchUpDue(BackupSyncPrefs.lastBackupMs(context), nowMs)) return false
        if (writerAdmission == null) {
            return syncLock.withLock {
                if (!BackupSyncPrefs.autoEnabled(context)) return@withLock false
                if (BackupSyncPrefs.treeUri(context) == null) return@withLock false
                if (!isCatchUpDue(BackupSyncPrefs.lastBackupMs(context), nowMs)) return@withLock false
                backupNowLocked(context, snapshotWriter, pruner)
            }
        }
        val gen = expectedGeneration ?: writerAdmission.currentGeneration()
        val admitted = writerAdmission.admitWithLease(
            kind = com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION,
            expectedGeneration = gen,
        ) { lease ->
            syncLock.withLock {
                if (!BackupSyncPrefs.autoEnabled(context)) return@withLock false
                if (BackupSyncPrefs.treeUri(context) == null) return@withLock false
                if (!isCatchUpDue(BackupSyncPrefs.lastBackupMs(context), nowMs)) return@withLock false
                writerAdmission.withBlockingLease(lease) {
                    backupNowLocked(context, snapshotWriter, pruner)
                }
            }
        }
        return admitted is com.noop.ProcessWriterAdmission.AdmissionResult.Executed && admitted.value
    }
}

/**
 * The worker that performs one scheduled backup. Re-checks the toggle (a stale enqueued job from before
 * the user turned auto off must not fire) and writes one snapshot into the chosen folder. A transient
 * failure (e.g. the folder's sync app has the tree busy) returns retry rather than poisoning the chain.
 */
class BackupSyncWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!BackupSyncPrefs.autoEnabled(applicationContext)) return Result.success()
        return if (BackupSync.backupNowSuspending(applicationContext)) Result.success() else Result.retry()
    }
}

/**
 * Unique one-shot catch-up worker enqueued from [BackupSync.enqueueCatchUpIfDue]. Re-checks the
 * catch-up window under [BackupSync.catchUpIfDueSuspending] so duplicate triggers or recent completions no-op.
 */
class BackupSyncCatchUpWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val nowMs = System.currentTimeMillis()
        if (!BackupSyncPrefs.autoEnabled(applicationContext)) return Result.success()
        if (BackupSyncPrefs.treeUri(applicationContext) == null) return Result.success()
        if (!BackupSync.isCatchUpDue(BackupSyncPrefs.lastBackupMs(applicationContext), nowMs)) {
            return Result.success()
        }
        return if (BackupSync.catchUpIfDueSuspending(applicationContext, nowMs)) Result.success() else Result.retry()
    }
}

/**
 * Small SharedPreferences-backed store for the folder destination + schedule state. Mirrors the Apple
 * `FolderBackup` UserDefaults keys: a persisted SAF tree uri, the auto toggle (default OFF), the last
 * backup instant, and the keep-N (default [BackupSync.DEFAULT_KEEP]). Single-user, on-device.
 */
object BackupSyncPrefs {
    private const val FILE = "backup_sync"
    private fun p(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun treeUri(c: Context): Uri? = p(c).getString("tree_uri", null)?.let(Uri::parse)
    fun setTreeUri(c: Context, uri: Uri?) = p(c).edit().apply {
        if (uri == null) remove("tree_uri") else putString("tree_uri", uri.toString())
    }.apply()

    /** Master enable for the daily auto-backup. Default OFF (every NOOP automation is opt-in). */
    fun autoEnabled(c: Context): Boolean = p(c).getBoolean("auto", false)
    fun setAutoEnabled(c: Context, on: Boolean) = p(c).edit().putBoolean("auto", on).apply()

    /** Time-of-day the daily backup runs, minutes since local midnight. Default [BackupSync.BACKUP_MINUTE_OF_DAY]
     *  (01:00). Clamped to a valid minute so a corrupt value can't schedule at nonsense o'clock. */
    fun backupMinute(c: Context): Int =
        p(c).getInt("backup_minute", BackupSync.BACKUP_MINUTE_OF_DAY).coerceIn(0, 24 * 60 - 1)
    fun setBackupMinute(c: Context, m: Int) =
        p(c).edit().putInt("backup_minute", m.coerceIn(0, 24 * 60 - 1)).apply()

    fun lastBackupMs(c: Context): Long = p(c).getLong("last_ms", 0L)
    fun setLastBackupMs(c: Context, ms: Long) = p(c).edit().putLong("last_ms", ms).apply()

    /** Why the doses are not in the last backup, in the core's words, and null when they are. The Backup page prints it. */
    fun lastWithoutDoses(c: Context): String? = p(c).getString("last_without_doses", null)
    fun setLastWithoutDoses(c: Context, why: String?) = p(c).edit().putString("last_without_doses", why).apply()

    fun keepCount(c: Context): Int = p(c).getInt("keep", BackupSync.DEFAULT_KEEP)
    fun setKeepCount(c: Context, n: Int) = p(c).edit().putInt("keep", n.coerceIn(1, 100)).apply()
}
