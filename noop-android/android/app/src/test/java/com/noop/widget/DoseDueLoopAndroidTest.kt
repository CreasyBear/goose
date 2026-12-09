package com.noop.widget

import android.app.AlarmManager
import android.app.Application
import android.content.Intent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.impl.Processor
import androidx.work.impl.WorkDatabase
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.constraints.trackers.Trackers
import androidx.work.impl.utils.SynchronousExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.TitrationStep
import com.noop.notif.DoseDueActionReceiver
import com.noop.notif.DoseDueNotifier
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/** The loop against real WorkManager and prefs: no work without a widget or reminders, and a running session redraws. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseDueLoopAndroidTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val active = listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)
    private var previous: WorkManagerImpl? = null
    /** Held as Any: Room, WorkDatabase's supertype, is not on the test compile classpath. */
    private var db: Any? = null

    /**
     * Its own in-memory WorkManager, as `NetworkDefaultsTest` builds one: the delegate is static in a shared sandbox, so
     * another class's leftover work (BackupSync) or executor never reaches these assertions, and the one before is put back.
     */
    @Before
    fun installWorkManager() {
        previous = WorkManagerImpl.getInstance()
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        val executor = WorkManagerTaskExecutor(config.taskExecutor)
        val workDb = WorkDatabase.create(app, executor.serialTaskExecutor, config.clock, true)
        db = workDb
        WorkManagerImpl.setDelegate(
            WorkManagerImpl(app, config, executor, workDb, emptyList(), Processor(app, config, executor, workDb), Trackers(app, executor)),
        )
    }

    @After
    fun restoreWorkManager() {
        WorkManagerImpl.setDelegate(previous)
        db?.let { it.javaClass.getMethod("close").invoke(it) }
    }

    /**
     * Reminders on with a dose due later arms exactly one Doze-permitted alarm (B1) and no work. Turning reminders off
     * with no widget placed leaves no alarm and no work at all, periodic or otherwise.
     */
    @Test
    fun `no widget and no reminders leaves zero work enqueued`() = runBlocking {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val workManager = WorkManager.getInstance(app)
        val zone = ZoneId.systemDefault()
        val day = LocalDate.of(2026, 12, 8)
        val nowMs = day.atTime(9, 0).atZone(zone).toEpochSecond() * 1_000L
        BiohackStoreProvider.get(app).upsertSchedule(
            DoseSchedule(
                id = "sched_later",
                compoundId = PkCompoundCatalog.MAGNESIUM_GLYCINATE.id,
                startEpochSec = day.minusDays(10).atTime(11, 0).atZone(zone).toEpochSecond(),
                steps = listOf(TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), 24.0, 60)),
            ),
        )

        DoseLoopPrefs.setReminders(app, true)
        DoseDueLoop.reconcile(app, nowMs)
        val alarm = alarms.scheduledAlarms.single()
        assertTrue("the wake must be allowed through Doze", alarm.isAllowWhileIdle)
        assertEquals(day.atTime(11, 0).atZone(zone).toEpochSecond() * 1_000L, alarm.triggerAtMs)
        assertEquals(DoseDueNotifier.ACTION_WAKE, shadowOf(alarm.operation).savedIntent.action)
        assertEquals(DoseDueActionReceiver::class.java.name, shadowOf(alarm.operation).savedIntent.component?.className)
        assertEquals("a wake is an alarm, not delayed work", emptyList<WorkInfo>(), workManager.getWorkInfos(WorkQuery.fromStates(active)).get())

        DoseLoopPrefs.setReminders(app, false)
        DoseDueLoop.reconcile(app, nowMs)
        assertEquals("the alarm is cancelled", emptyList<Any>(), alarms.scheduledAlarms)
        assertEquals(emptyList<WorkInfo>(), workManager.getWorkInfosForUniqueWork("noop.doseDue").get().filter { it.state in active })
        assertEquals(emptyList<WorkInfo>(), workManager.getWorkInfos(WorkQuery.fromStates(active)).get().filter { it.periodicityInfo != null })
        assertEquals("no work at all, under any name", emptyList<WorkInfo>(), workManager.getWorkInfos(WorkQuery.fromStates(active)).get())
    }

    /** A2: tapping Undo after its window closed undoes nothing but still redraws from what is true now. */
    @Test
    fun `an expired undo tap still reconciles`() = runBlocking {
        DoseLoopPrefs.setReminders(app, false)
        DoseLoopPrefs.saveReceipt(app, "{}", System.currentTimeMillis() - DoseLoopPrefs.UNDO_WINDOW_MS - 1)
        DoseLoopPrefs.setNotifiedSlots(app, "stale")
        assertNull(DoseDueLoop.undoLast(app))
        // Only a reconcile clears the notified mark here, so this is the redraw having happened.
        assertNull(DoseLoopPrefs.notifiedSlots(app))
    }

    /**
     * A1: the widget's composition reads its model from snapshot state, so a publish after a Taken recomposes a
     * session that is still running, and the newer model wins over the one the session started with.
     */
    @Test
    fun `a publish reaches a running session's composition`() {
        val started = dosesPlaceholder(app.resources).copy(state = DoseWidgetState.OVERDUE, atMs = 1_000L)
        val logged = dosesPlaceholder(app.resources).copy(state = DoseWidgetState.LOGGED, atMs = 2_000L)
        Snapshot.withMutableSnapshot { DosesWidgetLive.model.value = null }

        var observed = false
        val reading = Snapshot.takeSnapshot(readObserver = { if (it === DosesWidgetLive.model) observed = true })
        assertSame(started, reading.enter { DosesWidgetLive.newest(started) })
        reading.dispose()
        assertTrue("the composition must subscribe to the published model", observed)

        var changed = false
        val handle = Snapshot.registerApplyObserver { written, _ -> if (DosesWidgetLive.model in written) changed = true }
        DosesWidgetLive.publish(logged)
        handle.dispose()
        assertTrue("publishing must invalidate that read", changed)
        assertSame(logged, DosesWidgetLive.newest(started))
        // An older model never replaces a newer cold start.
        assertSame(logged, DosesWidgetLive.newest(started.copy(atMs = 500L)))
        assertEquals(3_000L, DosesWidgetLive.newest(started.copy(atMs = 3_000L)).atMs)
    }

    /** B-R2-1: a reconcile that read the store before a Taken but publishes after it cannot put the old model back. */
    @Test
    fun `publish keeps the newest model`() {
        Snapshot.withMutableSnapshot { DosesWidgetLive.model.value = null }
        val newer = dosesPlaceholder(app.resources).copy(atMs = 2L)
        DosesWidgetLive.publish(newer)
        DosesWidgetLive.publish(newer.copy(state = DoseWidgetState.DUE, atMs = 1L))
        assertSame(newer, DosesWidgetLive.model.value)
    }

    /** The loop's wake alarm reaches the receiver, which reconciles there and then rather than queueing work. */
    @Test
    fun `the wake alarm reconciles in the receiver`() = runBlocking {
        DoseLoopPrefs.setReminders(app, false)
        DoseLoopPrefs.setNotifiedSlots(app, "stale")
        DoseDueNotifier.handle(app, Intent(DoseDueNotifier.ACTION_WAKE))
        // Only a reconcile clears the notified mark here.
        assertNull(DoseLoopPrefs.notifiedSlots(app))
        assertEquals(emptyList<WorkInfo>(), WorkManager.getInstance(app).getWorkInfos(WorkQuery.fromStates(active)).get())
    }
}
