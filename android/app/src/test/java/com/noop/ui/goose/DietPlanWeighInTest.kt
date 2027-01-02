package com.noop.ui.goose

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import com.noop.DietPlanDetailContent
import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.DietPlanIntent
import com.noop.readmodel.DietPlanState
import com.noop.readmodel.PageAction
import com.noop.readmodel.PlanChange
import com.noop.ui.designsystem.GooseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DietPlanWeighInTest {
    @get:Rule val compose = createComposeRule()
    private val plan = mutableStateOf(
        DietPlanState(
            generation = 71L, sourceRevision = 1L, dayISO = "2026-12-03", zoneID = "UTC",
            source = "measured", missingReasons = emptyList(), revision = 1L,
            targetKcal = 2100.0, changePending = false, advice = emptyList(), trainingGoals = emptyList(),
            weighInsKg = listOf(75.0), weeklyChangeKg = null,
        ),
    )
    private val attempts = mutableListOf<DietPlanIntent>()
    private val writes = mutableListOf<Double>()
    private val receipt = CompletableDeferred<Unit>()
    private var accept = false
    private var writerCalls = 0

    @Before fun bind() {
        FoodAdapter.resetForTest()
        FoodAdapter.ioDispatcher = Dispatchers.Unconfined
        FoodAdapter.hostGenerationProvider = { plan.value.generation }
        FoodAdapter.hostWeightWriter = { session, day, kg ->
            assertEquals("live", session)
            assertEquals("2026-12-03", day)
            writerCalls++
            if (accept) writes += kg
            accept
        }
    }

    @After fun reset() {
        FoodAdapter.resetForTest()
    }

    // The original fire-and-forget handler and the receipt callback both reach the
    // same real adapter. Only its final host write is replaced with synthetic storage.
    private suspend fun submit(intent: DietPlanIntent): Boolean {
        attempts += intent
        val state = plan.value
        val command = PlanChange(
            "live", intent.generation, state.dayISO, state.zoneID, checkNotNull(intent.operationId),
            state.sourceRevision, checkNotNull(intent.draftId), state.sourceRevision,
        )
        val result = FoodAdapter.saveDietPlan(command)
        if (result !is Result.Ok) {
            assertEquals(Result.Err(CoreStoreError.Storage), result)
            return false
        }
        assertEquals(intent.operationId, result.value.operationId)
        receipt.await()
        return true
    }

    private fun mount() {
        compose.setContent {
            val scope = rememberCoroutineScope()
            GooseTheme {
                DietPlanDetailContent(
                    state = plan.value, allowLocalBack = true, onBack = {},
                    send = { intent -> scope.launch { submit(intent) } },
                    saveSetup = ::submit,
                )
            }
        }
        compose.onNodeWithText("Log weigh-in ›").performScrollTo().performClick()
    }

    private fun field() = compose.onNodeWithContentDescription("Today's weigh-in (kg)")
    private fun save() = compose.onNodeWithText("Save weigh-in")
    private fun failure() = compose.onNodeWithText("Weigh-in could not be saved. Try again.")

    @Test fun refusedWeightStaysVisibleThroughOneDeliberateRetry() {
        mount()
        field().performScrollTo().performTextReplacement("29.9")
        save().assertIsNotEnabled()
        field().performTextReplacement("61.50")
        save().performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(1, writerCalls)
        assertTrue(writes.isEmpty())
        assertEquals(1L, FoodAdapter.currentRevision())
        assertEquals(
            DietPlanIntent(PageAction.save, 71L, "2026-12-03", "weigh_in", null,
                "weightKg=61.5", "weigh_in:2026-12-03:61.5"),
            attempts.single(),
        )
        field().assertTextEquals("61.50").assertIsDisplayed()
        failure().assertIsDisplayed()
        save().assertIsEnabled().assertIsDisplayed()
        compose.runOnIdle {
            plan.value = plan.value.copy(revision = 2L, weighInsKg = listOf(74.0))
            accept = true
        }
        field().assertTextEquals("61.50")
        failure().assertIsDisplayed()
        assertEquals(1, writerCalls)
        save().performClick()
        save().assertIsNotEnabled()
        field().assertTextEquals("61.50")
        failure().assertIsDisplayed()
        assertEquals(attempts.first(), attempts.last())
        compose.runOnIdle { receipt.complete(Unit) }
        field().assertDoesNotExist()
        failure().assertDoesNotExist()
        assertEquals(2, attempts.size)
        assertEquals(2, writerCalls)
        assertEquals(listOf(61.5), writes)
        assertEquals(2L, FoodAdapter.currentRevision())
    }

    @Test fun doubleDeliveryAndLateReceiptLeaveTheNewEditAlone() {
        accept = true
        mount()
        field().performScrollTo().performTextReplacement("82.4")
        save().performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { click ->
            click()
            click()
        }
        save().assertIsNotEnabled()
        field().performTextReplacement("83.2")
        compose.runOnIdle { receipt.complete(Unit) }
        field().assertTextEquals("83.2")
        save().assertIsEnabled()
        assertEquals(1, attempts.size)
        assertEquals(listOf(82.4), writes)
    }

    @Test fun sourceSwitchDropsTheDraftAndSampleHasNoWriteAction() {
        mount()
        field().performScrollTo().performTextReplacement("88")
        compose.runOnIdle { plan.value = plan.value.copy(source = "sample", generation = 72L) }
        field().assertDoesNotExist()
        save().assertDoesNotExist()
        compose.onNodeWithText("Log weigh-in ›").assertDoesNotExist()
        compose.runOnIdle { plan.value = plan.value.copy(source = "measured", generation = 73L) }
        field().assertDoesNotExist()
        compose.onNodeWithText("Log weigh-in ›").performScrollTo().performClick()
        field().assertTextEquals("75.0")
        assertTrue(attempts.isEmpty())
        assertTrue(writes.isEmpty())
    }
}
