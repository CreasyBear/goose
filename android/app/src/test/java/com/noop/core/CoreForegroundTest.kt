package com.noop.core

import android.app.Activity
import android.app.Application
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import com.noop.prefs.ProfileStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CoreForegroundTest {
    private data class RecordedCall(
        val op: String,
        val args: String,
        val threadName: String,
        val isDaemon: Boolean,
        val isMainLooper: Boolean,
    )

    @Before
    fun setUp() {
        CoreForeground.resetForTest()
    }

    @After
    fun tearDown() {
        CoreForeground.resetForTest()
    }

    @Test
    fun lifecycleTransitionsDispatchOffMainOnDaemonExecutorInOrder() {
        val calls = CopyOnWriteArrayList<RecordedCall>()
        val latch = CountDownLatch(3)
        CoreForeground.resetForTest(
            isCoreAvailable = { true },
            backgroundCaller = { op, args ->
                calls += RecordedCall(
                    op = op,
                    args = args,
                    threadName = Thread.currentThread().name,
                    isDaemon = Thread.currentThread().isDaemon,
                    isMainLooper = Looper.myLooper() == Looper.getMainLooper(),
                )
                latch.countDown()
                """{"ok":true}"""
            },
        )

        val app = RuntimeEnvironment.getApplication()
        CoreForeground.install(app)
        val firstController = Robolectric.buildActivity(Activity::class.java).create()
        val secondController = Robolectric.buildActivity(Activity::class.java).create()
        try {
            val first = firstController.get()
            val second = secondController.get()

            // 0 -> 1: enters foreground
            CoreForeground.onActivityStarted(first)
            // 1 -> 2 -> 1: stays foreground (no extra calls)
            CoreForeground.onActivityStarted(second)
            CoreForeground.onActivityStopped(first)
            // 1 -> 0: enters background
            CoreForeground.onActivityStopped(second)
            // Extra stop at 0: no underflow, no duplicate background call
            CoreForeground.onActivityStopped(second)
            // 0 -> 1: returns to foreground
            CoreForeground.onActivityStarted(first)

            assertTrue("expected 3 background transitions off Main", latch.await(5, TimeUnit.SECONDS))
            assertEquals(3, calls.size)
            assertEquals(
                listOf(
                    "analysis.background" to """{"background":false}""",
                    "analysis.background" to """{"background":true}""",
                    "analysis.background" to """{"background":false}""",
                ),
                calls.map { it.op to it.args },
            )
            for (call in calls) {
                assertEquals("core-foreground", call.threadName)
                assertTrue("executor thread must be daemon", call.isDaemon)
                assertFalse("CoreRuntime.call must never run on Main thread", call.isMainLooper)
            }
        } finally {
            firstController.destroy()
            secondController.destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun skipsDispatchWhenCoreIsUnavailable() {
        val calls = CopyOnWriteArrayList<String>()
        CoreForeground.resetForTest(
            isCoreAvailable = { false },
            backgroundCaller = { op, _ ->
                calls += op
                """{"ok":true}"""
            },
        )
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        try {
            val activity = controller.get()
            CoreForeground.onActivityStarted(activity)
            CoreForeground.onActivityStopped(activity)
            val barrier = CountDownLatch(1)
            CoreForeground.executor.execute { barrier.countDown() }
            assertTrue(barrier.await(5, TimeUnit.SECONDS))
            assertTrue("no analysis.background call when core unavailable", calls.isEmpty())
        } finally {
            controller.destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun shutDownExecutorDoesNotThrowOnMainAndResetShutsDownPreviousExecutor() {
        val shutDown = Executors.newSingleThreadExecutor()
        shutDown.shutdownNow()
        val calls = CopyOnWriteArrayList<String>()
        CoreForeground.resetForTest(
            executor = shutDown,
            isCoreAvailable = { true },
            backgroundCaller = { op, _ ->
                calls += op
                """{"ok":true}"""
            },
        )
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        try {
            val activity = controller.get()
            // Must swallow RejectedExecutionException cleanly on Main without crashing.
            CoreForeground.onActivityStarted(activity)
            CoreForeground.onActivityStopped(activity)
            assertTrue("shut-down executor rejected submission cleanly", calls.isEmpty())
        } finally {
            controller.destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }

        val replaceable = Executors.newSingleThreadExecutor()
        CoreForeground.resetForTest(executor = replaceable)
        assertFalse(replaceable.isShutdown)
        CoreForeground.resetForTest()
        assertTrue("resetForTest shuts down replaced ExecutorService", replaceable.isShutdown)
    }

    @Test
    fun coreAnalysisExtrasSerializesAfterOffloadFlag() {
        val ctx = RuntimeEnvironment.getApplication()
        val profile = ProfileStore.from(ctx)
        val defaultJson = JSONObject(
            CoreAnalysis.extras(
                context = ctx,
                profile = profile,
                spo2CandidateDisplay = false,
            ),
        )
        assertFalse(defaultJson.getBoolean("afterOffload"))
        assertFalse(defaultJson.getBoolean("backstop"))

        val postOffloadJson = JSONObject(
            CoreAnalysis.extras(
                context = ctx,
                profile = profile,
                spo2CandidateDisplay = false,
                rawMutation = true,
                afterOffload = true,
            ),
        )
        assertTrue(postOffloadJson.getBoolean("afterOffload"))
        assertFalse(postOffloadJson.getBoolean("backstop"))
        assertEquals("rawMutation", postOffloadJson.getString("analysisCause"))

        val backstopJson = JSONObject(
            CoreAnalysis.extras(
                context = ctx,
                profile = profile,
                spo2CandidateDisplay = false,
                rawMutation = true,
                backstop = true,
            ),
        )
        assertFalse(backstopJson.getBoolean("afterOffload"))
        assertTrue(backstopJson.getBoolean("backstop"))
        assertEquals("rawMutation", backstopJson.getString("analysisCause"))
    }
}
