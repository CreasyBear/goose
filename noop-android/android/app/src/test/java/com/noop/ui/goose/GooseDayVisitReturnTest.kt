package com.noop.ui.goose

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate

/** Go to day pushes a dated Day visit; Back returns to the chart with its pin (S2a). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseDayVisitReturnTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createComposeRule()

    private val key = DatasetKey("strap", "charge", "D14", "UTC", 7L)
    private val day = LocalDate.of(2026, 11, 25)

    @Test fun pinnedDayAndBucketReadingsSurviveSaveAndRestore() {
        val dayPin = ChartScrubState(key, ScrubMode.Pinned(ChartHit.DayCell(day, 3, ValueState.Measured(44.0))))
        assertEquals(dayPin, GooseScrubStateSaver.restore(GooseScrubStateSaver.save(dayPin)))
        val bucket = ChartHit.BucketCell(2, day, day.plusDays(6), 5, 7, 51.5, 40.0, 60.0, day, day.plusDays(2))
        val bucketPin = ChartScrubState(key, ScrubMode.Pinned(bucket))
        assertEquals(bucketPin, GooseScrubStateSaver.restore(GooseScrubStateSaver.save(bucketPin)))
        // A drag in progress is not a pin: it restores idle.
        val drag = ChartScrubState(key, ScrubMode.Dragging(bucket, null, false, 1L))
        assertFalse(GooseScrubStateSaver.restore(GooseScrubStateSaver.save(drag))!!.isPinned)
    }

    @Test fun chartPinSurvivesActivityRecreation() {
        val tester = StateRestorationTester(compose)
        lateinit var holder: GooseScrubStateHolder
        tester.setContent { holder = rememberGooseScrubState(key) }
        compose.runOnIdle { holder.state = ChartScrubState(key, ScrubMode.Pinned(ChartHit.DayCell(day, 3, ValueState.Missing))) }
        tester.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue(holder.state.isPinned)
            assertEquals(day, (holder.state.activeHit as ChartHit.DayCell).day)
        }
    }

    @Test fun tabChartKeepsItsPinWhileAPushedDayVisitCoversIt() {
        // Mirrors GooseRoot: the tab content sits in its own saveable slot while a pushed entry is shown.
        var dayVisitOpen by mutableStateOf(false)
        lateinit var holder: GooseScrubStateHolder
        compose.setContent {
            val holderState = rememberSaveableStateHolder()
            if (!dayVisitOpen) {
                holderState.SaveableStateProvider("goose_root_tabs") { holder = rememberGooseScrubState(key) }
            } else {
                holderState.SaveableStateProvider(1L) { }
            }
        }
        compose.runOnIdle { holder.state = ChartScrubState(key, ScrubMode.Pinned(ChartHit.DayCell(day, 3, ValueState.Measured(44.0)))) }
        compose.runOnIdle { dayVisitOpen = true }
        compose.runOnIdle { dayVisitOpen = false }
        compose.runOnIdle {
            assertTrue("Back must return to the pinned reading", holder.state.isPinned)
            assertEquals(day, (holder.state.activeHit as ChartHit.DayCell).day)
        }
    }

    @Test fun everyChartGoToDayPushesADatedVisitInsteadOfResettingTheApp() {
        val root = File(locatePkDisplaySources().parentFile, "GooseRoot.kt").readText()
        assertFalse("Go to day must not clear the stack", root.contains("onJumpToDay = ::jumpToDay"))
        // The root tabs and the one pushed-route body.
        assertEquals(2, Regex("onJumpToDay = ::openDayVisit").findAll(root).count())
        val visit = root.substringAfter("fun openDayVisit(").substringBefore("\n    }")
        assertTrue(visit.contains("pushDrilldown(GooseDrilldownRoute.DayTimeline("))
        assertFalse(visit.contains("clearStack"))
        val chart = File(locatePkDisplaySources(), "GooseChartPrimitives.kt").readText()
        assertFalse("Go to day keeps the chart pin", chart.contains("scrubHolder.dismiss()\n                            onJumpToDay(targetDay)"))
    }
}
