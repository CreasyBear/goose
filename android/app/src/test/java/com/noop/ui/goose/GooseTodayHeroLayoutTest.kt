package com.noop.ui.goose

import android.annotation.SuppressLint
import com.noop.domain.StrainTargetBand
import com.noop.ui.designsystem.GooseInterFamily
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType


import com.noop.ui.rememberTodayScreenSlots
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.today.GooseTodaySnapshot
import android.app.Application
import android.app.Instrumentation
import android.os.Looper
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.ui.AppViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.rememberTodayPresenter
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.platform.LocalView
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import java.io.File

/**
 * Today, rendered whole at the emulator's 411 x 857 dp (720 x 1500 px, 280 dpi): nothing on the first screen is cut off at font scale 1.0
 * or 1.3, no text is under 12 sp, there is one dial and one of each row, and every way in is at least 48 dp. The goose's own controls
 * belong to `twin/`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
class GooseTodayHeroLayoutTest {
    init { Snapshot.sendApplyNotifications() }
    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @org.junit.After fun tearDownFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.uninstall() }
    @get:Rule val ui = createComposeRule()
    @get:Rule val viewModels = com.noop.ui.ViewModelStoreRule()

    private lateinit var listState: LazyListState
    private var rootView: View? = null

    @org.junit.After
    fun resetFontScale() {
        RuntimeEnvironment.setFontScale(1f)
    }

    // Lint cannot resolve app types from unit-test sources, so it reads this remember as returning Unit (a false positive).
    @SuppressLint("RememberReturnType")
    private fun render(fontScale: Float, exportShot: String? = null) {
        RuntimeEnvironment.setFontScale(fontScale)
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as NoopApplication
        val vm = ViewModelProvider(viewModels.newStore(), object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        })[AppViewModel::class.java]
        ui.setContent {
            rootView = LocalView.current
            GooseTheme {
                listState = rememberLazyListState()
                val router = androidx.compose.runtime.remember { GooseRouter() }
                val (model, onEvent) = rememberTodayPresenter(
                    selectedDate = com.noop.domain.logicalDayNow(), today = com.noop.domain.logicalDayNow(), viewModel = vm, isSample = false, router = router, choices = null,
                    push = {}, openDoses = {}, openFood = {}, openConcierge = {},
                )
                GooseTodayScreen(
                    model = model,
                    listState = listState,
                    onEvent = onEvent,
                    slots = rememberTodayScreenSlots(vm),
                )
            }
        }
        ui.waitUntil(15_000) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag("today.dial").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        if (exportShot != null) {
            val dirPath = (System.getenv("GOOSE_SHOT_OUT_DIR") ?: System.getProperty("goose.shotOutDir"))
                ?.takeIf { it.isNotBlank() }
            val v = rootView
            if (dirPath != null && v != null && v.width > 0 && v.height > 0) {
                ui.runOnIdle {
                    val dir = File(dirPath).apply { mkdirs() }
                    val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
                    v.draw(Canvas(bmp))
                    File(dir, exportShot).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    bmp.recycle()
                }
            }
        }
    }

    private fun SemanticsNode.textLayout(): TextLayoutResult? {
        val results = mutableListOf<TextLayoutResult>()
        config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.firstOrNull()
    }

    private fun firstScreenTexts(): List<Pair<SemanticsNode, TextLayoutResult>> {
        val height = ui.onRoot().fetchSemanticsNode().boundsInRoot.height
        return ui.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes()
            .filter { it.boundsInRoot.top < height }
            .mapNotNull { n -> n.textLayout()?.let { n to it } }
    }

    private fun isCoordinateRole(style: TextStyle): Boolean =
        style.fontFamily == GooseInterFamily &&
            style.fontSize == GooseType.Coordinate.fontSize &&
            style.lineHeight == GooseType.Coordinate.lineHeight &&
            style.letterSpacing == GooseType.Coordinate.letterSpacing

    private fun assertNothingCutOrSmall(scale: Float, minTexts: Int = 3) {
        val texts = firstScreenTexts()
        assertTrue("text on the first screen", texts.size > minTexts)
        for ((_, layout) in texts) {
            val text = layout.layoutInput.text.text
            assertTrue("'$text' is cut at font scale $scale", !layout.didOverflowHeight)
            for (line in 0 until layout.lineCount) {
                assertTrue("'$text' is ellipsised at font scale $scale", !layout.isLineEllipsized(line))
                assertTrue("'$text' runs past its box at font scale $scale", layout.getLineRight(line) <= layout.multiParagraph.width + 0.5f)
            }
            val style = layout.layoutInput.style
            val sp = style.fontSize
            if (sp.isSp) {
                if (isCoordinateRole(style)) {
                    assertTrue("'$text' coordinate is ${sp.value} sp", sp.value == 12f)
                } else {
                    assertTrue("'$text' is ${sp.value} sp", sp.value >= 12f)
                }
            }
        }
    }

    @Test fun nothingOnTheFirstScreenIsCutAtFontScale1() {
        render(1.0f)
        assertNothingCutOrSmall(1.0f)
    }

    @Test fun nothingOnTheFirstScreenIsCutAtFontScale1Point3() {
        render(1.3f)
        assertNothingCutOrSmall(1.3f)
    }

    /** One dial and one of each reading, and one way to the Timeline. */
    @Test fun theUnifiedSpacetimeHeroFitsCleanlyWithZeroDuplicateDial() {
        render(1.0f, exportShot = "android-real-GooseTodayScreen.png")
        for (tag in listOf("today.dial", "today.vital.recovery")) {
            assertEquals(tag, 1, ui.onAllNodesWithTag(tag).fetchSemanticsNodes().size)
        }
        assertEquals("the Timeline's button", 1, ui.onAllNodesWithText("Timeline").fetchSemanticsNodes().size)
        for (row in listOf("today.vital.sleep", "today.vital.strain", "today.vital.hrv", "today.vital.caffeineatbed", "today.row.health", "today.row.stress")) {
            ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(row))
            assertEquals(row, 1, ui.onAllNodesWithTag(row).fetchSemanticsNodes().size)
        }
    }

    @Test fun everyDoorOnTheFirstScreenIsAtLeast48dp() {
        render(1.0f)
        val density = ui.density.density
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        val doors = ui.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .filter { it.boundsInRoot.height > 0f && it.boundsInRoot.bottom < root.bottom - 1f }
        assertTrue("doors on the first screen", doors.size >= 5)
        val small = doors.filter { it.boundsInRoot.height / density < 47.5f }
        assertTrue(
            "doors under 48 dp: " + small.map { "${it.boundsInRoot.height / density} dp at ${it.boundsInRoot.top / density}: " + it.config.getOrNull(SemanticsProperties.Text) },
            small.isEmpty(),
        )
    }
}
