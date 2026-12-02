package com.noop.stability

import android.app.Application
import com.noop.CrashCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CrashLoopGuardTest {

    @Test
    fun `two crashes within 60s stays normal`() {
        val first = CrashLoopGuard.evaluateCrash(emptyList(), nowMs = 10_000L)
        assertFalse(first.enterSafeMode)
        assertEquals(listOf(10_000L), first.retainedTimestampsMs)

        val second = CrashLoopGuard.recordCrash(first.retainedTimestampsMs, nowMs = 35_000L)
        assertFalse(second)
    }

    @Test
    fun `three crashes within or at 60s triggers Safe Mode`() {
        val t0 = 1_000_000L
        val e1 = CrashLoopGuard.evaluateCrash(emptyList(), nowMs = t0)
        val e2 = CrashLoopGuard.evaluateCrash(e1.retainedTimestampsMs, nowMs = t0 + 30_000L)
        assertFalse(e2.enterSafeMode)

        // Exact 60_000ms boundary is inclusive -> enters Safe Mode.
        val triggered = CrashLoopGuard.recordCrash(e2.retainedTimestampsMs, nowMs = t0 + 60_000L)
        assertTrue(triggered)
    }

    @Test
    fun `three crashes spread over more than 60s stays normal`() {
        val t0 = 1_000_000L
        val e1 = CrashLoopGuard.evaluateCrash(emptyList(), nowMs = t0)
        val e2 = CrashLoopGuard.evaluateCrash(e1.retainedTimestampsMs, nowMs = t0 + 35_000L)
        // t0 is 60_001ms old -> evicted from the 60s window, leaving only 2 crashes.
        val e3 = CrashLoopGuard.evaluateCrash(e2.retainedTimestampsMs, nowMs = t0 + 60_001L)
        assertFalse(e3.enterSafeMode)
        assertEquals(listOf(t0 + 35_000L, t0 + 60_001L), e3.retainedTimestampsMs)
    }

    @Test
    fun `CrashCapture prefs persist Safe Mode and clearSafeMode resets cleanly`() {
        val ctx = RuntimeEnvironment.getApplication()
        CrashCapture.clearSafeMode(ctx)
        assertFalse(CrashCapture.isSafeMode(ctx))

        assertFalse(CrashCapture.recordCrashAt(ctx, nowMs = 100_000L))
        assertFalse(CrashCapture.recordCrashAt(ctx, nowMs = 120_000L))
        assertFalse(CrashCapture.isSafeMode(ctx))

        assertTrue(CrashCapture.recordCrashAt(ctx, nowMs = 145_000L))
        assertTrue(CrashCapture.isSafeMode(ctx))
        assertEquals(3, CrashCapture.recentCrashTimestampsMs(ctx).size)

        CrashCapture.clearSafeMode(ctx)
        assertFalse(CrashCapture.isSafeMode(ctx))
        assertTrue(CrashCapture.recentCrashTimestampsMs(ctx).isEmpty())
    }

    @Test
    fun `SM-15 lifecycle reducer refuses maintenance in Safe Mode and recovers on ExitSafeMode`() {
        var state: StabilityLifecycleState = StabilityLifecycleState.Normal()
        state = StabilityLifecycleReducer.step(state, StabilityEvent.CrashObserved(1_000L)).nextState
        state = StabilityLifecycleReducer.step(state, StabilityEvent.CrashObserved(20_000L)).nextState
        state = StabilityLifecycleReducer.step(state, StabilityEvent.CrashObserved(40_000L)).nextState
        assertTrue(state is StabilityLifecycleState.SafeMode)

        val blockedMaint = StabilityLifecycleReducer.step(state, StabilityEvent.MaintenanceRequested(45_000L))
        assertFalse(blockedMaint.shouldRunMaintenance)
        assertTrue(blockedMaint.refusedReason != null)

        val recovered = StabilityLifecycleReducer.step(state, StabilityEvent.ExitSafeMode).nextState
        assertTrue(recovered is StabilityLifecycleState.Normal)
        val allowedMaint = StabilityLifecycleReducer.step(recovered, StabilityEvent.MaintenanceRequested(50_000L))
        assertTrue(allowedMaint.shouldRunMaintenance)
    }
}
