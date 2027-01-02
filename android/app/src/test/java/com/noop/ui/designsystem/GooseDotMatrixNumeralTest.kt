package com.noop.ui.designsystem

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp")
class GooseDotMatrixNumeralTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /**
     * Validator pinning the comma-vs-period legibility law (`implementation-spec.md` §1):
     * a thousands comma must contain multiple dots forming a hook, where a period is one wide dot,
     * and descend below the period's baseline row so `1,837` can never be misread as `1.837`.
     */
    private fun isCommaDistinguishableFromPeriod(
        comma: DotMatrixGlyph,
        period: DotMatrixGlyph,
    ): Boolean {
        if (comma.dots.size <= period.dots.size) return false
        val periodMaxRow = period.dots.maxOfOrNull { it.row } ?: return false
        val commaMaxRow = comma.dots.maxOfOrNull { it.row } ?: return false
        val commaDistinctCols = comma.dots.map { it.col }.distinct().size
        return commaMaxRow > periodMaxRow && commaDistinctCols >= 2
    }

    /** One glyph as the live layout draws it: a lone [ch] laid out from column 0. */
    private fun glyphOf(ch: Char): DotMatrixGlyph? = layoutDotMatrix(ch.toString(), 10f)?.let { laid ->
        DotMatrixGlyph(widthCols = laid.totalColumns, dots = laid.dots.map { DotGridCoord(col = it.col, row = it.row) })
    }

    @Test
    fun allSupportedGlyphsAndGridRatiosMatchSpec() {
        assertEquals(0.10f, DOT_MATRIX_PITCH_EM, 1e-6f)
        assertEquals(0.36f, DOT_MATRIX_RADIUS_RATIO, 1e-6f)
        assertEquals(1, DOT_MATRIX_GLYPH_GAP_COLS)

        val supported = "0123456789:.,-−+%/ hm"
        for (ch in supported) {
            // Laid out after a digit, so the blank glyph (space) is reached too.
            assertNotNull("Expected dot-matrix glyph for '$ch'", layoutDotMatrix("0$ch", 10f))
        }
        assertTrue(canRenderDotMatrix("07:14"))
        assertTrue(canRenderDotMatrix("1,837"))
        assertTrue(canRenderDotMatrix("−808"))
        assertTrue(canRenderDotMatrix("7h 48m"))
        assertFalse(canRenderDotMatrix("—"))
        assertFalse(canRenderDotMatrix(""))
        assertNull(layoutDotMatrix("No signal", 44f))
    }

    @Test
    fun commaIsTwoColumnDescendingHookDistinctFromPeriodWithNegativeControl() {
        val comma = requireNotNull(glyphOf(','))
        val period = requireNotNull(glyphOf('.'))

        assertEquals(2, comma.widthCols)
        assertEquals(
            listOf(
                DotGridCoord(col = 1, row = 5),
                DotGridCoord(col = 1, row = 6),
                DotGridCoord(col = 0, row = 7),
            ),
            comma.dots,
        )
        assertEquals(2, period.widthCols)
        assertEquals(listOf(DotGridCoord(col = 0, row = 6)), period.dots)
        assertTrue(isCommaDistinguishableFromPeriod(comma, period))

        // In-suite negative controls: a 1-column single-dot comma or a non-descending 1-column vertical tick MUST fail.
        val defectiveSingleDotComma = DotMatrixGlyph(widthCols = 1, dots = listOf(DotGridCoord(col = 0, row = 6)))
        val defectiveFlatComma = DotMatrixGlyph(
            widthCols = 2,
            dots = listOf(DotGridCoord(col = 0, row = 6), DotGridCoord(col = 1, row = 6)),
        )
        assertFalse(
            "Negative control must reject a single-dot comma identical to period",
            isCommaDistinguishableFromPeriod(defectiveSingleDotComma, period),
        )
        assertFalse(
            "Negative control must reject a non-descending comma that stays on row 6",
            isCommaDistinguishableFromPeriod(defectiveFlatComma, period),
        )

        val groupedSamples = listOf("1,837" to "1.837", "2,645" to "2.645", "1,225" to "1.225")
        for ((withComma, withPeriod) in groupedSamples) {
            val commaLayout = requireNotNull(layoutDotMatrix(withComma, emPx = 44f))
            val periodLayout = requireNotNull(layoutDotMatrix(withPeriod, emPx = 44f))

            assertEquals(periodLayout.totalColumns, commaLayout.totalColumns)
            assertEquals(1, periodLayout.dots.count { it.isDecimalPoint })
            assertEquals(0, commaLayout.dots.count { it.isDecimalPoint })
            assertEquals(periodLayout.dots.size + 2, commaLayout.dots.size)

            val commaMaxY = commaLayout.dots.maxOf { it.yPx }
            val periodMaxY = periodLayout.dots.maxOf { it.yPx }
            assertEquals(commaLayout.pitchPx, commaMaxY - periodMaxY, 1e-3f)
        }
    }

    @Test
    fun dotMatrixLayoutScalesLinearlyFrom1xTo8xInputLength() {
        val unit = "1,225"
        val layout1x = requireNotNull(layoutDotMatrix(unit, emPx = 40f))
        val eightUnits = List(8) { unit }.joinToString(" ")
        val layout8x = requireNotNull(layoutDotMatrix(eightUnits, emPx = 40f))

        // 8 blocks of `unit` separated by 7 spaces (each space = 2 cols + 2 surrounding 1-col gaps = 4 cols)
        assertEquals(8 * layout1x.dots.size, layout8x.dots.size)
        assertEquals(8 * layout1x.totalColumns + 7 * (2 + 2 * DOT_MATRIX_GLYPH_GAP_COLS), layout8x.totalColumns)
    }

    @Test
    fun composeDotMatrixPreservesSemanticsSwitchesLiveToTabularAndFallsBackGracefully() {
        var activeStyle by mutableStateOf(GooseNumeralStyle.DOT_MATRIX)

        compose.setContent {
            GooseTheme {
                ProvideGooseNumeralStyle(activeStyle) {
                    GooseDotMatrixText(
                        text = "1,837",
                        unitForSemantics = "kcal",
                        style = GooseType.HeroTile,
                        testTag = "hero_kcal",
                    )
                }
            }
        }

        val node = compose.onNodeWithTag("hero_kcal")
        node.assertIsDisplayed()
        node.assertContentDescriptionEquals("1,837 kcal")
        assertEquals(
            GooseNumeralStyle.DOT_MATRIX,
            node.fetchSemanticsNode().config.getOrNull(GooseRenderedNumeralStyleKey),
        )

        compose.runOnIdle { activeStyle = GooseNumeralStyle.TABULAR }
        compose.waitForIdle()

        compose.onNodeWithTag("hero_kcal").assertContentDescriptionEquals("1,837 kcal")
        assertEquals(
            GooseNumeralStyle.TABULAR,
            compose.onNodeWithTag("hero_kcal").fetchSemanticsNode().config.getOrNull(GooseRenderedNumeralStyleKey),
        )
    }

    @Test
    fun narrowWidthAndOversizedFontScaleAutomaticallyFallbackToTabular() {
        compose.setContent {
            GooseTheme {
                // 32 dp cannot fit "1,837" at 42 sp (~114 dp needed) -> must fall back to TABULAR cleanly
                Box(modifier = Modifier.width(32.dp)) {
                    GooseDotMatrixText(
                        text = "1,837",
                        semanticText = "1,837 kcal",
                        style = GooseType.HeroTile,
                        testTag = "narrow_numeral",
                    )
                }
                // Font scale 1.30f (> MONUMENT_MAX_FONT_SCALE 1.15f) -> must fall back to TABULAR
                CompositionLocalProvider(LocalDensity provides Density(density = 2f, fontScale = 1.30f)) {
                    GooseDotMatrixText(
                        text = "86",
                        semanticText = "86 percent",
                        style = GooseType.HeroTile,
                        testTag = "scaled_numeral",
                    )
                }
            }
        }

        assertEquals(
            GooseNumeralStyle.TABULAR,
            compose.onNodeWithTag("narrow_numeral").fetchSemanticsNode().config.getOrNull(GooseRenderedNumeralStyleKey),
        )
        compose.onNodeWithTag("narrow_numeral").assertContentDescriptionEquals("1,837 kcal")

        assertEquals(
            GooseNumeralStyle.TABULAR,
            compose.onNodeWithTag("scaled_numeral").fetchSemanticsNode().config.getOrNull(GooseRenderedNumeralStyleKey),
        )
        compose.onNodeWithTag("scaled_numeral").assertContentDescriptionEquals("86 percent")
    }
}
