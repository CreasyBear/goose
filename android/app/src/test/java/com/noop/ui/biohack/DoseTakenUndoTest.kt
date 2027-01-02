package com.noop.ui.biohack

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.noop.ui.designsystem.GooseTheme
import com.noop.widget.DoseLoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R5-07 A1: the in-app Undo for a Taken logged outside the app follows the receipt. Once the widget or the notification
 * undoes the dose (the receipt is cleared), the next resume takes the bar away instead of leaving it up forever.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [com.noop.widget.WidgetLaunchShadow::class])
class DoseTakenUndoTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun anUndoOutsideTheAppClearsTheBarOnTheNextResume() {
        val ctx = compose.activity
        DoseLoopPrefs.saveReceipt(ctx, "receipt", System.currentTimeMillis())
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) { GooseTheme { DoseTakenUndo() } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("from the widget or notification", substring = true).assertExists()

        // Undo on the widget: the receipt goes while goose is in the background, then goose comes back.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        DoseLoopPrefs.clearReceipt(ctx)
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("from the widget or notification", substring = true).fetchSemanticsNodes().size)
    }
}
