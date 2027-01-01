package com.noop.ui.designsystem

import android.app.Application
import androidx.activity.ComponentDialog
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.noJournalInIt
import com.noop.biohack.format.restoreWithoutDoses
import com.noop.ui.cutsText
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
class GooseConfirmModalTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createComposeRule()

    private val title = "Replace local data?"
    private val warning = "Restoring this backup archive replaces local Goose data on this device. " +
        "Export a fresh backup first if you want to keep your current records. This cannot be undone."
    private val replace = "Replace & Restore"
    private val answers = mutableListOf<String>()

    @After fun resetScale() = RuntimeEnvironment.setFontScale(1f)

    private fun showQuestion(message: String = warning, confirm: String = replace) {
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                GooseConfirmModal(
                    title, message, confirm, destructive = true,
                    onConfirm = { answers.add("confirm") },
                    onDismiss = { answers.add("cancel") },
                )
            }
        }
    }

    private fun layout(text: String, scale: Float): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(results)) }
        val result = results.single()
        assertEquals(scale, result.layoutInput.density.fontScale, 0.01f)
        assertFalse("Cut text in $text", result.cutsText())
        assertEquals(text.length, result.getLineEnd(result.lineCount - 1, visibleEnd = true))
        return result
    }

    private fun visibleLabel(label: String, scale: Float) {
        val result = layout(label, scale)
        val bounds = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(label, result.size.width.toFloat(), bounds.width, 1f)
        assertEquals(label, result.size.height.toFloat(), bounds.height, 1f)
        for (word in Regex("[A-Za-z]+").findAll(label)) {
            assertEquals("Split $word in $label", result.getLineForOffset(word.range.first), result.getLineForOffset(word.range.last))
        }
        val ink = if (label == "Cancel") GooseDarkTokens.textPrimary else GooseDarkTokens.low
        assertEquals(ink, result.layoutInput.style.color)
    }

    private fun back() = compose.runOnUiThread {
        (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
    }

    @Test fun normalRestoreShowsBothAnswersAndBackCancels() {
        showQuestion()
        layout(title, 1f)
        layout(warning, 1f)
        visibleLabel("Cancel", 1f)
        visibleLabel(replace, 1f)
        back()
        assertEquals(listOf("cancel"), answers)
    }

    @Test fun shorterAnswersStillShareARowAtTheSameWidth() {
        showQuestion(confirm = "Replace")
        visibleLabel("Cancel", 1f)
        visibleLabel("Replace", 1f)
        val cancel = compose.onNodeWithText("Cancel").fetchSemanticsNode().boundsInRoot
        val confirm = compose.onNodeWithText("Replace").fetchSemanticsNode().boundsInRoot
        assertEquals(cancel.top, confirm.top, 1f)
        assertTrue(cancel.right < confirm.left)
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("cancel"), answers)
    }

    @Test fun doubleTypeStacksTheActionsAndKeepsEachWordWhole() {
        RuntimeEnvironment.setFontScale(2f)
        showQuestion()
        layout(title, 2f)
        layout(warning, 2f)
        compose.onNodeWithText("Cancel").performScrollTo()
        visibleLabel("Cancel", 2f)
        visibleLabel(replace, 2f)
        val cancel = compose.onNodeWithText("Cancel").fetchSemanticsNode().boundsInRoot
        val confirm = compose.onNodeWithText(replace).fetchSemanticsNode().boundsInRoot
        assertTrue(confirm.bottom < cancel.top)
        assertEquals(confirm.width, cancel.width, 1f)
        compose.onNodeWithText(replace).performClick()
        assertEquals(listOf("confirm"), answers)
    }

    @Test
    @Config(qualifiers = "w320dp-h480dp-xhdpi")
    fun shortWindowScrollsThroughTheFinalDisclosureAndBothAnswers() {
        RuntimeEnvironment.setFontScale(2f)
        val message = warning + " " + GooseFormatter.restoreWithoutDoses(GooseFormatter.noJournalInIt)
        showQuestion(message)
        val text = layout(message, 2f)
        assertTrue(text.lineCount > 10)
        val firstTop = compose.onNodeWithText(message).fetchSemanticsNode().positionInRoot.y
        compose.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed()
        val scrolled = compose.onNodeWithText(message).fetchSemanticsNode()
        assertTrue(scrolled.positionInRoot.y < firstTop)
        val last = text.lineCount - 1
        assertTrue(scrolled.positionInRoot.y + text.getLineTop(last) >= scrolled.boundsInRoot.top - 1f)
        assertTrue(scrolled.positionInRoot.y + text.getLineBottom(last) <= scrolled.boundsInRoot.bottom + 1f)
        visibleLabel(replace, 2f)
        visibleLabel("Cancel", 2f)
        assertTrue(answers.isEmpty())
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("cancel"), answers)
    }

    @Test fun singleAnswerAndBackHaveSeparateCallbacks() {
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                GooseConfirmModal(
                    "Backup exported", "Local backup exported.", "OK", dismissLabel = "",
                    onConfirm = { answers.add("ok") }, onDismiss = { answers.add("dismiss") },
                    onClose = { answers.add("close") },
                )
            }
        }
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        compose.onNodeWithText("OK").assertIsDisplayed().performClick()
        back()
        assertEquals(listOf("ok", "close"), answers)
    }

    @Test fun progressWithoutAnswersAddsNoTargets() {
        val progress = "Verifying and restoring the backup…"
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                GooseConfirmModal(
                    "", progress, "", dismissLabel = "",
                    onConfirm = { answers.add("confirm") }, onDismiss = {},
                )
            }
        }
        layout(progress, 1f)
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        back()
        compose.onNodeWithText(progress).assertIsDisplayed()
        assertTrue(answers.isEmpty())
    }
}
