package com.noop.ui.trends

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.noop.ui.AppViewModel
import com.noop.ui.ArrivalTestApplication
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.today.GooseSampleSandbox
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = ArrivalTestApplication::class, qualifiers = "en-rUS-w320dp-h568dp-xhdpi")
class TrendsDeltasAccessTest {
    init { Snapshot.sendApplyNotifications() }

    private val ui = createAndroidComposeRule<ComponentActivity>()
    private var sandbox: GooseSampleSandbox? = null
    private val session = object : ExternalResource() {
        override fun after() {
            runBlocking { sandbox?.exit() }
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(session).around(ui)

    @Test fun changeWindowsClearSystemBarsAndBackReturnsTo90Days() = checkWindows(1f)

    @Test fun enlargedChangeWindowsClearSystemBarsAndBackReturnsTo90Days() = checkWindows(2f)

    private fun checkWindows(scale: Float) {
        val day = LocalDate.of(2026, 12, 22)
        val vm = ViewModelProvider(ui.activity)[AppViewModel::class.java]
        sandbox = vm.sampleSandbox
        runBlocking { vm.sampleSandbox.enter(day) }
        val router = GooseRouter(initialEpochDay = day.toEpochDay())
        router.openTrends(SpacetimeTrendWindow.D90)
        router.push(GooseRoute.DeltasDetail)
        lateinit var view: View
        var parentInset by mutableStateOf(false)
        ui.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                GooseTheme {
                    Box(if (parentInset) Modifier.safeDrawingPadding() else Modifier) {
                        if (router.topRoute == GooseRoute.DeltasDetail) {
                            TrendsDeltasDetailScreen(day, vm, onBack = { router.pop() })
                        }
                    }
                }
            }
        }
        ui.runOnIdle {
            val top = with(ui.density) { 32.dp.roundToPx() }
            val bottom = with(ui.density) { 24.dp.roundToPx() }
            view.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, top, 0, 0))
                .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, bottom))
                .setVisible(WindowInsets.Type.systemBars(), true).build())
        }
        val back = ui.onNodeWithContentDescription("Back")
        val list = ui.onNode(hasScrollToIndexAction())
        val bar = back.assertIsDisplayed().getUnclippedBoundsInRoot()
        val viewport = list.getUnclippedBoundsInRoot()
        assertTrue("Back overlaps the status bar at $bar", bar.top >= 32.dp)
        assertEquals(ui.onRoot().getUnclippedBoundsInRoot().bottom - 24.dp, viewport.bottom)
        ui.runOnIdle { parentInset = true }
        assertEquals(bar, back.getUnclippedBoundsInRoot())
        assertEquals(viewport, list.getUnclippedBoundsInRoot())
        ui.runOnIdle { parentInset = false }

        ui.onNodeWithTag("door3_window_30").assertIsSelected()
        for (days in listOf(7, 30)) {
            list.performScrollToIndex(0)
            val option = ui.onNodeWithTag("door3_window_$days").assertIsDisplayed()
            option.performTouchInput { click() }
            option.assertIsSelected()
            val title = ui.onNodeWithContentDescription("$days-day change")
                .assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("Title overlaps system or content at $title",
                title.top >= 32.dp && title.bottom <= list.getUnclippedBoundsInRoot().top)
            ui.waitUntil(10_000L) {
                ui.onAllNodesWithText("→", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            val footer = ui.onNodeWithText("Rest, sick and unfinished days are left out.")
            val before = footer.getUnclippedBoundsInRoot().bottom
            footer.performScrollTo().assertIsDisplayed()
            val after = footer.getUnclippedBoundsInRoot().bottom
            if (days == 30) assertTrue("The full comparison should scroll", after < before)
            assertTrue("Footer reaches under the navigation bar", after <= viewport.bottom)
        }
        back.performTouchInput { click() }
        ui.onNodeWithTag(TRENDS_DELTAS_SCREEN_TAG).assertDoesNotExist()
        ui.runOnIdle {
            assertNull(router.topRoute)
            assertEquals(GooseDoor.Trends, router.door)
            assertEquals(SpacetimeTrendWindow.D90, router.trendsWindow)
            assertEquals(day.toEpochDay(), router.selectedEpochDay)
        }
    }
}
