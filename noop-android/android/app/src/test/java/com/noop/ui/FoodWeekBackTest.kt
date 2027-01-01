package com.noop.ui

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import com.noop.FoodHostDispatcher
import com.noop.FoodRouteHost
import com.noop.TestBleApplication
import com.noop.core.CoreWearerBody
import com.noop.corebridge.FoodAdapter
import com.noop.domain.logicalDayNow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.LogicalDay
import com.noop.ui.presenter.ROOT_TABS_STATE_KEY
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w412dp-h732dp-mdpi")
class FoodWeekBackTest {
    init { Snapshot.sendApplyNotifications() }

    private val compose = createComposeRule()
    private val viewModels = ViewModelStoreRule()
    private val bindings = object : ExternalResource() {
        override fun after() {
            FoodHostDispatcher.onFoodDay = null
            FoodHostDispatcher.onFoodEnergy = null
            FoodHostDispatcher.onDietQuality = null
            CoreWearerBody.callSeam = null
            FoodAdapter.resetForTest()
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(bindings).around(viewModels).around(compose)

    private val today = logicalDayNow()
    private val selected = today.minusDays(5)
    private lateinit var dispatcher: OnBackPressedDispatcher
    private lateinit var router: GooseRouter

    private fun route(child: FoodChild) = GooseRoute.FoodEnergy(LogicalDay(selected.toString()), child)

    private fun open(child: FoodChild? = null) {
        val vm = ViewModelProvider(
            viewModels.newStore(), ViewModelProvider.AndroidViewModelFactory(RuntimeEnvironment.getApplication()),
        )[AppViewModel::class.java]
        router = GooseRouter(
            initialDoor = if (child == null) GooseDoor.Journal else GooseDoor.Today,
            initialJournalSegment = JournalSegment.Food,
            initialEpochDay = selected.toEpochDay(),
        )
        if (child != null) router.push(route(child))
        FoodAdapter.resetForTest()
        CoreWearerBody.callSeam = { _, _ -> null }
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, raw ->
            val args = JSONObject(raw)
            val day = args.optString("day")
            when (op) {
                "food.day" -> """{"day":"$day","meals":[]}"""
                "energy.detail" -> """{"day":"$day","today":"$today"}"""
                "energy.burns" -> """{"today":"$today","burns":[]}"""
                "food.week" -> {
                    val single = args.getString("qualitySpan") == "day"
                    """{"loggedDays":1,"nutrients":{"to":"$day","loggedDays":1,"rows":[
                       {"nutrient":"protein_g","today":${if (single) 17 else 0},"average":17}]}}"""
                }
                else -> null
            }
        }
        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                GoosePredictiveBack(enabled = router.shouldInterceptBack(), onProgress = {}) {
                    router.handleBack(holder)
                }
                val entry = router.topEntry
                if (entry == null && router.door == GooseDoor.Journal) {
                    holder.SaveableStateProvider(ROOT_TABS_STATE_KEY) {
                        GooseRootDoors(
                            router = router, viewModel = vm, saveableStateHolder = holder, today = today,
                            sampleActive = false, hideBottomDock = false, strapChrome = StrapStatusChrome(),
                            onClosedInSample = {}, onEnterSample = {}, onExitSample = {}, onOpenDoseMark = {},
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else if (entry != null) {
                    holder.SaveableStateProvider(entry.first) {
                        FoodRouteHost(
                            allowLocalBack = router.modal == null, route = entry.second as GooseRoute.FoodEnergy,
                            fallbackDate = router.selectedDate, viewModel = vm, onBack = { router.pop(holder) },
                            onSelectDate = router::showDay, onOpenCapture = { _, _, _ -> },
                            onOpenChild = { day, target -> router.push(GooseRoute.FoodEnergy(LogicalDay(day.toString()), target)) },
                            onOpenProfile = {},
                        )
                    }
                }
            }
        }
    }

    private fun awaitText(text: String) {
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun systemBack() = compose.runOnIdle { dispatcher.onBackPressed() }

    private fun openWeek() {
        awaitText("7 days")
        compose.onNodeWithText("7 days").performScrollTo().performClick()
        compose.onNodeWithTag("food_week_page").assertExists()
    }

    private fun compareBack(child: FoodChild?) {
        open(child)
        val parent = router.topEntry
        val door = router.door
        for (system in listOf(false, true)) {
            openWeek()
            if (system) {
                compose.runOnIdle { router.openModal(GooseModal.DatePicker()) }
                systemBack()
                compose.runOnIdle { assertNull(router.modal) }
                compose.onNodeWithTag("food_week_page").assertExists()
                systemBack()
            } else {
                compose.onNodeWithTag("header.back").performClick()
            }
            compose.runOnIdle {
                assertEquals(parent, router.topEntry)
                assertEquals(door, router.door)
                assertEquals(JournalSegment.Food, router.journalSegment)
                assertEquals(selected, router.selectedDate)
            }
            compose.onNodeWithTag("food_day_page").assertExists()
            compose.onNodeWithTag("food_week_page").assertDoesNotExist()
        }
        systemBack()
        compose.runOnIdle {
            assertNull(router.topRoute)
            assertEquals(GooseDoor.Today, router.door)
        }
    }

    @Test fun journalWeekReturnsToSelectedFoodBeforeLeavingJournal() = compareBack(null)

    @Test fun datedLogWeekReturnsToSelectedFoodBeforePoppingLog() = compareBack(FoodChild.LOG)

    @Test fun pushedWeekReturnsToEnergyThenEmbeddedWeekThenLog() {
        open(FoodChild.LOG)
        openWeek()
        awaitText("Energy")
        compose.onNodeWithText("Energy").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(route(FoodChild.ENERGY), router.topRoute) }
        awaitText("Food week")
        compose.onNodeWithText("Food week").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(route(FoodChild.WEEK), router.topRoute) }
        systemBack()
        compose.runOnIdle { assertEquals(route(FoodChild.ENERGY), router.topRoute) }
        compose.onNodeWithTag("food_energy_page").assertExists()
        systemBack()
        compose.runOnIdle { assertEquals(route(FoodChild.LOG), router.topRoute) }
        compose.onNodeWithTag("food_week_page").assertExists()
        systemBack()
        compose.onNodeWithTag("food_day_page").assertExists()
        compose.runOnIdle { assertEquals(route(FoodChild.LOG), router.topRoute) }
    }

    @Test fun dayTabChangesOnlyNutrientsAndPreservesWeeklyDenominator() {
        open(FoodChild.QUALITY)
        awaitText("1 of 7 days logged")
        compose.onNodeWithText("5 logged days needed for a score.", substring = true).assertExists()
        compose.onNodeWithText("17.0 g").assertDoesNotExist()
        compose.onNodeWithText("Day").performScrollTo().assertIsDisplayed().performClick()
        awaitText("17.0 g")
        compose.onNodeWithText("Day").assertIsSelected()
        compose.onNodeWithText("17.0 g").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1 of 7 days logged", substring = true).assertExists()
        compose.onNodeWithText("7 days").performScrollTo().assertIsDisplayed().performClick()
        awaitText("logged days needed for daily averages.")
        compose.onNodeWithText("7 days").assertIsSelected()
        awaitText("1 of 7 days logged")
        compose.onNodeWithText("17.0 g").assertDoesNotExist()
    }
}
