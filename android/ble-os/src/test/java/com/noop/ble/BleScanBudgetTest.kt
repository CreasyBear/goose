package com.noop.ble

import android.app.Application
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.noop.ble.clock.LinkClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BleScanBudgetTest {
    @Test fun fifoSkipsCancelledOwnersAndHonorsEachRollingBoundary() {
        val handler = Handler(Looper.getMainLooper())
        val budget = BleScanBudget(LinkClock(SystemClock::elapsedRealtime))
        val owners = List(8) { BudgetedScan(budget, handler) }
        val starts = mutableListOf<Int>()
        fun request(i: Int) = owners[i].start({ true }, {}) { starts += i }
        handler.postDelayed({ request(7) }, 30_000)
        for (i in 0..3) {
            request(i)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        }
        request(4)
        request(5)
        request(6)
        owners[5].cancel()
        ShadowLooper.idleMainLooper(29_600, TimeUnit.MILLISECONDS)
        assertEquals(listOf(0, 1, 2, 3, 4), starts)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertEquals(listOf(0, 1, 2, 3, 4, 6), starts)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertEquals(listOf(0, 1, 2, 3, 4, 6, 7), starts)
    }

    @Test fun perOwnerLooperIsolation_preservesEachConsumersCallbackThreadRegardlessOfInitOrder() {
        val app = RuntimeEnvironment.getApplication()
        val mainLooper = Looper.getMainLooper()
        val actorThread = HandlerThread("whoop-ble-scan-test").apply { start() }
        try {
            val actorLooper = actorThread.looper
            assertNotSame(mainLooper, actorLooper)

            // Order A: non-WHOOP consumer initializes first on Main, WHOOP consumer initializes second on actorLooper.
            val nonWhoop = BudgetedScan.forApplication(app, mainLooper)
            val whoop = BudgetedScan.forApplication(app, actorLooper)
            val actorCallbackLoopers = mutableListOf<Looper?>()
            val mainCallbackLoopers = mutableListOf<Looper?>()

            // Fill all 4 rolling slots from the non-WHOOP consumer.
            repeat(4) { nonWhoop.start({ true }, {}) {} }

            // Queue one deferred scan for WHOOP (actorLooper) and one for non-WHOOP (mainLooper).
            whoop.start(
                allowed = { actorCallbackLoopers += Looper.myLooper(); true },
                denied = {},
                register = { actorCallbackLoopers += Looper.myLooper() },
            )
            nonWhoop.start(
                allowed = { mainCallbackLoopers += Looper.myLooper(); true },
                denied = {},
                register = { mainCallbackLoopers += Looper.myLooper() },
            )

            // Advance 30 s and drain actor looper first: WHOOP's callbacks run strictly on actorLooper.
            ShadowLooper.idleMainLooper(30_000, TimeUnit.MILLISECONDS)
            assertEquals("Draining Main alone must not run WHOOP's callbacks", 0, actorCallbackLoopers.size)
            Shadows.shadowOf(actorLooper).idle()
            assertEquals(listOf(actorLooper, actorLooper), actorCallbackLoopers)

            // Hand-off to non-WHOOP's looper runs strictly on mainLooper.
            ShadowLooper.idleMainLooper()
            assertEquals(listOf(mainLooper, mainLooper), mainCallbackLoopers)

            // Verify radioOff delivers denied() strictly on each waiting consumer's own looper.
            repeat(2) { nonWhoop.start({ true }, {}) {} } // total 4 active in window now
            var whoopDeniedLooper: Looper? = null
            var nonWhoopDeniedLooper: Looper? = null
            whoop.start({ true }, denied = { whoopDeniedLooper = Looper.myLooper() }) {}
            nonWhoop.start({ true }, denied = { nonWhoopDeniedLooper = Looper.myLooper() }) {}

            // Trigger radioOff from Main thread: nonWhoop runs on Main, whoop posts to actorLooper.
            BudgetedScan.radioOff(app)
            assertSame(mainLooper, nonWhoopDeniedLooper)
            assertEquals("WHOOP denied() must not run inline on Main", null, whoopDeniedLooper)
            Shadows.shadowOf(actorLooper).idle()
            assertSame(actorLooper, whoopDeniedLooper)
        } finally {
            actorThread.quitSafely()
            actorThread.join(2_000)
        }
    }

    @Test fun submitImmediateAdmitReleasesMonitorBeforeInvokingCallbacksAndNeverDeadlocksOnReentry() {
        val mainLooper = Looper.getMainLooper()
        val mainHandler = Handler(mainLooper)
        val actorThread = HandlerThread("ble-scan-budget-m1-test").apply { start() }
        try {
            val actorLooper = actorThread.looper
            val actorHandler = Handler(actorLooper)
            val budget = BleScanBudget(LinkClock(SystemClock::elapsedRealtime))
            val whoopOwner = BudgetedScan(budget, actorHandler)
            val otherOwner = BudgetedScan(budget, mainHandler)

            var registerHeldMonitor = true
            var crossThreadCompleted = false
            var registerLooper: Looper? = null

            // Submit from Main on behalf of actor-owned BudgetedScan: must NOT hold budget monitor
            // and must marshal onto actorHandler when called off-looper.
            whoopOwner.start(
                allowed = { true },
                denied = {},
                register = {
                    registerLooper = Looper.myLooper()
                    registerHeldMonitor = Thread.holdsLock(budget)
                    // Prove another thread can acquire the BleScanBudget monitor concurrently
                    // (re-entrant start + cancel + radioOff) without deadlocking!
                    val done = java.util.concurrent.CountDownLatch(1)
                    val worker = Thread {
                        otherOwner.start({ true }, {}) {}
                        otherOwner.cancel()
                        done.countDown()
                    }
                    worker.start()
                    crossThreadCompleted = done.await(2, TimeUnit.SECONDS)
                    worker.join(2_000)
                },
            )
            // Because submit was called from Main for an actor-owned BudgetedScan, register() must
            // marshal onto actorLooper rather than executing synchronously on Main.
            assertEquals("Off-looper immediate admit must marshal to owner looper", null, registerLooper)
            Shadows.shadowOf(actorLooper).idle()
            assertSame(actorLooper, registerLooper)
            assertEquals("BleScanBudget monitor must NOT be held during register()", false, registerHeldMonitor)
            assertEquals("Cross-thread re-entrant start/cancel must not deadlock", true, crossThreadCompleted)

            // Same-looper immediate admit for expired deadline invokes denied() inline WITHOUT holding monitor.
            var deniedHeldMonitor = true
            var deniedCrossThread = false
            otherOwner.start(
                allowed = { true },
                denied = {
                    deniedHeldMonitor = Thread.holdsLock(budget)
                    val done = java.util.concurrent.CountDownLatch(1)
                    val worker = Thread {
                        whoopOwner.cancel()
                        done.countDown()
                    }
                    worker.start()
                    deniedCrossThread = done.await(2, TimeUnit.SECONDS)
                    worker.join(2_000)
                },
                deadlineMs = SystemClock.elapsedRealtime() - 1L,
                register = {},
            )
            assertEquals("BleScanBudget monitor must NOT be held during denied()", false, deniedHeldMonitor)
            assertEquals("Cross-thread cancel inside denied() must not deadlock", true, deniedCrossThread)
        } finally {
            actorThread.quitSafely()
            actorThread.join(2_000)
        }
    }
}
