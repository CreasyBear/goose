package com.noop.ui.goose

import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTopBar


import com.noop.readmodel.MealEditState
import com.noop.readmodel.PageAction
import com.noop.ui.MealEditPage
import com.noop.ui.capture.FoodEditorWriteStatus
import com.noop.ui.biohack.*

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import com.noop.ui.StrapStatusChrome
import android.os.Looper
import org.robolectric.Shadows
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
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        android.provider.Settings.System.putString(
            org.robolectric.RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.System.TIME_12_24,
            "24",
        )
    }

    @org.junit.After
    fun drainMainLooper() {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun refusedMealShowsTheWriterReason() {
        compose.setContent { GooseTheme { FoodEditorWriteStatus(DoseWriteState.Failed("The journal is busy. Try again."), onDismiss = {}) } }
        compose.onNodeWithText("The journal is busy. Try again.").assertIsDisplayed()
    }

    @Test fun deniedFoodDeleteKeepsTheEditedMealAndCaller() {
        val state = MealEditState(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = "1970-01-01",
            zoneID = "UTC",
            source = "core",
            missingReasons = emptyList(),
            mealId = "F",
            revision = 1L,
            title = "Brewed coffee · 240.0 g",
            kcal = 5.0,
            fieldErrors = emptyList(),
        )
        var dismissed = 0
        var emitted = 0
        var deletedEntityId: String? = null
        compose.setContent {
            GooseTheme {
                var writeState by remember { mutableStateOf<DoseWriteState>(DoseWriteState.Ready) }
                Column {
                    FoodEditorWriteStatus(
                        state = writeState,
                        onDismiss = { writeState = DoseWriteState.Ready },
                    )
                    MealEditPage(
                        state = state,
                        send = { intent ->
                            if (intent.action == PageAction.delete) {
                                deletedEntityId = intent.entityId
                                // Refused deletion keeps editor open and emits no undo receipt.
                                writeState = DoseWriteState.Failed("The meal is still saved.")
                            } else if (intent.action == PageAction.cancel || intent.action == PageAction.dismiss) {
                                dismissed++
                            }
                        },
                    )
                }
            }
        }
        compose.onNodeWithText("Remove entry").performClick()
        compose.onNodeWithText("Confirm remove").performClick()

        compose.waitForIdle()
        assertEquals("F", deletedEntityId)
        assertEquals("A denied native deletion must keep this editor", 0, dismissed)
        assertEquals(0, emitted)
        compose.onNodeWithText("The meal is still saved.").assertIsDisplayed()
        compose.onNodeWithText("Back to meal").performClick()
        compose.onNodeWithText("Brewed coffee · 240.0 g").assertExists()
        compose.waitForIdle()
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowStepperDisplaysTheWholeDate() = assertNarrowDate("Wed 30 Sep 2026", 1f)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowStepperDisplaysTheWholeDateAtLargeFontScale() = assertNarrowDate("Fri 4 Dec", 1.3f)

    private fun assertNarrowDate(date: String, fontScale: Float) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                GooseTheme {
                    Box(Modifier.width(320.dp)) {
                        GooseTopBar(
                            chrome = StrapStatusChrome(), dateLabel = date, canGoNextDay = true,
                            onPrevDay = {}, onResetToday = {}, onNextDay = {}, onOpenStrapHub = {},
                        )
                    }
                }
            }
        }
        val previous = compose.onNodeWithContentDescription("Previous day")
        val next = compose.onNodeWithContentDescription("Next day")
        val dateNode = compose.onNodeWithText(date)
        // The slim bar carries the date stepper and the strap readout only: no profile, grid or capture tool.
        for (gone in listOf("Settings and Profile", "Open Telemetry Grid", "Add activity or log journal")) {
            compose.onNodeWithContentDescription(gone).assertDoesNotExist()
        }
        val targets = listOf(previous, dateNode, next, compose.onNodeWithContentDescription("Strap Not connected"))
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
                    onNextDay = { taps += "next" }, onOpenStrapHub = {},
                )
            }
        }
        compose.onNodeWithContentDescription("Previous day").performTouchInput { click() }
        compose.onNodeWithText("Dec 2").performTouchInput { click() }
        compose.onNodeWithContentDescription("Next day").performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("previous", "reset", "next"), taps) }
    }

}
