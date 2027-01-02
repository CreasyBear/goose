package com.noop.ui.today

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.doseLogged
import com.noop.biohack.format.dosesThatDay
import com.noop.biohack.format.sessions
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinWearStatus
import com.noop.core.CoreGooseWire.CoreTodaySnapshot
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.TodayEvent
import com.noop.ui.presenter.TodayUiModel
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What each row of Today opens, what the rows say of a day with doses and of an empty one, and how long a tap can be taken back. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class TodayDoorsTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private val golden = TodayTestDay.golden("00_zero_compounds")
    private val utc = ZoneId.of("UTC")
    private val events = mutableListOf<TodayEvent>()
    private var model by mutableStateOf(TodayGolden.model(golden))

    private fun showToday(first: TodayUiModel, slots: TodayScreenSlots = TodayScreenSlots()) {
        model = first
        compose.setContent {
            GooseTheme(reducedMotion = true) { GooseTodayScreen(model = model, onEvent = { events += it }, choices = null, slots = slots) }
        }
        compose.waitForIdle()
    }

    private fun change(to: TodayUiModel) {
        compose.runOnIdle { model = to }
        compose.waitForIdle()
    }

    private fun scrollTo(tag: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(tag))
    }

    /** What is pressed is the row itself, which can stand inside the box that has the name. */
    private fun isRow(tag: String) = hasClickAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)))

    private fun opens(tag: String): TodayEvent {
        events.clear()
        scrollTo(tag)
        compose.onNode(isRow(tag)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        return events.single()
    }

    private fun says(tag: String, words: String) {
        scrollTo(tag)
        compose.onNode(isRow(tag) and hasText(words, substring = true)).assertExists()
    }

    /** With nothing on board and no dose taken, too: an empty row is still the way to its page. */
    @Test
    fun eachRowOpensItsOwnPage() {
        showToday(TodayGolden.model(golden))
        assertEquals(TodayEvent.OpenSleep, opens("today.vital.sleep"))
        assertEquals(TodayEvent.OpenStrain, opens("today.vital.strain"))
        assertEquals(TodayEvent.OpenHrvHistory, opens("today.vital.hrv"))
        assertEquals(TodayEvent.OpenCompound(ClinicalCatalog.CAFFEINE.id), opens("today.vital.caffeineatbed"))
        assertEquals(TodayEvent.OpenDoses, opens("today.row.doses"))
        assertEquals(TodayEvent.OpenFoodEnergy, opens("today.row.food"))
        assertEquals(TodayEvent.OpenStrain, opens("today.row.activity"))
        assertEquals(TodayEvent.OpenHealthMonitor, opens("today.row.health"))
        assertEquals(TodayEvent.OpenStress, opens("today.row.stress"))
        // A session that runs is what the row goes back to.
        change(model.copy(activeWorkoutSportName = "Run"))
        says("today.row.activity", "Run")
        assertEquals(TodayEvent.OpenLiveWorkout, opens("today.row.activity"))
    }

    /** A day that is over: its doses and its sessions are counted, and an empty one says None and names neither. */
    @Test
    fun aPastDayCountsItsDosesAndSessionsAndIsQuietWhenEmpty() {
        fun past(doses: TodayPastDoses?, workouts: List<WorkoutRow>) = TodayGolden.model(golden).let {
            val reads = TodayReads(date = it.selectedDate, pastDoses = TodayAnswer.Known(doses))
            it.copy(today = it.today.plusDays(1), reads = reads, dayWorkouts = workouts)
        }
        val run = WorkoutRow("fixture", 120, 160, "Run", "manual")
        showToday(past(TodayPastDoses(due = 3, taken = 2, unscheduled = 1, skipped = 0), listOf(run, run)))
        says("today.row.doses", GooseFormatter.dosesThatDay(taken = 3, skipped = 0, missed = 1)!!)
        says("today.row.activity", GooseFormatter.sessions(2))
        change(past(null, emptyList()))
        says("today.row.doses", "None")
        says("today.row.activity", "None")
    }

    /** The doses of one stack are doses of the day like any other: each is counted, and each has its mark, also at one moment. */
    @Test
    fun aStackCountsAsEachOfItsDoses() {
        val calm = TodayGolden.snapshot(golden)
        val at = golden.today.nowEpochSec - 3_600
        val marks = listOf("caffeine", "l_theanine").map { CoreTodaySnapshot.DoseMark(it, at) } + CoreTodaySnapshot.DoseMark("caffeine", at - 3_600)
        val base = TodayGolden.core(golden).let { it.copy(core = it.core.copy(doseMarks = marks)) }
        assertEquals(marks.map { it.takenAtEpochSec }, TodayDialModel.doses(base.core, TodayLevels(base), emptyList(), utc).map { it.at })
        assertEquals("3 taken, no schedule", TodayLogged.doses(calm, base.core, utc))
        assertEquals("0 taken, no schedule", TodayLogged.doses(calm, TodayGolden.core(golden).core, utc))
    }

    /** In safe mode a backup is one tap away, and so is the way out. */
    @Test
    fun safeModeHasTheWayToABackup() {
        showToday(TodayGolden.model(golden).copy(safeModeActive = true))
        for ((button, event) in listOf("Open backup" to TodayEvent.OpenLocalBackup, "Leave safe mode" to TodayEvent.ExitSafeMode)) {
            events.clear()
            compose.onNode(hasText(button) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
            compose.waitForIdle()
            assertEquals(button, listOf(event), events.toList())
        }
    }

    /** The list of the schedules is one tap from what is on board. */
    @Test
    fun onBoardHasTheWayToTheSchedule() {
        showToday(TodayGolden.model(golden))
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Schedule"))
        events.clear()
        compose.onNode(hasText("Schedule") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(listOf<TodayEvent>(TodayEvent.OpenSchedule), events.toList())
    }

    @Test
    fun theComposerIsThereOnlyWhileItsSwitchIsOn() {
        val on = TodayGolden.model(golden).copy(conciergeComposerEnabled = true)
        showToday(on, TodayScreenSlots(concierge = { _, _ -> Box(Modifier.size(48.dp).testTag("composer")) }))
        scrollTo("composer")
        compose.onAllNodesWithTag("composer").assertCountEquals(1)
        change(on.copy(conciergeComposerEnabled = false))
        compose.onAllNodesWithTag("composer").assertCountEquals(0)
    }

    /** The list offers an Undo as long as the core does, says how long that is, and never offers one that is over. */
    @Test
    fun anUndoIsOfferedUntilTheCoresTimeIsOver() {
        val made = 1_772_985_600_000L
        val tap = UndoableOperation("op", "dose.logged", "100 mg Caffeine", mapOf("doses" to 1), madeAtMs = made, endsAtMs = made + 15 * 60_000)
        fun left(afterMs: Long) = TodayUndo.item(tap, made + afterMs, utc)?.minutesLeft
        assertEquals(15, left(0))
        assertEquals("a part of a minute counts as one", 15, left(1_000))
        assertEquals(5, left(10 * 60_000))
        assertEquals(1, left(15 * 60_000 - 1))
        assertNull(left(15 * 60_000))
        assertNull(left(16 * 60_000))
        assertEquals(GooseFormatter.doseLogged("100 mg Caffeine"), TodayUndo.item(tap, made, utc)?.title)
    }

    /** Whatever the goose is doing, it says plain words that fit its line. A day that is over has no live heart rate. */
    @Test
    fun whatTheGooseSaysIsPlainAndShort() {
        val loud = GooseTwinSignalSnapshot(
            monotonicElapsedMs = 5_000L, wallEpochSec = 1_765_098_000L, civilDateIso = "2026-12-07", localMinuteOfDay = 9 * 60,
            wearStatus = TwinWearStatus.SCORED, chargePct = 100.0, hrvRmssdMs = 188.0, restingHrBpm = 148, sleepMinutes = 599.0, dayStrain = 20.9,
            liveBpm = 188, caffeineActiveNowMg = 412.0, lastMealKcal = 1_480,
        )
        val bare = GooseTwinSignalSnapshot(
            monotonicElapsedMs = 5_000L, wallEpochSec = 1_765_098_000L, civilDateIso = "2026-12-07", localMinuteOfDay = 9 * 60,
        )
        for (state in TwinStateId.entries) {
            for (signal in listOf(loud, bare)) {
                for (isToday in listOf(true, false)) {
                    val words = TodayDialModel.says(state, signal, isCombo = true, isToday = isToday)
                    assertTrue("$state: $words", words.isNotBlank() && words.length <= 56 && "_" !in words && "null" !in words)
                    if (!isToday) assertTrue("$state: $words", "bpm" !in words)
                }
            }
        }
    }
}
