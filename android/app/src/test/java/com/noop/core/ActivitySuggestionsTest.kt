package com.noop.core

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiFrameClock
import androidx.compose.ui.platform.compositionContext
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import androidx.core.view.allViews
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.noop.ui.AppViewModel
import com.noop.ui.strain.ActivityConfirmation
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import com.noop.data.WorkoutRow
import com.noop.notif.ActivitySuggestionNotifier.forSuggestion
import com.noop.ui.device.collectCurrentSnapshot
import com.noop.ui.device.ActivitySubmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import com.noop.notif.ActivitySuggestionNotifier
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ActivitySuggestionsTest {
    /** Clears the view model this test makes, so its `viewModelScope` never outlives the test. */
    @get:org.junit.Rule val viewModels = com.noop.ui.ViewModelStoreRule()

    private lateinit var owner: ActivitySuggestions.Scope

    @org.junit.Before fun setUpDevice() = runBlocking(Dispatchers.IO) {
        CoreRuntime.resetScopeForTest(started = true, activeId = "device", invoker = { """{"ok":true}""" })
        val snapshot = CoreRuntime.readerScopeSnapshot()
        owner = ActivitySuggestions.Scope(snapshot.scope.activeDeviceId, snapshot.generation)
    }

    @org.junit.After fun resetDevice() {
        viewModels.clearAll()
        CoreRuntime.resetScopeForTest()
        // Send pending global snapshot writes and drain the main looper after clearing ViewModelStores so no
        // AndroidUiDispatcher dispatch outlives the test and wedges Compose for later suites (D48-2).
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private val item = CoreActivity.Item("sample", "walk", 100, 200, null, 0.0, listOf("walk"), "open", true)

    @Test fun notificationAndInlineAnswerOnceThenUndoRefreshesBothViews() = runBlocking {
        var stored = item
        val writes = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val controller = ActivitySuggestions(conflicts = { _, _, _, _ -> false }, read = { _, _ ->
            CoreActivity.Result(if (stored.state == "open") listOf(stored) else emptyList(), listOf(stored), emptyMap())
        }, acknowledged = { _, id -> cancelled.add(id) }, write = { _, answer, origin, _, _, _, shown ->
            assertNotNull(shown)
            stored = item.copy(state = answer)
            writes.add(origin)
            true
        }, remove = { stored = item; true })
        controller.reload()
        controller.markShown(owner, item)
        val attempts = listOf("notification", "today").map { origin ->
            async { controller.answer(owner, item, "walk", origin) }
        }.awaitAll()
        assertEquals(1, attempts.count { it.accepted })
        assertEquals(1, writes.size)
        assertEquals(listOf(item.id), cancelled)
        assertTrue(controller.result.value!!.rows.toAsk.isEmpty())
        assertEquals(1L, controller.workoutRevision.value)
        assertTrue(controller.undo(owner, controller.result.value!!.rows.inbox.single()).accepted)
        assertEquals(listOf(item), controller.result.value!!.rows.toAsk)
        assertEquals(2L, controller.workoutRevision.value)
    }

    @Test fun rejectedAnswerLeavesNotificationAndSuggestionAndLaterLastsUntilRestart() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Application
        val manager = context.getSystemService(NotificationManager::class.java)
        val notificationId = 7400 + (item.id.hashCode() and 0x7FFF)
        manager.notify(notificationId, Notification.Builder(context, "sample").setContentTitle("Sample").build())
        fun controller() = ActivitySuggestions(conflicts = { _, _, _, _ -> false }, read = { _, later ->
            CoreActivity.Result(listOf(item).filter { it.id !in later }, listOf(item), emptyMap())
        }, acknowledged = { scope, id -> ActivitySuggestionNotifier.answered(context, scope, id) },
            write = { _, _, _, _, _, _, _ -> false })
        val c = controller()
        c.reload()
        ActivitySuggestionNotifier.handle(Intent(ActivitySuggestionNotifier.ACTION_SAVE)
            .forSuggestion(owner, item.id), c)
        assertEquals(notificationId, manager.activeNotifications.single().id)
        assertFalse(c.answer(owner, item, "walk", "today").accepted)
        assertEquals(listOf(item), c.result.value!!.rows.toAsk)
        assertEquals(0L, c.workoutRevision.value)
        c.later(owner, item)
        c.reload()
        assertTrue(c.result.value!!.rows.toAsk.isEmpty())
        assertEquals(listOf(item), controller().also { it.reload() }.result.value!!.rows.toAsk)
    }

    private fun SQLiteDatabase.occupancy(request: WorkoutOccupiedRequest): Result<WorkoutOccupiedReply, CoreStoreError> {
        assertEquals(owner.generation, request.generation.value)
        val occupied = rawQuery("""
            SELECT 1 FROM workout w WHERE w.deviceId=? AND w.startTs=? AND w.sport=?
            AND (w.source <> 'detected-confirmed' OR NOT EXISTS (
              SELECT 1 FROM activitySuggestionAnswer a WHERE a.track=? AND a.candidateStartTs=?
                AND a.workoutDeviceId=w.deviceId AND a.workoutStartTs=w.startTs AND a.workoutSport=w.sport))
        """, arrayOf(request.owner.value, request.start.value.toString(), request.sport.value,
            request.track.wireName, request.detectedStart.value.toString())).use { it.moveToFirst() }
        return Result.Ok(WorkoutOccupiedReply(occupied))
    }

    @Test fun occupiedAdjustedKeyPreservesDraftAndOnlyItsOwnerCanRetry() = runBlocking {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE workout(deviceId TEXT,startTs INTEGER,sport TEXT,source TEXT,PRIMARY KEY(deviceId,startTs,sport))")
            db.execSQL("CREATE TABLE activitySuggestionAnswer(track TEXT,candidateStartTs INTEGER,workoutDeviceId TEXT,workoutStartTs INTEGER,workoutSport TEXT)")
            val row = WorkoutRow("device", 8 * 3600, 9 * 3600, "Running", "manual")
            db.execSQL("INSERT INTO workout VALUES ('device',28800,'Running','manual')")
            fun collision(owner: String, start: Long, sport: String): Boolean {
                return occupiedWorkoutKey(owner, item, start, sport) { request -> db.occupancy(request) }
            }
            assertFalse(collision("another", row.startTs, row.sport))
            assertFalse(collision(row.deviceId, row.startTs + 1, row.sport))
            assertFalse(collision(row.deviceId, row.startTs, "running"))
            var writes = 0
            val controller = ActivitySuggestions(read = { _, _ -> CoreActivity.Result(listOf(item), listOf(item), emptyMap()) },
                acknowledged = { _, _ -> }, conflicts = { device, _, start, sport -> collision(device, start, sport) },
                write = { _, _, _, _, _, _, _ -> writes++; true })
            controller.reload()
            val submission = ActivitySubmission()
            var dismissed = false
            val save = suspend { controller.answer(owner, item, "sport", "sheet", row.sport, row.startTs, row.endTs) }
            submission.submit({ dismissed = true }, save)
            assertEquals(ActivitySuggestions.Outcome.Conflict.message, submission.error)
            assertFalse(dismissed)
            assertFalse(submission.busy)
            assertEquals(0, writes)
            db.execSQL("UPDATE workout SET source='detected-confirmed'")
            db.execSQL("INSERT INTO activitySuggestionAnswer VALUES ('walk',99,'device',28800,'Running')")
            assertTrue(collision(row.deviceId, row.startTs, row.sport))
            db.execSQL("UPDATE activitySuggestionAnswer SET candidateStartTs=100")
            submission.submit({ dismissed = true }, save)
            assertTrue(dismissed)
            assertEquals(1, writes)
        }
    }

    @Test fun acknowledgedRowCannotRepeatAfterRefreshThrows() = runBlocking {
        var failRead = false
        var writes = 0
        val list = CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        val c = ActivitySuggestions(conflicts = { _, _, _, _ -> false }, read = { _, _ -> if (failRead) throw IllegalStateException() else list },
            acknowledged = { _, _ -> throw IllegalStateException() }, write = { _, _, _, _, _, _, _ -> writes++; true })
        c.reload()
        failRead = true
        assertEquals(ActivitySuggestions.Outcome.SavedRefreshFailed, c.answer(owner, item, "walk", "today"))
        assertTrue(c.result.value!!.rows.inbox.isEmpty())
        assertTrue(c.result.value!!.rows.toAsk.isEmpty())
        assertEquals(1L, c.workoutRevision.value)
        assertEquals(ActivitySuggestions.Reload.Unavailable, c.reload())
        assertEquals(ActivitySuggestions.Outcome.Rejected, c.answer(owner, item, "walk", "today"))
        assertEquals(1, writes)
        failRead = false
        assertEquals(ActivitySuggestions.Reload.Loaded, c.reload())
        assertEquals(list, c.result.value!!.rows)
    }

    @Test fun writeExceptionAndCancellationReleasePendingWithoutDismissing() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val submission = ActivitySubmission()
        var dismissed = false
        val c = ActivitySuggestions(conflicts = { _, _, _, _ -> false }, read = { _, _ -> CoreActivity.Result(listOf(item), listOf(item), emptyMap()) },
            acknowledged = { _, _ -> }, write = { _, _, _, _, _, _, _ -> throw IllegalStateException() })
        c.reload()
        val job = async {
            submission.submit({ dismissed = true }) {
                entered.complete(Unit)
                release.await()
                c.answer(owner, item, "walk", "today")
            }
        }
        entered.await()
        assertTrue(submission.busy)
        submission.submit({ fail("duplicate") }) { error("duplicate submission") }
        release.complete(Unit)
        job.await()
        assertEquals(ActivitySuggestions.Outcome.Rejected.message, submission.error)
        assertFalse(dismissed)
        assertFalse(submission.busy)
        val cancelled = ActivitySuggestions(conflicts = { _, _, _, _ -> false }, read = { _, _ -> CoreActivity.Result(listOf(item), listOf(item), emptyMap()) },
            acknowledged = { _, _ -> }, write = { _, _, _, _, _, _, _ -> throw CancellationException() })
        cancelled.reload()
        try {
            submission.submit({ fail("cancelled") }) { cancelled.answer(owner, item, "walk", "today") }
            fail("cancellation swallowed")
        } catch (_: CancellationException) { assertFalse(submission.busy) }
    }

    @Test fun quickAndNotificationSavePreserveAnOccupiedFiveMinuteWorkout() = runBlocking {
        val start = 8 * 3600L
        val run = item.copy(track = "activity", start = start, end = start + 1800, kinds = listOf("run"))
        val rows = CoreActivity.Result(listOf(run), listOf(run), emptyMap())
        val context = RuntimeEnvironment.getApplication() as Application
        val manager = context.getSystemService(NotificationManager::class.java)
        val intent = Intent(ActivitySuggestionNotifier.ACTION_SAVE).forSuggestion(owner, run.id)
        val notificationId = 7400 + (run.id.hashCode() and 0x7FFF)
        manager.notify(intent.dataString, notificationId, Notification.Builder(context, "sample").setContentTitle("Run").build())
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE workout(deviceId TEXT,startTs INTEGER,endTs INTEGER,sport TEXT,source TEXT)")
            db.execSQL("CREATE TABLE activitySuggestionAnswer(track TEXT,candidateStartTs INTEGER,workoutDeviceId TEXT,workoutStartTs INTEGER,workoutSport TEXT)")
            db.execSQL("INSERT INTO workout VALUES ('device',28800,29100,'Running','manual')")
            var writes = 0
            val c = ActivitySuggestions(read = { _, _ -> rows },
                acknowledged = { scope, id -> ActivitySuggestionNotifier.answered(context, scope, id) },
                conflicts = { device, candidate, from, sport ->
                    occupiedWorkoutKey(device, candidate, from, sport, owner.generation) { db.occupancy(it) }
                }, write = { _, _, _, _, _, _, _ -> writes++; true })
            c.reload()
            assertEquals(ActivitySuggestions.Outcome.Conflict, c.answer(owner, run, "sport", "today", "Running"))
            assertEquals(ActivitySuggestions.Outcome.Conflict, ActivitySuggestionNotifier.handle(intent, c))
            assertEquals(notificationId, manager.activeNotifications.single().id)
            assertEquals(listOf(run), c.result.value!!.rows.toAsk)
            assertEquals(0, writes)
            db.execSQL("DELETE FROM workout")
            assertTrue(c.answer(owner, run, "sport", "today", "Running").accepted)
            assertEquals(1, writes)
        }
    }

    @Test fun displayedScopeAndPreflightStayBoundToTheWriteAcrossDeviceSwitches() = runBlocking(Dispatchers.IO) {
        val lock = ReentrantLock()
        val initial = CoreRuntime.readerScopeSnapshot()
        var active = initial
        val next = initial.copy(scope = initial.scope.copy(activeDeviceId = "another"), generation = initial.generation + 1)
        val checked = CountDownLatch(1)
        val switchAttempt = CountDownLatch(1)
        val answered = CountDownLatch(1)
        val writes = mutableListOf<CoreReaderSnapshot>()
        val rows = CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        val c = ActivitySuggestions(read = { _, _ -> rows }, reader = object : ActivityReaderScope {
                override fun <T> locked(action: (CoreReaderSnapshot) -> T): T = lock.withLock { action(active) }
            }, acknowledged = { _, _ -> },
            conflicts = { device, _, _, _ ->
                assertEquals(owner.owner, device)
                checked.countDown()
                assertTrue(switchAttempt.await(5, TimeUnit.SECONDS))
                false
            }, write = { _, _, _, name, start, _, _ ->
                assertEquals("Walking", name)
                assertEquals(item.start, start)
                writes.add(active)
                true
            })
        c.reload()
        val displayed = c.result.value!!.scope
        val switch = async(Dispatchers.IO) {
            assertTrue(checked.await(5, TimeUnit.SECONDS))
            val acquired = lock.tryLock()
            if (acquired) lock.unlock()
            switchAttempt.countDown()
            assertFalse("Switch acquired scope between preflight and write", acquired)
            // The switch lands after the save returns; one landing inside the post-save refresh reports SavedRefreshFailed.
            assertTrue(answered.await(60, TimeUnit.SECONDS))
            lock.withLock { active = next }
        }
        val saved = c.answer(displayed, item, "walk", "today")
        answered.countDown()
        assertEquals(ActivitySuggestions.Outcome.Saved, saved)
        switch.await()
        assertEquals(listOf(initial), writes)
        assertEquals(ActivitySuggestions.Outcome.StaleScope, c.answer(displayed, item, "walk", "sheet"))
        lock.withLock { active = initial.copy(generation = initial.generation + 2) }
        c.reload()
        val oldNotification = Intent(ActivitySuggestionNotifier.ACTION_SAVE).forSuggestion(displayed, item.id)
        assertEquals(ActivitySuggestions.Outcome.StaleScope, ActivitySuggestionNotifier.handle(oldNotification, c))
        assertEquals(ActivitySuggestions.Outcome.StaleScope, c.answer(displayed, item, "walk", "sheet"))
        assertEquals(listOf(initial), writes)
    }

    @Test fun productionScopeHoldsFromWorkoutLookupThroughWriteAndRejectsFormerOwner() = runBlocking {
        val switchEntered = CountDownLatch(1)
        val switcher = kotlin.concurrent.thread(start = false, name = "activity-device-switch") {
            switchEntered.countDown()
            StrapNativeSession.followActive("second")
        }
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        var prepared = false
        val startupSnapshot = kotlin.concurrent.thread(start = false, name = "startup-scope-reader") {
            CoreRuntime.readerScopeSnapshot()
        }
        var writes = 0
        val rows = CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        val callerThread = Thread.currentThread()
        try {
            CoreRuntime.resetScopeForTest()
            val c = ActivitySuggestions(
                prepare = {
                    if (!prepared) synchronized(CoreRuntime) {
                        // A reader can enter the scope monitor even while preparation holds the startup monitor.
                        startupSnapshot.start()
                        startupSnapshot.join(5_000)
                        assertFalse("Preparation held the scope lock", startupSnapshot.isAlive)
                        CoreRuntime.resetScopeForTest(started = true, activeId = "first", invoker = {
                            events.add("switch")
                            """{"ok":true}"""
                        })
                        prepared = true
                        events.add("prepared")
                    }
                },
                read = { _, _ -> rows },
                acknowledged = { _, _ -> },
                conflicts = { device, candidate, start, sport ->
                    occupiedWorkoutKey(device, candidate, start, sport) {
                        assertNotSame(callerThread, Thread.currentThread())
                        assertEquals("first", device)
                        events.add("preflight")
                        switcher.start()
                        assertTrue(switchEntered.await(5, TimeUnit.SECONDS))
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                        while (switcher.isAlive && switcher.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                            Thread.yield()
                        }
                        assertEquals(Thread.State.BLOCKED, switcher.state)
                        Result.Ok(WorkoutOccupiedReply(false))
                    }
                },
                write = { _, _, _, _, _, _, _ ->
                    assertEquals("first", CoreRuntime.readerScope.activeDeviceId)
                    assertEquals(Thread.State.BLOCKED, switcher.state)
                    writes++
                    events.add("write")
                    true
                },
                remove = { fail("stale Undo reached native removal"); false },
            )
            c.reload()
            val displayed = c.result.value!!.scope
            assertEquals(ActivitySuggestions.Outcome.Saved, c.answer(displayed, item, "walk", "today"))
            switcher.join(5_000)
            assertFalse(switcher.isAlive)
            assertEquals(listOf("prepared", "preflight", "write", "switch"), events.toList())
            assertEquals("second", CoreRuntime.readerScope.activeDeviceId)
            assertEquals(ActivitySuggestions.Outcome.StaleScope, c.answer(displayed, item, "walk", "sheet"))
            assertEquals(ActivitySuggestions.Outcome.StaleScope, c.answer(displayed, item, "everyday", "inbox"))
            assertEquals(ActivitySuggestions.Outcome.StaleScope, c.undo(displayed, item.copy(state = "walk")))
            assertEquals(1, writes)
        } finally {
            startupSnapshot.join(5_000)
            switcher.join(5_000)
            CoreRuntime.resetScopeForTest()
        }
    }

    @Test fun mainDisplaysUnavailableAndProcessesWorkWhileActivityAnswerHoldsScope() = runBlocking {
        val main = android.os.Looper.getMainLooper()
        assertSame(main.thread, Thread.currentThread())
        val mainQueue = org.robolectric.Shadows.shadowOf(main)
        val host = org.robolectric.Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val csCls = Class.forName("com.noop.core.CoreShadow"); val csInst = csCls.getField("INSTANCE").get(null); val scopeLock = csCls.getDeclaredField("scopeLock").apply { isAccessible = true }.get(csInst)
        val entered = CountDownLatch(1)
        val frame = CountDownLatch(1)
        val rows = CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        val controller = ActivitySuggestions(read = { _, _ -> rows }, acknowledged = { _, _ -> },
            write = { _, _, _, _, _, _, _ ->
                assertNotSame(main.thread, Thread.currentThread())
                assertTrue(Thread.holdsLock(scopeLock))
                entered.countDown()
                frame.await(5, TimeUnit.SECONDS)
            })
        val recomposer = Recomposer(Dispatchers.Main)
        try {
            controller.reload()
            val answer = async(Dispatchers.IO) { controller.answer(owner, item, "everyday", "today") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val sample = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { activityReaderScopes.first() }
            val displayed = mutableListOf<ActivitySuggestions.Snapshot?>()
            // Compose binds its main dispatcher and frame clock once per JVM, to the Choreographer of the first test
            // that composed. Robolectric replaces the Choreographer per test, so after an earlier Compose test neither
            // frames nor global snapshot writes reach this composition. Drive both from this test's own Choreographer.
            val clock = Dispatchers.Main + AndroidUiFrameClock(android.view.Choreographer.getInstance())
            host.get().window.decorView.compositionContext = recomposer
            kotlinx.coroutines.CoroutineScope(clock).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
            host.get().setContent {
                val snapshot = controller.collectCurrentSnapshot()
                SideEffect {
                    if (displayed.isEmpty()) android.os.Handler(main).post { frame.countDown() }
                    displayed.add(snapshot)
                }
            }
            mainQueue.idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals("Main must run the posted callback before the write releases scopeLock",
                ActivitySuggestions.Outcome.Saved, answer.await())
            assertNull("Cached rows must wait for an IO scope sample", displayed.first())
            assertEquals(owner, sample.await())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (displayed.last()?.scope != owner && System.nanoTime() < deadline) {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()   // what the stale pump would do
                mainQueue.idleFor(64, TimeUnit.MILLISECONDS)
            }
            assertEquals(ActivitySuggestions.Snapshot(owner, rows), displayed.last())
        } finally {
            frame.countDown()
            host.pause().stop().destroy()
            recomposer.cancel()
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    @Test fun nativeListFailureKeepsOtherOpenRowsAfterAcknowledgement() = runBlocking {
        val other = item.copy(id = "other")
        val rows = listOf(item, other)
        var failRead = false
        val c = ActivitySuggestions(read = { _, _ ->
            if (failRead) CoreActivity.parse("""{"error":"noStore"}""") else CoreActivity.Result(rows, rows, emptyMap())
        }, acknowledged = { _, _ -> }, write = { _, _, _, _, _, _, _ -> failRead = true; true })
        c.reload()
        assertEquals(ActivitySuggestions.Outcome.SavedRefreshFailed, c.answer(owner, item, "everyday", "today"))
        assertEquals(listOf(other), c.result.value!!.rows.toAsk)
        assertEquals(ActivitySuggestions.Reload.Unavailable, c.reload())
        assertEquals(listOf(other), c.result.value!!.rows.inbox)
        val row = """{"id":"a","track":"walk","start":1,"end":2,"load":12.5,"kinds":[],"state":"open","asks":true}"""
        val valid = """{"toAsk":[$row],"inbox":[],"labels":{}}"""
        assertEquals(12.5, CoreActivity.parse(valid)!!.toAsk.single().load, 0.0)
        for (bad in listOf(valid + "x", valid.replace("12.5", "\"12.5\""), valid.replace("true", "1"),
            valid.replace("\"inbox\":[]", "\"inbox\":{}"), valid.replace("\"inbox\":[],", ""),
            valid.replace("\"labels\"", "\"error\":null,\"labels\""), valid.replace("\"toAsk\":", "\"toAsk\":[],\"toAsk\":"))) {
            assertNull(bad, CoreActivity.parse(bad))
        }
    }

    @Test fun refreshedAdjustmentKeepsEditedFields() = runBlocking {
        val host = org.robolectric.Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val recomposer = Recomposer(Dispatchers.Main)
        try {
            val row = mutableStateOf(WorkoutRow("device", 10_000, 10_500, "Running", "manual"))
            lateinit var entry: MutableState<ActivityEntry>
            lateinit var submission: ActivitySubmission
            var compositions = 0
            val clock = Dispatchers.Main + AndroidUiFrameClock(android.view.Choreographer.getInstance())
            host.get().window.decorView.compositionContext = recomposer
            kotlinx.coroutines.CoroutineScope(clock).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            host.get().setContent {
                val day = LocalDate.of(2025, 1, 1)
                val state = rememberActivityEdit(item.id, row.value, day, day)
                val sub = rememberActivitySubmission(item.id, day)
                SideEffect {
                    compositions++
                    entry = state
                    submission = sub
                }
            }
            fun compose() {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(64, TimeUnit.MILLISECONDS)
            }
            compose()
            assertEquals(1, compositions)
            val typed = entry.value.choose("Cycling", null).copy(at = ActivityWhen.StartsAt(9_900), minutes = 10.5)
            entry.value = typed
            submission.submit({ fail() }) { ActivitySuggestions.Outcome.Conflict }
            row.value = row.value.copy(endTs = 10_800, avgHr = 102)
            compose()
            assertTrue(compositions >= 2)
            assertEquals(typed, entry.value)
            assertEquals(9_900L to 10_530L, entry.value.hours(0))
            assertEquals(ActivitySuggestions.Outcome.Conflict.message, submission.error)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var writes = 0
            val saving = async {
                submission.submit({}) {
                    writes++
                    entered.complete(Unit)
                    release.await()
                    ActivitySuggestions.Outcome.Saved
                }
            }
            entered.await()
            val beforeBusyRefresh = compositions
            row.value = row.value.copy(endTs = 11_000)
            compose()
            assertTrue(compositions > beforeBusyRefresh)
            assertTrue(submission.busy)
            submission.submit({ fail("concurrent submit") }) {
                writes++
                ActivitySuggestions.Outcome.Saved
            }
            assertEquals(1, writes)
            release.complete(Unit)
            saving.await()
            assertFalse(submission.busy)
            assertNull(submission.error)
        } finally {
            host.pause().stop().destroy()
            recomposer.cancel()
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    @Test fun secondUndoWhilePendingLeavesRestoredRowWithoutError() = runBlocking {
        var stored = item.copy(state = "walk")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var removes = 0
        val c = ActivitySuggestions(read = { _, _ ->
            CoreActivity.Result(listOf(stored).filter { it.state == "open" }, listOf(stored), emptyMap())
        }, acknowledged = { _, _ -> }, remove = {
            removes++
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            stored = item
            true
        })
        c.reload()
        val answered = c.result.value!!.rows.inbox.single()
        val submission = ActivitySubmission()
        val undo = suspend { submission.submit({}) { c.undo(owner, answered) } }
        val first = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { undo() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        undo()
        release.countDown()
        first.await()
        assertEquals(1, removes)
        assertFalse(submission.busy)
        assertNull(submission.error)
        assertEquals(listOf(item), c.result.value!!.rows.toAsk)
    }

    @Test fun atomicWriterConflictAndRejectedUndoReachTheController() = runBlocking {
        var live = item
        var undoCalls = 0
        val controller = ActivitySuggestions(acknowledged = { _, _ -> }, read = { _, _ -> CoreActivity.Result(listOf(live), listOf(live), emptyMap()) },
            conflicts = { _, _, _, _ -> false },
            write = { _, _, _, _, _, _, _ -> CoreActivity.confirmationResult("""{"error":"workoutKeyConflict"}""") },
            remove = { undoCalls++; false })
        controller.reload()
        assertEquals(ActivitySuggestions.Outcome.Conflict, controller.answer(owner, live, "walk", "today"))
        assertTrue(CoreActivity.confirmationResult("""{"ok":true}"""))
        live = item.copy(state = "walk")
        controller.reload()
        assertEquals(ActivitySuggestions.Outcome.Rejected, controller.undo(owner, live))
        assertEquals(1, undoCalls)
    }

    @Test fun malformedVacancyNeverPermitsQuickNotificationOrAdjustedWrite() = runBlocking {
        val rows = CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        val context = RuntimeEnvironment.getApplication() as Application
        val manager = context.getSystemService(NotificationManager::class.java)
        val intent = Intent(ActivitySuggestionNotifier.ACTION_SAVE).forSuggestion(owner, item.id)
        val notificationId = 7400 + (item.id.hashCode() and 0x7FFF)
        var writes = 0
        assertEquals(Result.Ok(WorkoutOccupiedReply(false)), WorkoutOccupiedReply.decode("""{"value":false}"""))
        for (reply in listOf("""{"value":0}""", """{"value":"false"}""", """{"value":null}""", """{"rows":[]}""", """{"columns":false,"rows":[]}""",
            """{"columns":[1],"rows":[]}""", """{"columns":["wrong"],"rows":[]}""",
            """{"columns":["occupied"],"rows":[[]]}""", """{"columns":["occupied"],"rows":[false]}""",
            """{"columns":["occupied"],"rows":[[0,1]]}""", """{"columns":[],"rows":[]}""",
            """{"columns":["occupied"],"rows":[["0"]]}""", """{"columns":["occupied"],"rows":[[false]]}""",
            """{"columns":["occupied"],"rows":[[0]],"error":null}""", """{"columns":["occupied"],"rows":[[0]]}x""",
            """{"columns":[],"columns":["occupied"],"rows":[[0]]}""")) {
            manager.notify(intent.dataString, notificationId, Notification.Builder(context, "sample").setContentTitle("Activity").build())
            val c = ActivitySuggestions(read = { _, _ -> rows },
                acknowledged = { scope, id -> ActivitySuggestionNotifier.answered(context, scope, id) },
                conflicts = { device, candidate, start, sport -> occupiedWorkoutKey(device, candidate, start, sport, owner.generation) { WorkoutOccupiedReply.decode(reply) } },
                write = { _, _, _, _, _, _, _ -> writes++; true })
            c.reload()
            assertEquals(reply, ActivitySuggestions.Outcome.Rejected, c.answer(owner, item, "walk", "today"))
            assertEquals(reply, ActivitySuggestions.Outcome.Rejected, ActivitySuggestionNotifier.handle(intent, c))
            assertEquals(notificationId, manager.activeNotifications.single().id)
            assertEquals(reply, ActivitySuggestions.Outcome.Rejected, c.answer(owner, item, "sport", "today", "Running", 101, 209))
        }
        assertEquals(0, writes)
    }

    @Test fun reloadSupersededAtPublicationDoesNotPublishOrDeliver() = runBlocking {
        val rows = CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        val delivered = mutableListOf<String>()
        var reads = 0
        val c = ActivitySuggestions(read = { _, _ -> rows }, acknowledged = { _, _ -> },
            reader = object : ActivityReaderScope {
                override fun <T> locked(action: (CoreReaderSnapshot) -> T): T {
                    if (++reads == 2) StrapNativeSession.followActive("second")
                    return CoreRuntime.withReaderScope(action)
                }
            }, onLoaded = { _, _ -> delivered.add(CoreRuntime.readerScope.activeDeviceId) })
        val outcome = c.reload()
        assertEquals("second", CoreRuntime.readerScope.activeDeviceId)
        assertTrue("Published ${c.result.value?.scope} and delivered on $delivered", c.result.value == null && delivered.isEmpty())
        assertEquals(ActivitySuggestions.Reload.Superseded, outcome)
    }

    @Test fun switchContendingWithStatePublicationBlocksThenSuppressesDelivery() = runBlocking {
        val trying = CountDownLatch(1)
        val switcher = kotlin.concurrent.thread(start = false) {
            trying.countDown()
            StrapNativeSession.followActive("second")
        }
        var posted = false
        var blockedDuringPublish = false
        val c = ActivitySuggestions(read = { _, _ -> CoreActivity.Result(listOf(item), listOf(item), emptyMap()) },
            acknowledged = { _, _ -> }, onLoaded = { expected, _ ->
                // Delivery is outside the scope monitor, so the waiting switch can finish here.
                switcher.join(5_000)
                assertFalse(switcher.isAlive)
                ActivitySuggestionNotifier.postIfCurrent(expected, { posted = true }, { posted = false })
            })
        val publication = launch(Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            c.result.filterNotNull().take(1).collect {
                switcher.start()
                assertTrue(trying.await(5, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (switcher.isAlive && switcher.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
                blockedDuringPublish = switcher.state == Thread.State.BLOCKED
            }
        }
        try {
            assertEquals(ActivitySuggestions.Reload.Superseded, c.reload())
            publication.join()
            assertTrue(blockedDuringPublish)
            assertFalse(posted)
            assertNull(c.result.value)
        } finally {
            publication.cancel()
            switcher.join(5_000)
        }
    }

    @Test fun laterAfterReturningToSameOwnerLeavesRetiredPromptIntact() = runBlocking {
        var snoozed: Set<String> = emptySet()
        val c = ActivitySuggestions(read = { _, hidden ->
            snoozed = hidden.toSet()
            CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        }, acknowledged = { _, _ -> })
        c.reload()
        val displayed = c.result.value!!
        StrapNativeSession.followActive("second")
        StrapNativeSession.followActive(owner.owner)
        c.later(displayed.scope, item)
        assertEquals(displayed, c.result.value)
        c.reload()
        assertTrue(snoozed.isEmpty())
    }

    @Test fun notificationSwitchDuringPostCancelsItsTagAndFollowingSwitchRetiresEarlierPost() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication() as Application
        val manager = app.getSystemService(NotificationManager::class.java)
        val tag = Intent().forSuggestion(owner, item.id).dataString!!
        val notification = Notification.Builder(app, "sample").setContentTitle("Activity").build()
        val id = 8
        val post = { manager.notify(tag, id, notification) }
        val cancel = { manager.cancel(tag, id) }
        assertFalse(ActivitySuggestionNotifier.postIfCurrent(owner, {
            post()
            StrapNativeSession.followActive("second")
        }, cancel))
        assertTrue(manager.activeNotifications.isEmpty())
        assertFalse(ActivitySuggestionNotifier.postIfCurrent(owner, { fail("posted after switch") }, cancel))

        val current = CoreRuntime.readerScopeSnapshot().activityScope()
        val currentTag = Intent().forSuggestion(current, item.id).dataString!!
        val observer = ActivitySuggestionNotifier.observeScope(app)
        try {
            assertTrue(ActivitySuggestionNotifier.postIfCurrent(current, { manager.notify(currentTag, id, notification) },
                { manager.cancel(currentTag, id) }))
            assertEquals(currentTag, manager.activeNotifications.single().tag)
            StrapNativeSession.followActive("third")
            kotlinx.coroutines.withTimeout(5_000) {
                while (manager.activeNotifications.isNotEmpty()) kotlinx.coroutines.delay(10)
            }
        } finally { observer.cancel(); observer.join() }
    }

    @Test fun returningToOwnerDoesNotRedeliverOrChargeQuota() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication() as Application
        com.noop.prefs.NoopPrefs.setAutoDetectWorkouts(app, true)
        val manager = app.getSystemService(NotificationManager::class.java)
        val rows = CoreActivity.Result(listOf(item), listOf(item), emptyMap())
        val oldZone = java.util.TimeZone.getDefault()
        val utcHour = java.time.Instant.now().atZone(java.time.ZoneOffset.UTC).hour
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(java.time.ZoneOffset.ofHours(12 - utcHour)))
        val observer = ActivitySuggestionNotifier.observeScope(app)
        try {
            ActivitySuggestionNotifier.update(app, owner, rows)
            assertEquals(Intent().forSuggestion(owner, item.id).dataString, manager.activeNotifications.single().tag)
            StrapNativeSession.followActive("second")
            kotlinx.coroutines.withTimeout(5000) {
                while (manager.activeNotifications.isNotEmpty()) kotlinx.coroutines.delay(10)
            }
            StrapNativeSession.followActive(owner.owner)
            val returned = CoreRuntime.readerScopeSnapshot().activityScope()
            assertNotEquals(owner, returned)
            ActivitySuggestionNotifier.update(app, returned, rows)
            val prefs = com.noop.prefs.NoopPrefs.of(app)
            val state = JSONObject(prefs.getString("noop.activityDetection.notifyState", "{}")!!)
            assertEquals("Quota and number of live notifications", 1 to 0,
                state.getInt("sent") to manager.activeNotifications.size)

            StrapNativeSession.followActive("second")
            val second = CoreRuntime.readerScopeSnapshot().activityScope()
            ActivitySuggestionNotifier.update(app, second, rows)
            assertEquals(Intent().forSuggestion(second, item.id).dataString, manager.activeNotifications.single().tag)
            assertEquals(2, JSONObject(prefs.getString("noop.activityDetection.notifyState", "{}")!!).getInt("sent"))
        } finally {
            observer.cancel()
            observer.join()
            java.util.TimeZone.setDefault(oldZone)
        }
    }

    @Test fun acknowledgementMigratesScopedHistoryAndPreservesOtherOwnersAndQuota() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication() as Application
        val prefs = com.noop.prefs.NoopPrefs.of(app)
        val other = ActivitySuggestions.Scope("second/device", 5)
        val id = "walk/100"
        fun tag(scope: ActivitySuggestions.Scope) = Intent().forSuggestion(scope, id).dataString!!
        val history = JSONObject().put(tag(owner), 10).put(tag(other), 20).put(tag(other.copy(generation = 6)), 30)
        val key = "noop.activityDetection.notifyState"
        prefs.edit().putString(key, JSONObject().put("sent", 3).put("notified", history).toString()).apply()
        ActivitySuggestionNotifier.answered(app, owner.copy(generation = 99), id)
        val migrated = JSONObject(prefs.getString(key, "{}")!!)
        val remaining = migrated.getJSONObject("notified")
        assertEquals(3, migrated.getInt("sent"))
        val entry = remaining.keys().asSequence().single()
        assertEquals(listOf(other.owner, id), android.net.Uri.parse(entry).pathSegments)
        assertEquals(30L, remaining.getLong(entry))
    }

    @Test fun switchAndAcknowledgementRetireUntaggedActivityNotifications() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication() as Application
        val manager = app.getSystemService(NotificationManager::class.java)
        val activity = Notification.Builder(app, "noop_activity_detection").setContentTitle("Activity").build()
        val other = Notification.Builder(app, "other").setContentTitle("Unrelated").build()
        val id = 7400 + (item.id.hashCode() and 0x7fff)
        fun seed(scope: ActivitySuggestions.Scope) {
            manager.notify(id, activity)
            manager.notify(Intent().forSuggestion(scope, item.id).dataString, id, activity)
        }
        manager.notify(id + 1, other)
        seed(owner)
        StrapNativeSession.followActive("second")
        val observer = ActivitySuggestionNotifier.observeScope(app)
        try {
            kotlinx.coroutines.withTimeout(5000) {
                while (manager.activeNotifications.any { it.tag != null }) kotlinx.coroutines.delay(10)
            }
        } finally { observer.cancel(); observer.join() }
        val afterSwitch = manager.activeNotifications.map { it.id }
        val live = CoreRuntime.readerScopeSnapshot().activityScope()
        seed(live)
        ActivitySuggestionNotifier.answered(app, live, item.id)
        val afterAnswer = manager.activeNotifications.map { it.id }
        assertEquals("Only the unrelated channel survives switch and acknowledgement",
            listOf(id + 1) to listOf(id + 1), afterSwitch to afterAnswer)
    }

    @org.robolectric.annotation.Implements(value = AppViewModel::class, isInAndroidSdk = false)
    class TestActivityViewModel {
        @org.robolectric.annotation.Implementation
        fun __constructor__(application: Application) {}
        @org.robolectric.annotation.Implementation
        fun getActiveStrapId() = "device"
        // The sheet's overlap and running-session checks read the view model's flows; the constructor is skipped, so supply idle ones.
        @org.robolectric.annotation.Implementation
        fun getWorkouts(): kotlinx.coroutines.flow.StateFlow<List<com.noop.data.WorkoutRow>> =
            kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        @org.robolectric.annotation.Implementation
        fun getActiveWorkout(): kotlinx.coroutines.flow.StateFlow<AppViewModel.ActiveWorkout?> =
            kotlinx.coroutines.flow.MutableStateFlow(null)
        @org.robolectric.annotation.Implementation
        fun getUnreadableWorkout(): kotlinx.coroutines.flow.StateFlow<Boolean> =
            kotlinx.coroutines.flow.MutableStateFlow(false)
    }

    // The offline unit variant lacks Compose's popup and bottom-sheet accessibility strings.
    @org.robolectric.annotation.Implements(android.content.res.Resources::class)
    class SheetResources : org.robolectric.shadows.ShadowResources() {
        @org.robolectric.annotation.RealObject lateinit var resources: android.content.res.Resources
        @org.robolectric.annotation.Implementation
        fun getString(id: Int): String = if (id ushr 24 == 0x7f) "Sheet" else resources.getText(id).toString()
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Config(shadows = [TestActivityViewModel::class, SheetResources::class, SleepActionsTest.OfflineFonts::class],
        instrumentedPackages = ["androidx.core.content.res"])
    @Test fun adjustedInboxOnlySuggestionKeepsItsSheetAndSubmitsEditedValues() {
        val host = org.robolectric.Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val recomposer = Recomposer(Dispatchers.Main)
        val shared = ActivitySuggestions::class.java.getDeclaredField("shared").apply { isAccessible = true }
        val previous = shared.get(null)
        try {
            val candidate = item.copy(start = 10_000, end = 11_800)
            var prompt = true
            var saved = false
            var savedRow: Triple<String?, Long?, Long?>? = null
            val release = CompletableDeferred<Unit>()
            val c = ActivitySuggestions(read = { scope, _ ->
                if (scope != owner) release.await()
                val open = if (saved) emptyList() else listOf(candidate)
                CoreActivity.Result(if (prompt) open else emptyList(), open, emptyMap())
            }, acknowledged = { _, _ -> }, conflicts = { _, _, _, _ -> false }, write = { _, _, _, sport, start, end, _ ->
                savedRow = Triple(sport, start, end)
                saved = true
                true
            })
            shared.set(null, c)
            runBlocking { c.reload() }
            val vm = androidx.lifecycle.ViewModelProvider(viewModels.newStore(), object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = AppViewModel(RuntimeEnvironment.getApplication()) as T
            })[AppViewModel::class.java]
            val clock = Dispatchers.Main + AndroidUiFrameClock(android.view.Choreographer.getInstance())
            host.get().window.decorView.compositionContext = recomposer
            kotlinx.coroutines.CoroutineScope(clock).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            host.get().setContent { ActivityConfirmation(vm, LocalDate.of(1970, 1, 1), "today") }
            fun nodes(): List<SemanticsNode> {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(160, TimeUnit.MILLISECONDS)
                fun visit(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::visit)
                return android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap { view ->
                    view.allViews.filterIsInstance<RootForTest>().flatMap { root ->
                        root.measureAndLayoutForTest()
                        visit(root.semanticsOwner.rootSemanticsNode).asSequence()
                    }.toList()
                }
            }
            fun buttons(label: String) = nodes().filter { n ->
                (n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                    n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == label } == true) &&
                    n.config.getOrNull(SemanticsActions.OnClick) != null
            }
            fun click(label: String) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                var button = buttons(label).firstOrNull()
                while (button == null && System.nanoTime() < deadline) button = buttons(label).firstOrNull()
                checkNotNull(button) { "Missing button: $label" }
                assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
            }
            click("Change the type or the times")
            // The sheet's sports sit behind its Activity row.
            click("Activity")
            click("Cycling")
            assertTrue(buttons("Save session").isNotEmpty())
            assertTrue(CoreRuntime.applyDevicesUpdate(null, listOf(owner.owner, "second")))
            val live = runBlocking { activityReaderScopes.first() }
            assertEquals(owner.owner, live.owner)
            assertNotEquals(owner.generation, live.generation)
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (buttons("Save session").isNotEmpty() && System.nanoTime() < deadline) Thread.yield()
                assertTrue("Retired Adjust draft stayed mounted", buttons("Save session").isEmpty())
            } finally { release.complete(Unit) }
            click("Change the type or the times")
            assertEquals("Fresh generation must publish without a manual reload", live, c.result.value?.scope)
            assertTrue(buttons("Save session").isNotEmpty())
            // The Activity row carries the suggestion's own sport again, not the retired edit.
            assertTrue("Fresh sheet restored the retired sport edit", nodes().any { node ->
                val texts = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
                "Activity" in texts && "Walking" in texts
            })
            click("Activity")
            click("Cycling")
            click("+5 min")
            prompt = false
            runBlocking { c.reload() }
            assertTrue("Open Inbox suggestion lost its adjustment sheet", buttons("Save session").isNotEmpty())
            click("Save session")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (buttons("Save session").isNotEmpty() && System.nanoTime() < deadline) Thread.yield()
            // The sheet's ruler steps length in five-minute steps; the start stays anchored to the suggestion's start.
            assertEquals(Triple("Cycling", candidate.start, candidate.end + 300), savedRow)
            assertTrue(buttons("Save session").isEmpty())
        } finally {
            host.pause().stop().destroy()
            recomposer.cancel()
            shared.set(null, previous)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    @Test fun adjustmentKeepsSecondsAndCrossesMidnight() {
        val row = WorkoutRow("sample", 10 * 3600 + 3 * 60 + 13, 10 * 3600 + 26 * 60 + 42, "Running", "manual")
        val entry = ActivityEntry.of(row)
        assertEquals(row.startTs to row.endTs, entry.hours(0))
        assertEquals(entry.hours(0), entry.choose("Walking", null).hours(0))
        // Five minutes to midnight. The end moves with the length, and the start with the end.
        val late = ActivityEntry(ActivityWhen.StartsAt(23 * 3600 + 55 * 60), sport = "Running", minutes = 15.0)
        assertEquals(86_400L + 10 * 60, late.hours(0)!!.second)
        assertEquals(86_400L - 15 * 60, late.copy(at = ActivityWhen.EndsAt(86_400)).hours(0)!!.first)
    }
}
