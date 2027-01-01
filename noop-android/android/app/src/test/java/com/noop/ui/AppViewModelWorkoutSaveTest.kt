package com.noop.ui

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.analytics.WorkoutSport
import com.noop.core.CoreRecord
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Saved workouts are there when the app starts, and a finished one is never dropped before it is stored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class AppViewModelWorkoutSaveTest {
    @get:Rule val viewModels = ViewModelStoreRule()
    private lateinit var app: NoopApplication

    @Before fun setUp() { app = RuntimeEnvironment.getApplication() as NoopApplication }

    @After fun tearDown() {
        CoreRecord.callSeam = null
        runBlocking {
            val admission = NoopApplication.writerAdmissionOrNull(app)
            if (admission?.isSampleMode == true) admission.exitSampleMode()
        }
    }

    private fun viewModel() = ViewModelProvider(
        viewModels.newStore(),
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        },
    )[AppViewModel::class.java]

    private fun waitFor(what: String, met: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!met()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** STRAIN-014 */
    @Test fun savedWorkoutsAreReadAtStartWithNothingAskingForThem() {
        runBlocking { requireNotNull(NoopApplication.writerAdmissionOrNull(app)).enterSampleMode(LocalDate.of(2026, 5, 1)) }
        val vm = viewModel()
        waitFor("the saved workouts") { vm.workouts.value.isNotEmpty() }
    }

    /** STRAIN-034: what the core does not save stays on the page, with the core's reason, and a second try has the same end. */
    @Test fun aRefusedSaveKeepsTheWorkoutAndASecondTapAnswersTheQuestion() {
        val finishes = mutableListOf<JSONObject>()
        CoreRecord.callSeam = { op, args ->
            when (op) {
                "workout.readRunning" -> "null"
                "workout.finish" -> { finishes += JSONObject(args); """{"error":"askShort","seconds":20}""" }
                else -> """{"ok":true}"""
            }
        }
        val vm = viewModel()
        vm.startWorkoutImpl(WorkoutSport.all.first(), gpsEnabled = false, targetZone = null)

        assertTrue(vm.endWorkout())
        waitFor("the question") { vm.endNotice.value != null }
        val kept = requireNotNull(vm.activeWorkout.value) { "the workout was dropped" }
        assertNull(vm.lastWorkout.value)

        assertTrue(vm.endWorkout())
        waitFor("the second try") { finishes.size == 2 }
        assertFalse(finishes[0].getBoolean("keepShort"))
        assertTrue("the second tap keeps a short one", finishes[1].getBoolean("keepShort"))
        assertEquals("the end is when it was finished, not when it was saved", kept.endedAtMs!! / 1000.0, finishes[1].getDouble("end"), 0.001)
    }

    /** A workout that ran when the app was killed is on the page again, with its pause and its readings. */
    @Test fun aRunningWorkoutComesBackFromTheCore() {
        CoreRecord.callSeam = { op, _ ->
            if (op != "workout.readRunning") """{"ok":true}""" else """{"start":1767000000,"sport":"Running","paused":true,
                "pauses":[{"startUnixSeconds":1767000600}],"readings":[{"at":1767000010.5,"bpm":120}],"zoneSeconds":[],"distanceM":0}"""
        }
        val vm = viewModel()
        waitFor("the workout") { vm.activeWorkout.value != null }
        val back = requireNotNull(vm.activeWorkout.value)
        assertEquals(1_767_000_000_000L, back.startMs)
        assertEquals(1_767_000_600_000L, back.pausedAtMs)
        assertEquals(listOf(120), back.samples.map { it.bpm })
    }
}
