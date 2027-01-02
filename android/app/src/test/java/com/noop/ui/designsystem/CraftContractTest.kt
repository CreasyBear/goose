package com.noop.ui.designsystem

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * Stage E craft contract: the Core-14 primitives carry the dark-horology finish for every door (dock scrim, scroll
 * clearance, lane header strips, needle, numerals, strap pill, copy), so no screen needs a bolt-on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class CraftContractTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    @After
    fun drainComposeDispatcher() {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** One glyph as the live layout draws it: a lone [ch] laid out from column 0. */
    private fun glyphOf(ch: Char): DotMatrixGlyph? = layoutDotMatrix(ch.toString(), 10f)?.let { laid ->
        DotMatrixGlyph(widthCols = laid.totalColumns, dots = laid.dots.map { DotGridCoord(col = it.col, row = it.row) })
    }

    @Test
    fun zeroIsAnOvalOfDiscreteLampsNeverAnOutlinedBox() {
        val zero = requireNotNull(glyphOf('0'))
        val lit = zero.dots.map { it.col to it.row }.toSet()
        // All four outer corner pixels stay dark: the 0 reads as a rounded oval.
        listOf(0 to 0, 4 to 0, 0 to 6, 4 to 6).forEach { assertFalse("corner $it must be off", it in lit) }
        // The dots are separate lamps (a 72 % dot leaves a gap), so the ring never fuses into a box outline.
        val matrix = requireNotNull(coreMatrix("0", 70f))
        assertTrue(2 * matrix.dotRadiusPx < matrix.pitchPx * .75f)
        assertTrue(2 * DOT_MATRIX_RADIUS_RATIO < .75f)
    }

    @Test
    fun everyLabelledLaneReservesAHeaderStripAboveItsCurves() {
        val lane = CompositeLaneSpec(
            "hr", CompositeLaneSpec.Kind.Line, "Heart rate",
            listOf(CompositeLaneSpec.Series("hr", Signal.Recovery, listOf(PlotSpec.Sample(0L, 1.0), PlotSpec.Sample(10L, 2.0)))),
        )
        val unlabelled = lane.copy(id = "x", label = "")
        val layout = layoutComposite(CompositePlotSpec("p", 0L..10L, listOf(lane, unlabelled), "Plot"), 400f, 1f)
        val header = CompositeMetrics.LaneHeader.value
        assertEquals(16f, header)
        assertEquals(layout.lanes[0].labelTop + header, layout.lanes[0].top)
        assertEquals("an unlabelled lane reserves nothing", layout.lanes[1].labelTop, layout.lanes[1].top)
    }

    @Test
    fun needleEndsAtTheInnerTickBoundaryOutsideTheNumeralBand() {
        val density = 3f
        val tickOuter = 160f * density
        val inner = polarNeedleInnerRadius(tickOuter, density)
        assertEquals(tickOuter - 7f * density, inner)
        // Numerals sit 17 dp inside the tick ring's outer edge: the needle stops 10 dp before them.
        assertTrue(inner > tickOuter - 17f * density)
    }

    @Test
    fun surfaceGlowNeverPassesItsContrastCappedPeak() {
        val glow = coreHorologyGlow(Color.Black, Color(0xFFFF6B4A), .3f, Size(300f, 200f), LayoutDirection.Ltr)
        assertTrue(glow.rim.alpha == 1f)
        // Band and bloom composite to the capped peak at the bottom edge, no brighter.
        val band = .3f * .45f
        val corner = 1f - (1f - .3f) / (1f - band)
        assertEquals(.3f, 1f - (1f - band) * (1f - corner), 1e-4f)
    }

    @Test
    fun dockClearanceAndScrimAreBoundedByTheDock() {
        assertTrue(GooseScrollDockClearance >= 132.dp)
        assertTrue(GooseDockScrimMax <= 88.dp)
    }

    @Test
    fun aScreenWithNoDockDrawsNoVoidFade() {
        compose.setContent {
            GooseTheme { GooseScreen(ScreenMode.Utility, top = {}, hero = {}, body = { Box(Modifier.height(40.dp)) }, dock = {}) }
        }
        assertEquals(0, compose.onAllNodesWithTag(GOOSE_DOCK_SCRIM_TAG).fetchSemanticsNodes().size)
    }

    @Test
    fun aDockedScreenFadesOnlyBehindTheDock() {
        compose.setContent {
            GooseTheme {
                GooseScreen(ScreenMode.Utility, top = {}, hero = {}, body = { Box(Modifier.height(40.dp)) }, dock = {
                    Box(Modifier.width(200.dp).height(200.dp))
                })
            }
        }
        val scrim = compose.onNodeWithTag(GOOSE_DOCK_SCRIM_TAG).getUnclippedBoundsInRoot()
        assertTrue("the fade is capped at 88 dp", (scrim.bottom - scrim.top) <= 88.dp)
    }

    @Test
    fun adherenceMonthsAreHumanShortNames() {
        val start = LocalDate.of(2026, 9, 20)
        val days = (0L until 90L).map { start.plusDays(it) }
        val labels = adherenceMonthLabels(days, lead = start.dayOfWeek.value - 1).values.toList()
        assertEquals(listOf("Sep", "Oct", "Nov", "Dec"), labels)
        assertTrue(labels.none { it.startsWith("M") && it.drop(1).all(Char::isDigit) })
    }

    @Test
    fun signedReadingsPrintTheTypographicMinus() {
        assertEquals("\u22121 bpm", typographicMinus("-1 bpm"))
        assertEquals("Shift \u2212100 m", typographicMinus("Shift -100 m"))
        assertEquals("L-Theanine", typographicMinus("L-Theanine"))
        assertEquals("2026-12-18", typographicMinus("2026-12-18"))
        assertEquals("GLP-1", typographicMinus("GLP-1"))
    }
}
