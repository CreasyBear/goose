package com.noop.ui.designsystem

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.ui.twin.HONK_BURST_FRAMES
import com.noop.ui.twin.runApertureShutterLoop
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Battery Saver slows the goose and the Pond and never stops a tap's answer. The twin sources load Android classes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GooseBatterySaverCadenceTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @After
    fun drainComposeDispatcher() {
        // Writing Compose Snapshot state under Robolectric without a Compose rule leaves the global
        // snapshot apply collector queued on AndroidUiDispatcher.Main across the looper reset.
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    @Test
    fun withoutBatterySaverNothingChanges() {
        for (loop in CoreLoopId.entries) {
            assertEquals(loop, GooseBatterySaverCadence.twinShutterLoop(loop, batterySaver = false))
        }
        assertFalse(GooseBatterySaverCadence.holdsTwinStill(false))
        assertEquals(GoosePondWorldEngine.WORLD_TICK_PERIOD_MS, GooseBatterySaverCadence.pondTickPeriodMs(false))
    }

    @Test
    fun underBatterySaverThePondStepsOnceASecond() {
        assertEquals(1_000L, GooseBatterySaverCadence.pondTickPeriodMs(true))
    }

    @Test
    fun underBatterySaverEveryTwinLoopStopsAtOnceAndHoldsItsStillPose() = runTest {
        assertTrue(GooseBatterySaverCadence.holdsTwinStill(true))
        for (loop in CoreLoopId.entries) {
            val tick = mutableIntStateOf(3)
            val honk = mutableIntStateOf(0)
            val job = launch {
                runApertureShutterLoop(GooseBatterySaverCadence.twinShutterLoop(loop, true), loop.defaultFramePeriodMs, tick, honk)
            }
            runCurrent()
            assertTrue("$loop: the shutter returns at once", job.isCompleted)
            assertEquals("$loop: no frame is advanced", 3, tick.intValue)
        }
    }

    @Test
    fun underBatterySaverATapStillPlaysItsBurstThenStops() = runTest {
        val tick = mutableIntStateOf(0)
        val honk = mutableIntStateOf(HONK_BURST_FRAMES)
        val job = launch {
            runApertureShutterLoop(GooseBatterySaverCadence.twinShutterLoop(CoreLoopId.IDLE_PERCH, true), 0L, tick, honk)
        }
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals("the burst plays every frame", HONK_BURST_FRAMES, tick.intValue)
        assertEquals(0, honk.intValue)
        assertTrue("then the shutter stops instead of looping", job.isCompleted)
    }
}
