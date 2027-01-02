package com.noop.ui.goose

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.noop.ui.RetainedDoorLifecycle
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What two pages both hold, such as the strap's live heart rate, is not let go between them. If the page that goes stopped
 * first, the strap would be told to stop its stream and to start it again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RetainedDoorLifecycleTest {
    @get:Rule val compose = createComposeRule()

    private val events = mutableListOf<String>()
    private val app = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }
    private var shown by mutableStateOf("live")
    private var mounted by mutableStateOf(listOf("live", "breathe"))

    @Composable
    private fun Page(name: String) = RetainedDoorLifecycle(active = shown == name) { Recorded(name) }

    @Composable
    private fun Recorded(name: String) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) events += "$name starts"
                if (event == Lifecycle.Event.ON_STOP) events += "$name stops"
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                events += "$name is gone"
            }
        }
    }

    private fun open() {
        compose.runOnUiThread { app.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides app) { for (name in mounted) key(name) { Page(name) } }
        }
        compose.waitForIdle()
        assertEquals(listOf("live starts"), events)
        events.clear()
    }

    @Test fun thePageThatComesStartsBeforeThePageThatGoesStops() {
        open()
        compose.runOnIdle { shown = "breathe" }
        compose.waitForIdle()
        assertEquals(listOf("breathe starts", "live stops"), events)
    }

    @Test fun leavingTheAppStopsAPageAtOnceAndComingBackStartsOnlyTheOneShown() {
        open()
        compose.runOnIdle { shown = "breathe" }
        compose.waitForIdle()
        events.clear()
        compose.runOnUiThread {
            app.lifecycle.currentState = Lifecycle.State.CREATED
            assertEquals(listOf("breathe stops"), events)
            app.lifecycle.currentState = Lifecycle.State.RESUMED
            assertEquals(listOf("breathe stops", "breathe starts"), events)
        }
    }

    /** As in the shell: the tab is shown among the tabs, and the tabs together go under the page. */
    @Test fun aTabUnderAPushedPageStopsAfterThePageHasStarted() {
        shown = "tab"
        compose.runOnUiThread { app.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides app) {
                RetainedDoorLifecycle(active = shown == "tab") { RetainedDoorLifecycle(active = true) { Recorded("tab") } }
                Page("live")
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { shown = "live" }
        compose.waitForIdle()
        assertEquals(listOf("tab starts", "live starts", "tab stops"), events)
    }

    @Test fun aPageThatIsRemovedStopsBeforeItIsGone() {
        open()
        compose.runOnIdle { mounted = listOf("breathe") }
        compose.waitForIdle()
        assertEquals(listOf("live stops", "live is gone"), events)
    }
}
