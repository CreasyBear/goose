package com.noop.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import com.noop.FoodHostDispatcher
import com.noop.FoodRouteHost
import com.noop.TestBleApplication
import com.noop.core.CoreWearerBody
import com.noop.corebridge.FoodAdapter
import com.noop.domain.logicalDayNow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.LogicalDay
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject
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
@Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w360dp-h732dp-mdpi")
class FoodEnergyWindowTest {
    init { Snapshot.sendApplyNotifications() }

    private val compose = createComposeRule()
    private val viewModels = ViewModelStoreRule()
    private val bindings = object : ExternalResource() {
        override fun after() {
            FoodHostDispatcher.onFoodEnergy = null
            CoreWearerBody.callSeam = null
            FoodAdapter.resetForTest()
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(bindings).around(viewModels).around(compose)

    private val today = logicalDayNow()
    private val anchor = today.minusDays(5)
    private val selected = mutableStateOf(anchor)
    private val label = DateTimeFormatter.ofPattern("EEE d MMM", Locale.US)

    private fun open(scale: Float) {
        val vm = ViewModelProvider(
            viewModels.newStore(), ViewModelProvider.AndroidViewModelFactory(RuntimeEnvironment.getApplication()),
        )[AppViewModel::class.java]
        FoodAdapter.resetForTest()
        CoreWearerBody.callSeam = { _, _ -> null }
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, raw ->
            val day = JSONObject(raw).optString("day")
            when (op) {
                "food.day" -> {
                    val kcal = when (day) {
                        anchor.toString() -> 1100
                        anchor.minusDays(2).toString() -> 2500
                        anchor.minusDays(28).toString() -> 1300
                        else -> null
                    }
                    """{"day":"$day","meals":[],"totals":{"energy_kcal":$kcal}}"""
                }
                "energy.detail" -> """{"day":"$day","today":"$today","selected":{"day":"$day","total":900}}"""
                "energy.burns" -> """{"today":"$today","cutoffSec":${System.currentTimeMillis() / 1000},"burns":[
                    {"day":"$anchor","total":900},{"day":"${anchor.minusDays(1)}","total":700},
                    {"day":"${anchor.minusDays(28)}","total":1500}]}"""
                else -> null
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                GooseTheme {
                    FoodRouteHost(
                        allowLocalBack = true,
                        route = GooseRoute.FoodEnergy(LogicalDay(selected.value.toString()), FoodChild.ENERGY),
                        fallbackDate = selected.value, viewModel = vm, onBack = {}, onSelectDate = { selected.value = it },
                        onOpenCapture = { _, _, _ -> }, onOpenChild = { _, _ -> }, onOpenProfile = {},
                    )
                }
            }
        }
        awaitText("What was burned")
    }

    private fun awaitText(text: String) {
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun choose(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    @Test fun weekShowsOnlyMatchedAveragesAndKeepsGapsWhenDateChanges() {
        open(1f)
        choose("7 days")
        compose.onNodeWithText("What was burned").assertDoesNotExist()
        awaitText("1 of 7 days with both values")
        compose.onNodeWithText("Net +200 kcal est.").assertExists()
        compose.onNodeWithText("Eaten 2,500 kcal").assertExists()
        compose.onNodeWithText("Burned 700 kcal est.").assertExists()
        val burnOnly = hasAnyAncestor(hasTestTag("food_energy_day_${anchor.minusDays(1)}"))
        val intakeOnly = hasAnyAncestor(hasTestTag("food_energy_day_${anchor.minusDays(2)}"))
        compose.onNode(burnOnly and hasText("Eaten —")).assertExists()
        compose.onNode(burnOnly and hasText("Burned 700 kcal est.")).assertExists()
        compose.onNode(intakeOnly and hasText("Eaten 2,500 kcal")).assertExists()
        compose.onNode(intakeOnly and hasText("Burned —")).assertExists()
        compose.onNodeWithText(label.format(anchor.minusDays(6))).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label.format(anchor.minusDays(7))).assertDoesNotExist()

        compose.runOnIdle { selected.value = anchor.minusDays(1) }
        awaitText("0 of 7 days with both values")
        compose.onNodeWithText("Net +200 kcal est.").assertDoesNotExist()
        compose.onNodeWithText(label.format(anchor)).assertDoesNotExist()
        compose.onNodeWithText(label.format(anchor.minusDays(7))).assertExists()
        choose("Day")
        awaitText("What was burned")
    }

    @Test fun thirtyDaysAtDoubleTextIncludesOldestDateAndReturnsToDay() {
        open(2f)
        choose("30 days")
        compose.onNodeWithText("What was burned").assertDoesNotExist()
        awaitText("2 of 30 days with both values")
        compose.onNodeWithText("Net +0 kcal est.").assertExists()
        compose.onNodeWithText(label.format(anchor)).assertExists()
        compose.onNodeWithText(label.format(anchor.minusDays(29))).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label.format(anchor.minusDays(30))).assertDoesNotExist()
        choose("Day")
        awaitText("What was burned")
    }
}
