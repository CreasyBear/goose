package com.noop.ui.goose.twin

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.prefs.NoopPrefs
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.MainActivity
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.twin.*
import java.io.File
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GoosePondWindowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val scene get() = compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove")
    private var initialTwinOptIn = false
    private var minuteOfDay by mutableStateOf(9 * 60)
    private val directPortals = mutableListOf<QuipPortal>()

    @After fun restoreOptIn() {
        compose.runOnUiThread { NoopPrefs.setGooseTwinEnabled(compose.activity, initialTwinOptIn) }
    }

    @Test fun sceneFillsDialogAndHudStaysInsideSafeDrawing() {
        openFromPorthole()
        assertWindowAndHudBounds()
        captureModesIfRequested("portrait")
        compose.onNodeWithContentDescription("Weather").performTouchInput { click() }
        compose.onNodeWithContentDescription("Weather").assert(
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Breeze"),
        )
        compose.onNodeWithContentDescription("Inspect").performTouchInput { click() }
        compose.onNodeWithContentDescription("1-bit mode").assertExists()
        compose.onNodeWithText("Campfire", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("Cozy Campfire & Hammock").assertExists()
        compose.onNodeWithContentDescription("Weather").performTouchInput { click() }
        compose.onNodeWithText("Cozy Campfire & Hammock").assertExists()
        pressBack()
        compose.onNodeWithContentDescription("1-bit mode").assertDoesNotExist()
        scene.assertExists()
        pressBack()
        scene.assertDoesNotExist()
    }

    @Test fun rotatingKeepsInspectAndCloseDisposesPond() {
        openFromPorthole()
        compose.onNodeWithContentDescription("Inspect").performClick()
        val before = decorBounds().first
        val landscape = before.height() > before.width()
        compose.runOnUiThread {
            compose.activity.requestedOrientation =
                if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        compose.waitUntil(timeoutMillis = 10_000) {
            val orientation = compose.activity.resources.configuration.orientation
            (orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) == landscape
        }
        scene.assertExists()
        compose.onNodeWithContentDescription("1-bit mode").assertExists()
        val after = assertWindowAndHudBounds()
        assertTrue((after.width() > after.height()) == landscape)
        captureModesIfRequested("landscape")
        compose.onNodeWithContentDescription("Close Pocket Pond").performTouchInput { click() }
        scene.assertDoesNotExist()
    }

    @Test fun foregroundReturnKeepsThePondOpen() {
        openFromPorthole()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        scene.assertExists()
        assertWindowAndHudBounds()
    }

    @Test fun landmarkPortalsCloseThePondAndDispatchOnce() {
        installPorthole()
        TwinPortalNavBus.consume()
        for (id in PondLandmarkId.entries) {
            openPorthole()
            compose.onNodeWithContentDescription("Inspect").performClick()
            compose.onNodeWithText(id.shortLabel, substring = true).performScrollTo().performClick()
            compose.onNodeWithText(id.portalBadgeLabel).performScrollTo().performClick()
            scene.assertDoesNotExist()
            if (id.portal == QuipPortal.RECOVERY_DETAIL) {
                assertEquals(listOf(id.portal), directPortals)
            } else {
                assertEquals(id.portal, TwinPortalNavBus.consume())
                assertEquals(null, TwinPortalNavBus.consume())
            }
        }
    }

    private fun captureModesIfRequested(orientation: String) {
        val run = InstrumentationRegistry.getArguments().getString("pondCapture") ?: return
        val inspect = compose.onNodeWithContentDescription("Inspect")
        val weather = compose.onNodeWithContentDescription("Weather")
        val wasInspectOpen = compose.onAllNodesWithContentDescription("1-bit mode").fetchSemanticsNodes().isNotEmpty()
        if (wasInspectOpen) inspect.performClick()
        capture("$run-$orientation-day")
        compose.runOnIdle { minuteOfDay = 23 * 60 }
        capture("$run-$orientation-night")
        compose.runOnIdle { minuteOfDay = 9 * 60 }
        awaitRasterFrame().recycle()
        inspect.performClick()
        compose.onNodeWithContentDescription("1-bit mode").performClick()
        inspect.performClick()
        capture("$run-$orientation-mono", waitForRaster = false)
        inspect.performClick()
        compose.onNodeWithContentDescription("1-bit mode").performClick()
        inspect.performClick()
        repeat(2) { weather.performClick() }
        capture("$run-$orientation-rain")
        weather.performClick()
        if (wasInspectOpen) inspect.performClick()
    }

    private fun capture(name: String, waitForRaster: Boolean = true) {
        val bitmap = if (waitForRaster) awaitRasterFrame() else screenshot()
        try {
            File(compose.activity.cacheDir, "pond-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun screenshot(): Bitmap {
        compose.waitForIdle()
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
    }

    private fun awaitRasterFrame(): Bitmap {
        var found: Bitmap? = null
        compose.waitUntil(timeoutMillis = 5_000) {
            val bitmap = screenshot()
            // The far-left bank is flat in the placeholder and stippled once the async raster arrives.
            val top = bitmap.height * 7 / 10
            val ink = bitmap.getPixel(12, top)
            val hasStipple = (top until top + 32).any { row ->
                (12..43).any { column -> bitmap.getPixel(column, row) != ink }
            }
            if (hasStipple) found = bitmap else bitmap.recycle()
            hasStipple
        }
        return requireNotNull(found)
    }

    private fun openFromPorthole() {
        installPorthole()
        openPorthole()
    }

    private fun installPorthole() {
        val day = LocalDate.of(2026, 1, 2)
        compose.runOnUiThread {
            initialTwinOptIn = NoopPrefs.gooseTwinEnabled(compose.activity)
            NoopPrefs.setGooseTwinEnabled(compose.activity, true)
            compose.activity.setContent {
                GooseTheme {
                    val snapshot = GooseTwinSignalSnapshot(
                        1000L, 1767344400L, day.toString(), minuteOfDay, chargePct = 72.0,
                    )
                    val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snapshot).plan
                    var open by remember { mutableStateOf(false) }
                    var mono by remember { mutableStateOf(false) }
                    if (NoopPrefs.gooseTwinEnabled(compose.activity)) {
                        Box(Modifier.size(196.dp)) {
                            GooseTwinDialAperture(
                                plan, "Charge", "72%", "High", mono, 0, false, rememberLazyListState(), {}, {},
                                isModalOccluded = open, onOpenPond = { open = true },
                            )
                        }
                    }
                    if (open) {
                        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
                        GoosePondWorldOverlay(
                            day, snapshot, plan, GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX,
                            emptyList(), mono, { mono = !mono },
                            onNavigatePortal = { portal ->
                                dispatchPondPortalNavigation(portal, { open = false },
                                    { directPortals += QuipPortal.RECOVERY_DETAIL }, {}, {})
                            },
                            onDismiss = { open = false },
                        )
                    }
                }
            }
        }
    }

    private fun openPorthole() {
        compose.onNodeWithContentDescription("Silly Goose biometric twin", substring = true)
            .performTouchInput { longClick() }
        scene.assertExists()
    }

    private fun assertWindowAndHudBounds(): Rect {
        val (decor, insets) = decorBounds()
        if (Build.VERSION.SDK_INT >= 30) {
            val window = compose.activity.windowManager.currentWindowMetrics.bounds
            assertEquals(window, decor)
            assertEquals(0, decor.left)
            assertEquals(0, decor.top)
        } else {
            println("Pocket Pond API ${Build.VERSION.SDK_INT} decor $decor, insets $insets")
        }
        val bounds = scene.fetchSemanticsNode().boundsInRoot
        assertEquals(0f, bounds.left, 0f)
        assertEquals(0f, bounds.top, 0f)
        assertEquals(decor.width().toFloat(), bounds.width, 0f)
        assertEquals(decor.height().toFloat(), bounds.height, 0f)
        val minTouch = with(compose.density) { 48.dp.toPx() }
        for (name in listOf("Close Pocket Pond", "Feed", "Honk", "Weather", "Inspect")) {
            val target = compose.onNodeWithContentDescription(name).fetchSemanticsNode().boundsInRoot
            assertTrue("$name lies inside safe drawing: $target", target.left >= insets.left &&
                target.top >= insets.top && target.right <= bounds.right - insets.right &&
                target.bottom <= bounds.bottom - insets.bottom)
            assertTrue("$name touch target: $target", target.width >= minTouch - 0.5f &&
                target.height >= minTouch - 0.5f)
        }
        return decor
    }

    private fun decorBounds(): Pair<Rect, Insets> {
        var measured: Pair<Rect, Insets>? = null
        onView(isRoot()).inRoot(isDialog()).check { root: View?, missing ->
            if (missing != null) throw missing
            val view = requireNotNull(root)
            val xy = IntArray(2)
            view.getLocationOnScreen(xy)
            val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            val insets = requireNotNull(ViewCompat.getRootWindowInsets(view)).getInsets(types)
            measured = Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height) to insets
        }
        return requireNotNull(measured)
    }
}
