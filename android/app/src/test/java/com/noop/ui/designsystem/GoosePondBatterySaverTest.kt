package com.noop.ui.designsystem

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinRecoveryTier
import com.noop.biohack.twin.TwinWearStatus
import com.noop.ui.twin.PondWorldSessionHolder
import com.noop.ui.twin.runPondWorldTickerLoop
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Under Battery Saver the Pond world steps at 1 Hz, keeps its state, and still stops when the Pond closes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GoosePondBatterySaverTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @After
    fun drainComposeDispatcher() {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    @Test
    fun theSaverPondStepsFiveTimesSlowerAndStopsOnCancel() = runTest {
        val snap = GooseTwinSignalSnapshot(
            monotonicElapsedMs = 5_000L,
            wallEpochSec = 1_764_666_000L,
            civilDateIso = "2026-12-02",
            localMinuteOfDay = 9 * 60 + 30,
            wearStatus = TwinWearStatus.SCORED,
            chargePct = 82.0,
            recoveryTier = TwinRecoveryTier.HIGH,
            hrvRmssdMs = 70.0,
            hrvBaseline7dMs = 65.0,
            restingHrBpm = 47,
            rhrBaseline7dBpm = 48.5,
            sleepMinutes = 455.0,
            caffeineActiveNowMg = 95.0,
        )
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())),
            snap,
        )
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed),
            initialLandmarks = landmarks,
        )
        val tickState = mutableIntStateOf(0)
        val job = launch {
            runPondWorldTickerLoop(holder, snap, plan, seed, tickState, periodMs = GooseBatterySaverCadence.pondTickPeriodMs(true))
        }
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("1 Hz: five steps in five seconds", 5, tickState.intValue)
        assertEquals(5, holder.worldState.tick)
        job.cancel()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("closing the Pond stops it", 5, tickState.intValue)
    }
}
