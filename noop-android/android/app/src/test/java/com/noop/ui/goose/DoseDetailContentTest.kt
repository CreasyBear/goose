package com.noop.ui.goose


import com.noop.ui.today.FoodEditorWriteStatus
import com.noop.ui.biohack.*
import com.noop.ui.nutrition.*

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.ui.StrapStatusChrome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class DoseDetailContentTest {
    init {
        // The Compose 1.6 test rule waits for pending global writes before installing its frame clock.
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    @org.junit.Before
    fun use24HourClock() {
        android.provider.Settings.System.putString(
            org.robolectric.RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.System.TIME_12_24,
            "24",
        )
    }

    @Test fun refusedMealShowsTheWriterReason() {
        compose.setContent { GooseTheme { FoodEditorWriteStatus(DoseWriteState.Failed("The journal is busy. Try again.")) {} } }
        compose.onNodeWithText("The journal is busy. Try again.").assertIsDisplayed()
    }

    @Test fun deniedFoodDeleteKeepsTheEditedMealAndCaller() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val entry = com.noop.core.CoreFood.Entry(
            id = "F", loggedAt = 60780, day = "1970-01-01", meal = null, foodId = null,
            name = "Brewed coffee", brand = null, grams = 240.0, portionLabel = null,
            totals = emptyMap(), per100g = null, origin = "search", healthId = null,
        )
        var dismissed = 0
        var emitted = 0
        compose.setContent {
            GooseTheme {
                FoodEnergyModalOverlays(context, ZoneOffset.UTC, entry, null, false, 70.0, false,
                    onDismissEdit = { dismissed++ }, onDismissRecipe = {}, onDismissWeighIn = {},
                    onDismissSettings = {}, onEmitUndoReceipt = { emitted++ }, onMutateAsync = { _, _ -> })
            }
        }
        compose.onNodeWithText("Delete").performClick()
        compose.waitForIdle()
        assertEquals("A denied native deletion must keep this editor", 0, dismissed)
        assertEquals(0, emitted)
        compose.waitUntil(6_000) {
            compose.onAllNodesWithText("Back to meal").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Back to meal").performClick()
        compose.onNodeWithText("EDIT LOGGED FOOD").assertExists()
        compose.onNodeWithText("240").assertExists()
    }

    @Test
    fun partialDetailKeepsAuthoredFacts() {
        val dose = DoseEvent("D", "caffeine", "Caffeine", 96.0, 60780, 5.5, note = "Focused")
        compose.setContent {
            GooseTheme {
                DoseDetailContent(DoseDetailState.Partial(dose, "Sleep data is unavailable."),
                    zone = ZoneOffset.UTC, onEvent = {})
            }
        }
        compose.onNodeWithText("Focused").assertIsDisplayed()
        compose.onNodeWithText("16:53").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }

    @Test
    fun detailDistinguishesLoadingAbsentEmptyFailedPartialAndStaleFacts() {
        val dose = DoseEvent("d-A", "caffeine", "Caffeine", 80.0, 3600, 5.5)
        val snapshot = PkDoseActivityDetailSnapshot(
            dose, PkCompoundCatalog.CAFFEINE, isLongActingWeekly = false,
            windowStartEpochSec = 0, windowEndEpochSec = 86400,
            activeWindowStartEpochSec = 3600, activeWindowEndEpochSec = 18000,
            curve = PkCurveResult.NonKinetic("caffeine", "Fixture"), mealEpochsSec = emptyList(),
            sessionNotes = emptyList(), activeWorkouts = emptyList(), activeWindowMeanHrBpm = null,
            activeWindowPeakHrBpm = null, daytimeStressMean = null, thatNight = PkDoseNightContext(),
            thisDayOutcome = PkDayBodyOutcome("1970-01-01"), similarDays = emptyList(),
        )
        val input = mutableStateOf<DoseDetailState>(DoseDetailState.Loading)
        val events = mutableListOf<DoseDetailEvent>()
        compose.setContent { GooseTheme { DoseDetailContent(input.value, ZoneOffset.UTC, onEvent = { events += it }) } }
        val authored = "Caffeine · 80\u00A0mg"
        val intake = "Intake timeline"
        val cases = listOf(
            DoseDetailState.Loading to listOf("Loading dose activity…"),
            DoseDetailState.Empty to listOf("No doses logged."),
            DoseDetailState.Unavailable("d-A") to listOf("This dose entry is no longer available."),
            DoseDetailState.Failed to listOf("Couldn’t load dose details."),
            DoseDetailState.Partial(dose, "Sleep data is unavailable.") to listOf(authored, "Sleep data is unavailable."),
            DoseDetailState.Content(snapshot, revision = 3, stale = true) to listOf(authored, intake, "Showing the last loaded dose."),
            DoseDetailState.Content(snapshot, revision = 4, stale = false) to listOf(authored, intake),
        )
        val messages = cases.flatMap { it.second }.toSet()
        for ((state, visible) in cases) {
            compose.runOnIdle { Snapshot.withMutableSnapshot { input.value = state } }
            val rendered = messages.filter { compose.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(state.javaClass.simpleName, visible.toSet(), rendered.toSet())
            for (message in visible) compose.onAllNodesWithText(message).onFirst().assertIsDisplayed()
            val edit = compose.onNodeWithContentDescription("Edit dose")
            if (state is DoseDetailState.Content) edit.performClick() else edit.assertDoesNotExist()
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("+ Note"))
        compose.onNodeWithText("+ Note").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf(DoseDetailEvent.Edit, DoseDetailEvent.Edit, DoseDetailEvent.AddNote, DoseDetailEvent.Back), events)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowStepperDisplaysTheWholeDate() = assertNarrowDate("Yesterday · Dec 2", 1f)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowStepperDisplaysTheWholeDateAtLargeFontScale() = assertNarrowDate("Friday, Dec 4", 1.3f)

    private fun assertNarrowDate(date: String, fontScale: Float) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                GooseTheme {
                    Box(Modifier.width(320.dp)) {
                        GooseTopBar(
                            chrome = StrapStatusChrome(), dateLabel = date, canGoNextDay = true,
                            onPrevDay = {}, onResetToday = {}, onNextDay = {}, onOpenSettings = {},
                            onOpenStrapHub = {}, onActionClick = {}, onOpenTelemetryGrid = {},
                        )
                    }
                }
            }
        }
        val previous = compose.onNodeWithContentDescription("Previous day")
        val next = compose.onNodeWithContentDescription("Next day")
        val dateNode = compose.onNodeWithText(date)
        val targets = listOf(previous, dateNode, next, compose.onNodeWithContentDescription("Settings and Profile"),
            compose.onNodeWithContentDescription("Open Telemetry Grid"), compose.onNodeWithContentDescription("MG Strap Hub Offline · not synced"),
            compose.onNodeWithContentDescription("Add activity or log journal"))
        for (arrow in listOf(previous, next)) {
            val node = arrow.fetchSemanticsNode()
            assertTrue(node.size.width >= with(node.layoutInfo.density) { 48.dp.roundToPx() })
            assertTrue(node.size.height >= with(node.layoutInfo.density) { 48.dp.roundToPx() })
            targets.filter { it !== arrow }.forEach {
                assertFalse(node.touchBoundsInRoot.overlaps(it.fetchSemanticsNode().touchBoundsInRoot))
            }
        }
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(date).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(results))
        }
        val layout = results.single()
        assertFalse("320 dp at font scale $fontScale ellipsized $date", layout.isLineEllipsized(0))
        assertEquals(1, layout.lineCount)
        assertEquals(date.length, layout.getLineEnd(0, visibleEnd = true))
        val textBounds = compose.onNodeWithText(date, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // The text advance is fractional, whereas Compose places the text node in whole pixels.
        assertTrue("Date line extends beyond $textBounds", layout.getLineRight(0) <= textBounds.width + 1f)
        assertTrue("Date line is clipped vertically", layout.getLineBottom(0) <= textBounds.height + 1f)
    }

    @Test
    fun previousDateResetAndNextDeliverTheirActions() {
        val taps = mutableListOf<String>()
        compose.setContent {
            GooseTheme {
                GooseTopBar(
                    chrome = StrapStatusChrome(), dateLabel = "Dec 2", canGoNextDay = true,
                    onPrevDay = { taps += "previous" }, onResetToday = { taps += "reset" },
                    onNextDay = { taps += "next" }, onOpenSettings = {}, onOpenStrapHub = {},
                )
            }
        }
        compose.onNodeWithContentDescription("Previous day").performTouchInput { click() }
        compose.onNodeWithText("Dec 2").performTouchInput { click() }
        compose.onNodeWithContentDescription("Next day").performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("previous", "reset", "next"), taps) }
    }
}
