package com.noop.ui.designsystem.components

import android.app.Application
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** Typed work is lost when a sheet closes by itself, and a record is lost when one Undo runs twice. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w375dp-h667dp-xhdpi")
class GooseSheetAsksTest {
    init {
        // The Compose 1.6 test rule waits for pending global writes before installing its frame clock.
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private var asks by mutableStateOf(false)
    private var dismissed = 0
    private var discarded = 0

    private val question = GooseSheetQuestion(
        title = "Close without logging?",
        sentences = listOf("Nothing was logged."),
        buttons = listOf(
            GooseSheetButton(GooseAction("Discard dose") { discarded++ }, GooseButtonKind.Destructive),
            GooseSheetButton(GooseAction("Keep editing") { asks = false }, GooseButtonKind.Main),
        ),
    )

    private fun swipeDown() = compose.onAllNodes(isRoot()).onLast()
        .performTouchInput { swipe(Offset(centerX, height * .3f), Offset(centerX, height * .9f), durationMillis = 200) }

    private fun tapOutside() = compose.onAllNodes(isRoot()).onLast().performTouchInput { click(Offset(centerX, 1f)) }

    private fun systemBack() = compose.runOnUiThread {
        (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
    }

    /** Past the moment in which a second tap is ignored. */
    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500L)
        compose.waitForIdle()
    }

    @Test
    fun everyWayOfClosingAsksAndTheSafeAnswerKeepsWhatWasTyped() {
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                GooseSheet(
                    title = "Log",
                    dismiss = { dismissed++; asks = true },
                    footer = {
                        GooseSheetFooter(
                            lines = listOf("120 mg Caffeine, oral, now"),
                            buttons = listOf(GooseSheetButton(GooseAction("Log 120 mg") {}, GooseButtonKind.Main)),
                        )
                    },
                    question = question.takeIf { asks },
                ) { GooseText("120 mg", GooseType.Body) }
            }
        }
        val ways = listOf(
            { compose.onNodeWithContentDescription("Close").performClick(); Unit },
            { swipeDown(); Unit },
            { tapOutside(); Unit },
            { systemBack() },
        )
        ways.forEachIndexed { index, close ->
            close()
            settle()
            assertEquals("way $index asks once", index + 1, dismissed)
            compose.onNodeWithText(question.title).assertIsDisplayed()

            compose.onNodeWithText("Keep editing").performClick()
            settle()
            compose.onNodeWithText("120 mg").assertIsDisplayed()
        }
        // The same ways while it asks: the safe answer, and never the other one. Close is under the question then.
        for (close in ways.drop(1)) {
            compose.runOnIdle { asks = true }
            settle()
            close()
            settle()
            assertEquals(false, asks)
        }
        assertEquals(ways.size, dismissed)
        assertEquals(0, discarded)
    }

    @Test
    fun twoTapsOnUndoRunItOnce() {
        var fromNotice by mutableIntStateOf(0)
        val fromList = mutableListOf<String>()
        var page by mutableStateOf("notice")
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                if (page == "notice") GooseNotice(title = "Took 2 doses at 21:35", gone = {}, undo = GooseAction("Undo") { fromNotice++ })
                else GooseUndoList(listOf(GooseUndoItem("take", "Took 2 doses", "21:35", 15)), undo = { fromList.add(it) })
            }
        }
        repeat(2) { compose.onNodeWithText("Undo", useUnmergedTree = true).performClick() }
        assertEquals(1, fromNotice)
        compose.runOnIdle { page = "list" }
        repeat(2) { compose.onNodeWithContentDescription("Undo Took 2 doses", useUnmergedTree = true).performClick() }
        assertEquals(listOf("take"), fromList)
    }
}
