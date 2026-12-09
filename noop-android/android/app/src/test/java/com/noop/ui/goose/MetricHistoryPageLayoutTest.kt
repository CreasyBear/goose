package com.noop.ui.goose


import com.noop.ui.trends.GooseMetricDrilldownScreen
import com.noop.ui.trends.GooseMetricKey
import android.app.Application
import android.app.Instrumentation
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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.ui.AppViewModel
import com.noop.ui.ShadowEmptyCoreDb
import com.noop.ui.trends.METRIC_HISTORY_MAJOR_TAG
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDate

/** The metric history page, rendered whole (empty store) at 1500 px by density 280: major, ellipsis, text size, targets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [ShadowEmptyCoreDb::class], qualifiers = "en-rUS-w411dp-h857dp-280dpi")
class MetricHistoryPageLayoutTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()

    private fun show(scale: Float) {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as NoopApplication
        val vm = ViewModelProvider(ViewModelStore(), object : ViewModelProvider.Factory {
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
        assertTrue("major is 0.55 to 0.65 of the screen at scale $scale, was $share", share in 0.55f..0.65f)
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
            assertTrue("clickable node is $w x $h dp, under 48", w >= 47.9f && h >= 47.9f)
        }
    }

    @Test fun majorAtThreeFifthsNothingTruncatesAtScale1() = check(1.0f)

    @Test fun majorAtThreeFifthsNothingTruncatesAtScale1Point3() = check(1.3f)
}
