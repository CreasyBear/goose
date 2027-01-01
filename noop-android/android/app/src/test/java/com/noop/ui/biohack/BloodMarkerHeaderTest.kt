package com.noop.ui.biohack

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.noop.TestBleApplication
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseTheme
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w360dp-h800dp-xhdpi")
class BloodMarkerHeaderTest {
    init { Snapshot.sendApplyNotifications() }
    private val ui = createComposeRule()
    private val models = ViewModelStoreRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(models).around(ui)

    @Test fun ordinaryHeaderClearsStatusBar() = checkHeader(1f)
    @Test fun doubleTextKeepsWholeWordsAndActionsClear() = checkHeader(2f)

    private fun checkHeader(scale: Float) {
        val app = RuntimeEnvironment.getApplication() as TestBleApplication
        val vm = ViewModelProvider(models.newStore(), ViewModelProvider.AndroidViewModelFactory(app))[AppViewModel::class.java]
        val day = LocalDate.of(2026, 12, 22)
        val parentPadded = mutableStateOf(false)
        lateinit var view: View
        var backs = 0
        runBlocking { app.writerAdmission.enterSampleMode(day) }
        try {
            ui.setContent {
                view = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    GooseTheme {
                        Box(if (parentPadded.value) Modifier.statusBarsPadding() else Modifier) {
                            MarkerLibraryRoute(vm, day) { backs++ }
                        }
                    }
                }
            }
            ui.runOnIdle {
                val inset = with(ui.density) { 32.dp.roundToPx() }
                view.dispatchApplyWindowInsets(WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, inset, 0, 0))
                    .setVisible(WindowInsets.Type.statusBars(), true).build())
            }
            val back = ui.onNodeWithContentDescription("Back").assertHasClickAction()
            val filter = ui.onNode(hasText("Filter") and hasClickAction()).assertIsEnabled()
            val labels = listOf("Blood markers", "Filter", "Sample").map { label ->
                val text = ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                val layout = layouts.single()
                assertFalse(label, layout.cutsText())
                val lines = (0 until layout.lineCount).map {
                    label.substring(layout.getLineStart(it), layout.getLineEnd(it, visibleEnd = true))
                }
                assertEquals("A word broke across lines", label, lines.joinToString(" "))
                text.getUnclippedBoundsInRoot()
            }
            val frames = labels + back.assertIsDisplayed().getUnclippedBoundsInRoot()
            frames.forEachIndexed { index, frame ->
                assertTrue("Under the status bar: $frame", frame.top >= 32.dp)
                assertFalse("Overlapping header: $frames", frames.take(index).any {
                    it.left < frame.right && it.right > frame.left && it.top < frame.bottom && it.bottom > frame.top
                })
            }
            ui.runOnIdle { parentPadded.value = true }
            assertEquals(frames.last().top, back.getUnclippedBoundsInRoot().top)
            back.performTouchInput { click() }
            ui.runOnIdle { assertEquals(1, backs) }
            filter.performTouchInput { click() }
            ui.onNodeWithText("Filter panel").assertIsDisplayed()
            ui.onNodeWithText("Import CSV").assertDoesNotExist()
        } finally {
            runBlocking { app.writerAdmission.exitSampleMode() }
        }
    }
}
