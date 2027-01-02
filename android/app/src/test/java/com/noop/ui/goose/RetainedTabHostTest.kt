package com.noop.ui.goose

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.noop.ui.RetainedDoorHost
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.GooseDoor
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RetainedTabHostTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun visitedTabsRetainTheirCompositionAndOnlyTheActiveTabIsExposed() {
        var selected by mutableStateOf(GooseDoor.Today)
        val mounted = mutableMapOf<GooseDoor, Int>()
        val disposed = mutableListOf<GooseDoor>()
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                RetainedDoorHost(selected) { door ->
                    DisposableEffect(door) {
                        mounted[door] = mounted.getOrDefault(door, 0) + 1
                        onDispose { disposed.add(door) }
                    }
                    CoreText(door.label)
                }
            }
        }
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("Journal").assertDoesNotExist()
        compose.runOnIdle { selected = GooseDoor.Journal }
        compose.onNodeWithText("Journal").assertIsDisplayed()
        compose.onNodeWithText("Today").assertDoesNotExist()
        compose.runOnIdle { selected = GooseDoor.Today }
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(mapOf(GooseDoor.Today to 1, GooseDoor.Journal to 1), mounted)
            assertEquals(emptyList<GooseDoor>(), disposed)
        }
    }
}
