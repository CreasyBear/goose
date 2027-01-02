package com.noop.ui.strain

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.noop.analytics.Sport
import com.noop.core.CoreHeartZones
import com.noop.data.HrSample
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/** What the page of a running session says, on the sample person's ride of Sat 19 December, 31 minutes in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w411dp-h857dp-280dpi")
class LiveSessionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val perth = ZoneId.of("Australia/Perth")
    private val start = LocalDate.of(2026, 12, 19).atTime(17, 0).atZone(perth).toEpochSecond()

    private fun ride(pauses: List<AppViewModel.WorkoutPause> = emptyList(), ended: Long? = null) = AppViewModel.ActiveWorkout(
        startMs = start * 1000, sport = Sport(exerciseType = 8, name = "Cycling", isDistanceSport = true), gpsEnabled = false, peakHr = 162,
        samples = listOf(120, 162, 150).mapIndexed { index, bpm -> HrSample(deviceId = "strap", ts = start + 60L * index, bpm = bpm) },
        pauses = pauses, endedAtMs = ended,
    )

    private fun page(session: AppViewModel.ActiveWorkout?, bpm: Int? = 162) =
        LivePage(session = session, now = start + 31 * 60, seconds = 31 * 60 + 40, zone = perth, bpm = bpm)

    private fun show(page: LivePage) = compose.setContent { GooseTheme { LiveContent(page, LiveActions()) } }

    @Test
    fun aPauseBreaksTheLine() {
        val beats = page(ride(listOf(AppViewModel.WorkoutPause((start + 70) * 1000, (start + 80) * 1000)))).beats
        assertEquals(listOf(120.0, 162.0, null, 150.0), beats.map { it.value })
        assertEquals(start + 70, beats[2].at)
    }

    @Test
    fun aHeartRateThatStoppedIsADashAndSaidSo() {
        show(page(ride(), bpm = null))
        compose.onNodeWithText("No heart rate is being recorded. The time goes on.").assertExists()
        compose.onNodeWithText("Since 17:00").assertExists()
        compose.onNodeWithText("Pause").assertExists()
    }

    @Test
    fun aPausedOneOffersResumeAndAFinishedOneOnlyItsSave() {
        show(page(ride(listOf(AppViewModel.WorkoutPause((start + 90) * 1000)))))
        compose.onNodeWithText("Resume").assertExists()
        compose.onNodeWithText("Finish").assertExists()
        compose.onAllNodesWithText("Save session").assertCountEquals(0)
    }

    @Test
    fun withNoneRunningNothingOfAnEarlierSessionShows() {
        show(page(null))
        compose.onNodeWithText("No session is running").assertExists()
        compose.onAllNodesWithText("Time in zones").assertCountEquals(0)
    }

    @Test
    fun theZonesCountAgainstTheWholeTimeAndZoneZeroWaits() {
        val limits = listOf(95 to 113, 114 to 132, 133 to 151, 152 to 170, 171 to 190).mapIndexed { index, (first, last) ->
            CoreHeartZones.Zone(index + 1, first.toDouble(), last + 1.0, 0.0, 0.0, first, last)
        }
        val rows = GooseZoneRow.running(listOf(240.0, 480.0, 840.0, 300.0, 0.0), 31.0, CoreHeartZones.Zones(limits, restingHr = 0.0, maxHr = 190.0))
        assertEquals(listOf(5, 4, 3, 2, 1), rows.map { it.number })
        assertEquals(listOf("0 of 31 min", "5 of 31 min", "14 of 31 min", "8 of 31 min", "4 of 31 min"), rows.map { it.time.text })
        assertNull(rows.firstOrNull { it.number == 0 })
    }
}
