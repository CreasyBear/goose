package com.noop.core

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.noop.ProcessWriterAdmission
import com.noop.data.DataBackup
import com.noop.ui.device.GooseArchiveCopy
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * A restore waits a bounded time to acquire writer admission and the journal write lock, then refuses with the busy
 * words having touched nothing; it never waits without end. Every holder below never releases until the test says so,
 * so any bound expires and timing cannot change an answer. The JUnit timeouts only stop a regression from stalling CI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BoundedWriterAcquisitionTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val process get() = CoreStoreLatch.process
    private val staged get() = File(File(context.cacheDir, "core-backup"), "import.noopbak")
    private val oneMs = TimeUnit.MILLISECONDS.toNanos(1)

    private val archive: ByteArray = java.io.ByteArrayOutputStream().use { bytes ->
        java.util.zip.ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("noop.sqlite"))
            zip.write("not a database".toByteArray())
            zip.closeEntry()
        }
        bytes.toByteArray()
    }

    @Before
    fun clean() {
        // Process-wide state an earlier test class may have left set (as JournalRecurringDefaultsTest resets it): a
        // committed restore marks the journal restart-required, and a set latch refuses every write.
        CoreUserInputs::class.java.getDeclaredField("restartRequired").apply {
            isAccessible = true
            setBoolean(null, false)
        }
        process.resetForTest()
        DoseArchive.clearRecoveryQuarantineForTest()
        CoreStoreFile.file(context).parentFile?.mkdirs()
        staged.delete()
    }

    @After
    fun reopen() {
        process.resetForTest()
        CoreRuntime.resetScopeForTest()
    }

    @Test(timeout = 60_000)
    fun aRestoreWhileAnotherWriterHoldsAdmissionRefusesWithTheBusyWordsAndTouchesNothing() {
        val admission = ProcessWriterAdmission()
        val holding = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val holder = Thread {
            runBlocking { admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { holding.countDown(); release.await() } }
        }.apply { start() }
        assertTrue(holding.await(5, TimeUnit.SECONDS))
        val touched = Collections.synchronizedList(mutableListOf<String>())
        try {
            // Before the bound (admit, unbounded) this call never returned while the holder held admission.
            val result = CoreBackup.restore(
                context = context,
                input = ByteArrayInputStream(archive),
                allowOversize = true,
                writerAdmission = admission,
                captureRollback = { touched += "image"; DoseArchive.captureRollbackSnapshot(it) },
                rollback = { touched += "rollback"; true },
                admissionBoundNanos = oneMs,
                replaceCore = { _, _, _ -> touched += "core"; "imported" },
            )
            assertEquals(CoreBackup.Result.Failed(CoreBackup.BUSY_REFUSAL), result)
            assertFalse("nothing was staged", staged.exists())
            assertTrue("no image, no swap, no rollback", touched.isEmpty())
            assertFalse(DoseArchive.hasArmedRollback(context))
            assertEquals("the latch was never closed", CoreStoreLatch.State.Open, process.state.value)
            assertEquals("the holder's admission is untouched", ProcessWriterAdmission.Kind.LIVE_MUTATION, admission.activeWriter.value)
            // The restore screens show these words as they are (no new string).
            assertEquals(GooseArchiveCopy.BUSY, com.noop.ui.device.gooseRestoreFailure(DataBackup.importFailure(CoreBackup.BUSY_REFUSAL)).copy)
            val warnings = ShadowLog.getLogsForTag("CoreBackup").filter { it.type == android.util.Log.WARN }.map { it.msg }
            assertTrue(warnings.toString(), warnings.any {
                Regex("restore wait timed out: wait=admission activeWriter=LIVE_MUTATION waitedMs=\\d+").matches(it)
            })
        } finally {
            release.complete(Unit)
            holder.join(5_000)
        }
        assertNull("the holder released admission itself", admission.activeWriter.value)
        assertTrue(runBlocking { admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "next" } }
            is ProcessWriterAdmission.AdmissionResult.Executed)
    }

    @Test(timeout = 60_000)
    fun aRestoreWhileAnotherCoroutineHoldsTheJournalLockRefusesAndReleasesAdmission() {
        val admission = ProcessWriterAdmission()
        val holding = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val holder = Thread {
            runBlocking { CoreUserInputs.withJournalWriteLock { holding.countDown(); release.await() } }
        }.apply { start() }
        assertTrue("the journal lock is held (a restart-required journal would refuse it)", holding.await(5, TimeUnit.SECONDS))
        val touched = Collections.synchronizedList(mutableListOf<String>())
        try {
            val result = CoreBackup.restore(
                context = context,
                input = ByteArrayInputStream(archive),
                allowOversize = true,
                writerAdmission = admission,
                captureRollback = { touched += "image"; DoseArchive.captureRollbackSnapshot(it) },
                rollback = { touched += "rollback"; true },
                journalBoundNanos = oneMs,
                replaceCore = { _, _, _ -> touched += "core"; "imported" },
            )
            assertEquals(CoreBackup.Result.Failed(CoreBackup.BUSY_REFUSAL), result)
            assertFalse("nothing was staged", staged.exists())
            assertTrue("no image, no swap, no rollback", touched.isEmpty())
            assertFalse(DoseArchive.hasArmedRollback(context))
            assertEquals(CoreStoreLatch.State.Open, process.state.value)
            assertNull("the restore released its admission", admission.activeWriter.value)
            assertTrue("admission is free for the next writer",
                runBlocking { admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "next" } }
                    is ProcessWriterAdmission.AdmissionResult.Executed)
            val warnings = ShadowLog.getLogsForTag("CoreBackup").filter { it.type == android.util.Log.WARN }.map { it.msg }
            assertTrue(warnings.toString(), warnings.any {
                Regex("restore wait timed out: wait=journal activeWriter=RESTORE waitedMs=\\d+").matches(it)
            })
        } finally {
            release.complete(Unit)
            holder.join(5_000)
        }
    }

    @Test(timeout = 60_000)
    fun withNothingHeldAnAdmittedRestoreRunsAsBefore() {
        // CoreStoreLatchTest's latch-order restore, through writer admission (the bounded acquisitions at their defaults).
        database(CoreStoreFile.file(context))
        val admission = ProcessWriterAdmission()
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val result = CoreBackup.restore(
            context = context,
            input = ByteArrayInputStream(archive),
            allowOversize = true,
            writerAdmission = admission,
            captureRollback = { seen += "image ${process.state.value}"; DoseArchive.captureRollbackSnapshot(it) },
            replaceCore = { _, _, _ -> seen += "core ${process.state.value}"; "failed:damaged" },
        )
        val why = (result as CoreBackup.Result.Failed).why
        assertTrue(why, why != CoreBackup.BUSY_REFUSAL)
        assertEquals(listOf("image ${CoreStoreLatch.State.Restoring}", "core ${CoreStoreLatch.State.Restoring}"), seen.toList())
        assertEquals("nothing was swapped: writes resume", CoreStoreLatch.State.Open, process.state.value)
        assertNull(admission.activeWriter.value)
        assertTrue(ShadowLog.getLogsForTag("CoreBackup").none { it.msg.startsWith("restore wait timed out") })
    }

    private fun database(file: File) {
        file.parentFile?.mkdirs()
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS probe (id INTEGER PRIMARY KEY)")
        }
    }
}
