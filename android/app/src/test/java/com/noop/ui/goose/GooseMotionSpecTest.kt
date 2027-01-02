package com.noop.ui.goose

import android.app.Application
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.Level
import com.noop.ui.designsystem.detent
import com.noop.ui.designsystem.drillTransition
import com.noop.ui.designsystem.goosePressScale
import com.noop.ui.designsystem.resolve
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseMotionSpecTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    @After fun restoreClock() {
        compose.mainClock.autoAdvance = true
    }

    @Test fun motionSpecsStayNoBouncy() {
        assertEquals(0.97f, GooseMotion.PRESS_SCALE, 0.0001f)
        assertNotNull(GooseMotion.coreRise)
        assertNotNull(GooseMotion.coreFade)
        assertNotNull(GooseMotion.corePush)
    }

    @Test fun motionKeepsTheTwoEntryPointsWithoutPushScale() {
        // 1. Entry point 1 & 2: drillTransition + detent under standard vs reduced motion without push scale.
        val pushMid = GooseMotion.resolve(Level.L1, reduced = false, progress = 0.5f)
        assertEquals("Drill push transition must never apply scale", 1.0f, pushMid.scale, 1e-4f)
        assertTrue("Standard drill push translates horizontally while in flight", pushMid.translationDp > 0f)
        assertFalse(pushMid.complete)

        val pushSettled = GooseMotion.resolve(Level.L1, reduced = false, progress = 1.0f)
        assertEquals(1.0f, pushSettled.scale, 1e-4f)
        assertEquals(0.0f, pushSettled.translationDp, 1e-4f)
        assertTrue(pushSettled.complete)

        val reducedPush = GooseMotion.resolve(Level.L1, reduced = true, progress = 0.35f)
        assertEquals("Reduced motion snaps immediately with 0ms duration", 0, reducedPush.durationMs)
        assertEquals(0.0f, reducedPush.translationDp, 1e-4f)
        assertEquals(1.0f, reducedPush.scale, 1e-4f)
        assertTrue(reducedPush.complete)

        assertTrue(GooseMotion.detent(previous = 10L, next = 11L, elapsedMs = 55L, enabled = true))
        assertFalse(GooseMotion.detent(previous = 10L, next = 11L, elapsedMs = 54L, enabled = true))
        assertFalse(GooseMotion.detent(previous = 10L, next = 10L, elapsedMs = 90L, enabled = true))
        assertFalse(GooseMotion.detent(previous = 10L, next = 11L, elapsedMs = 90L, enabled = false))

        // 2. Mount real AnimatedContent with GooseMotion.drillTransition(isPush) + press control with manual clock stepping.
        compose.mainClock.autoAdvance = false
        var depth by mutableStateOf(0)
        val mounted = mutableSetOf<Int>()

        compose.setContent {
            GooseTheme {
                Box {
                    AnimatedContent(
                        targetState = depth,
                        transitionSpec = { GooseMotion.drillTransition(isPush = targetState > initialState) },
                        label = "drill",
                    ) { page ->
                        DisposableEffect(page) {
                            mounted.add(page)
                            onDispose { mounted.remove(page) }
                        }
                        Box(Modifier.size(200.dp, 120.dp).testTag("drill_page_$page")) {
                            Text("Route depth $page")
                        }
                    }
                    Box(
                        Modifier
                            .size(120.dp, 48.dp)
                            .goosePressScale(enabled = true)
                            .testTag("press_target"),
                    )
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        val initialSize = compose.onNodeWithTag("drill_page_0").fetchSemanticsNode().size
        // With auto-advance off, deliver the snapshot and wait for the entering content
        // before measuring elapsed transition time. Both pages must coexist mid-push.
        fun startTransition(target: Int) {
            compose.runOnIdle {
                depth = target
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 500L) { target in mounted }
            compose.waitForIdle()
        }
        startTransition(1)
        compose.mainClock.advanceTimeBy(90L)
        compose.waitForIdle()
        compose.onNodeWithTag("drill_page_0").assertExists()
        // Mid-transition pushed route already keeps unscaled layout size (no scaleIn distortion).
        assertEquals(initialSize, compose.onNodeWithTag("drill_page_1").fetchSemanticsNode().size)

        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        compose.onNodeWithText("Route depth 1").assertIsDisplayed()
        compose.onNodeWithTag("drill_page_0").assertDoesNotExist()
        assertEquals(initialSize, compose.onNodeWithTag("drill_page_1").fetchSemanticsNode().size)

        // Pop back to depth 0 via drillTransition(isPush = false) and verify settled geometry matches original bounds.
        startTransition(0)
        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        compose.onNodeWithText("Route depth 0").assertIsDisplayed()
        compose.onNodeWithTag("drill_page_1").assertDoesNotExist()
        assertEquals(initialSize, compose.onNodeWithTag("drill_page_0").fetchSemanticsNode().size)

        // Negative control: supported Level.L3 press effect exhibits legitimate transient scale (< 1.0f) before settling to 1.0f.
        val transientPress = GooseMotion.resolve(Level.L3, reduced = false, progress = 1.0f)
        assertEquals(GooseMotion.PRESS_SCALE, transientPress.scale, 1e-4f)
        assertTrue(transientPress.scale < 1.0f)
        val releasedPress = GooseMotion.resolve(Level.L3, reduced = false, progress = 0.0f)
        assertEquals(1.0f, releasedPress.scale, 1e-4f)

        compose.onNodeWithTag("press_target").performTouchInput { down(Offset(20f, 20f)) }
        compose.mainClock.advanceTimeBy(120L)
        compose.onNodeWithTag("press_target").performTouchInput { up() }
        compose.mainClock.advanceTimeBy(200L)
        compose.waitForIdle()
    }
}
