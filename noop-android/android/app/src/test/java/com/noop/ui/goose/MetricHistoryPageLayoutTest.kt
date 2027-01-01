package com.noop.ui.goose

import com.noop.domain.GooseChartRange
import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.trends.GooseMetricDrilldownScreen
import com.noop.ui.trends.GooseMetricKey
import android.app.Application
import android.os.Looper
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.ui.AppViewModel
import com.noop.ui.trends.METRIC_HISTORY_MAJOR_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDate

/** The metric history page, rendered whole (empty store) at 1500 px by density 280: major, ellipsis, text size, targets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
class MetricHistoryPageLayoutTest {
    init { Snapshot.sendApplyNotifications() }
    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @org.junit.After fun tearDownFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.uninstall() }
    private val ui = createComposeRule()
    private val viewModels = com.noop.ui.ViewModelStoreRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(viewModels).around(ui)

    private fun show(scale: Float) {
        val host = RuntimeEnvironment.getApplication()
        val app = viewModels.newApplication(host)
        val vm = ViewModelProvider(viewModels.newStore(), object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        })[AppViewModel::class.java]
        ui.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, scale)) {
                GooseTheme {
                    GooseMetricDrilldownScreen(
                        initialMetric = GooseMetricKey.Hrv, initialRange = GooseChartRange.D30, anchorDate = LocalDate.now(),
                        viewModel = vm, onBack = {}, onJumpToDay = {}, onOpenMetric = { _, _ -> },
                    )
                }
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        ui.waitForIdle()
    }

    private fun check(scale: Float) {
        show(scale)
        val density = ui.density.density
        val major = ui.onNodeWithTag(METRIC_HISTORY_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val share = major.height / density / 857f
        println("HISTORY major at font scale $scale: ${major.height / density} dp = $share of 857 dp")
        assertTrue("major is 0.30 to 0.65 of the screen at scale $scale, was $share", share in 0.30f..0.65f)
        for (node in ui.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)).fetchSemanticsNodes()
            .filter { it.boundsInRoot.top / density < 857f - 96f }) {
            val out = ArrayList<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
            val layout = out.first()
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            assertTrue("'$text' is ellipsized at scale $scale", (0 until layout.lineCount).none { layout.isLineEllipsized(it) })
            assertTrue("'$text' is under 12 sp", layout.layoutInput.style.fontSize.value >= 12f)
        }
        ui.onAllNodes(hasClickAction()).fetchSemanticsNodes().forEach {
            // A Material switch reports its 52 x 32 dp track; its 48 dp target is the minimum interactive size around it.
            if (it.config.getOrNull(SemanticsProperties.Role) == Role.Switch || it.boundsInRoot.bottom >= 857f * density - 1f) return@forEach
            val w = it.boundsInRoot.width / density
            val h = it.boundsInRoot.height / density
            if (w > 0f && h > 0f) {
                assertTrue("visible clickable node is $w x $h dp, under 48", w >= 47.9f && h >= 47.9f)
            }
        }
    }

    @Test fun majorAtThreeFifthsNothingTruncatesAtScale1() = check(1.0f)

    @Test fun majorAtThreeFifthsNothingTruncatesAtScale1Point3() = check(1.3f)

    /**
     * The distribution's median and the percentile under the major are row values (Inter semibold 18 on a 24 sp line, the
     * iPhone's stat rows), not a second and third dot-matrix number on the page. Fails on `Focal(20)`: the matrix draws no
     * text, and its sans fallback is 20 sp.
     */
    @Test
    fun theMedianAndThePercentileAreCompactRowValues() {
        show(1.0f)
        for (spoken in listOf("Median", "percentile")) {
            val values = ui.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and
                    hasAnyAncestor(hasContentDescription(spoken, substring = true, ignoreCase = true)),
                useUnmergedTree = true,
            ).fetchSemanticsNodes()
            assertTrue("no value is drawn as text under '$spoken'", values.isNotEmpty())
            for (node in values) {
                val out = ArrayList<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
                val style = out.first().layoutInput.style
                assertEquals(18.sp, style.fontSize)
                assertEquals(24.sp, style.lineHeight)
                assertEquals(FontWeight.SemiBold, style.fontWeight)
            }
        }
    }
}
