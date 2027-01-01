package com.noop.ui.device

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.LocalGooseSampleData
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every page of the sample says that it is one, and there is always a way out of it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class SampleWayOutTest {
    @get:Rule
    val compose = createComposeRule()

    /** A page in a window of its own, under what the shell says of the sample. */
    private fun showWindow(openSampleData: (() -> Unit)?) = compose.setContent {
        GooseTheme {
            CompositionLocalProvider(LocalGooseSampleData provides openSampleData) {
                Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                    GooseHeader(GooseHeader("Settings"))
                }
            }
        }
    }

    @Test
    fun `a page of the sample has the mark, which opens the way out`() {
        var opened = 0
        showWindow { opened++ }
        compose.onNodeWithContentDescription("Sample data").assertIsDisplayed().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `a page of the user's own app has none`() {
        showWindow(null)
        compose.onNodeWithText("Settings").assertIsDisplayed()
        compose.onNodeWithContentDescription("Sample data").assertDoesNotExist()
    }

    /** No header stands there yet, so the way out is on the page. */
    @Test
    fun `a sample that does not open has the way out`() {
        var left = 0
        compose.setContent { GooseTheme { GooseSampleWayOut(onExit = { left++ }) { GooseStoreUnavailable(onRestart = {}) } } }
        compose.onNodeWithText(GooseArrivalCopy.UNAVAILABLE_TITLE).assertIsDisplayed()
        compose.onNodeWithTag(GOOSE_SAMPLE_EXIT_TAG).assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(1, left)
    }

    /** The live rows of More, in the sample: one row leaves it, and nothing there offers to start it again. */
    @Test
    fun `the sample row of More is the way out while sample data shows`() {
        val inSample = gooseSources({}, {}, {}, onTrySampleData = null, onExitSampleData = {})
        assertEquals("Exit Sample Data", inSample.single { it.id == GooseSourceId.SampleData }.title)
        val own = gooseSources({}, {}, {}, onTrySampleData = {})
        assertEquals("Try Sample Data", own.single { it.id == GooseSourceId.SampleData }.title)
    }
}
