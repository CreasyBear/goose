package com.noop.ui.goals

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.noop.core.CoreMomentum
import kotlinx.coroutines.CompletableDeferred
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Today momentum message: every field the feed sends is shown, its door carries the core's destination. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h800dp")
class MomentumMessageTest {
    @get:Rule val compose = createComposeRule()

    private val weekly = CoreMomentum.parse("""{"messages":[{"kind":"weeklyGoal","tone":"positive",
        "headline":"One session to go","detail":"Your weekly workouts goal is within reach.","actionLine":"A short ride counts.",
        "progress":0.75,"progressLabel":"3 of 4 workouts","progressChip":"Ahead","deltaText":"+1 vs last week",
        "actionTitle":"Open goals","destination":"goalJourney"}]}""")!!.single()

    private fun show(message: CoreMomentum.Message, actions: MutableList<String?>, snoozes: MutableList<Unit>) {
        compose.setContent { GooseTheme { MomentumMessage(message, onAction = { actions += it }, onSnooze = { snoozes += Unit }) } }
        compose.waitForIdle()
    }

    @Test
    fun rendersEveryFieldAndHandsTheDestinationToTheAction() {
        val actions = mutableListOf<String?>()
        val snoozes = mutableListOf<Unit>()
        show(weekly, actions, snoozes)
        compose.onNodeWithText("One session to go").assertExists()
        compose.onNodeWithText("Your weekly workouts goal is within reach.").assertExists()
        compose.onNodeWithText("A short ride counts.").assertExists()
        compose.onNodeWithText("3 of 4 workouts · Ahead · +1 vs last week").assertExists()
        compose.onNodeWithText("Open goals").performClick()
        assertEquals(listOf<String?>("goalJourney"), actions)
        assertEquals(0, snoozes.size)
    }

    @Test
    fun notTodaySnoozesWithoutActing() {
        val actions = mutableListOf<String?>()
        val snoozes = mutableListOf<Unit>()
        show(weekly, actions, snoozes)
        compose.onNodeWithText("Not today").performClick()
        assertEquals(1, snoozes.size)
        assertEquals(emptyList<String?>(), actions)
    }

    @Test
    fun aMessageWithoutAnActionOffersOnlyTheSnooze() {
        val bare = weekly.copy(actionTitle = null, destination = null, progress = null, actionLine = null)
        show(bare, mutableListOf(), mutableListOf())
        compose.onNodeWithText("Open goals").assertDoesNotExist()
        compose.onNodeWithText("+1 vs last week").assertExists()
        compose.onNodeWithText("Not today").assertExists()
    }

    // ---- MomentumSlot: the Today mount ----------------------------------------------------------------------------

    private class FakeSource(var message: CoreMomentum.Message?) : MomentumSource {
        val snoozed = mutableListOf<String>()
        override suspend fun leading(live: CoreMomentum.Live) = message
        override suspend fun snooze(kind: String) { snoozed += kind; message = null }
    }

    @Test
    fun anEmptyFeedRendersNothing() {
        compose.setContent { GooseTheme { MomentumSlot(onAction = {}, source = FakeSource(null)) } }
        compose.waitForIdle()
        compose.onNodeWithTag(MOMENTUM_MESSAGE_TAG).assertDoesNotExist()
    }

    @Test
    fun notTodayHidesTheMessageAndSnoozesItsKind() {
        val source = FakeSource(weekly)
        compose.setContent { GooseTheme { MomentumSlot(onAction = {}, source = source) } }
        compose.waitForIdle()
        compose.onNodeWithText("One session to go").assertExists()
        compose.onNodeWithText("Not today").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(MOMENTUM_MESSAGE_TAG).assertDoesNotExist()
        assertEquals(listOf("weeklyGoal"), source.snoozed)
    }

    @Test
    fun aFeedReReadBeforeTheSnoozeIsStoredDoesNotBringTheMessageBack() {
        val stored = CompletableDeferred<Unit>()
        val source = object : MomentumSource {
            val snoozed = mutableListOf<String>()
            // The store still answers the old feed until the snooze lands.
            override suspend fun leading(live: CoreMomentum.Live) = weekly
            override suspend fun snooze(kind: String) { snoozed += kind; stored.await() }
        }
        var live by mutableStateOf(CoreMomentum.Live())
        compose.setContent { GooseTheme { MomentumSlot(onAction = {}, live = live, source = source) } }
        compose.waitForIdle()
        compose.onNodeWithText("Not today").performClick()
        compose.waitForIdle()
        live = CoreMomentum.Live(strapHoursRemaining = 3.0)
        compose.waitForIdle()
        compose.onNodeWithTag(MOMENTUM_MESSAGE_TAG).assertDoesNotExist()
        assertEquals(listOf("weeklyGoal"), source.snoozed)
        stored.complete(Unit)
    }

    @Test
    fun theSlotHandsTheDestinationOn() {
        val actions = mutableListOf<String?>()
        compose.setContent { GooseTheme { MomentumSlot(onAction = { actions += it }, source = FakeSource(weekly)) } }
        compose.waitForIdle()
        compose.onNodeWithText("Open goals").performClick()
        assertEquals(listOf<String?>("goalJourney"), actions)
    }

    @Test
    fun withoutTheCoreTheDefaultSlotRendersNothing() {
        // The JVM test has no native core: the real source answers null without touching the store.
        compose.setContent { GooseTheme { MomentumSlot(onAction = {}) } }
        compose.waitForIdle()
        compose.onNodeWithTag(MOMENTUM_MESSAGE_TAG).assertDoesNotExist()
    }
}
