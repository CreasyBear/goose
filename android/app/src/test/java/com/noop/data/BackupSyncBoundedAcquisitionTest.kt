package com.noop.data

import android.app.Application
import android.net.Uri
import com.noop.ProcessWriterAdmission
import com.noop.core.CoreBackup
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * The folder restore entry ([BackupSync.restoreFromSuspending]) waits a bounded time for writer admission and for its
 * sync lock, then refuses with the busy words and never calls the importer. Each holder below never releases until the
 * test says so, so any bound expires and timing cannot change an answer; the JUnit timeouts only stop a regression from
 * stalling CI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BackupSyncBoundedAcquisitionTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://example/backup.noopbak")
    private val oneMs = TimeUnit.MILLISECONDS.toNanos(1)
    private val busy = DataBackup.ImportResult.Failed(CoreBackup.BUSY_REFUSAL)

    private fun warnings() = ShadowLog.getLogsForTag("BackupSync").filter { it.type == android.util.Log.WARN }.map { it.msg }

    @Test(timeout = 60_000)
    fun whileAnotherWriterHoldsAdmissionTheRestoreRefusesWithTheBusyWordsAndNeverImports() {
        val admission = ProcessWriterAdmission()
        val holding = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val holder = Thread {
            runBlocking { admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { holding.countDown(); release.await() } }
        }.apply { start() }
        assertTrue(holding.await(5, TimeUnit.SECONDS))
        val imports = AtomicInteger()
        try {
            // Before the bound (admitWithLease, unbounded) this call never returned while the holder held admission.
            val result = runBlocking {
                BackupSync.restoreFromSuspending(
                    context = context,
                    uri = uri,
                    writerAdmission = admission,
                    admissionBoundNanos = oneMs,
                    importer = { _, _, _ -> imports.incrementAndGet(); DataBackup.ImportResult.NeedsRestart() },
                )
            }
            assertEquals(busy, result)
            assertEquals("the importer never ran", 0, imports.get())
            assertEquals("the holder's admission is untouched", ProcessWriterAdmission.Kind.LIVE_MUTATION, admission.activeWriter.value)
            assertTrue(warnings().toString(), warnings().any {
                Regex("restore wait timed out: wait=admission activeWriter=LIVE_MUTATION waitedMs=\\d+").matches(it)
            })
        } finally {
            release.complete(Unit)
            holder.join(5_000)
        }
        assertNull(admission.activeWriter.value)
    }

    @Test(timeout = 60_000)
    fun whileAnotherCoroutineHoldsTheSyncLockTheRestoreRefusesAndReleasesAdmission() {
        BackupSyncPrefs.setTreeUri(context, Uri.parse("content://com.example.provider/tree/backups"))
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        // A folder backup with no admission holds only the sync lock, parked inside its snapshot writer.
        val holder = Thread {
            runBlocking {
                BackupSync.backupNowSuspending(
                    context = context,
                    writerAdmission = null,
                    snapshotWriter = { _, _ -> holding.countDown(); release.await(30, TimeUnit.SECONDS); null },
                    pruner = { _, _ -> },
                )
            }
        }.apply { start() }
        assertTrue(holding.await(5, TimeUnit.SECONDS))
        val admission = ProcessWriterAdmission()
        val imports = AtomicInteger()
        try {
            val admitted = runBlocking {
                BackupSync.restoreFromSuspending(
                    context = context,
                    uri = uri,
                    writerAdmission = admission,
                    syncLockBoundNanos = oneMs,
                    importer = { _, _, _ -> imports.incrementAndGet(); DataBackup.ImportResult.NeedsRestart() },
                )
            }
            assertEquals(busy, admitted)
            assertEquals(0, imports.get())
            assertNull("the restore released its admission", admission.activeWriter.value)
            assertTrue("admission is free for the next writer",
                runBlocking { admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "next" } }
                    is ProcessWriterAdmission.AdmissionResult.Executed)
            assertTrue(warnings().toString(), warnings().any {
                Regex("restore wait timed out: wait=syncLock activeWriter=RESTORE waitedMs=\\d+").matches(it)
            })

            // The entry without admission bounds the same lock.
            val unadmitted = runBlocking {
                BackupSync.restoreFromSuspending(
                    context = context,
                    uri = uri,
                    writerAdmission = null,
                    syncLockBoundNanos = oneMs,
                    importer = { _, _, _ -> imports.incrementAndGet(); DataBackup.ImportResult.NeedsRestart() },
                )
            }
            assertEquals(busy, unadmitted)
            assertEquals(0, imports.get())
        } finally {
            release.countDown()
            holder.join(5_000)
        }
    }

    @Test(timeout = 60_000)
    fun withNothingHeldTheImporterRunsOnceUnderTheRestoreLease() {
        val admission = ProcessWriterAdmission()
        val imports = AtomicInteger()
        val leaseKind = AtomicReference<ProcessWriterAdmission.Kind?>()
        val result = runBlocking {
            BackupSync.restoreFromSuspending(
                context = context,
                uri = uri,
                writerAdmission = admission,
                importer = { _, _, _ ->
                    imports.incrementAndGet()
                    // What CoreBackup.restore inherits on this thread instead of taking admission again.
                    leaseKind.set(admission.currentThreadLeaseOrNull()?.kind)
                    DataBackup.ImportResult.NeedsRestart()
                },
            )
        }
        assertEquals(DataBackup.ImportResult.NeedsRestart(), result)
        assertEquals(1, imports.get())
        assertEquals(ProcessWriterAdmission.Kind.RESTORE, leaseKind.get())
        assertNull(admission.activeWriter.value)
        assertNull("no lease outlives the restore", admission.currentThreadLeaseOrNull())
        assertTrue(warnings().none { it.startsWith("restore wait timed out") })
    }

    @Test(timeout = 60_000)
    fun anInterruptedSyncLockWaitAnswersAsATimeoutAndKeepsTheInterruptFlag() {
        val imports = AtomicInteger()
        // The flag is set inside the coroutine, after runBlocking's own interrupt check, and the entry without admission
        // reaches tryLock with no suspension: tryLock sees the flag first and throws InterruptedException at once,
        // whether or not the lock is free. Before the catch that exception escaped the restore.
        val result = runBlocking {
            Thread.currentThread().interrupt()
            BackupSync.restoreFromSuspending(
                context = context,
                uri = uri,
                writerAdmission = null,
                importer = { _, _, _ -> imports.incrementAndGet(); DataBackup.ImportResult.NeedsRestart() },
            )
        }
        assertTrue("the interrupt flag was set again (this also clears it)", Thread.interrupted())
        assertEquals(busy, result)
        assertEquals("the importer never ran", 0, imports.get())
        // Nothing is left held: a restore on another thread acquires the lock at once and imports.
        val next = AtomicReference<DataBackup.ImportResult>()
        Thread {
            next.set(runBlocking {
                BackupSync.restoreFromSuspending(
                    context = context,
                    uri = uri,
                    writerAdmission = null,
                    syncLockBoundNanos = oneMs,
                    importer = { _, _, _ -> imports.incrementAndGet(); DataBackup.ImportResult.NeedsRestart() },
                )
            })
        }.apply { start(); join(5_000) }
        assertEquals(DataBackup.ImportResult.NeedsRestart(), next.get())
        assertEquals(1, imports.get())
    }
}
