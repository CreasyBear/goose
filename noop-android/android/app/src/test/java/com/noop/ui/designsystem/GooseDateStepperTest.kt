package com.noop.ui.designsystem

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The one date bar: Today's masthead moved to the design system, drawn the same wherever a door mounts it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h891dp")
class GooseDateStepperTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val day = LocalDate.parse("2026-12-09")

    @Test
    fun aPastDayOffersTodayAndEveryActionAnswers() {
        val calls = mutableListOf<String>()
        compose.setContent {
            GooseTheme {
                GooseDateStepper(
                    day = day, isToday = false, strap = { GooseStrapWording("Synced · 82%", Signal.Recovery) },
                    onPrev = { calls += "prev" }, onNext = { calls += "next" }, onChooseDate = { calls += "choose" },
                    onToday = { calls += "today" }, onStrap = { calls += "strap" },
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                )
            }
        }
        compose.onNodeWithTag(GOOSE_DATE_STEPPER_TAG).assertExists()
        compose.onNodeWithText(gooseDateStepperLabel(day)).assertExists()
        compose.onNodeWithContentDescription("Previous day").performClick()
        compose.onNodeWithContentDescription("Next day").performClick()
        compose.onNodeWithTag("date.label").performClick()
        compose.onNodeWithTag("date.today").performClick()
        compose.onNodeWithTag("today.strap").performClick()
        compose.waitForIdle()
        assertEquals(listOf("prev", "next", "choose", "today", "strap"), calls)
        compose.onNodeWithContentDescription("Strap, Synced · 82%").assertExists()
    }

    @Test
    fun onTodayNextIsOffAndTheTodayPillIsGone() {
        var next = 0
        compose.setContent {
            GooseTheme {
                GooseDateStepper(
                    day = day, isToday = true, strap = { GooseStrapWording("Offline", Signal.Neutral) },
                    onPrev = {}, onNext = { next++ }, onChooseDate = {}, onToday = {}, onStrap = {},
                )
            }
        }
        compose.onAllNodesWithTag("date.today").fetchSemanticsNodes().let { assertEquals(0, it.size) }
        compose.onNodeWithContentDescription("Next day").assertIsNotEnabled()
        assertEquals(0, next)
    }

    @Test
    fun aDoorWithNoStrapStatusDrawsNoStrapPill() {
        compose.setContent {
            GooseTheme {
                GooseDateStepper(
                    day = day, isToday = false, strap = { null },
                    onPrev = {}, onNext = {}, onChooseDate = {}, onToday = {}, onStrap = {},
                )
            }
        }
        compose.onAllNodesWithTag("today.strap").fetchSemanticsNodes().let { assertEquals(0, it.size) }
        compose.onNodeWithTag("date.today").assertExists()
    }

    @Test
    fun theBarRunsFromOnePageEdgeToTheOther() {
        compose.setContent {
            GooseTheme {
                Box(Modifier.fillMaxWidth()) {
                    GooseDateStepper(
                        day = day, isToday = false, strap = { GooseStrapWording("Offline", Signal.Neutral) },
                        onPrev = {}, onNext = {}, onChooseDate = {}, onToday = {}, onStrap = {},
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                    )
                }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        val prev = compose.onNodeWithContentDescription("Previous day").getUnclippedBoundsInRoot()
        val strap = compose.onNodeWithTag("today.strap").getUnclippedBoundsInRoot()
        assertEquals(16f, prev.left.value, 0.5f)
        assertEquals((width - 16.dp).value, strap.right.value, 0.5f)
    }

    @Test
    fun theBarRedrawsTheStrapWordsFromTheStateItReads() {
        var words by mutableStateOf(GooseStrapWording("Offline", Signal.Neutral))
        compose.setContent {
            GooseTheme {
                GooseDateStepper(
                    day = day, isToday = true, strap = { words },
                    onPrev = {}, onNext = {}, onChooseDate = {}, onToday = {}, onStrap = {},
                )
            }
        }
        compose.onNodeWithContentDescription("Strap, Offline").assertExists()
        words = GooseStrapWording("Synced · 64%", Signal.Recovery)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Strap, Synced · 64%").assertExists()
    }
}
