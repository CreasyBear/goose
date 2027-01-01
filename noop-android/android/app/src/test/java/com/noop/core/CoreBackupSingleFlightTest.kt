package com.noop.core

import android.app.Application
import android.net.Uri
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.impl.Processor
import androidx.work.impl.WorkDatabase
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.constraints.trackers.Trackers
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.noop.data.BackupSync
import com.noop.data.BackupSyncPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CoreBackupSingleFlightTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `allocateExportPaths produces distinct per-call archive and extras staging paths`() {
        val root = tmp.newFolder("core-backup")
        val a = CoreBackup.allocateExportPaths(root)
        val b = CoreBackup.allocateExportPaths(root)

        assertNotEquals(a.stagedArchive.path, b.stagedArchive.path)
        assertNotEquals(a.runScratch.path, b.runScratch.path)
        assertNotEquals(a.extrasDir.path, b.extrasDir.path)
        assertTrue(a.stagedArchive.name.startsWith("export-"))
        assertTrue(a.stagedArchive.name.endsWith(".noopbak"))
        assertNotEquals("export.noopbak", a.stagedArchive.name)
        assertEquals("export-extras", a.extrasDir.name)
        assertEquals(a.runScratch, a.extrasDir.parentFile)
    }

    @Test
    fun `withExportLock strictly serializes concurrent export callers`() {
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(4)
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(4) {
                pool.execute {
                    startGate.await(5, TimeUnit.SECONDS)
                    CoreBackup.withExportLock {
                        val nowActive = active.incrementAndGet()
                        maxConcurrent.accumulateAndGet(nowActive, Math::max)
                        Thread.sleep(25L)
                        active.decrementAndGet()
                        completed.incrementAndGet()
                    }
                    doneGate.countDown()
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, TimeUnit.SECONDS))
            assertEquals(4, completed.get())
            assertEquals("Concurrent exports must never overlap", 1, maxConcurrent.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `BackupSync constraints require storage and battery not low and catch-up uses unique WorkManager job`() {
        val constraints = BackupSync.backupConstraints()
        assertTrue(constraints.requiresStorageNotLow())
        assertTrue(constraints.requiresBatteryNotLow())

        val ctx = RuntimeEnvironment.getApplication()
        val config = Configuration.Builder().build()
        val executor = WorkManagerTaskExecutor(config.taskExecutor)
        val db = WorkDatabase.create(ctx, executor.serialTaskExecutor, config.clock, true)
        WorkManagerImpl.setDelegate(
            WorkManagerImpl(
                ctx,
                config,
                executor,
                db,
                emptyList(),
                Processor(ctx, config, executor, db),
                Trackers(ctx, executor),
            ),
        )

        // Default OFF -> no work enqueued.
        BackupSyncPrefs.setAutoEnabled(ctx, false)
        assertFalse(BackupSync.enqueueCatchUpIfDue(ctx, nowMs = 1_800_000_000_000L))
        val wm = WorkManager.getInstance(ctx)
        assertTrue(wm.getWorkInfos(WorkQuery.fromStates(WorkInfo.State.entries)).get().isEmpty())

        // Enabled + folder + due -> enqueues one unique KEEP work item, duplicate calls do not stack.
        BackupSyncPrefs.setAutoEnabled(ctx, true)
        BackupSyncPrefs.setTreeUri(ctx, Uri.parse("content://com.example.provider/tree/backups"))
        BackupSyncPrefs.setLastBackupMs(ctx, 0L)
        assertTrue(BackupSync.enqueueCatchUpIfDue(ctx, nowMs = 1_800_000_000_000L))
        assertTrue(BackupSync.enqueueCatchUpIfDue(ctx, nowMs = 1_800_000_000_000L))

        val infos = wm.getWorkInfosForUniqueWork("noop_backup_sync_catchup").get()
        assertEquals(1, infos.size)
        assertTrue(infos.single().constraints.requiresStorageNotLow())
        assertTrue(infos.single().constraints.requiresBatteryNotLow())
    }
}
