package com.noop.ui.designsystem

import android.app.Application
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.corebridge.DiagnosticsAdapter
import com.noop.ui.BluetoothControl
import com.noop.ui.BluetoothGate
import com.noop.ui.BluetoothSafetyPage
import com.noop.ui.DiagnosticsPage
import com.noop.ui.DiagnosticsPageIntent
import com.noop.ui.DiagnosticsRead
import com.noop.ui.MotionPage
import com.noop.ui.MotionPageIntent
import com.noop.ui.SetupRead
import com.noop.ui.SetupSource
import com.noop.ui.designsystem.components.GooseDialFace
import com.noop.ui.designsystem.components.gooseDialDrag
import com.noop.ui.device.SetupContent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** TODAY-024: a finger that sets off up or down on the dial scrolls the page; one that sets off sideways scrubs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseSpacetimeDialScrollTest {
    @get:Rule val compose = createComposeRule()

    @Test fun anUpwardSwipeFromAnywhereOnTheDialScrollsThePage() {
        val page = ScrollState(0)
        val hours = mutableListOf<Float?>()
        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxWidth().verticalScroll(page)) {
                    Box(Modifier.size(280.dp).testTag("dial").gooseDialDrag("d") { angle ->
                        hours += angle?.let { ((it / 15.0 + 12.0) % 24.0).toFloat() }
                    }) {
                        GooseDialFace(arcs = emptyList())
                    }
                    Spacer(Modifier.height(3_000.dp))
                }
            }
        }
        // The middle, the left and right of the ring, and its top.
        for (x in listOf(.5f, .06f, .94f)) {
            val before = compose.runOnIdle { page.value }
            compose.onNodeWithTag("dial").performTouchInput {
                swipe(Offset(width * x, height * .6f), Offset(width * x, height * .6f - 60f), durationMillis = 200)
            }
            compose.runOnIdle { assertTrue("a swipe at $x scrolled the page", page.value > before) }
        }
        compose.runOnIdle { assertEquals("the dial took none of them", emptyList<Float?>(), hours) }

        compose.runOnIdle { page.dispatchRawDelta(-10_000f) }
        compose.onNodeWithTag("dial").performTouchInput {
            swipe(Offset(width * .35f, height * .06f), Offset(width * .65f, height * .06f), durationMillis = 200)
        }
        compose.runOnIdle {
            assertTrue("a sideways drag reads out times", hours.filterNotNull().isNotEmpty())
            assertEquals("and lets go on release", null, hours.last())
        }
    }

    @Test fun setupScrollsAcrossSourceRowsWithoutSelectingOne() {
        val read = SetupRead(
            title = "Get started", subtitle = "Choose a source",
            sources = List(12) { SetupSource("$it", "Source $it", "Readings", true, "source.$it") },
            version = "1", checked = false, consent = "Consent", skip = "Skip", terms = "Terms",
            disclaimer = "Local", notice = null, points = emptyList(), attest = "", statements = emptyList(), footer = "",
        )
        var taps = 0
        compose.setContent {
            GooseTheme { Box(Modifier.height(475.dp)) { SetupContent(read) { taps++ } } }
        }
        val before = compose.onNodeWithTag("source.0").fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithTag("source.0").performTouchInput {
            swipe(Offset(width * .5f, height * .9f), Offset(width * .5f, height * .1f), durationMillis = 200)
        }
        val after = compose.onNodeWithTag("source.0").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Setup moved up", after < before)
        compose.runOnIdle { assertEquals(0, taps) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
class DiagnosticsPageTest {
    @get:Rule val compose = createComposeRule()

    private val ready = DiagnosticsAdapter.Query(
        sample = false, current = true, permission = true, connected = true, encrypted = true,
        mg = true, consent = true, historyBlocked = false, ecgBusy = false, active = false,
        pending = false, ownsSession = false, rateHz = null,
    )

    @Test fun offlineEcgArchiveNavigationNeverRequestsRecording() {
        val capability = DiagnosticsAdapter.diagnostics(ready.copy(connected = false, permission = false))
        assertFalse(capability.start)
        val events = mutableListOf<DiagnosticsPageIntent>()
        compose.setContent {
            GooseTheme {
                DiagnosticsPage(DiagnosticsRead(sample = false, archive = capability.archive)) { events += it }
            }
        }
        compose.onNodeWithText("ECG recordings").performClick()
        compose.runOnIdle { assertEquals(listOf(DiagnosticsPageIntent.Archive), events) }
    }

    @Test fun missingSignalAndUnavailableSensorAreNotAZeroRateOrAStart() {
        val unavailable = DiagnosticsAdapter.diagnostics(ready.copy(mg = false))
        compose.setContent {
            GooseTheme {
                MotionPage(DiagnosticsRead(sample = false, motionAllowed = true, rateHz = unavailable.rateHz,
                    motionRefusal = unavailable.refusal)) { error("Unexpected $it") }
            }
        }
        compose.onNodeWithText("Arrival rate · Not measured").assertExists()
        compose.onNodeWithTag("motion.record").assertIsNotEnabled()
    }

    @Test fun sampleHidesStaleArchiveGatesAndLiveReadings() {
        val stale = DiagnosticsRead(sample = true, archive = true, rateHz = 95, canStop = true,
            gates = listOf(BluetoothGate(BluetoothControl.Writes, "Settings", "Writes", "Persistent", true)))
        compose.setContent {
            GooseTheme {
                Column {
                    DiagnosticsPage(stale) { error("Unexpected $it") }
                    BluetoothSafetyPage(stale) { error("Unexpected $it") }
                    MotionPage(stale) { error("Unexpected $it") }
                }
            }
        }
        compose.onNodeWithText("ECG recordings").assertDoesNotExist()
        compose.onNodeWithText("Writes").assertDoesNotExist()
        compose.onNodeWithText("Arrival rate · 95 Hz").assertDoesNotExist()
        compose.onNodeWithTag("motion.stop").assertDoesNotExist()
    }

    @Test fun pendingStopSurvivesDenialButNeverTargetsAnotherDevice() {
        val waiting = ready.copy(active = false, pending = true, ownsSession = true, connected = false,
            consent = false, permission = false, rateHz = 99)
        val read = DiagnosticsAdapter.diagnostics(waiting)
        assertTrue(read.stop)
        assertFalse(read.start)
        assertEquals(null, read.rateHz)
        val actions = mutableListOf<MotionPageIntent>()
        compose.setContent {
            GooseTheme {
                MotionPage(DiagnosticsRead(false, motionRefusal = read.refusal, canStop = read.stop)) { actions += it }
            }
        }
        compose.onNodeWithTag("motion.stop").performClick()
        compose.runOnIdle { assertEquals(listOf(MotionPageIntent.Stop), actions) }
        for (stale in listOf(waiting.copy(ownsSession = false), waiting.copy(current = false), waiting.copy(sample = true))) {
            assertFalse(DiagnosticsAdapter.diagnostics(stale).stop)
        }
    }

    @Test fun reconnectCannotRestartUntilEveryGateIsReady() {
        for (blocked in listOf(
            ready.copy(sample = true), ready.copy(current = false), ready.copy(permission = false),
            ready.copy(connected = false), ready.copy(encrypted = false), ready.copy(mg = false),
            ready.copy(consent = false), ready.copy(historyBlocked = true), ready.copy(ecgBusy = true),
            ready.copy(active = true), ready.copy(pending = true),
        )) assertFalse(DiagnosticsAdapter.diagnostics(blocked).start)
        assertTrue(DiagnosticsAdapter.diagnostics(ready).start)
        assertFalse(DiagnosticsAdapter.diagnostics(ready.copy(sample = true)).archive)
    }

    @Test fun dismissalCancelsOnlyItsOwnUnfinishedStart() {
        fun cancel(token: Long? = 1L, sameDevice: Boolean = true, current: Boolean = true,
                   active: Boolean = true, pending: Boolean = false, started: Boolean = false) =
            DiagnosticsAdapter.cancelOnDismiss(token, 1L, sameDevice, current, active, pending, started)
        assertTrue(cancel())
        assertFalse(cancel(token = null))
        assertFalse(cancel(token = 2L))
        assertFalse(cancel(sameDevice = false))
        assertFalse(cancel(active = false))
        assertFalse(cancel(pending = true))
        assertFalse(cancel(started = true))
        assertTrue(cancel(started = true, current = false))
    }
}
