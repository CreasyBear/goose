package com.noop.widget

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.JournalDoor
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreBiohack
import com.noop.data.DoseUnitCode
import com.noop.ui.GooseDeepLinkBus
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseOverlayBlockerRegistry
import com.noop.ui.GooseShellDeepLinkEffect
import com.noop.ui.LocalGooseOverlayBlockerRegistry
import com.noop.ui.biohack.CompoundSheet
import com.noop.ui.biohack.CompoundsPage
import com.noop.ui.biohack.DoseEditForm
import com.noop.ui.biohack.DoseFeltSheet
import com.noop.ui.biohack.DoseReads
import com.noop.ui.biohack.NewCompoundSheet
import com.noop.ui.biohack.RecipeForm
import com.noop.ui.biohack.SupplyPage
import com.noop.ui.biohack.VialForm
import com.noop.ui.biohack.encodeSupplyRoute
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.presenter.CompoundsRead
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.Recipe
import com.noop.ui.presenter.RecipesRead
import com.noop.ui.presenter.VialsRead
import com.noop.ui.presenter.buildRootLandscapeBlockers
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.ZoneOffset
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

/**
 * Verifies B5 on Android: warm widget deep links hold instead of clearing the stack or discarding
 * an open draft across all five dose-domain capture forms ([DoseEditForm], [DoseFeltSheet],
 * [VialForm], [RecipeForm], and [CompoundSheet] / [NewCompoundSheet]), and navigate normally once closed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DoseFormWidgetHoldTest {
    @get:Rule val directory = TemporaryFolder()
    @get:Rule val compose = createComposeRule()

    private enum class ActiveForm {
        NONE,
        EDIT_DOSE,
        HOW_IT_FELT,
        VIAL,
        RECIPE,
        COMPOUND,
        NEW_COMPOUND,
        ALL_COMPOUNDS_PAGE,
    }

    private val owner = ProcessWriterAdmission(initialGeneration = 71L)
    private val bus by lazy { GooseDeepLinkBus(SavedStateHandle()).apply { attach(directory.root, owner) } }
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 12, 3)
    private val atSec = day.atTime(9, 0).toEpochSecond(zone)
    private val route = GooseRoute.DoseDetail("dose-1", day.toEpochDay())
    private val router by lazy { GooseRouter(initialDoor = GooseDoor.Journal, initialJournalSegment = JournalSegment.Doses) }
    private val registry = GooseOverlayBlockerRegistry()
    private val activeForm = mutableStateOf(ActiveForm.NONE)

    private val dose = DoseEvent(
        id = "dose-1",
        compoundId = ClinicalCatalog.CAFFEINE.id,
        compoundName = ClinicalCatalog.CAFFEINE.name,
        doseMg = 100.0,
        takenAtEpochSec = atSec,
        halfLifeHours = 5.0,
        note = "Morning",
    )

    private fun mount(initial: ActiveForm) {
        FakeCoreBiohackSeam.install()
        assertTrue(BiohackStoreProvider.door(app) is JournalDoor.Open)
        activeForm.value = initial
        router.push(route)
        val doseReads = DoseReads(dose, emptyList(), emptyList(), null, null, RecoveryRead.NotLoaded)
        val vialsRead = VialsRead(
            lots = emptyList(),
            supplies = emptyMap(),
            expired = emptySet(),
            low = emptySet(),
            open = emptyList(),
            compounds = listOf(ClinicalCatalog.SEMAGLUTIDE_SC),
            deleted = emptySet(),
            recipes = 0,
            now = atSec,
            generation = owner.currentGeneration(),
            readOnly = false,
        )
        val recipe = Recipe(
            stored = CoreBiohack.StackRecipeWire(
                id = "rec-1",
                name = "Morning Stack",
                signature = "caffeine:100MG",
            ),
            doses = listOf(
                CoreBiohack.RecipeDoseWire(
                    index = 0,
                    compoundId = ClinicalCatalog.CAFFEINE.id,
                    compoundName = ClinicalCatalog.CAFFEINE.name,
                    amount = 100.0,
                    unit = DoseUnitCode.MG,
                    route = "ORAL",
                    formulation = "IMMEDIATE_RELEASE",
                ),
            ),
        )
        val recipesRead = RecipesRead(
            recipes = listOf(recipe),
            compounds = listOf(ClinicalCatalog.CAFFEINE),
            deleted = emptySet(),
        )
        val compoundsRead = CompoundsRead(
            compounds = listOf(ClinicalCatalog.CAFFEINE),
            overrides = emptyMap(),
            lastTaken = emptyMap(),
            vials = emptyMap(),
        )

        compose.setContent {
            val holder = rememberSaveableStateHolder()
            GooseShellDeepLinkEffect(
                deepLinks = bus,
                router = router,
                saveableStateHolder = holder,
                workouts = emptyList(),
                activeBlockers = buildRootLandscapeBlockers(registry.activeBlockers, router.modal),
                holdLinks = false,
                sampleActive = false,
                onBlockedInSample = { error("Unexpected sample block") },
            )
            GooseTheme(reducedMotion = true) {
                CompositionLocalProvider(LocalGooseOverlayBlockerRegistry provides registry) {
                    when (activeForm.value) {
                        ActiveForm.NONE -> Unit
                        ActiveForm.EDIT_DOSE -> DoseEditForm(
                            dose = dose,
                            name = dose.compoundName,
                            spec = ClinicalCatalog.CAFFEINE,
                            mark = GooseMark.NoCurve,
                            zone = zone,
                            stored = doseReads,
                            recent = emptyList(),
                            now = atSec + 60,
                            today = day,
                            close = { activeForm.value = ActiveForm.NONE },
                            offeredUnits = { listOf(DoseUnit.MG) },
                            commit = { _, _ -> },
                        )
                        ActiveForm.HOW_IT_FELT -> DoseFeltSheet(
                            dose = dose,
                            name = dose.compoundName,
                            zone = zone,
                            today = day,
                            close = { activeForm.value = ActiveForm.NONE },
                        )
                        ActiveForm.VIAL -> VialForm(
                            vial = null,
                            compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
                            read = vialsRead,
                            close = { activeForm.value = ActiveForm.NONE },
                        )
                        ActiveForm.RECIPE -> RecipeForm(
                            recipe = recipe,
                            read = recipesRead,
                            taken = emptyList(),
                            close = { activeForm.value = ActiveForm.NONE },
                        )
                        ActiveForm.COMPOUND -> CompoundSheet(
                            spec = ClinicalCatalog.CAFFEINE,
                            read = compoundsRead,
                            log = {},
                            openDoses = {},
                            close = { activeForm.value = ActiveForm.NONE },
                        )
                        ActiveForm.NEW_COMPOUND -> NewCompoundSheet(
                            searched = "",
                            open = {},
                            close = { activeForm.value = ActiveForm.NONE },
                        )
                        ActiveForm.ALL_COMPOUNDS_PAGE -> CompoundsPage(
                            back = { router.pop() },
                            log = {},
                            openDoses = {},
                            load = { compoundsRead },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @After
    fun close() {
        BiohackStoreProvider.startOver()
        FakeCoreBiohackSeam.uninstall()
    }

    private fun tapTodayWidget() {
        val tap = GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.TODAY, owner.currentGeneration())
        compose.runOnIdle {
            bus.accept(tap)
            bus.accept(Intent(tap))
        }
        compose.waitForIdle()
    }

    private fun assertHeld() {
        compose.waitForIdle()
        assertEquals(route, router.topRoute)
        assertEquals(GooseDoor.Journal, router.door)
        assertEquals(1, bus.pending.value.size)
        assertEquals(setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG), registry.activeBlockers)
    }

    private fun assertDeliveredToToday() {
        compose.waitForIdle()
        assertTrue(registry.activeBlockers.isEmpty())
        assertEquals(GooseDoor.Today, router.door)
        assertTrue(router.stack.isEmpty())
        assertTrue(bus.pending.value.isEmpty())
    }

    private fun feltNoteField() =
        compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("doseDetail.felt.text")))

    /** Lets GooseSheetPanel's SECOND_TAP_MS (350 ms) pointer cover expire after question state transitions. */
    private fun settleSheetGuard() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(400L)
        compose.waitForIdle()
    }

    @Test
    fun howItFeltDraftHoldsWarmWidgetTapThroughDiscardPromptAndNavigatesAfterClose() {
        mount(ActiveForm.HOW_IT_FELT)
        feltNoteField().performScrollTo().performTextReplacement("Calm focus")
        tapTodayWidget()
        assertHeld()

        // Tapping Close inside the GooseSheet Dialog brings up the discard prompt while keeping the hold and typed text intact.
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Close without saving?").assertExists()
        assertHeld()
        settleSheetGuard()
        compose.onNodeWithText("Keep editing").performClick()
        settleSheetGuard()
        compose.onNodeWithText("Close without saving?").assertDoesNotExist()
        feltNoteField().assertTextEquals("Calm focus")
        assertHeld()

        // Explicit discard closes the form, releases MODAL_OR_DIALOG, and delivers the queued widget link.
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Close without saving?").assertExists()
        settleSheetGuard()
        compose.onNodeWithText("Discard note").performClick()
        assertDeliveredToToday()
    }

    @Test
    fun editDoseVialRecipeAndCompoundFormsAllHoldWarmWidgetLinksUntilClosed() {
        mount(ActiveForm.EDIT_DOSE)
        for (form in listOf(
            ActiveForm.EDIT_DOSE,
            ActiveForm.VIAL,
            ActiveForm.RECIPE,
            ActiveForm.COMPOUND,
            ActiveForm.NEW_COMPOUND,
        )) {
            compose.runOnIdle {
                if (router.topRoute != route) {
                    router.selectDestination(com.noop.ui.presenter.GooseDockDestination(GooseDoor.Journal, JournalSegment.Doses))
                    router.push(route)
                }
                activeForm.value = form
            }
            compose.waitForIdle()
            tapTodayWidget()
            assertHeld()

            compose.runOnIdle { activeForm.value = ActiveForm.NONE }
            assertDeliveredToToday()
        }
    }

    @Test
    fun moreAllCompoundsNewCompoundDraftHoldsWarmTodayLinkAndDeliversToTodayOnDiscard() {
        val allCompoundsRoute = GooseRoute.BodyLoadPk(initialCompoundId = encodeSupplyRoute(listOf(SupplyPage.Compounds.name)))
        mount(ActiveForm.ALL_COMPOUNDS_PAGE)
        compose.runOnIdle {
            router.selectDoor(GooseDoor.More)
            router.push(allCompoundsRoute)
        }
        compose.waitUntil(5_000L) {
            compose.onAllNodes(hasTestTag("compounds.search")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasText("Add compound") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("Add compound") and isEnabled()).performClick()
        compose.waitUntil(5_000L) {
            compose.onAllNodes(hasTestTag("sheet.newCompound")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()

        val nameField = compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("compound.new.name")))
        nameField.performTextReplacement("Taurine")
        tapTodayWidget()
        compose.waitForIdle()

        // While NewCompoundSheet is open above All compounds, the link stays queued and the draft survives.
        assertEquals(allCompoundsRoute, router.topRoute)
        assertEquals(GooseDoor.More, router.door)
        assertEquals(1, bus.pending.value.size)
        assertEquals(setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG), registry.activeBlockers)
        nameField.assertTextEquals("Taurine")

        // Closing and discarding NewCompoundSheet disposes GooseCapturePage, drains activeBlockers to empty,
        // and immediately delivers the queued single-top Today link (clearing All compounds from router.stack).
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Close without saving?").assertExists()
        settleSheetGuard()
        compose.onNodeWithText("Discard compound").performClick()
        assertDeliveredToToday()
    }
}
