package com.noop.ui.goose

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.recovery.RecoveryActions
import com.noop.ui.recovery.RecoveryContent
import com.noop.ui.recovery.RecoveryPageFixture
import com.noop.ui.recovery.RecoveryPart
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Recovery page on the 720 × 1500 px, density 280 reference phone (411 × 857 dp). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class RecoveryPageLayoutTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** [fontScale] scales sp text; [tallDp] lays the page out in a viewport tall enough to compose every item. */
    private fun show(opened: MutableList<GooseMetricKey> = mutableListOf(), fontScale: Float = 1f, tallDp: Int? = null) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                GooseTheme {
                    Box((if (tallDp != null) Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(411.dp, tallDp.dp) else Modifier)) {
                        RecoveryContent(RecoveryPageFixture.page(), RecoveryActions(openMetric = { opened += it }, openSleep = {}))
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private val textLayouts = SemanticsMatcher("has a text layout") { it.config.contains(SemanticsActions.GetTextLayoutResult) }

    private fun layoutOf(node: SemanticsNode): TextLayoutResult? {
        val results = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.firstOrNull()
    }

    private fun checkFirstScreenNeverEllipsizes(fontScale: Float) {
        show(fontScale = fontScale)
        val density = compose.activity.resources.displayMetrics.density
        val screenDp = compose.activity.resources.displayMetrics.heightPixels / density
        val allCut = compose.onAllNodes(textLayouts).fetchSemanticsNodes()
            .filter { it.boundsInRoot.top / density < screenDp }
            .mapNotNull { node -> layoutOf(node)?.takeIf { r -> (0 until r.lineCount).any { r.isLineEllipsized(it) } }?.let { r -> r.layoutInput.text.text } }
        val cut = allCut
        assertTrue("font scale $fontScale: ellipsized on the first screen: $cut", cut.isEmpty())
    }

    @Test fun nothingOnTheFirstScreenTruncatesAtFontScaleOne() = checkFirstScreenNeverEllipsizes(1f)

    @Test fun nothingOnTheFirstScreenTruncatesAtFontScaleOnePointThree() = checkFirstScreenNeverEllipsizes(1.3f)

    @Test
    fun noTextIsUnderTwelveSpAndEveryTapTargetIsFortyEightDp() {
        show(tallDp = 4000)
        val density = compose.activity.resources.displayMetrics.density
        val small = compose.onAllNodes(textLayouts).fetchSemanticsNodes().mapNotNull { node ->
            layoutOf(node)?.takeIf { it.layoutInput.style.fontSize.value in 0.1f..11.99f }?.layoutInput?.text?.text
        }
        assertTrue("text under 12 sp: $small", small.isEmpty())
        val short = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .filter { minOf(it.size.width, it.size.height) / density < 47.5f }
            .map { n -> "${n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }} ${n.size.width / density}x${n.size.height / density}dp" }
        assertTrue("tap targets under 48 dp: $short", short.isEmpty())
    }

    @Test
    fun thePageHasItsPartsInOrder() {
        show(tallDp = 4000)
        val titles = listOf("Contributors", "Last night", "On board overnight", "Baselines", "Related")
        val tops = titles.map { compose.onAllNodesWithText(it).onFirst().fetchSemanticsNode().boundsInRoot.top }
        assertEquals(titles, titles.sortedBy { tops[titles.indexOf(it)] })
    }

    @Test
    fun theFiveContributorsOpenTheirOwnHistory() {
        val opened = mutableListOf<GooseMetricKey>()
        show(opened, tallDp = 4000)
        for (part in RecoveryPart.entries) {
            compose.onAllNodes(hasText(part.title, substring = true) and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        }
        assertEquals(RecoveryPart.entries.map { it.history }, opened)
    }
}
