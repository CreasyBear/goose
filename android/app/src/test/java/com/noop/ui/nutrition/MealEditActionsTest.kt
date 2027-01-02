package com.noop.ui.nutrition

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.readmodel.MealEditIntent
import com.noop.readmodel.MealEditState
import com.noop.readmodel.PageAction
import com.noop.ui.MealEditPage
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseDockFade
import com.noop.ui.designsystem.components.GooseHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class MealEditActionsTest {
    @get:Rule val compose = createComposeRule()
    private val list = LazyListState()
    private val sent = mutableListOf<MealEditIntent>()

    private fun show(scale: Float, source: String, heightDp: Int) {
        val meal = MealEditState(
            generation = 1L, sourceRevision = 2L, dayISO = "2026-12-22", zoneID = "UTC",
            source = source, missingReasons = emptyList(), mealId = "oats", revision = 3L,
            title = "Rolled oats", kcal = 310.0, fieldErrors = emptyList(),
        )
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                GooseTheme {
                    Box(Modifier.fillMaxWidth().height(heightDp.dp)) {
                        GooseDetailPage(
                            header = GooseHeader("Edit meal", back = GooseAction(label = "Back", run = {})),
                            figure = { MealEditPage(meal) { sent += it } },
                            listState = list,
                        )
                        GooseDockFade(Modifier.align(Alignment.BottomCenter).testTag("dock-fade"))
                    }
                }
            }
        }
    }

    private fun checkActionsAtEnd() {
        compose.runOnIdle {
            // MealEditPage is one scrollable detail item. Scroll past the last button's
            // first visible pixel to include all the room the page gives the dock.
            list.dispatchRawDelta(list.layoutInfo.visibleItemsInfo.sumOf { it.size }.toFloat() + list.layoutInfo.afterContentPadding)
        }
        compose.runOnIdle { assertFalse(list.canScrollForward) }
        val fade = compose.onNodeWithTag("dock-fade").fetchSemanticsNode().boundsInRoot
        for (label in listOf("Cancel", "Save")) {
            val text = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
            val layout = layouts.single()
            val visible = text.fetchSemanticsNode().boundsInRoot
            assertEquals("$label should fit on one line", 1, layout.lineCount)
            assertEquals(label, layout.layoutInput.text.text)
            assertEquals("$label must be complete", label.length, layout.getLineEnd(0, visibleEnd = true))
            // Compose can reconstruct a paragraph as wide as the available space.
            // Check the actual line for overflow or ellipsis and the node for clipping.
            val details = "$label measured=${layout.size} visible=$visible advance=${layout.multiParagraph.getLineWidth(0)}"
            assertFalse(details, layout.cutsText())
            assertTrue(details, visible.width + 0.5f >= layout.size.width && visible.height + 0.5f >= layout.size.height)
            val action = compose.onNode(hasText(label) and hasClickAction())
                .assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                .fetchSemanticsNode()
            assertTrue("$label intersects the dock fade at $fade", action.boundsInRoot.bottom <= fade.top)
        }
    }

    @Test fun sampleAtDoubleTextKeepsBothActionsAboveTheDock() {
        show(2f, "sample", 857)
        checkActionsAtEnd()
        compose.onNodeWithTag("meal_edit_save_cta").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(listOf(PageAction.cancel), sent.map { it.action })
    }

    @Test fun defaultTextKeepsTheEditedMealReachable() {
        show(1f, "core", 857)
        compose.onNodeWithContentDescription("Portion (g)").performTextReplacement("125")
        checkActionsAtEnd()
        compose.onNodeWithTag("meal_edit_save_cta").assertIsEnabled().performClick()
        assertEquals(listOf(PageAction.edit, PageAction.save), sent.map { it.action })
        assertEquals("mealId=oats;grams=125", sent.last().draftId)
    }

    @Test fun reducedViewportAtDoubleTextKeepsDirtySampleCancellable() {
        show(2f, "sample", 390)
        compose.onNodeWithContentDescription("Portion (g)").performScrollTo().performTextReplacement("125")
        checkActionsAtEnd()
        compose.onNodeWithTag("meal_edit_save_cta").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Discard unsaved edits?").performScrollTo().assertIsDisplayed()
        assertEquals(listOf(PageAction.edit), sent.map { it.action })
        compose.onNodeWithText("Discard changes").performScrollTo().performClick()
        assertEquals(listOf(PageAction.edit, PageAction.dismiss), sent.map { it.action })
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-280dpi")
    fun narrowEditorKeepsDoubleTextActionsReachableAfterValidation() {
        show(2f, "core", 390)
        val portion = compose.onNodeWithContentDescription("Portion (g)")
        portion.performScrollTo().performTextReplacement("0")
        checkActionsAtEnd()
        compose.onNodeWithTag("meal_edit_save_cta").assertIsNotEnabled()
        assertTrue(sent.isEmpty())
        portion.performScrollTo().performTextReplacement("150")
        checkActionsAtEnd()
        compose.onNodeWithTag("meal_edit_save_cta").assertIsEnabled().performClick()
        assertEquals(listOf(PageAction.edit, PageAction.save), sent.map { it.action })
        assertEquals("mealId=oats;grams=150", sent.last().draftId)
    }
}
