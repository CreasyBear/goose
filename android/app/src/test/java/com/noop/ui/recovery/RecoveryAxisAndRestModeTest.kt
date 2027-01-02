package com.noop.ui.recovery

import android.app.Application
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.noop.ui.designsystem.GooseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecoveryAxisAndRestModeTest {

    @get:Rule val compose = createComposeRule()

    @Test
    fun thePlotNamesItsLinesAndItsRanges() {
        compose.setContent { GooseTheme { RecoveryContent(RecoveryPageFixture.page(), RecoveryActions()) } }
        compose.waitForIdle()
        for (range in listOf("7 nights", "14 nights", "30 nights", "90 nights")) compose.onNodeWithText(range).assertExists()
        compose.onNodeWithText("7 nights scored, average 72%").assertExists()
    }

    @Test
    fun aPastDayShowsRestModeAndSaysWhereItIsChanged() {
        val past = RecoveryPageFixture.page(rest = RecoverySwitch(isOn = true, change = null), today = RecoveryPageFixture.date.plusDays(1))
        compose.setContent { GooseTheme { RecoveryContent(past, RecoveryActions()) } }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Rest mode"))
        compose.onNodeWithText("It is turned on and off on the day itself", substring = true).assertExists()
    }

    @Test
    fun restModeSwitchShowsConciseDescriptionSubtitle() {
        compose.setContent {
            GooseTheme {
                GooseRestModeToggleContent(
                    active = false,
                    enabled = true,
                    failed = false,
                    onCheckedChange = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Rest mode").assertExists()
        compose.onNodeWithText("Pauses daily strain targets while resting or recovering").assertExists()
    }
}
