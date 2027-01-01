package com.noop.ui.trends

import android.app.Application
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import com.noop.data.DailyMetric
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.designsystem.components.GooseDockFade
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
class TrendsChangesSheetTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createComposeRule()

    private fun sample(): Map<SpacetimeTrendWindow, TrendsAnalysis> {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "spec/sample-person.json") }.first { it.isFile }
        val sample = JSONObject(file.readText())
        val anchor = LocalDate.parse(sample.getString("day"))
        val zone = ZoneId.of(sample.getJSONObject("person").getString("timeZone"))
        val days = listOf("earlierDays", "nights").flatMap { key ->
            val nights = sample.getJSONArray(key)
            List(nights.length()) { i ->
                val night = nights.getJSONObject(i)
                DailyMetric(deviceId = "sample", day = night.getString("date"), totalSleepMin = night.getDouble("asleepMin"),
                    avgHrv = night.getDouble("hrvMs"), restingHr = night.getInt("restingHr"),
                    recovery = night.getDouble("recovery"), spo2Pct = night.getDouble("bloodOxygen"))
            }
        }
        return SpacetimeTrendWindow.entries.associateWith { window ->
            analyseTrends(TrendsAnalysisKey(days, anchor, window, emptyList(), zone))
        }
    }

    private fun reachEvidence(scale: Float, back: Boolean) {
        val results = sample()
        val window = mutableStateOf(SpacetimeTrendWindow.D90)
        val open = mutableStateOf(true)
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                Box(Modifier.fillMaxSize()) {
                    if (open.value) TrendsChangesSheet(results.getValue(window.value), { window.value = it }, { open.value = false })
                    // The shell draws this over the tab after Trends has drawn its content.
                    GooseDockFade(Modifier.align(Alignment.BottomCenter))
                }
            }
        }
        val inSheet = hasAnyAncestor(isDialog())
        val scroll = compose.onNode(inSheet and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        fun range() = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        compose.onNode(inSheet and hasText("4 Nov")).assertExists()
        compose.onNode(inSheet and hasText("+41m")).assertExists()
        for (days in listOf(90, 21)) {
            val option = compose.onNodeWithTag("door3_window_$days")
            if (days == 21) option.performScrollTo().performClick()
            option.assertIsSelected()
            if (scale > 1f) assertTrue("$days days should need a scroll", range().maxValue() > 0f)
            repeat(6) {
                if (range().value() < range().maxValue()) scroll.performTouchInput { swipeUp() }
            }
            assertEquals("$days days did not reach the end", range().maxValue(), range().value(), 1f)
            val viewport = scroll.fetchSemanticsNode().boundsInRoot
            val note = "Each side needs seven scored days. Timing alone cannot show a cause."
            for (label in listOf("SpO₂", "No change detected", "—", note)) {
                val node = compose.onAllNodes(inSheet and hasText(label), useUnmergedTree = true).onLast()
                    .assertIsDisplayed().fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                val layout = layouts.single()
                val bounds = node.boundsInRoot
                val fade = with(layout.layoutInput.density) { GooseSpacing.S24.toPx() }
                assertEquals(scale, layout.layoutInput.density.fontScale, 0.01f)
                assertTrue("$days days cut '$label'", !layout.cutsText())
                assertEquals("$label clipped horizontally", layout.size.width.toFloat(), bounds.width, 1f)
                assertEquals("$label clipped", layout.size.height.toFloat(), bounds.height, 1f)
                assertTrue("$label at $bounds outside $viewport or under the $fade px fade",
                    bounds.top >= viewport.top && bounds.bottom <= viewport.bottom - fade + 1f)
            }
        }
        if (back) compose.runOnUiThread {
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        } else compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Trend changes").assertDoesNotExist()
        assertEquals(SpacetimeTrendWindow.D21, window.value)
    }

    @Test fun evidenceClearsTheFadeAtBothRangesAndCloseReturns() = reachEvidence(1f, back = false)

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi")
    fun shortScreenAtDoubleTypeScrollsToBothNotesAndBackReturns() {
        RuntimeEnvironment.setFontScale(2f)
        try {
            reachEvidence(2f, back = true)
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }
}
