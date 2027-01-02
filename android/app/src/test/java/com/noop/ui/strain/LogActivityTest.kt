package com.noop.ui.strain

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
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

/** The sheet of an activity, on the sample person's evening of Tue 22 December and their ride of the Saturday before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w411dp-h857dp-280dpi")
class LogActivityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val perth = ZoneId.of("Australia/Perth")
    private val today = LocalDate.of(2026, 12, 22)
    private val now = today.atTime(21, 1).atZone(perth).toEpochSecond()
    private val saturday = LocalDate.of(2026, 12, 19).atTime(17, 0).atZone(perth).toEpochSecond()
    private val ride = WorkoutRow("strap", saturday, saturday + 2_400, "Cycling", "whoop")

    private fun page(
        entry: ActivityEntry, day: LocalDate = today, live: LiveWith? = LiveWith(), refusal: String? = null, ask: ActivityAsk? = null,
        running: Pair<String, Long>? = null,
    ) = LogActivityPage(
        entry = entry, opened = ActivityEntry.fresh(day == today), day = day, today = today, now = now, zone = perth, latest = listOf(ride),
        energy = CoreRead.WorkoutEnergy(320.0, withoutHeartRate = true).takeIf { entry.minutes != null && !entry.isNap }, live = live, refusal = refusal, ask = ask,
        running = running,
    )

    private fun show(page: LogActivityPage, actions: LogActivityActions = LogActivityActions()) =
        compose.setContent { GooseTheme { LogActivityContent(page, actions) } }

    @Test
    fun whatIsAboveTheButtonIsWhatItSaves() {
        val entry = ActivityEntry.fresh(isPresent = true).choose("Cycling", ride)
        assertEquals(now - 2_400 to now, entry.hours(now))
        assertEquals(listOf("40 min Cycling, 320 kcal est., 20:21 to 21:01, effort and note not recorded"), page(entry).saved)
        assertEquals(listOf("40 min Cycling, 320 kcal est., 20:21 to 21:01, effort 7 of 10, with a note"), page(entry.copy(felt = 7, note = "Wind")).saved)
        val nap = ActivityEntry.fresh(isPresent = true).chooseNap()
        assertEquals(emptyList<String>(), page(nap).saved)
        assertEquals(listOf("20 min nap, 20:41 to 21:01"), page(nap.copy(minutes = 20.0)).saved)
    }

    @Test
    fun onAnotherDayNoTimeIsMadeUp() {
        val entry = ActivityEntry.fresh(isPresent = false).choose("Cycling", ride)
        assertNull(entry.hours(now))
        show(page(entry, day = today.minusDays(1), live = null))
        compose.onAllNodesWithText("Start live").assertCountEquals(0)
        compose.onAllNodesWithText("Log 40 min").assertCountEquals(0)
    }

    @Test
    fun nothingIsChosenAsItOpensAndARecentSessionFillsIt() {
        var taken: ActivityEntry? = null
        show(page(ActivityEntry.fresh(isPresent = true)), LogActivityActions(change = { taken = it }))
        compose.onNodeWithText("Choose an activity").assertIsNotEnabled()
        compose.onNodeWithText("Your recent sessions").assertExists()
        compose.onNodeWithText("Nap").assertExists()
        compose.onNodeWithText("Cycling").performClick()
        assertEquals(40.0, taken?.minutes)
        assertEquals(saturday, taken?.filledFrom)
    }

    @Test
    fun aRefusedTimeSaysWhyAndTurnsTheButtonOff() {
        show(page(ActivityEntry.fresh(isPresent = true).choose("Cycling", ride), refusal = "An activity can't end in the future."))
        compose.onNodeWithText("Log 40 min").assertIsNotEnabled()
        compose.onNodeWithText("An activity can't end in the future.").assertExists()
        compose.onNodeWithText("Start live").assertIsEnabled()
    }

    @Test
    fun closingWithSomethingTypedAsks() {
        show(page(ActivityEntry.fresh(isPresent = true).choose("Cycling", ride), ask = ActivityAsk.Close))
        compose.onNodeWithText("Close without logging?").assertExists()
        compose.onNodeWithText("Keep editing").assertExists()
        compose.onNodeWithText("Discard session").assertExists()
    }

    @Test
    fun aRunningSessionIsTheFirstThingAndNoSecondOneCanStart() {
        show(page(ActivityEntry.fresh(isPresent = true).choose("Running", null).copy(minutes = 30.0), live = null, running = "Cycling" to saturday))
        compose.onNodeWithText("In progress").assertExists()
        compose.onAllNodesWithText("Start live").assertCountEquals(0)
    }
}
