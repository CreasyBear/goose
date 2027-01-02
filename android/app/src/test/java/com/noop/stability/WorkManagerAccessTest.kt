package com.noop.stability

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import android.os.PersistableBundle
import androidx.work.impl.utils.SynchronousExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.noop.NoopApplication
import com.noop.data.BackupSync
import com.noop.data.GoldenFixtureBoot
import com.noop.notif.BodyMeasurementReminder
import com.noop.notif.StaleBatteryWorker
import com.noop.push.SelfHostedPushScheduler
import com.noop.ui.DebugExportScheduler
import com.noop.widget.DoseDueLoop
import com.noop.widget.DosesWidgetReceiver
import com.noop.widget.HrWidgetReceiver
import com.noop.widget.NoopCompactWidgetReceiver
import com.noop.widget.NoopWidgetReceiver
import com.noop.widget.StressWidgetReceiver
import com.noop.widget.StressWidgetRefresh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A phone whose disk is full: WorkManager's own database cannot open, and the app keeps running.
 *
 * WorkManager's `ForceStopRunnable` cannot be driven onto a full disk in a JVM test; the device check is in the gate's
 * list (launch with 16 MB free on `/data`: no FATAL). Here the guard runs under WorkManager's real serial task queue, the
 * production configuration's pool takes a `SQLiteFullException`, and every scheduling site meets a WorkManager that throws.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WorkManagerAccessTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val asks = AtomicInteger(0)
    private val logs = AtomicInteger(0)

    @Before
    fun countEveryAskAndLog() {
        WorkManagerAccess.resetForTest()
        WorkManagerAccess.log = { _, _ -> logs.incrementAndGet() }
    }

    @After
    fun putTheRealOnesBack() {
        WorkManagerAccess.resetForTest()
        GoldenFixtureBoot.processNameOverride = null
    }

    private fun failEveryAsk() {
        WorkManagerAccess.provider = {
            asks.incrementAndGet()
            throw IllegalStateException("WorkManager could not be built")
        }
    }

    @Test
    fun aGetInstanceThatThrowsIsSkippedAndLoggedOnce() {
        failEveryAsk()

        assertNull(WorkManagerAccess.orNull(app, "first"))
        assertNull(WorkManagerAccess.orNull(app, "second"))

        assertEquals(2, asks.get())
        assertEquals("one log line for the process, not one per ask", 1, logs.get())
    }

    @Test
    fun aGoldenFixtureRefusalStillFailsLoud() {
        WorkManagerAccess.provider = { throw GoldenFixtureBoot.FixtureProcessRefusal("WorkManager") }

        assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) { WorkManagerAccess.orNull(app, "fixture") }
        assertEquals(0, logs.get())
    }

    /** Each site asks once, skips its work, and returns: nothing throws and nothing asks again on its own. */
    @Test
    fun everySchedulingSiteSkipsOnceAndDoesNotRetry() {
        failEveryAsk()
        val sites: List<Pair<String, () -> Unit>> = listOf(
            "quarantined schedulers" to { GooseSchedulerPolicy.silenceQuarantinedSchedulers(app) },
            "maintenance schedule" to { GooseMaintenanceWorker.ensureScheduled(app) },
            "maintenance cancel" to { GooseMaintenanceWorker.cancel(app) },
            "stale battery schedule" to { StaleBatteryWorker.ensureScheduled(app) },
            "stress widget schedule" to { StressWidgetRefresh.ensureScheduled(app) },
            "stress widget cancel" to { StressWidgetRefresh.cancel(app) },
            "dose-due loop" to { DoseDueLoop.requestReconcile(app) },
            "body measurement reminder" to { BodyMeasurementReminder.refresh(app) },
            "debug export schedule" to { DebugExportScheduler.reschedule(app) },
            "debug export cancel" to { DebugExportScheduler.cancel(app) },
            "backup schedule" to { BackupSync.reschedule(app) },
            "backup time change" to { BackupSync.applyTimeChange(app) },
            "push cancel" to { SelfHostedPushScheduler.cancel(app) },
        )
        val expectedAsks = mapOf("backup time change" to 2) // its own cancel, then the reschedule it calls

        for ((name, site) in sites) {
            val before = asks.get()
            site()
            assertEquals("$name asks once and stops", expectedAsks[name] ?: 1, asks.get() - before)
        }
        assertEquals("one log line for all of them", 1, logs.get())
    }

    /**
     * WorkManager's own serial task queue over the guard: a task that hits a full disk is logged and dropped, and the
     * next task still runs. Without the guard the first throw leaves the executor's thread (the launch crash).
     */
    @Test
    fun aFullDiskInsideAWorkManagerTaskIsDroppedAndTheQueueGoesOn() {
        val tasks = WorkManagerTaskExecutor(WorkManagerAccess.guard(SynchronousExecutor()))
        var after = false

        tasks.executeOnTaskThread { throw SQLiteFullException("database or disk is full (code 13 SQLITE_FULL)") }
        tasks.executeOnTaskThread { after = true }
        tasks.executeOnTaskThread { throw SQLiteFullException("database or disk is full (code 13 SQLITE_FULL)") }

        assertTrue("the task after the failure ran", after)
        assertEquals(1, logs.get())
    }

    /**
     * `data-23`: the widget library waits on WorkManager's answer inside an `async`, which fails the coroutine around it whatever is
     * caught there. Each widget's own context takes the error, so it never reaches the thread.
     */
    @Test
    fun aWidgetThatCannotBeDrawnDoesNotEndTheApp() = kotlinx.coroutines.runBlocking {
        val widgets = listOf(NoopWidgetReceiver(), NoopCompactWidgetReceiver(), HrWidgetReceiver(), StressWidgetReceiver(), DosesWidgetReceiver())
        for (widget in widgets) {
            WorkManagerAccess.resetForTest()
            logs.set(0)
            WorkManagerAccess.log = { _, _ -> logs.incrementAndGet() }
            CoroutineScope(SupervisorJob() + widget.coroutineContext).launch {
                runCatching { async { throw SQLiteFullException("database or disk is full (code 13 SQLITE_FULL)") }.await() }
            }.join()
            assertEquals(widget::class.java.simpleName, 1, logs.get())
        }
    }

    /** SQLite says "disk I/O error" when there is no room for the files beside a database. That is a full disk, and only then. */
    @Test
    fun aDiskErrorCountsAsFullOnlyWhileNothingIsFree() {
        val noRoomForShm = SQLiteDiskIOException("disk I/O error (code 4874 SQLITE_IOERR_SHMSIZE)")
        assertFalse(WorkManagerAccess.isDiskFull(noRoomForShm))
        WorkManagerAccess.freeBytes = { 0L }
        assertTrue(WorkManagerAccess.isDiskFull(noRoomForShm))
        assertTrue(WorkManagerAccess.isDiskFull(SQLiteCantOpenDatabaseException("unable to open database file")))
        assertFalse(WorkManagerAccess.isDiskFull(android.database.sqlite.SQLiteDatabaseCorruptException("malformed")))
    }

    @Test
    fun aThrowThatIsNotTheDatabaseIsNotSwallowed() {
        val guarded = WorkManagerAccess.guard(SynchronousExecutor())

        assertThrows(IllegalArgumentException::class.java) { guarded.execute { throw IllegalArgumentException("a bug") } }
        assertEquals(0, logs.get())
    }

    @Test
    fun aFullDiskIsFoundAnywhereInTheCauseChainAndNoOtherDatabaseFailure() {
        assertTrue(WorkManagerAccess.isDiskFull(SQLiteFullException("full")))
        assertTrue(WorkManagerAccess.isDiskFull(IllegalStateException("wrapped", SQLiteFullException("full"))))
        assertFalse(WorkManagerAccess.isDiskFull(IllegalStateException("no database here")))
        assertFalse(WorkManagerAccess.isDiskFull(android.database.sqlite.SQLiteDatabaseCorruptException("corrupt")))
        assertFalse(WorkManagerAccess.isDiskFull(IllegalStateException("wrapped", android.database.sqlite.SQLiteDatabaseLockedException("locked"))))
        val guarded = WorkManagerAccess.guard(SynchronousExecutor())
        assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) {
            guarded.execute { throw GoldenFixtureBoot.FixtureProcessRefusal("task") }
        }
        assertEquals(0, logs.get())
        val corrupt = android.database.sqlite.SQLiteDatabaseCorruptException("corrupt")
        WorkManagerAccess.log = { _, cause -> assertSame(corrupt, cause); logs.incrementAndGet() }
        guarded.execute { throw corrupt }
        assertEquals(1, logs.get())
    }

    @Test
    fun schedulerDatabaseFaultsAreQuarantinedEvenWithFreeSpace() {
        WorkManagerAccess.freeBytes = { 16_777_216L }
        val executor = WorkManagerAccess.configuration().taskExecutor
        var now = 0L
        WorkManagerAccess.clockMs = { now }
        for (fault in listOf(SQLiteDiskIOException("io"), SQLiteCantOpenDatabaseException("open"))) {
            val logged = java.util.concurrent.CompletableFuture<Pair<String, Throwable>>()
            WorkManagerAccess.log = { _, cause -> logged.complete(Thread.currentThread().name to cause) }
            executor.execute { throw fault }
            val (thread, reported) = logged.get(5, TimeUnit.SECONDS)
            assertTrue(thread.startsWith("WM.task-"))
            assertSame(fault, reported)
            now += WorkManagerAccess.LOG_EVERY_MS
        }
    }

    /**
     * One line per kind per hour, naming how many were dropped since: a long-lived process still shows a full disk that
     * comes back hours later (the review's change; the line was once per process).
     */
    @Test
    fun aFailureIsLoggedAgainAfterAnHourWithTheCountBetween() {
        var now = 0L
        val lines = mutableListOf<String>()
        WorkManagerAccess.clockMs = { now }
        WorkManagerAccess.log = { message, _ -> lines += message }
        val guarded = WorkManagerAccess.guard(SynchronousExecutor())
        repeat(3) { guarded.execute { throw SQLiteFullException("full") } }
        assertEquals(1, lines.size)
        now += WorkManagerAccess.LOG_EVERY_MS - 1
        guarded.execute { throw SQLiteFullException("full") }
        assertEquals("still within the hour", 1, lines.size)
        now += 1
        guarded.execute { throw SQLiteFullException("full") }
        assertEquals(2, lines.size)
        assertTrue(lines[1], lines[1].endsWith("(3 more since the last line)"))
    }

    /** What `NoopApplication` hands WorkManager: the guarded pool and an initialization handler that does not throw. */
    @Test
    fun theProductionConfigurationLogsAFullDiskInsteadOfDying() {
        GoldenFixtureBoot.processNameOverride = "com.noop"
        val config = NoopApplication().workManagerConfiguration
        assertSame("one guarded pool for the process", WorkManagerAccess.configuration().taskExecutor, config.taskExecutor)

        val handler = config.initializationExceptionHandler
        assertNotNull("WorkManager routes its start-up failures here instead of throwing them", handler)
        handler!!.accept(
            IllegalStateException("The file system on the device is in a bad state.", SQLiteCantOpenDatabaseException("no")),
        )
        assertEquals(1, logs.get())

        val logged = CountDownLatch(1)
        WorkManagerAccess.log = { _, _ -> logs.incrementAndGet(); logged.countDown() }
        val ran = CountDownLatch(1)
        config.taskExecutor.execute { throw SQLiteFullException("database or disk is full (code 13 SQLITE_FULL)") }
        config.taskExecutor.execute { ran.countDown() }

        assertTrue("the pool's failure was caught and logged", logged.await(5, TimeUnit.SECONDS))
        assertTrue("the pool still runs work", ran.await(5, TimeUnit.SECONDS))
        assertEquals("the start-up line and the task line, one each", 2, logs.get())
    }

    /** Android JobScheduler pending-job extraction matches SystemJobService jobs by EXTRA_WORK_SPEC_ID only. */
    @Test
    fun pendingSystemJobWorkSpecIdsFiltersToWorkManagerSystemJobService() {
        val jobScheduler = app.getSystemService(JobScheduler::class.java)!!
        val systemJobComponent = ComponentName(app, GooseSchedulerPolicy.SYSTEM_JOB_SERVICE_CLASS)
        val otherComponent = ComponentName(app, "com.noop.OtherJobService")

        jobScheduler.schedule(
            JobInfo.Builder(101, systemJobComponent)
                .setMinimumLatency(60_000L)
                .setExtras(PersistableBundle().apply {
                    putString(GooseSchedulerPolicy.EXTRA_WORK_SPEC_ID, "battery-work-uuid")
                })
                .build(),
        )
        jobScheduler.schedule(
            JobInfo.Builder(102, otherComponent)
                .setMinimumLatency(60_000L)
                .setExtras(PersistableBundle().apply {
                    putString(GooseSchedulerPolicy.EXTRA_WORK_SPEC_ID, "unrelated-uuid")
                })
                .build(),
        )

        val ids = GooseSchedulerPolicy.pendingSystemJobWorkSpecIds(app, jobScheduler)
        assertEquals(setOf("battery-work-uuid"), ids)
    }
}
