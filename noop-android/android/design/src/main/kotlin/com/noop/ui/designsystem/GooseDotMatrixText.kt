package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import kotlin.math.ceil

/**
 * User-selectable hero numeral face (`implementation-spec.md` §1):
 * - [DOT_MATRIX]: `5×7` LED/LCD instrument matrix (default)
 * - [TABULAR]: Tabular Space Grotesk / Inter (`fontFeatureSettings = "tnum"`)
 */
enum class GooseNumeralStyle {
    DOT_MATRIX,
    TABULAR,
}

val LocalGooseNumeralStyle = staticCompositionLocalOf { GooseNumeralStyle.DOT_MATRIX }

val GooseRenderedNumeralStyleKey = SemanticsPropertyKey<GooseNumeralStyle>("GooseRenderedNumeralStyle")
var SemanticsPropertyReceiver.gooseRenderedNumeralStyle by GooseRenderedNumeralStyleKey

@Composable
fun ProvideGooseNumeralStyle(
    style: GooseNumeralStyle,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalGooseNumeralStyle provides style, content = content)
}

const val DOT_MATRIX_PITCH_EM: Float = 0.10f
const val DOT_MATRIX_RADIUS_RATIO: Float = 0.36f
const val DOT_MATRIX_GLYPH_GAP_COLS: Int = 1
private const val DOT_MATRIX_TOP_ORIGIN_EM: Float = 0.18f

/** Grid coordinate of a single lit dot inside a glyph (`row` 0..6 above baseline; `row` 7 for descender hooks). */
@Immutable
data class DotGridCoord(val col: Int, val row: Int)

/** Glyph definition on the `5×7` (+1 descender row) matrix grid. */
@Immutable
data class DotMatrixGlyph(
    val widthCols: Int,
    val dots: List<DotGridCoord>,
)

/**
 * Pixel-space dot center produced by [layoutDotMatrix]. [isDecimalPoint] marks the one dot of a decimal point, which
 * [drawMatrixDot] draws twice as wide as the others.
 */
@Immutable
data class DotPixelCenter(
    val xPx: Float,
    val yPx: Float,
    val charIndex: Int,
    val col: Int,
    val row: Int,
    val isDecimalPoint: Boolean = false,
)

/** Deterministic pixel geometry of a laid-out dot-matrix string. */
@Immutable
data class DotMatrixLayout(
    val text: String,
    val widthPx: Float,
    val heightPx: Float,
    val totalColumns: Int,
    val pitchPx: Float,
    val dotRadiusPx: Float,
    val dots: List<DotPixelCenter>,
)

private fun parseBitmapRows(widthCols: Int, vararg rows: String): DotMatrixGlyph {
    val coords = ArrayList<DotGridCoord>()
    rows.forEachIndexed { rowIdx, pattern ->
        require(pattern.length == widthCols) { "Row $rowIdx length ${pattern.length} != $widthCols" }
        for (colIdx in 0 until widthCols) {
            if (pattern[colIdx] == '#') {
                coords.add(DotGridCoord(col = colIdx, row = rowIdx))
            }
        }
    }
    return DotMatrixGlyph(widthCols = widthCols, dots = coords)
}

private val GLYPH_MAP: Map<Char, DotMatrixGlyph> = buildMap {
    put('0', parseBitmapRows(5, ".###.", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."))
    put('1', parseBitmapRows(5, "..#..", ".##..", "..#..", "..#..", "..#..", "..#..", ".###."))
    put('2', parseBitmapRows(5, ".###.", "#...#", "....#", "..##.", ".#...", "#....", "#####"))
    put('3', parseBitmapRows(5, ".###.", "#...#", "....#", "..##.", "....#", "#...#", ".###."))
    put('4', parseBitmapRows(5, "...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."))
    put('5', parseBitmapRows(5, "#####", "#....", "####.", "....#", "....#", "#...#", ".###."))
    put('6', parseBitmapRows(5, "..##.", ".#...", "#....", "####.", "#...#", "#...#", ".###."))
    put('7', parseBitmapRows(5, "#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."))
    put('8', parseBitmapRows(5, ".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."))
    put('9', parseBitmapRows(5, ".###.", "#...#", "#...#", ".####", "....#", "...#.", ".##.."))

    // Single-column punctuation. The decimal point takes two columns for its one wide dot.
    put(':', parseBitmapRows(1, ".", ".", "#", ".", "#", ".", "."))
    put('.', DotMatrixGlyph(widthCols = 2, dots = listOf(DotGridCoord(col = 0, row = 6))))
    put('·', parseBitmapRows(1, ".", ".", ".", "#", ".", ".", "."))

    // CRITICAL COMMA POLISH: 2-column descending hook (row 5 col 1 + row 6 col 1 + row 7 col 0, 1 row below baseline)
    // so grouped thousands (`1,837`, `2,149`, `2,645`, `1,225`) are NEVER mistaken for decimal points (`1.837`).
    put(
        ',',
        DotMatrixGlyph(
            widthCols = 2,
            dots = listOf(
                DotGridCoord(col = 1, row = 5),
                DotGridCoord(col = 1, row = 6),
                DotGridCoord(col = 0, row = 7),
            ),
        ),
    )

    val minus = parseBitmapRows(5, ".....", ".....", ".....", "#####", ".....", ".....", ".....")
    put('-', minus)
    put('−', minus)
    put('–', minus)
    put('+', parseBitmapRows(5, ".....", "..#..", "..#..", "#####", "..#..", "..#..", "....."))
    put('%', parseBitmapRows(5, "##..#", "##..#", "...#.", "..#..", ".#...", "#..##", "#..##"))
    put('/', parseBitmapRows(5, "....#", "...#.", "...#.", "..#..", ".#...", ".#...", "#...."))
    put(' ', DotMatrixGlyph(widthCols = 2, dots = emptyList()))
    put('h', parseBitmapRows(5, "#....", "#....", "####.", "#...#", "#...#", "#...#", "#...#"))
    put('m', parseBitmapRows(5, ".....", ".....", "##.#.", "#.#.#", "#.#.#", "#...#", "#...#"))
    put('d', parseBitmapRows(5, "....#", "....#", ".####", "#...#", "#...#", "#...#", ".####"))
    put('U', parseBitmapRows(5, "#...#", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."))
    put('g', parseBitmapRows(5, ".....", ".....", ".####", "#...#", ".####", "....#", ".###."))
    put('L', parseBitmapRows(4, "#...", "#...", "#...", "#...", "#...", "#...", "####"))
    put('Q', parseBitmapRows(5, ".###.", "#...#", "#...#", "#...#", "#.#.#", "#..#.", ".##.#"))
}

fun canRenderDotMatrix(text: String): Boolean =
    text.isNotEmpty() && text.any { !it.isWhitespace() } && text.all { it in GLYPH_MAP }

/**
 * Computes exact dot coordinates and bounding dimensions for [text] at [emPx].
 * Returns `null` if [text] is empty/blank, [emPx] is non-positive, or any character is outside the matrix set.
 */
fun layoutDotMatrix(text: String, emPx: Float): DotMatrixLayout? {
    if (!emPx.isFinite() || emPx <= 0f || !canRenderDotMatrix(text)) return null
    val pitch = emPx * DOT_MATRIX_PITCH_EM
    val radius = pitch * DOT_MATRIX_RADIUS_RATIO
    val topOriginY = emPx * DOT_MATRIX_TOP_ORIGIN_EM

    var colCursor = 0
    val centers = ArrayList<DotPixelCenter>(text.length * 18)
    text.forEachIndexed { idx, ch ->
        val glyph = GLYPH_MAP[ch] ?: return null
        if (idx > 0) {
            colCursor += DOT_MATRIX_GLYPH_GAP_COLS
        }
        for (coord in glyph.dots) {
            val cx = (colCursor + coord.col + if (ch == '.') 1f else 0.5f) * pitch
            val cy = topOriginY + (coord.row + 0.5f) * pitch
            centers.add(
                DotPixelCenter(
                    xPx = cx,
                    yPx = cy,
                    charIndex = idx,
                    col = colCursor + coord.col,
                    row = coord.row,
                    isDecimalPoint = ch == '.',
                ),
            )
        }
        colCursor += glyph.widthCols
    }

    return DotMatrixLayout(
        text = text,
        widthPx = colCursor * pitch,
        heightPx = emPx,
        totalColumns = colCursor,
        pitchPx = pitch,
        dotRadiusPx = radius,
        dots = centers,
    )
}

/**
 * Draws one lit dot at [scale] of its layout. A decimal point is one dot twice as wide as the others, standing on the
 * line their seventh row stands on, so `0.25` is never read as `025`.
 */
fun DrawScope.drawMatrixDot(dot: DotPixelCenter, radiusPx: Float, color: Color, scale: Float = 1f) {
    val radius = radiusPx * scale
    val center = Offset(dot.xPx * scale, dot.yPx * scale)
    if (dot.isDecimalPoint) drawCircle(color, radius * 2, center.copy(y = center.y - radius)) else drawCircle(color, radius, center)
}

fun shouldFallbackToTabularNumeral(
    numeralStyle: GooseNumeralStyle,
    fontScale: Float,
    layout: DotMatrixLayout?,
    maxAvailableWidthPx: Int,
): Boolean {
    if (numeralStyle == GooseNumeralStyle.TABULAR) return true
    if (fontScale > MONUMENT_MAX_FONT_SCALE) return true
    if (layout == null) return true
    if (maxAvailableWidthPx != Constraints.Infinity && ceil(layout.widthPx).toInt() > maxAvailableWidthPx) {
        return true
    }
    return false
}

/**
 * `5×7` Dot-Matrix Hero Numeral primitive (`implementation-spec.md` §1).
 *
 * Renders primary focal readouts on a crisp `5×7` dot grid (`pitch = 0.10 em`, `dotRadius = 0.36 * pitch`,
 * `1` empty column between glyphs, `2`-column descending comma hook) by default, and gracefully falls back
 * to tabular Space Grotesk / Inter when:
 * - [numeralStyle] is [GooseNumeralStyle.TABULAR],
 * - system [LocalDensity.fontScale] exceeds [MONUMENT_MAX_FONT_SCALE] (`1.15f`),
 * - [text] contains non-matrix characters (e.g. `"—"` missing reading), or
 * - available width constraints cannot fit the full dot-matrix value without clipping.
 *
 * Preserves full accessibility semantics (`contentDescription` = value + unit) and [testTag] passthrough.
 *
 * Kept as it is for screens not rebuilt yet. New code calls `GooseFigure`.
 */
@Composable
fun GooseDotMatrixText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = GooseType.HeroTile,
    color: Color = GooseTheme.tokens.contentPrimary,
    numeralStyle: GooseNumeralStyle = LocalGooseNumeralStyle.current,
    semanticText: String? = null,
    unitForSemantics: String? = null,
    testTag: String? = null,
    liveRegionPolite: Boolean = false,
) {
    val density = LocalDensity.current
    val clampedScale = clampedMonumentFontScale(density.fontScale)
    val emPx = with(density) { (style.fontSize.value * density.density * clampedScale) }
    val matrixLayout = remember(text, emPx) { layoutDotMatrix(text, emPx) }
    val resolvedSemantics = remember(text, semanticText, unitForSemantics) {
        when {
            !semanticText.isNullOrBlank() -> semanticText
            !unitForSemantics.isNullOrBlank() -> "$text $unitForSemantics"
            else -> text
        }
    }
    val tabularStyle = remember(style, color) {
        style.copy(color = color, fontFeatureSettings = "tnum")
    }

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.CenterStart,
    ) {
        val useTabular = shouldFallbackToTabularNumeral(
            numeralStyle = numeralStyle,
            fontScale = density.fontScale,
            layout = matrixLayout,
            maxAvailableWidthPx = constraints.maxWidth,
        )
        val activeFace = if (useTabular || matrixLayout == null) {
            GooseNumeralStyle.TABULAR
        } else {
            GooseNumeralStyle.DOT_MATRIX
        }
        val semanticModifier = Modifier
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clearAndSetSemantics {
                contentDescription = resolvedSemantics
                gooseRenderedNumeralStyle = activeFace
                if (liveRegionPolite) {
                    liveRegion = LiveRegionMode.Polite
                }
            }

        if (activeFace == GooseNumeralStyle.TABULAR || matrixLayout == null) {
            Box(modifier = semanticModifier) {
                Text(
                    text = text,
                    style = tabularStyle,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
            }
        } else {
            val widthDp = with(density) { matrixLayout.widthPx.toDp() }
            val heightDp = with(density) { matrixLayout.heightPx.toDp() }
            Box(
                modifier = semanticModifier.size(width = widthDp, height = heightDp),
            ) {
                Canvas(modifier = Modifier.size(width = widthDp, height = heightDp)) {
                    for (dot in matrixLayout.dots) drawMatrixDot(dot, matrixLayout.dotRadiusPx, color)
                }
            }
        }
    }
}

/**
 * Dot radius over pitch for Core-14 focal numerals: a 72 % dot leaves a clear gap between neighbours, so a `0` reads
 * as a ring of discrete lamps (its four outer corners are dark) rather than an outlined box.
 */
const val CORE_MATRIX_RADIUS_RATIO = .36f

fun coreMatrix(value: String, visualHeightPx: Float): DotMatrixLayout? {
    val hasDescent = ',' in value
    val pitch = visualHeightPx / 7f
    val base = layoutDotMatrix(value, pitch / DOT_MATRIX_PITCH_EM) ?: return null
    val top = base.dots.minOf { it.yPx - (it.row + 0.5f) * pitch }
    return base.copy(
        heightPx = pitch * if (hasDescent) 8 else 7,
        dotRadiusPx = pitch * CORE_MATRIX_RADIUS_RATIO,
        dots = base.dots.map { it.copy(yPx = it.yPx - top) },
    )
}
