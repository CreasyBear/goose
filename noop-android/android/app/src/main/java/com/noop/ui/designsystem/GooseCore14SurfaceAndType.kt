package com.noop.ui.designsystem

import android.graphics.Matrix
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ui.designsystem.components.GooseText
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

val LocalInsideGooseSurface = staticCompositionLocalOf { false }

internal fun GooseTokens.ground(tier: Tier): Color = when (tier) {
    Tier.Void -> surfaceCanvas
    Tier.Instrument -> surfaceInstrument
    Tier.Slab -> surfaceSlab
    Tier.Elevated -> surfaceElevated
    Tier.Dock -> surfaceDock
    Tier.GraphCanvas -> surfaceGraphCanvas
}

/**
 * Concentric corners: a surface nested inside another keeps its edges parallel to its parent's, so its radius is the
 * parent's radius minus the padding between them (`R_inner = R_outer - padding`), never an arbitrary token.
 */
object GooseConcentricRadius {
    fun inner(outer: Dp, padding: Dp): Dp = (outer - padding).coerceAtLeast(0.dp)

    /** A plot or inset well inside a slab with an 8 dp inset. */
    val plotWell: Dp get() = inner(GooseRadius.coreSlab, GooseSpacing.S8)

    /** A well inside a slab at the slab's standard 16 dp content padding. */
    val slabWell: Dp get() = inner(GooseRadius.coreSlab, GooseSpacing.S16)
}

internal fun contrastRatio(foreground: Color, background: Color): Float {
    val a = foreground.luminance() + .05f
    val b = background.luminance() + .05f
    return maxOf(a, b) / minOf(a, b)
}

/** Limit an atmospheric peak against the least prominent text that can occupy a surface. */
internal fun safeWashOpacity(fill: Color, tint: Color, requested: Float, colors: GooseTokens): Float {
    fun passes(alpha: Float): Boolean {
        val peak = tint.copy(alpha = alpha).compositeOver(fill)
        return contrastRatio(colors.coreTitleTail, peak) >= 4.5f && contrastRatio(colors.coreMeta, peak) >= 4.5f
    }
    if (passes(requested)) return requested
    var lower = 0f
    var upper = requested
    repeat(8) {
        val candidate = (lower + upper) / 2
        if (passes(candidate)) lower = candidate else upper = candidate
    }
    return lower
}

@Composable
internal fun Modifier.corePerimeter(
    fill: Color,
    shape: Shape,
    wash: Wash = Wash.None,
    solidRim: Color? = null,
    rimAccent: Signal? = null,
): Modifier {
    val colors = GooseTheme.colors
    val oled = LocalGoosePureOled.current
    val rimWidth = 1.dp
    return clip(shape)
        .background(fill)
        .drawWithCache {
            val (signal, alpha) = when (wash) {
                Wash.None -> Signal.Neutral to GooseCore21Tokens.NONE_WASH_ALPHA
                is Wash.Hero -> wash.signal to GooseCore21Tokens.HERO_WASH_ALPHA
                is Wash.Active -> wash.signal to GooseCore21Tokens.BENTO_WASH_ALPHA
            }
            val glow = if (oled || alpha <= 0f || size.maxDimension == 0f) null else {
                val color = colors.signal(signal)
                coreHorologyGlow(fill, color, safeWashOpacity(fill, color, alpha, colors), size, layoutDirection)
            }
            val isHighContrast = colors.coreRimTop == colors.coreRimBottom
            val rim = solidRim?.let { SolidColor(it) } ?: coreSpecularRimBrush(
                colors = colors,
                size = size,
                direction = layoutDirection,
                rimAccent = rimAccent,
                highContrast = isHighContrast,
            )
            val outline = shape.createOutline(size, layoutDirection, this)
            // The outline stroke straddles the edge and the clip keeps its inner half: exactly [rimWidth] inside.
            val stroke = Stroke(rimWidth.toPx() * 2)
            onDrawWithContent {
                glow?.let { drawRect(it.edge); drawRect(it.corner) }
                drawContent()
                drawOutline(outline, rim, style = stroke)
            }
        }
}

/**
 * Doop `goose-v03-core21.css` `155deg` specular mask rim (`#FFFFFF2A -> #FFFFFF14 -> #FFFFFF0D`),
 * with tinted `s-rim-danger` (`#F27FA3`) and `s-rim-mint` (`#68D7A1`) accents when requested.
 */
internal fun coreSpecularRimBrush(
    colors: GooseTokens,
    size: Size,
    direction: LayoutDirection,
    rimAccent: Signal? = null,
    highContrast: Boolean = false,
): Brush {
    val rad = 155.0 * PI / 180.0
    val rawDx = sin(rad).toFloat()
    val dx = if (direction == LayoutDirection.Ltr) rawDx else -rawDx
    val dy = -cos(rad).toFloat()
    val half = (abs(dx) * size.width + abs(dy) * size.height) * 0.5f
    val cx = size.width * 0.5f
    val cy = size.height * 0.5f
    val start = Offset(cx - dx * half, cy - dy * half)
    val end = Offset(cx + dx * half, cy + dy * half)
    return when {
        rimAccent == Signal.Danger -> Brush.linearGradient(
            0f to colors.core21.rimDangerTop,
            1f to colors.core21.rimDangerBottom,
            start = start,
            end = end,
        )
        rimAccent == Signal.Recovery -> Brush.linearGradient(
            0f to colors.core21.rimMintTop,
            1f to colors.core21.rimMintBottom,
            start = start,
            end = end,
        )
        rimAccent != null -> {
            val accent = colors.signal(rimAccent)
            Brush.linearGradient(
                0f to accent.copy(alpha = 0.62f),
                1f to accent.copy(alpha = 0.18f),
                start = start,
                end = end,
            )
        }
        else -> {
            val tail = if (highContrast) colors.coreRimBottom else colors.core21.rimTail
            Brush.linearGradient(
                0f to colors.coreRimTop,
                0.48f to colors.coreRimBottom,
                1f to tail,
                start = start,
                end = end,
            )
        }
    }
}

/** The Slava surface wash: an empty edge compatibility slot, the upper-right elliptical bloom, and its rim tint. */
internal class CoreHorologyGlow(val edge: Brush, val corner: Brush, val rim: Color)

/**
 * Doop `goose-v03-core21.css` upper-right studio key-light wash:
 * `radial-gradient(ellipse 77% 108% at 102% 0%, color-mix(in srgb, var(--glow) peak, transparent), transparent 82%)`.
 * [peak] is already contrast-capped by [safeWashOpacity] so meta and title-tail inks keep >= 4.5:1.
 */
internal fun coreHorologyGlow(fill: Color, color: Color, peak: Float, size: Size, direction: LayoutDirection): CoreHorologyGlow {
    val cx = if (direction == LayoutDirection.Ltr) size.width * 1.02f else size.width * -0.02f
    val cy = 0f
    val rx = (size.width * 0.77f).coerceAtLeast(1f)
    val ry = (size.height * 1.08f).coerceAtLeast(1f)
    val colorInt = color.copy(alpha = peak).toArgb()
    val midInt = color.copy(alpha = peak * 0.42f).toArgb()
    val clearInt = color.copy(alpha = 0f).toArgb()
    val bloom = object : ShaderBrush() {
        override fun createShader(brushSize: Size): Shader {
            val shader = RadialGradient(
                0f,
                0f,
                1f,
                intArrayOf(colorInt, midInt, clearInt),
                floatArrayOf(0f, 0.45f, 0.82f),
                Shader.TileMode.CLAMP,
            )
            val matrix = Matrix().apply {
                setScale(rx, ry)
                postTranslate(cx, cy)
            }
            shader.setLocalMatrix(matrix)
            return shader
        }
    }
    return CoreHorologyGlow(
        edge = SolidColor(Color.Transparent),
        corner = bloom,
        rim = color.copy(alpha = (peak * 2.2f).coerceIn(.18f, .6f)).compositeOver(fill),
    )
}

/**
 * A Core-14 surface. [cornerMark] is accepted for source compatibility and draws nothing: a decorative, non-tappable
 * `•••` glyph is never rendered. Nested surfaces inherit their parent's fill.
 */
@Composable
fun GooseSurface(
    tier: Tier,
    wash: Wash,
    cornerMark: Boolean,
    modifier: Modifier = Modifier,
    rimAccent: Signal? = null,
    content: Slot,
) = GooseSurface(
    tier = tier,
    wash = wash,
    cornerMark = cornerMark,
    modifier = modifier,
    propagateMinConstraints = false,
    rimAccent = rimAccent,
    content = content,
)

@Composable
internal fun GooseSurface(
    tier: Tier,
    wash: Wash,
    cornerMark: Boolean,
    modifier: Modifier = Modifier,
    propagateMinConstraints: Boolean = false,
    rimAccent: Signal? = null,
    content: Slot,
) {
    val nested = LocalInsideGooseSurface.current
    val colors = GooseTheme.colors
    val shape = when (tier) {
        Tier.Void -> RoundedCornerShape(0.dp)
        Tier.Instrument -> RoundedCornerShape(GooseRadius.coreHero)
        Tier.Slab, Tier.Elevated -> RoundedCornerShape(GooseRadius.coreSlab)
        Tier.Dock -> CircleShape
        Tier.GraphCanvas -> RoundedCornerShape(GooseRadius.coreField)
    }
    val surface = when {
        tier == Tier.GraphCanvas -> Modifier
            .clip(shape)
            .background(colors.coreRecess)
            .border(GooseSpacing.SurfaceHairlineWidth, colors.borderGraticuleFaint, shape)
        nested -> Modifier
        tier == Tier.Void -> Modifier.background(colors.ground(tier))
        else -> Modifier.corePerimeter(colors.ground(tier), shape, wash, rimAccent = rimAccent)
    }
    Box(modifier.then(surface), propagateMinConstraints = propagateMinConstraints) {
        CompositionLocalProvider(LocalInsideGooseSurface provides true, content = content)
    }
}

private val AsciiMinus = Regex("(^|\\s)-(?=\\.?\\d)")

/**
 * A signed reading prints the typographic minus (`−1 bpm`, `−100 m`), never ASCII hyphen-minus; a hyphen inside a
 * word or between figures (`2026-12-18`, `L-Theanine`, `GLP-1`) is left alone.
 */
internal fun typographicMinus(text: String): String = if ('-' !in text) text else text.replace(AsciiMinus, "$1\u2212")

@Composable
internal fun CoreText(
    text: String,
    modifier: Modifier = Modifier,
    size: Int = 15,
    color: Color = GooseTheme.colors.contentPrimary,
    weight: FontWeight = FontWeight.Medium,
    mono: Boolean = false,
    tabular: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    softWrap: Boolean = true,
    textAlign: TextAlign? = null,
) {
    val style = GooseType.TabularSmall
    GooseText(
        typographicMinus(text),
        role = style.copy(
            textAlign = textAlign ?: style.textAlign,
            fontSize = size.coerceAtLeast(12).sp,
            lineHeight = (size.coerceAtLeast(12) + 4).sp,
            fontFeatureSettings = if (tabular) "tnum" else null,
            fontWeight = weight,
            fontFamily = if (mono) GooseType.DiagnosticsMono.fontFamily else GooseType.TabularSmall.fontFamily,
        ),
        modifier = modifier,
        color = color,
        lines = maxLines,
        oldSoftWrap = softWrap,
    )
}

/**
 * Text in one of the [GooseType] roles, exactly as the role sets it: its face, size, line height, tracking and
 * figures. [weight] is the one override, for a role the iPhone sets semibold (a card title, a date). A signed reading
 * still prints the typographic minus.
 *
 * The old name for [GooseText], for screens not rebuilt yet. New code calls [GooseText].
 */
@Composable
internal fun CoreText(
    text: String,
    role: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = GooseTheme.colors.contentPrimary,
    weight: FontWeight? = null,
    maxLines: Int = Int.MAX_VALUE,
    softWrap: Boolean = true,
    textAlign: TextAlign? = null,
) {
    GooseText(
        typographicMinus(text),
        role = role.copy(fontWeight = weight ?: role.fontWeight, textAlign = textAlign ?: role.textAlign),
        modifier = modifier,
        color = color,
        lines = maxLines,
        oldSoftWrap = softWrap,
    )
}

/** Kept as it is for screens not rebuilt yet. New code calls `GooseFigure`. */
@Composable
fun GooseNumeral(
    value: String,
    unit: String?,
    type: Core14Type,
    spoken: String,
    modifier: Modifier = Modifier,
) {
    val colors = GooseTheme.colors
    val density = LocalDensity.current
    val preference = LocalGooseNumeralStyle.current
    if (type is Core14Type.Title) {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.contentPrimary, fontWeight = FontWeight(690))) { append(type.primary) }
                if (type.secondary.isNotBlank()) {
                    append(' ')
                    withStyle(SpanStyle(color = colors.coreTitleTail, fontWeight = FontWeight(450))) { append(type.secondary) }
                }
            },
            modifier = modifier.clearAndSetSemantics { contentDescription = spoken },
            maxLines = type.maxLines,
            softWrap = type.softWrap,
            overflow = if (type.maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
            // The old title keeps its Inter face. `GooseType.PageTitle` is now Space Grotesk, for `GooseText` only.
            style = GooseType.PageTitle.copy(
                fontFamily = GooseType.CardTitle.fontFamily,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.sp,
                fontSize = type.sizeSp.coerceAtLeast(12).sp,
                lineHeight = (type.sizeSp.coerceAtLeast(12) + 5).sp,
                fontFeatureSettings = "tnum",
            ),
        )
        return
    }
    if (type == Core14Type.CardValue) {
        NumberRoleReadout(value, unit, GooseType.CaptureReadout, spoken, modifier)
        return
    }
    if (type is Core14Type.RowValue) {
        NumberRoleReadout(value, unit, if (type.compact) GooseType.VitalNumber else GooseType.MetricNumber, spoken, modifier)
        return
    }
    val sizeSp = when (type) {
        is Core14Type.Focal -> type.sizeSp
        is Core14Type.Dense -> type.sizeSp
        is Core14Type.Mono -> type.sizeSp
        is Core14Type.Title, Core14Type.CardValue, is Core14Type.RowValue -> error("Handled above")
    }.coerceAtLeast(12)
    val em = with(density) { sizeSp.sp.toPx() }
    val matrix = remember(value, em, type) {
        if (type is Core14Type.Focal) coreMatrix(value, em * 0.72f) else null
    }
    val initialStyle = if (matrix != null && preference == GooseNumeralStyle.DOT_MATRIX && density.fontScale <= MONUMENT_MAX_FONT_SCALE) {
        GooseNumeralStyle.DOT_MATRIX
    } else {
        GooseNumeralStyle.TABULAR
    }
    var renderedStyle by remember(value, preference, density.fontScale, unit) { mutableStateOf(initialStyle) }
    BoxWithConstraints(modifier.semantics { gooseRenderedNumeralStyle = renderedStyle }) {
        val textMeasurer = rememberTextMeasurer()
        val unitReserve = if (unit.isNullOrBlank()) 0f else {
            val measurement = textMeasurer.measure(unit, GooseType.UnitMedium, softWrap = false)
            measurement.size.width.toFloat() + with(density) { 6.dp.toPx() }
        }
        val matrixScale = if (matrix == null) 0f else ((constraints.maxWidth - unitReserve) / matrix.widthPx).coerceIn(0f, 1f)
        val useMatrix = matrix != null && preference == GooseNumeralStyle.DOT_MATRIX &&
            density.fontScale <= MONUMENT_MAX_FONT_SCALE && matrixScale >= .65f
        val effectiveStyle = if (useMatrix) GooseNumeralStyle.DOT_MATRIX else GooseNumeralStyle.TABULAR
        if (renderedStyle != effectiveStyle) {
            SideEffect { renderedStyle = effectiveStyle }
        }
        val semantics = if (useMatrix) {
            Modifier.clearAndSetSemantics {
                contentDescription = spoken
                gooseRenderedNumeralStyle = effectiveStyle
            }
        } else {
            Modifier.semantics(mergeDescendants = true) {
                contentDescription = spoken
                gooseRenderedNumeralStyle = effectiveStyle
            }
        }
        val drawReading: @Composable (Modifier) -> Unit = { alignment ->
            if (useMatrix && matrix != null) {
                Canvas(alignment.size(
                    with(density) { (matrix.widthPx * matrixScale).toDp() },
                    with(density) { (matrix.heightPx * matrixScale).toDp() },
                )) {
                    matrix.dots.forEach {
                        drawMatrixDot(it, matrix.dotRadiusPx, colors.contentPrimary, matrixScale)
                    }
                }
            } else CoreText(value, alignment, size = sizeSp, mono = type is Core14Type.Mono, weight = FontWeight.SemiBold)
        }
        val drawUnit: @Composable (Modifier) -> Unit = { alignment ->
            // The one unit style beside a number of any role: UnitMedium, secondary (the iPhone's `GooseNumberRole.unitType`).
            if (!unit.isNullOrBlank()) CoreText(unit, role = GooseType.UnitMedium, modifier = alignment, color = colors.contentSecondary)
        }
        val textWidth = if (useMatrix) 0 else textMeasurer.measure(
            value, GooseType.TabularSmall.copy(fontSize = sizeSp.sp, fontWeight = FontWeight.SemiBold,
                fontFamily = if (type is Core14Type.Mono) GooseType.DiagnosticsMono.fontFamily else GooseType.TabularSmall.fontFamily),
            softWrap = false,
        ).size.width
        if (unitReserve > 0 && textWidth + unitReserve > constraints.maxWidth) {
            Column(semantics) {
                drawReading(Modifier)
                drawUnit(Modifier)
            }
        } else {
            Row(semantics, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                val baseline = if (useMatrix && matrix != null) {
                    // The seventh dot row sets the baseline. The comma's eighth row is descent.
                    Modifier.alignBy { ((6.5f * matrix.pitchPx + matrix.dotRadiusPx) * matrixScale).roundToInt() }
                } else Modifier.alignByBaseline()
                drawReading(baseline)
                drawUnit(Modifier.alignByBaseline())
            }
        }
    }
}

/**
 * A number drawn in a type role ([GooseType.CaptureReadout] for a card value, [GooseType.MetricNumber] or
 * [GooseType.VitalNumber] for a row value) with the one unit style beside it on a shared baseline: the iPhone's
 * `GooseNumeral` `roleReadout`. The value is primary ink; the unit is [GooseType.UnitMedium] in secondary ink.
 *
 * No figure is ever cut. A value wider than its row shrinks, never under 12 sp (the iPhone's `minimumScaleFactor`).
 * When the value and its unit do not fit side by side, the unit drops under the value and wraps there, as the focal
 * numeral's own gate does.
 */
@Composable
private fun NumberRoleReadout(value: String, unit: String?, role: TextStyle, spoken: String, modifier: Modifier) {
    val colors = GooseTheme.colors
    val shown = typographicMinus(value)
    val unitText = unit?.takeIf(String::isNotBlank)
    BoxWithConstraints(
        modifier.semantics(mergeDescendants = true) {
            if (spoken.isNotBlank()) contentDescription = spoken
            gooseRenderedNumeralStyle = GooseNumeralStyle.TABULAR
        },
    ) {
        val measurer = rememberTextMeasurer()
        val gap = with(LocalDensity.current) { 6.dp.toPx() }
        val room = constraints.maxWidth.toFloat()
        val valueWidth = measurer.measure(shown, role, softWrap = false).size.width.toFloat()
        // One pixel short of the room, so the shrunk value's rounding never spills past it.
        val fit = if (valueWidth <= room) 1f else maxOf(12f / role.fontSize.value, (room - 1f) / valueWidth)
        val valueStyle = role.copy(
            color = colors.contentPrimary,
            fontSize = role.fontSize * fit,
            lineHeight = role.lineHeight * fit,
        )
        val unitStyle = GooseType.UnitMedium.copy(color = colors.contentSecondary)
        val unitWidth = unitText?.let { measurer.measure(it, unitStyle, softWrap = false).size.width.toFloat() } ?: 0f
        if (unitText == null || valueWidth * fit + gap + unitWidth <= room) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(shown, Modifier.alignByBaseline(), style = valueStyle, maxLines = 1, softWrap = false)
                unitText?.let { Text(it, Modifier.alignByBaseline(), style = unitStyle, maxLines = 1, softWrap = false) }
            }
        } else {
            Column {
                Text(shown, style = valueStyle, maxLines = 1, softWrap = false)
                Text(unitText, style = unitStyle)
            }
        }
    }
}
