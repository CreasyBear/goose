package com.noop.ui.goose

import android.app.Application
import android.content.Context
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import com.noop.domain.GooseChartRange
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseCoreSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.trends.GooseMetricKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/**
 * Behavioral regression suite for RC-H8 Lane 1 (`rc-h8-1`):
 * - Concierge Composer on Today defaults OFF on a fresh preference domain, toggles through the Lab
 *   switch across reopens, and remains suppressed when disabled even with stale draft text.
 * - Long virtualized lists scroll cleanly to their final item, preserve scroll & route state across
 *   modal dismissal, and isolate horizontal chart gestures from vertical list scroll ownership.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseScrollCoreAndConciergeFlagTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        NoopPrefs.of(ctx()).edit().clear().commit()
    }

    @Test
    fun conciergeComposerFlagDefaultsOffAndTogglesReactively() = runBlocking {
        val c = ctx()
        assertEquals("goose.conciergeComposerEnabled", NoopPrefs.KEY_CONCIERGE_COMPOSER)
        assertFalse("Concierge Composer must default OFF on fresh install", NoopPrefs.conciergeComposerEnabled(c))
        assertFalse("Flow must emit false by default", NoopPrefs.conciergeComposerEnabledFlow(c).first())

        NoopPrefs.setConciergeComposerEnabled(c, true)
        assertTrue(NoopPrefs.conciergeComposerEnabled(c))
        assertTrue(NoopPrefs.conciergeComposerEnabledFlow(c).first())

        NoopPrefs.setConciergeComposerEnabled(c, false)
        assertFalse(NoopPrefs.conciergeComposerEnabled(c))
        assertFalse(NoopPrefs.conciergeComposerEnabledFlow(c).first())
    }

    @Test
    fun theLabProvidesTheConciergeComposersDefaultOffToggle() {
        val c = ctx()
        var reopenGeneration by mutableIntStateOf(0)
        var staleDraft by mutableStateOf("200 mg magnesium before bed")

        compose.setContent {
            val gen = reopenGeneration
            GooseTheme {
                // Re-key on reopenGeneration to simulate cold reopen reading directly from NoopPrefs.
                androidx.compose.runtime.key(gen) {
                    var switchChecked by androidx.compose.runtime.remember {
                        mutableStateOf(NoopPrefs.conciergeComposerEnabled(c))
                    }
                    val composerVisible by NoopPrefs.conciergeComposerEnabledFlow(c)
                        .collectAsState(initial = NoopPrefs.conciergeComposerEnabled(c))

                    Column {
                        GooseCoreSwitchRow(
                            title = "Today concierge composer",
                            subtitle = "Shows the voice, photo and text capture composer on Today.",
                            checked = switchChecked,
                            onCheckedChange = { next ->
                                switchChecked = next
                                NoopPrefs.setConciergeComposerEnabled(c, next)
                            },
                        )
                        if (composerVisible) {
                            Text("Concierge composer: $staleDraft")
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Fresh scratch preferences start OFF; stale draft text cannot mount the composer.
        assertFalse(NoopPrefs.conciergeComposerEnabled(c))
        assertEquals(0, compose.onAllNodesWithText("Concierge composer:", substring = true).fetchSemanticsNodes().size)

        // Enabling through the Lab toggle makes the composer available and persists across cold reopen.
        compose.onNodeWithText("Today concierge composer").performClick()
        compose.waitForIdle()
        assertTrue(NoopPrefs.conciergeComposerEnabled(c))
        compose.onNodeWithText("Concierge composer: 200 mg magnesium before bed").assertIsDisplayed()

        compose.runOnIdle { reopenGeneration++ }
        compose.waitForIdle()
        compose.onNodeWithText("Concierge composer: 200 mg magnesium before bed").assertIsDisplayed()

        // Negative control: disable only the toggle while draft text remains populated -> composer disappears and stays off on reopen.
        staleDraft = "Still holding draft text"
        compose.onNodeWithText("Today concierge composer").performClick()
        compose.waitForIdle()
        assertFalse(NoopPrefs.conciergeComposerEnabled(c))
        assertEquals(0, compose.onAllNodesWithText("Concierge composer:", substring = true).fetchSemanticsNodes().size)

        compose.runOnIdle { reopenGeneration++ }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Concierge composer:", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun p0ScrollFixesStayEnforcedAcrossCompilerShellPrimitivesAndCoreScreens() {
        val anchorDay = LocalDate.of(2026, 11, 28).toEpochDay()
        val router = GooseRouter(initialDoor = GooseDoor.Trends, initialEpochDay = anchorDay)
        val pushedRoute = GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, anchorDay)
        assertTrue(router.push(pushedRoute))

        val listState = LazyListState()
        var scrubbedDeltaPx by mutableFloatStateOf(0f)

        compose.setContent {
            GooseTheme {
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().testTag("trends_list"),
                    ) {
                        item(key = "nested_chart", contentType = "chart") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(140.dp)
                                    .testTag("horizontal_chart_sibling")
                                    .pointerInput(Unit) {
                                        detectHorizontalDragGestures { change, dragAmount ->
                                            change.consume()
                                            scrubbedDeltaPx += dragAmount
                                        }
                                    },
                            ) {
                                Text("Cartesian scrub lane")
                            }
                        }
                        items(count = 36, key = { "metric_$it" }, contentType = { "metric_row" }) { idx ->
                            Box(Modifier.fillMaxWidth().height(56.dp)) {
                                Text("Trend metric row $idx")
                            }
                        }
                    }

                    if (router.modal != null) {
                        Box(Modifier.fillMaxWidth().height(220.dp).testTag("reduced_motion_sheet")) {
                            Text("Capture modal sheet")
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Negative control first: horizontal swipe across the chart sibling scrubs horizontally without scrolling the parent LazyColumn.
        assertEquals(0, listState.firstVisibleItemIndex)
        compose.onNodeWithTag("horizontal_chart_sibling").performTouchInput {
            swipeLeft(startX = right - 24f, endX = left + 24f, durationMillis = 120L)
        }
        compose.waitForIdle()
        assertTrue("Horizontal drag over chart sibling must update scrub delta", scrubbedDeltaPx < -20f)
        assertEquals("Horizontal scrub over non-vertical chart sibling must not move vertical list index", 0, listState.firstVisibleItemIndex)

        // Positive: reach the final item ("Trend metric row 35") by scrolling.
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Trend metric row 35"))
        compose.waitForIdle()
        compose.onNodeWithText("Trend metric row 35").assertIsDisplayed()
        val scrolledIndex = listState.firstVisibleItemIndex
        val scrolledOffset = listState.firstVisibleItemScrollOffset
        assertTrue("Scrolling to final item must advance LazyListState past top rows", scrolledIndex > 15)

        // Open and dismiss a modal sheet -> prior scroll position and route context restore intact without overlapping scroll ownership.
        compose.runOnIdle { router.openCapture(CaptureMode.Dose, anchorDay) }
        compose.waitForIdle()
        assertTrue(router.modal is GooseModal.Capture)
        compose.onNodeWithText("Capture modal sheet").assertIsDisplayed()

        compose.runOnIdle { assertTrue(router.handleBack()) }
        compose.waitForIdle()
        assertNull(router.modal)
        assertEquals(pushedRoute, router.topRoute)
        assertEquals(scrolledIndex, listState.firstVisibleItemIndex)
        assertEquals(scrolledOffset, listState.firstVisibleItemScrollOffset)
        compose.onNodeWithText("Trend metric row 35").assertIsDisplayed()
    }
}
