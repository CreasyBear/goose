package com.noop.ui.biohack

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.noop.ui.CaptureMealCore
import com.noop.ui.CaptureUnavailableHealthConnect
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.designsystem.CAPTURE_LOG_TAG
import com.noop.ui.designsystem.FOOD_TARGET_IMPACT_V2_TAG
import com.noop.ui.designsystem.GooseTheme
import com.noop.domain.logicalDayNow
import com.noop.ui.presenter.CaptureMode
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
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class DoseCaptureDrawerTest {
    init {
        Snapshot.sendApplyNotifications()
    }
    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @org.junit.After fun tearDownFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.uninstall() }

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun clearsStationaryTrayWithBreathingRoom(row: DpRect, tray: DpRect, minGapDp: Float = 8f): Boolean =
        (tray.top.value - row.bottom.value) >= minGapDp - 0.5f

    /**
     * Checks that Food's Daily Target Impact card stays visible regardless of whether items are staged (`stagedCount > 0`).
     */
    private fun isFoodImpactCardAlwaysShownInDrawer(predicate: (showTopChrome: Boolean, stagedCount: Int) -> Boolean): Boolean =
        predicate(false, 0) && predicate(false, 1) && predicate(false, 3)

    /** DOSES-001, DOSES-008: a compound that is asked for opens with no amount, and nothing can be saved until one is typed. */
    @Test
    fun aCompoundOpensWithoutAnAmountAndTheUsualOneStandsBesideTheField() {
        val receipts = CopyOnWriteArrayList<UndoableCommitReceipt>()
        compose.setContent {
            GooseTheme {
                GooseCaptureDeck(
                    selectedDate = logicalDayNow(ZoneOffset.UTC),
                    initialMode = CaptureMode.Dose,
                    initialCompoundId = "caffeine",
                    isSample = true,
                    onDismiss = {},
                    onCommitted = { receipts += it },
                    zone = ZoneOffset.UTC,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Enter an amount").assertIsNotEnabled()
        compose.onNodeWithText("Usual in Goose").assertExists()

        compose.onNodeWithTag("log.amount").performTextReplacement("100")
        compose.waitForIdle()
        compose.onNodeWithText("Log 100 mg").assertIsEnabled()

        // A pane opens in the sheet's place and goes back to it.
        compose.onNodeWithText("Note and more").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Release").assertExists()
        compose.onNode(hasContentDescription("Back")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Log 100 mg").assertIsEnabled()
        assertEquals("Nothing is saved from a pane", 0, receipts.size)
    }

    /** DOSES-001, DOSES-003: one stray tap on Log saves nothing, and a compound is found by its everyday name. */
    @Test
    fun logDoseOpensWithNoCompoundAndSaveOffUntilOneIsPicked() {
        compose.setContent {
            GooseTheme {
                GooseCaptureDeck(
                    selectedDate = logicalDayNow(ZoneOffset.UTC),
                    initialMode = CaptureMode.Dose,
                    isSample = true,
                    onDismiss = {},
                    onCommitted = {},
                    zone = ZoneOffset.UTC,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Choose a compound").assertIsNotEnabled()

        val search = hasSetTextAction() and !hasTestTag("log.amount")
        compose.onNode(search).performTextReplacement("no such thing")
        compose.waitForIdle()
        compose.onNodeWithText("No compound by that name").assertExists()
        compose.onNode(search).performTextReplacement("coffee")
        compose.waitForIdle()
        compose.onAllNodesWithText("Caffeine").onFirst().performScrollTo().performClick()
        compose.waitForIdle()
        // Nobody said how much, in which unit or which way: a suggestion of the library is no answer.
        compose.onNodeWithText("Enter an amount").assertIsNotEnabled()
        compose.onNodeWithText("Oral is usual in Goose").assertExists()
    }

    @Test
    @Config(shadows = [CaptureMealCore::class, CaptureUnavailableHealthConnect::class])
    fun foodDrawerV2KeepsImpactCardVisibleWhenStagingPreservesTrayAcrossModesAndDismissNeverCommits() {
        CaptureMealCore.entries.clear()
        val today = logicalDayNow()
        var dismissed = false
        val receipts = CopyOnWriteArrayList<UndoableCommitReceipt>()
        compose.setContent {
            GooseTheme {
                GooseCaptureDeck(
                    selectedDate = today,
                    initialMode = CaptureMode.Food,
                    onDismiss = { dismissed = true },
                    onCommitted = { receipts += it },
                    zone = ZoneOffset.UTC,
                )
            }
        }
        compose.waitForIdle()

        // Impact card visible at 0 staged items
        compose.onNodeWithTag(FOOD_TARGET_IMPACT_V2_TAG).assertIsDisplayed()
        compose.onNodeWithTag("food-capture-methods").assertIsDisplayed()

        // In-suite negative control: legacy `showTopChrome || stagedCount == 0` hid the impact card on staging!
        assertTrue(isFoodImpactCardAlwaysShownInDrawer { _, _ -> true })
        assertFalse(
            "Negative control must reject legacy predicate that hid Food target impact once items were staged",
            isFoodImpactCardAlwaysShownInDrawer { showTopChrome, stagedCount -> showTopChrome || stagedCount == 0 },
        )

        // Search and stage 1 food item
        compose.onNode(hasContentDescription("Search foods")).performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextReplacement("Rice")
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodes(hasText("Rice") and !hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasContentDescription("Add Rice")).performClick()
        compose.waitForIdle()

        // Impact card MUST STILL BE DISPLAYED alongside TRAY · 1, and quick-action pills clear stationary tray by >= 8 dp (#3)!
        compose.onNodeWithTag(FOOD_TARGET_IMPACT_V2_TAG).assertIsDisplayed()
        compose.onNodeWithText("TRAY · 1").assertIsDisplayed()
        compose.onNodeWithTag(CAPTURE_LOG_TAG).assertIsDisplayed().assertHeightIsEqualTo(52.dp)
        val methodsBounds = compose.onNodeWithTag("food-capture-methods").assertIsDisplayed().getUnclippedBoundsInRoot()
        val foodTrayBounds = compose.onNodeWithTag(CAPTURE_LOG_TAG).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Food quick-action pills ($methodsBounds) must clear stationary tray ($foodTrayBounds) by >= 8 dp",
            clearsStationaryTrayWithBreathingRoom(methodsBounds, foodTrayBounds, minGapDp = 8f),
        )
        // In-suite negative control: baseline s24v2-05 sliced bottom edge (row.bottom=810dp vs tray.top=789dp) MUST fail!
        val slicedMethods = DpRect(left = 16.dp, top = 772.dp, right = 396.dp, bottom = 810.dp)
        val foodStationaryTray = DpRect(left = 0.dp, top = 789.dp, right = 412.dp, bottom = 915.dp)
        assertFalse(
            "Negative control must reject quick-action pills sliced by stationary tray",
            clearsStationaryTrayWithBreathingRoom(slicedMethods, foodStationaryTray, minGapDp = 8f),
        )

        // Switch Food -> Dose -> Food: staged item preserved!
        compose.onNodeWithText("Dose").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("All compounds").assertExists()

        compose.onNodeWithText("Food").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FOOD_TARGET_IMPACT_V2_TAG).assertIsDisplayed()
        compose.onNodeWithText("TRAY · 1").assertIsDisplayed()

        // Close asks discard confirmation and never commits
        compose.onNode(hasContentDescription("Close")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Discard draft").performClick()
        compose.waitForIdle()
        assertTrue(dismissed)
        assertEquals(0, receipts.size)
        assertEquals(0, CaptureMealCore.entries.size)
    }
}
