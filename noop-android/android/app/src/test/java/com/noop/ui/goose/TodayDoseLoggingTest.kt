package com.noop.ui.goose

import com.noop.ui.biohack.*
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.noop.biohack.JournalQuantity
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.data.WorkoutRow
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.noop.ui.today.renderTodayDayActivities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TodayDoseLoggingTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()

    @org.junit.Before
    fun use24HourClock() {
        android.provider.Settings.System.putString(
            org.robolectric.RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.System.TIME_12_24,
            "24",
        )
    }
    private lateinit var view: View

    private fun saveScreen(name: String) {
        val dir = System.getenv("GOOSE_S1B_SCREENS") ?: return
        ui.runOnIdle {
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun todayPlacesExactDosesAmongWorkoutsAndIsQuietWhenEmpty() {
        val workout = WorkoutRow("fixture", 120, 160, "Run", "manual")
        val a = GoosePkActivityRowModel("a", "caffeine", 200, "Coffee · 80 mg", "09:00", "")
        val b = a.copy(doseId = "b", title = "Coffee · 40 mg")
        val c = a.copy(doseId = "c", takenAtEpochSec = 90, title = "Breakfast blend · 2 scoops", subtitle = "07:40")
        val doses = mutableStateOf(listOf(c, b, a))
        val workouts = mutableStateOf(listOf(workout))
        val opens = mutableListOf<String>()
        ui.setContent {
            view = LocalView.current
            GooseTheme {
                LazyColumn(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument)) {
                    renderTodayDayActivities(
                        isToday = false, dayWorkouts = workouts.value, todayPkActivities = doses.value,
                        pendingSchedules = emptyList(), onStartActivity = {}, onAddPastActivity = {},
                        onOpenWorkout = { opens += it.sport }, onOpenDose = { opens += it },
                        onConfirmScheduleItem = {}, onConfirmScheduleStack = {},
                    )
                }
            }
        }
        // Earliest first; a dose title ends in its amount, which sits in the value column.
        val amounts = listOf("2 scoops", workout.sport, "80 mg", "40 mg")
        val positions = amounts.map { ui.onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
        assertTrue(positions.zipWithNext().all { (before, after) -> before < after })
        saveScreen("today-activity-list")
        amounts.forEach { ui.onNodeWithText(it).performClick() }
        assertEquals(listOf("c", "Run", "a", "b"), opens)
        ui.runOnIdle { doses.value = emptyList() }
        (listOf("Body Load", "Body load") + amounts.filter { it != workout.sport }).forEach { ui.onNodeWithText(it).assertDoesNotExist() }
        ui.runOnIdle { workouts.value = listOf(workout, workout) }
        val duplicateWorkouts = ui.onAllNodesWithText("Run")
        assertEquals(2, duplicateWorkouts.fetchSemanticsNodes().size)
        duplicateWorkouts[1].performClick()
        assertEquals("Run", opens.last())
    }

    @Test fun dueDoseLogsOnlyFromLogAndCanBeSkippedWhileItsBodyOpens() {
        val item = com.noop.biohack.PkPendingScheduleItem(
            "s", "slot", "tirzepatide", "Tirzepatide",
            com.noop.biohack.pk.DoseQuantity(5.0, com.noop.biohack.pk.DoseUnit.entries.first { it.symbol == "mg" }),
            100, 0, "", true, com.noop.biohack.pk.Route.SUBCUTANEOUS,
            com.noop.biohack.pk.Formulation.IMMEDIATE_RELEASE, 120.0,
        )
        val events = mutableListOf<String>()
        ui.setContent {
            GooseTheme {
                LazyColumn(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument)) {
                    renderTodayDayActivities(
                        isToday = true, dayWorkouts = emptyList(), todayPkActivities = emptyList(),
                        pendingSchedules = listOf(item), onStartActivity = {}, onAddPastActivity = {},
                        onOpenWorkout = {}, onOpenDose = {}, onOpenDue = { events += "open" },
                        onConfirmScheduleItem = { events += "log" }, onConfirmScheduleStack = {},
                        onSkipScheduleItem = { events += "skip" },
                    )
                }
            }
        }
        ui.onNodeWithText("Tirzepatide", substring = true).performClick()
        ui.onNodeWithText("Skip").performClick()
        ui.onNodeWithText("Log").performClick()
        assertEquals(listOf("open", "skip", "log"), events)
        ui.onNodeWithText("Overdue ", substring = true).assertExists()
        ui.onAllNodesWithText("due today", substring = true).assertCountEquals(0)
    }

    /** The Date field shows the day in the phone's own date order. */
    private fun fieldDate(day: LocalDate) = GooseDateFormats(is24Hour = true).dayMonthYear(day)

    @Test fun futureDatedSavedDoseCannotMoveFurtherAheadFromEitherPicker() {
        // An imported future-dated entry can stay put or move back, just like the existing step controls.
        val initial = LocalDate.of(2090, 12, 4).atTime(7, 40).toEpochSecond(ZoneOffset.UTC)
        val changes = mutableListOf<Long>()
        ui.setContent { GooseTheme { DoseDateTimeFields(initial, ZoneOffset.UTC, editing = true) { changes += it } } }
        ui.onNodeWithText(fieldDate(LocalDate.of(2090, 12, 4))).performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("December 5, 2090", substring = true).performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Set date").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("07:40").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithContentDescription("16 hours").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Save").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(initial, initial), changes)
    }

    @Test fun typeNameAndUnitAndChooseYesterdayWithinCapture() {
        val form = DoseLoggerController.decodeState("{}", PkCompoundCatalog.CAFFEINE, 0)
        val initial = LocalDate.of(2026, 12, 4).atTime(7, 40).toEpochSecond(ZoneOffset.UTC)
        var result: Pair<Long, JournalQuantity>? = null
        ui.setContent {
            view = LocalView.current
            var epoch by remember { mutableLongStateOf(initial) }
            GooseTheme {
                Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument)) {
                    DoseDateTimeFields(epoch, ZoneOffset.UTC) { epoch = it }
                    DoseCompoundSearchAndCabinetBlock(form, emptySet(), {}, {})
                    form.journalName?.let { name -> JournalDoseFields(name, null, "Stage $name", true) { result = epoch to it } }
                }
            }
        }
        ui.onAllNodes(hasSetTextAction())[0].performTextInput("Breakfast blend")
        ui.onNodeWithText("Use this name").performSemanticsAction(SemanticsActions.OnClick)
        ui.onAllNodes(hasSetTextAction())[1].performTextInput("2.00")
        ui.onAllNodes(hasSetTextAction())[2].performTextInput("scoops")
        ui.onNodeWithText(fieldDate(LocalDate.of(2026, 12, 4))).performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Thursday, December 3, 2026", substring = true).performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Set date").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText(fieldDate(LocalDate.of(2026, 12, 3))).assertExists()
        saveScreen("dated-dose-entry")
        ui.onNodeWithText("Stage Breakfast blend").performClick()
        assertEquals((initial - 86400) to JournalQuantity("2.00", "scoops"), result)
        assertEquals("ethanol", filterCompoundsForPicker(PkCompoundCatalog.ALL, "beer").first().id)
        assertEquals("caffeine", filterCompoundsForPicker(PkCompoundCatalog.ALL, "espresso").first().id)
    }
}
