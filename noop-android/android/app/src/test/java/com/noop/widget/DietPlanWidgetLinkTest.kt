package com.noop.widget

import android.app.Application
import android.content.Intent
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import com.noop.DietPlanDetailContent
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.JournalDoor
import com.noop.readmodel.DietPlanIntent
import com.noop.readmodel.DietPlanState
import com.noop.readmodel.PageAction
import com.noop.ui.GooseDeepLinkBus
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseOverlayBlockerRegistry
import com.noop.ui.GooseShellDeepLinkEffect
import com.noop.ui.LocalGooseOverlayBlockerRegistry
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.buildRootLandscapeBlockers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DietPlanWidgetLinkTest {
    @get:Rule val directory = TemporaryFolder()
    @get:Rule val compose = createComposeRule()
    private val owner = ProcessWriterAdmission(initialGeneration = 71L)
    private val bus by lazy { newBus() }
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val router by lazy { GooseRouter(initialDoor = GooseDoor.Journal, initialJournalSegment = JournalSegment.Food) }
    private val route = GooseRoute.FoodEnergy(FoodChild.PLAN)
    private val registry = GooseOverlayBlockerRegistry()
    private val otherDialog = mutableStateOf(false)
    private val sample = mutableStateOf(false)
    private lateinit var back: OnBackPressedDispatcher
    private val plan = mutableStateOf(
        DietPlanState(
            generation = 71L, sourceRevision = 1L, dayISO = "2026-12-03", zoneID = "UTC",
            source = "core", missingReasons = listOf("no_active_plan"), revision = 1L,
            targetKcal = null, changePending = false, advice = emptyList(), trainingGoals = emptyList(),
            weighInsKg = listOf(75.0), weeklyChangeKg = null,
        ),
    )

    private fun newBus() = GooseDeepLinkBus(SavedStateHandle()).apply { attach(directory.root, owner) }

    private fun mount(save: suspend (DietPlanIntent) -> Boolean = { error("Unexpected save") }) {
        FakeCoreBiohackSeam.install()
        assertTrue(BiohackStoreProvider.door(app) is JournalDoor.Open)
        router.push(route)
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            GooseShellDeepLinkEffect(
                deepLinks = bus, router = router, saveableStateHolder = holder, workouts = emptyList(),
                activeBlockers = buildRootLandscapeBlockers(registry.activeBlockers, router.modal),
                holdLinks = false, sampleActive = sample.value, onBlockedInSample = { error("Unexpected route") },
            )
            GooseTheme {
                CompositionLocalProvider(LocalGooseOverlayBlockerRegistry provides registry) {
                    if (otherDialog.value) RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
                    if (router.topRoute == route) {
                        DietPlanDetailContent(
                            state = plan.value, allowLocalBack = router.modal == null, onBack = { router.pop() },
                            send = { assertEquals(PageAction.edit, it.action) }, saveSetup = save,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @After fun close() {
        BiohackStoreProvider.startOver()
        FakeCoreBiohackSeam.uninstall()
    }

    private fun tapToday() {
        val tap = GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.TODAY, owner.currentGeneration())
        compose.runOnIdle {
            bus.accept(tap)
            bus.accept(Intent(tap))
        }
        compose.waitForIdle()
    }

    private fun click(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun startWeight() = compose.onNodeWithContentDescription("Starting weight (kg)")

    private fun assertHeld() {
        compose.waitForIdle()
        assertEquals(route, router.topRoute)
        assertEquals(GooseDoor.Journal, router.door)
        assertEquals(1, bus.pending.value.size)
        assertEquals(setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG), registry.activeBlockers)
    }

    private fun assertDelivered() {
        compose.waitForIdle()
        assertTrue(registry.activeBlockers.isEmpty())
        assertEquals(GooseDoor.Today, router.door)
        assertTrue(router.stack.isEmpty())
        assertTrue(bus.pending.value.isEmpty())
        assertTrue(newBus().pending.value.isEmpty())
    }

    @Test fun warmTodayWaitsThroughDiscardAndKeepEditingUntilExplicitDiscard() {
        mount()
        click("Set up a plan")
        startWeight().performScrollTo().performTextReplacement("81.5")
        tapToday()
        assertHeld()
        compose.onNodeWithTag("header.back").performClick()
        compose.onNodeWithText("Discard plan draft?").assertExists()
        assertHeld()
        click("Keep editing")
        compose.onNodeWithText("Discard plan draft?").assertDoesNotExist()
        compose.runOnIdle { plan.value = plan.value.copy(revision = 2L, weighInsKg = listOf(76.0)) }
        startWeight().assertTextEquals("81.5")
        assertHeld()
        click("Cancel")
        click("Discard draft")
        assertDelivered()
        compose.runOnIdle { router.selectDoor(GooseDoor.More) }
        compose.waitForIdle()
        assertEquals(GooseDoor.More, router.door)
    }

    @Test fun editedPlanStaysOpenThroughRefusalAndDelayedSuccessfulSave() {
        plan.value = plan.value.copy(targetKcal = 2100.0, missingReasons = emptyList())
        val receipt = CompletableDeferred<Boolean>()
        val saves = mutableListOf<DietPlanIntent>()
        mount { intent ->
            saves.add(intent)
            if (saves.size == 1) false else receipt.await()
        }
        click("Edit plan")
        startWeight().performScrollTo().performTextReplacement("79")
        compose.onNodeWithContentDescription("Goal weight (kg, optional)").performScrollTo().performTextReplacement("72")
        tapToday()
        click("Save plan")
        assertHeld()
        startWeight().assertTextEquals("79")
        compose.onNodeWithContentDescription("Goal weight (kg, optional)").assertTextEquals("72")
        click("Save plan")
        compose.onNodeWithTag("diet_plan_save_cta").assertIsNotEnabled()
        compose.runOnIdle { back.onBackPressed() }
        assertHeld()
        assertEquals(2, saves.size)
        assertEquals(saves.first(), saves.last())
        assertEquals(PageAction.save, saves.last().action)
        val submitted = JSONObject(checkNotNull(saves.last().draftId))
        assertEquals(79.0, submitted.getDouble("startWeightKg"), 0.0)
        assertEquals(72.0, submitted.getDouble("goalWeightKg"), 0.0)
        compose.runOnIdle { receipt.complete(true) }
        assertDelivered()
    }

    @Test fun leavingCompositionReleasesOnlyThisEditor() {
        mount()
        click("Set up a plan")
        tapToday()
        assertHeld()
        compose.runOnIdle { otherDialog.value = true }
        compose.runOnIdle { router.pop() }
        compose.waitForIdle()
        assertEquals(setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG), registry.activeBlockers)
        assertEquals(1, bus.pending.value.size)
        compose.runOnIdle { otherDialog.value = false }
        assertDelivered()
    }

    @Test fun sampleCannotEditOrReplayThePriorLiveGeneration() {
        mount()
        click("Set up a plan")
        tapToday()
        assertHeld()
        compose.runOnIdle {
            val generation = runBlocking { owner.enterSampleMode(java.time.LocalDate.parse(plan.value.dayISO)) }
            sample.value = true
            plan.value = plan.value.copy(generation = generation, source = "sample")
        }
        compose.onNodeWithTag("diet_plan_setup_cta").assertIsNotEnabled()
        assertTrue(registry.activeBlockers.isEmpty())
        assertEquals(1, bus.pending.value.size)
        compose.runOnIdle {
            val generation = runBlocking { owner.exitSampleMode() }
            sample.value = false
            plan.value = plan.value.copy(generation = generation, source = "none")
        }
        compose.waitForIdle()
        assertTrue(bus.pending.value.isEmpty())
        assertEquals(route, router.topRoute)
        assertEquals(GooseDoor.Journal, router.door)
        compose.onNodeWithTag("diet_plan_setup_form").assertDoesNotExist()
    }

    @Test fun closingCleanSetupRejectsOldGenerationButAllowsFreshTodayFromReadOnlyPage() {
        mount()
        click("Set up a plan")
        tapToday()
        assertHeld()
        compose.runOnIdle { owner.advanceGeneration() }
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()
        assertTrue(registry.activeBlockers.isEmpty())
        assertTrue(bus.pending.value.isEmpty())
        assertEquals(route, router.topRoute)
        assertEquals(GooseDoor.Journal, router.door)
        compose.onNodeWithTag("diet_plan_setup_cta").assertExists()
        tapToday()
        assertDelivered()
    }
}
