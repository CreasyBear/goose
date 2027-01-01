package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.noop.FoodWeekSelection
import com.noop.FoodWeekSubpageHost
import com.noop.ProcessWriterAdmission
import com.noop.core.CoreWearerBody
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.domain.GooseSessionClocks
import com.noop.presentFoodWeek
import com.noop.readmodel.FoodWeekIntent
import com.noop.readmodel.FoodWeekRequest
import com.noop.readmodel.PageAction
import com.noop.relatedFoodChild
import com.noop.ui.FoodWeekPage
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseDockSize
import com.noop.ui.isLinkable
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.LogicalDay
import com.noop.ui.showDay
import java.time.LocalDate
import java.time.ZoneId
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h732dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoodWeekNavigationTest {
    @get:Rule val compose = createComposeRule()
    private val today = LocalDate.of(2026, 12, 22)
    private val zone = ZoneId.of("Australia/Perth")
    // The civil date has advanced, but the selected session is still on Tuesday.
    private val clock = GooseSessionClocks.fixed(today.plusDays(1).atTime(3, 59).atZone(zone).toInstant(), zone)
    private val router = GooseRouter(
        initialDoor = GooseDoor.Journal,
        initialJournalSegment = JournalSegment.Food,
        initialEpochDay = today.toEpochDay(),
    )

    @Before fun setUp() {
        FoodAdapter.resetForTest()
        // Direct reads use the fixture's generation. The mounted route binds its own host.
        FoodAdapter.hostGenerationProvider = ProcessWriterAdmission(initialGeneration = 1L)::currentGeneration
        CoreWearerBody.callSeam = { _, _ -> null }
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, raw ->
            val day = JSONObject(raw).optString("day")
            when (op) {
                "food.day" -> if (day == today.toString()) """{"day":"$day","totals":{"energy_kcal":650}}"""
                    else """{"day":"$day","meals":[]}"""
                "energy.burns" -> """{"today":"$today","cutoffSec":${clock.nowSec()},"burns":[
                    {"day":"2026-12-17","total":1700},{"day":"2026-12-19","total":1800},
                    {"day":"2026-12-21","total":1400},{"day":"2026-12-22","total":580},
                    {"day":"2026-12-23","total":1200}]}"""
                else -> null
            }
        }
    }

    @After fun tearDown() {
        CoreWearerBody.callSeam = null
        FoodAdapter.resetForTest()
    }

    private fun push(day: LocalDate, child: FoodChild) {
        router.push(GooseRoute.FoodEnergy(LogicalDay(day.toString()), child))
    }

    private suspend fun week(day: LocalDate, calendar: Boolean = false, now: Long = clock.nowSec()) = presentFoodWeek((FoodAdapter.foodWeek(
        FoodWeekRequest(1, "sample", 1, now, day.toString(), zone.id, calendar),
    ) as Result.Ok).value)

    @Test fun logicalDayCapsRollingDatesAndCalendarKeepsItsOwnWeek() = runBlocking<Unit> {
        val monday = week(today.minusDays(1))
        assertEquals((15..21).map { "2026-12-$it" }, monday.days)
        assertEquals(0, monday.pairedCount)
        assertTrue(monday.kcal.all { it == null })
        assertNull(monday.cutoffSec)
        val tuesday = week(today)
        assertEquals((16..22).map { "2026-12-$it" }, tuesday.days)
        assertEquals(4, tuesday.burnKcal.filterNotNull().size)
        assertEquals(1, tuesday.pairedCount)
        assertEquals(70.0, requireNotNull(tuesday.meanPairedNet), 0.0)
        assertEquals(clock.nowSec(), tuesday.cutoffSec)
        assertEquals(tuesday, week(today.plusDays(8)))
        // A stale host clock cannot advance past the native session cutoff.
        assertEquals(tuesday, week(today.plusDays(1), now = clock.nowSec() + 60))
        val calendar = week(today.minusDays(1), calendar = true)
        assertEquals((21..27).map { "2026-12-$it" }, calendar.days)
        assertEquals("2026-12-21", calendar.dayISO)
        assertTrue(calendar.burnKcal.drop(2).all { it == null })
        assertTrue(calendar.kcal.drop(2).all { it == null })
    }

    @Test fun calendarEnergyLinkDoesNotBorrowAnotherDatesBurn() = runBlocking<Unit> {
        val monday = today.minusDays(1)
        val calendar = week(monday, calendar = true)
        val missing = calendar.copy(burnKcal = calendar.burnKcal.mapIndexed { i, burn -> if (i == 0) null else burn })
        assertEquals(580.0, requireNotNull(missing.meanPairedBurn), 0.0)
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodWeekPage(missing) { intent ->
                        FoodWeekSelection(monday).handle(intent, today, router::showDay, ::push, {}, {})
                    }
                }
            }
        }
        compose.onNode(hasText("Energy") and hasText("Open ›")).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(GooseRoute.FoodEnergy(LogicalDay(monday.toString()), FoodChild.ENERGY), router.topRoute)
        }
    }

    @Test fun relatedActionsUseTheDatedChildAndOnlyDaySelectionChangesTheLog() {
        push(today, FoodChild.LOG)
        val monday = today.minusDays(1)
        // The link carries its own selected date even when the parent still names Tuesday.
        val selection = FoodWeekSelection(today)
        fun send(action: PageAction, entity: String, date: LocalDate = monday) = selection.handle(
            FoodWeekIntent(action, 1, date.toString(), entity, null, null, null),
            today, router::showDay, ::push, onBack = { error("Unexpected Back") }, onRetry = { error("Unexpected retry") },
        )
        for ((id, child) in listOf("diet_plan" to FoodChild.PLAN, "food_energy" to FoodChild.ENERGY,
            "diet_quality" to FoodChild.QUALITY)) {
            assertEquals(selection, send(PageAction.selectItem, id))
            assertEquals(GooseRoute.FoodEnergy(LogicalDay(monday.toString()), child), router.topRoute)
            assertEquals(today, router.selectedDate)
            assertTrue(router.handleBack())
            assertEquals(GooseRoute.FoodEnergy(LogicalDay(today.toString()), FoodChild.LOG), router.topRoute)
        }
        assertEquals(FoodChild.WEEK, relatedFoodChild("food_week"))
        for (child in listOf(FoodChild.WEEK, FoodChild.QUALITY)) {
            assertFalse(GooseRoute.FoodEnergy(LogicalDay(monday.toString()), child).isLinkable())
        }
        send(PageAction.selectItem, "unknown")
        send(PageAction.selectDay, "2026-12-23", today.plusDays(1))
        assertEquals(today, router.selectedDate)
        send(PageAction.selectDay, monday.toString())
        assertEquals(monday, router.selectedDate)
        assertEquals(GooseRoute.FoodEnergy(LogicalDay(monday.toString()), FoodChild.LOG), router.topRoute)
        push(today, FoodChild.WEEK)
        send(PageAction.selectDay, monday.toString())
        assertEquals(GooseRoute.FoodEnergy(LogicalDay(monday.toString()), FoodChild.LOG), router.topRoute)
    }

    private fun awaitColumn(day: Int) {
        val tag = "food_week_col_2026-12-${day.toString().padStart(2, '0')}"
        compose.waitUntil(timeoutMillis = 10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun weekHostPreservesTheSteppedRangeOnBackAndClearsTheDock() {
        var dockHeight = 0.dp
        compose.setContent {
            GooseTheme {
                dockHeight = GooseDockSize.top
                val holder = rememberSaveableStateHolder()
                if (router.topRoute == null) holder.SaveableStateProvider("journal-food") {
                    FoodWeekSubpageHost(
                        activeDate = router.selectedDate, zone = zone, hasDock = true, sessionClock = clock,
                        onOpenChild = ::push, onSelectDay = router::selectDate, onBack = { error("Unexpected Back") },
                    )
                }
            }
        }
        awaitColumn(22)
        compose.onNodeWithContentDescription("Next week").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous week").performClick()
        awaitColumn(9)
        awaitColumn(15)
        compose.onNodeWithTag("food_week_col_2026-12-22").assertDoesNotExist()
        compose.onNode(hasScrollToNodeAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 10_000f) }
        val plan = compose.onNodeWithText("Diet plan").assertIsDisplayed()
        val dockTop = compose.onRoot().getUnclippedBoundsInRoot().bottom - dockHeight
        assertTrue("The whole plan row must clear the dock", plan.getUnclippedBoundsInRoot().bottom <= dockTop)
        plan.performClick()
        compose.runOnIdle {
            assertEquals(GooseRoute.FoodEnergy(LogicalDay("2026-12-15"), FoodChild.PLAN), router.topRoute)
            assertEquals(today, router.selectedDate)
            assertTrue(router.handleBack())
        }
        awaitColumn(9)
        awaitColumn(15)
        compose.onNodeWithContentDescription("Next week").performScrollTo().performClick()
        awaitColumn(16)
        awaitColumn(22)
        compose.onNodeWithText("Mon–Sun").performScrollTo().performClick()
        awaitColumn(27)
        compose.onNodeWithTag("food_week_col_2026-12-23").assertIsNotEnabled()
        compose.onNodeWithText("Energy").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(GooseRoute.FoodEnergy(LogicalDay(today.toString()), FoodChild.ENERGY), router.topRoute)
            assertTrue(router.handleBack())
        }
        awaitColumn(27)
        compose.onNodeWithText("Mon 21 Dec").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(today.minusDays(1), router.selectedDate) }
    }
}
