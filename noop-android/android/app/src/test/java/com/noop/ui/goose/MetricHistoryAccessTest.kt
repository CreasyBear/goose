package com.noop.ui.goose

import android.app.Application
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.noop.domain.GooseChartRange
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.MetricPageIntent
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w320dp-h720dp")
class MetricHistoryAccessTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()
    private val today = LocalDate.of(2026, 12, 22)
    private val ranges = listOf(7, 14, 30, 90)

    private fun history(day: LocalDate, days: Int): MetricHistoryRead {
        val date = if (day == today) "Tue 22 Dec" else "Mon 21 Dec"
        return MetricHistoryRead(
            MetricId.Hrv, "HRV", "ms", date, day, day < today, days, ranges, MetricHistoryRead.State.Ready,
            slots = listOf(MetricHistoryRead.Slot(day, date, 86.0, "86", "86 ms", "Sample data", false)),
        )
    }

    @Test fun backClearsTheStatusBarOnceAndReturnsToHealthAfterStepping() {
        lateinit var view: View
        val router = GooseRouter(initialEpochDay = today.toEpochDay())
        router.push(GooseRoute.Health)
        router.push(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D7, today.toEpochDay()))
        var parentInset by mutableStateOf(false)
        var day by mutableStateOf(today)
        ui.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                GooseTheme {
                    Box(if (parentInset) Modifier.statusBarsPadding() else Modifier) {
                        MetricPage(history(day, 7)) { intent ->
                            when (intent) {
                                is MetricPageIntent.Step -> day = day.plusDays(intent.offset)
                                MetricPageIntent.Back -> router.pop()
                                else -> error("Unexpected action: $intent")
                            }
                        }
                    }
                }
            }
        }
        ui.runOnIdle {
            val top = with(ui.density) { 32.dp.roundToPx() }
            view.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, top, 0, 0))
                .setVisible(WindowInsets.Type.statusBars(), true).build())
        }
        val back = ui.onNodeWithContentDescription("Back")
        val top = back.assertIsDisplayed().getUnclippedBoundsInRoot().top
        assertTrue("Back starts under the status bar at $top", top >= 32.dp)
        assertTrue(ui.onNodeWithText("HRV").getUnclippedBoundsInRoot().top >= 32.dp)
        ui.runOnIdle { parentInset = true }
        assertEquals(top, back.getUnclippedBoundsInRoot().top)
        ui.runOnIdle { parentInset = false }
        ui.onNodeWithContentDescription("Previous day").performTouchInput { click() }
        ui.onNodeWithContentDescription("Next day").assertIsEnabled()
        back.performTouchInput { click() }
        ui.runOnIdle {
            assertEquals(today.minusDays(1), day)
            assertEquals(GooseRoute.Health, router.topRoute)
            assertEquals(today.toEpochDay(), router.selectedEpochDay)
        }
    }

    @Test fun fullSizeIntervalsStayWholeAndSelectableBetweenChartAndReadings() {
        var days by mutableStateOf(7)
        val selected = mutableListOf<Int>()
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                GooseTheme {
                    MetricPage(history(today.minusDays(1), days)) {
                        days = (it as MetricPageIntent.Range).days
                        selected.add(days)
                    }
                }
            }
        }
        val page = ui.onNodeWithTag("screen.metricHistory")
        page.performScrollToNode(hasText("7 days"))
        for (range in ranges) {
            val label = "$range days"
            val option = ui.onNodeWithText(label).performScrollTo().assertIsDisplayed()
            val text = ui.onNodeWithText(label, useUnmergedTree = true)
            val results = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(results))
            }
            val layout = results.single()
            assertEquals(label, layout.layoutInput.text.text.replace('\u00A0', ' '))
            assertEquals(label, 1, layout.lineCount)
            assertEquals(label, label.length, layout.getLineEnd(0, visibleEnd = true))
            assertFalse("$label clipped or ellipsized", layout.cutsText())
            assertEquals(GooseType.Choice.fontSize, layout.layoutInput.style.fontSize)
            assertEquals(2f, layout.layoutInput.density.fontScale, 0f)

            // Semantics can rebuild the paragraph at the row width. Check the line at its actual origin.
            val node = text.fetchSemanticsNode()
            val box = Rect(node.positionInRoot, layout.size.toSize())
            val line = Rect(layout.getLineLeft(0), layout.getLineTop(0), layout.getLineRight(0), layout.getLineBottom(0))
                .translate(node.positionInRoot)
            val target = option.fetchSemanticsNode().boundsInRoot
            assertFalse("$label has no visible line", line.isEmpty)
            assertEquals("$label clipped by the viewport", box, box.intersect(node.boundsInRoot))
            assertEquals("$label outside its text box", line, line.intersect(box))
            assertEquals("$label outside its tap target", line, line.intersect(target))
        }
        for (range in listOf(14, 30, 90, 7)) {
            val option = ui.onNodeWithText("$range days")
            option.performScrollTo().assertIsDisplayed().assertHasClickAction()
                .assertWidthIsAtLeast(GooseSpacing.TouchTarget).assertHeightIsAtLeast(GooseSpacing.TouchTarget)
            option.performTouchInput { click() }
            option.assertIsSelected()
        }
        ui.runOnIdle { assertEquals(listOf(14, 30, 90, 7), selected) }
        page.performScrollToNode(hasText("Readings"))
        ui.onNodeWithText("Readings").assertIsDisplayed()
        page.performScrollToIndex(0)
        ui.onNodeWithTag("metric_history_major").assertIsDisplayed()
        ui.onNodeWithContentDescription("Back").assertIsDisplayed()
    }
}
