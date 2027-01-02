package com.noop.ui.nutrition

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.noop.QuickNoteModalHost
import com.noop.ble.SyntheticStrapHistory
import com.noop.corebridge.FoodAdapter
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.presenter.RouteOrigin
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class QuickNoteActionsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val note = "120 mg caffeine and 250 mcg BPC-157 left thigh, after dinner"

    @After fun reset() {
        RuntimeEnvironment.setFontScale(1f)
        FoodAdapter.resetForTest()
    }

    private fun checkLabel(label: String, scale: Float) {
        val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val layout = layouts.single()
        val visible = node.fetchSemanticsNode().boundsInRoot
        val details = "$label at $scale measured=${layout.size} visible=$visible"
        assertEquals(details, scale, layout.layoutInput.density.fontScale, 0.01f)
        assertEquals(details, GooseType.Button.fontSize, layout.layoutInput.style.fontSize)
        assertEquals(details, 1, layout.lineCount)
        assertEquals(details, label.length, layout.getLineEnd(0, visibleEnd = true))
        assertFalse(details, layout.cutsText())
        assertTrue(details, visible.width + 0.5f >= layout.size.width && visible.height + 0.5f >= layout.size.height)
        compose.onNode(hasText(label) and hasClickAction())
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    }

    private fun openReview(scale: Float): SemanticsNodeInteraction {
        RuntimeEnvironment.setFontScale(scale)
        val repo = SyntheticStrapHistory.inMemoryWhoopRepository()
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.search" -> """{"items":[]}"""
                "pk.catalog" -> """{"specs":[{"id":"caffeine","name":"Caffeine","unitFamily":"MASS","defaultRoute":"ORAL",
                    "defaultFormulation":"IMMEDIATE_RELEASE","model":{"halfLifeHours":5.5}}]}"""
                else -> null
            }
        }
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                GooseTheme(reducedMotion = true) {
                    QuickNoteModalHost(
                        selectedDate = LocalDate.of(2026, 12, 22), origin = RouteOrigin.journal, repo = repo,
                        onOpenFoodCapture = { error("Unexpected capture") },
                        onDataMutated = { error("Incomplete note submitted") },
                        onDismiss = { error("Unexpected dismissal") },
                    )
                }
            }
        }
        val field = compose.onNodeWithContentDescription("Quick note text")
        field.performSemanticsAction(SemanticsActions.SetText) { set -> assertTrue(set(AnnotatedString(note))) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Unrecognised").fetchSemanticsNodes().isNotEmpty() }
        return field
    }

    private fun checkReview(scale: Float) {
        val field = openReview(scale)
        for (words in listOf("Unrecognised", "250 mcg BPC-157 left thigh", "after dinner")) {
            compose.onNodeWithText(words).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("quick_note_confirm_cta").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Confirm").assertIsDisplayed().assertIsNotEnabled()
        checkLabel("Change", scale)
        checkLabel("Log 1 item", scale)
        field.assertIsNotFocused()
        compose.onNodeWithText("Change").assertIsEnabled().performClick()
        field.assertIsFocused().assertTextEquals(note)
    }

    private fun changeFromBottom() {
        val field = openReview(2f)
        field.performScrollTo().performClick()
        field.performSemanticsAction(SemanticsActions.SetSelection) { set -> set(note.length, note.length, false) }
        assertEquals(TextRange(note.length), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        val vertical = SemanticsProperties.VerticalScrollAxisRange
        val sheet = compose.onNode(SemanticsMatcher.keyIsDefined(vertical) and hasAnyDescendant(hasTestTag("quick_note_page")))
        fun scrollToReview() {
            val range = sheet.fetchSemanticsNode().config[vertical]
            sheet.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, range.maxValue()) }
            val end = sheet.fetchSemanticsNode().config[vertical]
            assertEquals(end.maxValue(), end.value(), 1f)
            field.assertIsFocused().assertIsNotDisplayed()
            compose.onNodeWithTag("quick_note_confirm_cta").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("Confirm").assertIsDisplayed().assertIsNotEnabled()
        }
        scrollToReview()
        compose.onNodeWithText("Change").assertIsDisplayed().performTouchInput { click() }

        // Focus survives manual scrolling. Check what is actually visible before typing or scrolling again.
        val node = field.assertIsFocused().assertTextEquals(note).assertIsDisplayed().fetchSemanticsNode()
        val selection = node.config[SemanticsProperties.TextSelectionRange]
        assertEquals(TextRange(note.length), selection)
        val layouts = mutableListOf<TextLayoutResult>()
        field.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val layout = layouts.single()
        val caret = layout.getCursorRect(selection.end).translate(node.positionInRoot)
        val viewport = sheet.fetchSemanticsNode().boundsInRoot
        val fade = with(layout.layoutInput.density) { GooseSpacing.S24.toPx() }
        assertEquals("The original note is clipped", layout.size.height.toFloat(), node.boundsInRoot.height, 1f)
        assertTrue("Caret $caret outside $viewport or under the fade",
            caret.top >= viewport.top && caret.bottom <= viewport.bottom - fade + 1f)
        scrollToReview()
    }

    @Test fun changeRevealsFocusedNoteAndCaretFromFullScroll() = changeFromBottom()

    @Test
    @Config(qualifiers = "w411dp-h480dp-280dpi")
    fun changeRevealsFocusedNoteAndCaretInReducedViewport() = changeFromBottom()

    @Test fun defaultTextKeepsBothActionsWhole() = checkReview(1f)
    @Test fun doubleTextKeepsBothActionsWhole() = checkReview(2f)

    @Test
    @Config(qualifiers = "w320dp-h640dp-280dpi")
    fun narrowSheetAtDefaultTextKeepsBothActionsWhole() = checkReview(1f)

    @Test
    @Config(qualifiers = "w320dp-h640dp-280dpi")
    fun narrowSheetAtDoubleTextKeepsBothActionsWhole() = checkReview(2f)
}
