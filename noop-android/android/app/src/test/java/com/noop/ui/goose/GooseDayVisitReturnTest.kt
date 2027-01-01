package com.noop.ui.goose

import com.noop.domain.DatasetKey
import com.noop.domain.GooseChartRange
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.MetricPageIntent
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberPlotPin
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.trends.GooseMetricKey

import android.app.Application
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/**
 * Go to day pushes a dated Day visit; Back returns to the chart with its pin (S2a). The pin a GoosePlot screen keeps
 * (the strain week's day, the day profile's reading) is a [rememberPlotPin].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseDayVisitReturnTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createComposeRule()

    private val key = DatasetKey("strap", "charge", "D14", "UTC", 7L)
    private val day = LocalDate.of(2026, 11, 25)

    @Test fun chartPinSurvivesActivityRecreation() {
        val tester = StateRestorationTester(compose)
        lateinit var pin: MutableState<Long?>
        tester.setContent { pin = rememberPlotPin(key) }
        compose.runOnIdle { pin.value = day.toEpochDay() }
        tester.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(day.toEpochDay(), pin.value) }
    }

    @Test fun tabChartKeepsItsPinWhileAPushedDayVisitCoversIt() {
        // Mirrors GooseRoot: the tab content sits in its own saveable slot while a pushed entry is shown.
        var dayVisitOpen by mutableStateOf(false)
        lateinit var pin: MutableState<Long?>
        compose.setContent {
            val holderState = rememberSaveableStateHolder()
            if (!dayVisitOpen) {
                holderState.SaveableStateProvider("goose_root_tabs") { pin = rememberPlotPin(key) }
            } else {
                holderState.SaveableStateProvider(1L) { }
            }
        }
        compose.runOnIdle { pin.value = day.toEpochDay() }
        compose.runOnIdle { dayVisitOpen = true }
        compose.runOnIdle { dayVisitOpen = false }
        compose.runOnIdle { assertEquals("Back must return to the pinned reading", day.toEpochDay(), pin.value) }
    }

    @Test fun anotherDatasetStartsUnpinned() {
        var current by mutableStateOf(key)
        lateinit var pin: MutableState<Long?>
        compose.setContent { pin = rememberPlotPin(current) }
        compose.runOnIdle { pin.value = day.toEpochDay() }
        compose.runOnIdle { current = key.copy(windowKey = "D30") }
        compose.runOnIdle { assertNull(pin.value) }
    }

    @Test fun everyChartGoToDayPushesADatedVisitInsteadOfResettingTheApp() {
        val today = LocalDate.of(2026, 11, 28)
        val anchor = LocalDate.of(2026, 11, 27)
        val historicalA = LocalDate.of(2026, 11, 25)
        val historicalB = LocalDate.of(2026, 11, 22)

        val router = GooseRouter(
            initialDoor = GooseDoor.Trends,
            initialEpochDay = today.toEpochDay(),
        )
        val metricRoute = GooseRoute.MetricHistory(
            metric = GooseMetricKey.Charge,
            range = GooseChartRange.D14,
            anchorEpochDay = anchor.toEpochDay(),
        )
        assertTrue(router.push(metricRoute))

        val read = MetricHistoryRead(
            metric = MetricId.Charge,
            title = "Recovery",
            unit = "%",
            date = "Nov 27",
            through = anchor,
            canAdvance = true,
            days = 14,
            ranges = listOf(7, 14, 30),
            state = MetricHistoryRead.State.Ready,
            slots = listOf(
                MetricHistoryRead.Slot(historicalB, "Nov 22", 64.0, "64", "64%", "From your strap", false),
                MetricHistoryRead.Slot(historicalA, "Nov 25", 83.0, "83", "83%", "From your strap", false),
                MetricHistoryRead.Slot(anchor, "Nov 27", 76.0, "76", "76%", "From your strap", false),
            ),
        )

        lateinit var pin: MutableState<Long?>
        lateinit var holderRef: SaveableStateHolder
        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                holderRef = holder
                val top = router.topEntry
                if (top != null) {
                    holder.SaveableStateProvider(top.first) {
                        when (val active = top.second) {
                            is GooseRoute.MetricHistory -> {
                                pin = rememberPlotPin(key)
                                MetricPage(read) { intent ->
                                    if (intent is MetricPageIntent.Day) {
                                        // Mirrors GooseRoot.openDayVisit(date) -> push(GooseRoute.DayTimeline(date.toEpochDay()))
                                        router.push(GooseRoute.DayTimeline(intent.day.toEpochDay()))
                                    }
                                }
                            }
                            is GooseRoute.DayTimeline -> {
                                androidx.compose.material3.Text("Visited day ${LocalDate.ofEpochDay(active.epochDay)}")
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Pin historical point A (Nov 25) and activate its dated reading row to jump to that day.
        compose.runOnIdle { pin.value = historicalA.toEpochDay() }
        compose.onNode(hasText("Nov 25") and hasClickAction()).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()

        // Positive: pushes a dated DayTimeline visit on top of MetricHistory instead of clearing the stack or resetting door to Today.
        assertEquals(GooseDoor.Trends, router.door)
        assertEquals(2, router.stack.size)
        assertEquals(GooseRoute.DayTimeline(historicalA.toEpochDay()), router.topRoute)
        assertEquals("Shared selected day must not be reset to visited point", today.toEpochDay(), router.selectedEpochDay)
        compose.onNodeWithText("Visited day 2026-11-25").assertIsDisplayed()

        // Back pops DayTimeline and restores the exact MetricHistory route, anchor date, and pinned Nov 25 selection.
        compose.runOnIdle { assertTrue(router.handleBack(holderRef)) }
        compose.waitForIdle()
        assertEquals(GooseDoor.Trends, router.door)
        assertEquals(1, router.stack.size)
        assertEquals(metricRoute, router.topRoute)
        compose.onNodeWithText("Recovery").assertIsDisplayed()
        compose.runOnIdle { assertEquals(historicalA.toEpochDay(), pin.value) }

        // Negative control: choosing a different historical point (Nov 22) pushes its distinct dated visit rather than Nov 25 or a Today reset.
        compose.onNode(hasText("Nov 22") and hasClickAction()).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(GooseDoor.Trends, router.door)
        assertEquals(2, router.stack.size)
        assertEquals(GooseRoute.DayTimeline(historicalB.toEpochDay()), router.topRoute)
        assertNotEquals(GooseRoute.DayTimeline(historicalA.toEpochDay()), router.topRoute)
        compose.onNodeWithText("Visited day 2026-11-22").assertIsDisplayed()
    }
}
