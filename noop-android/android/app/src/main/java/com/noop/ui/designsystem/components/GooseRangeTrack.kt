package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme

/** How wide a [GooseRangeTrack] or a [GooseAmountBar] is. The twin of the Swift enum. */
enum class GooseTrackWidth {
    /** Its width in a row: 64 for a track, which may be given 48 at larger text, and 88 for a bar. */
    Row,

    /** All the width it is given. */
    Full,
}

internal val TrackRowWidth = 64.dp
internal val TrackNarrowRowWidth = 48.dp

private val LineHeight = 2.dp
private val BandHeight = 6.dp

/** The least that brings every band colour to 3 to 1 on the page and on a sheet, and still lets the marker stand out. */
private const val BAND_OPACITY = 0.6f
private val EarlierHeight = 12.dp
private val EarlierWidth = 1.5.dp
private val MarkerHeight = 20.dp
private val MarkerWidth = 3.dp

/** The glow around the marker. */
private val GlowRadius = 10.dp
private const val GLOW_OPACITY = 0.45f

/**
 * Where one reading sits on its scale. The twin of `GooseRangeTrack.swift`: same name, same parameters.
 *
 * The scale of [track] is the caller's and stays the same from day to day. The band comes from the core. With no band
 * there is none here, and with no marker there is no marker. [domain] is `tokens.sleep` or `tokens.strain` for a
 * measurement that has a domain colour. It goes before the track's own tone. With neither, the band is grey. [compound] is the mark
 * of the compound whose level it is, "Caffeine at bed": the band has its colour, as strong as a domain's, and it goes before the
 * other two.
 *
 * The row that holds it speaks for it, so TalkBack passes it by.
 */
@Composable
fun GooseRangeTrack(
    track: GooseTrack,
    width: GooseTrackWidth,
    modifier: Modifier = Modifier,
    domain: Color? = null,
    compound: GooseMark? = null,
) {
    val tokens = GooseTheme.tokens
    // Only a compound that has a place has a colour.
    val band = (compound as? GooseMark.Place)?.curveColour(tokens) ?: domain ?: track.tone.bandColour() ?: tokens.textSecondary
    val sized = if (width == GooseTrackWidth.Row) Modifier.widthIn(TrackNarrowRowWidth, TrackRowWidth) else Modifier
    Canvas(modifier.then(sized).fillMaxWidth().height(MarkerHeight).clearAndSetSemantics {}) {
        val marker = MarkerWidth.toPx()
        if (size.width <= marker) return@Canvas
        bar(tokens.line, 0f, size.width, LineHeight.toPx())

        // The marker is whole at both ends of the scale, so everything stands half a marker in.
        fun x(value: Double): Float? = track.shareOf(value)?.let { marker / 2 + it.toFloat() * (size.width - marker) }
        track.band?.takeIf { it.high > it.low }?.let {
            val low = x(it.low)
            val high = x(it.high)
            if (low != null && high != null && high > low) {
                bar(band.copy(alpha = band.alpha * BAND_OPACITY), low, maxOf(high, low + LineHeight.toPx()), BandHeight.toPx())
            }
        }
        if (width == GooseTrackWidth.Full) {
            // The newest stands out most.
            track.earlier.take(6).forEachIndexed { index, value ->
                val at = x(value) ?: return@forEachIndexed
                val half = EarlierWidth.toPx() / 2
                bar(tokens.textPrimary.copy(alpha = 0.6f - 0.07f * index), at - half, at + half, EarlierHeight.toPx())
            }
        }
        track.marker?.let(::x)?.let { at ->
            drawHereGlow(tokens.nowBeam, Offset(at, size.height / 2))
            bar(tokens.nowBeam, at - marker / 2, at + marker / 2, MarkerHeight.toPx())
        }
    }
}

/** The halo of a marker that says "here", on a range and on a ruler. */
internal fun DrawScope.drawHereGlow(white: Color, centre: Offset) {
    val radius = GlowRadius.toPx()
    drawCircle(Brush.radialGradient(listOf(white.copy(alpha = GLOW_OPACITY), white.copy(alpha = 0f)), centre, radius), radius, centre)
}

/** A bar with round ends, in the middle of the height. */
private fun DrawScope.bar(colour: Color, start: Float, end: Float, height: Float) {
    drawRoundRect(
        colour,
        topLeft = Offset(start, (size.height - height) / 2),
        size = Size(end - start, height),
        cornerRadius = CornerRadius(minOf(end - start, height) / 2),
    )
}

/**
 * 0 at the lowest value of the scale, 1 at the highest. A value outside it stands at the end. Null when there is no
 * scale or no value.
 */
internal fun GooseTrack.shareOf(value: Double): Double? {
    val span = scaleHigh - scaleLow
    if (!value.isFinite() || !span.isFinite() || span <= 0) return null
    return ((value - scaleLow) / span).coerceIn(0.0, 1.0)
}

/** The same track with no reading on it. */
internal fun GooseTrack.withoutMarker(): GooseTrack = copy(marker = null)

/** The colour of a band, a bar or a dot with this tone. Null for `None`. */
@Composable
@ReadOnlyComposable
internal fun GooseTone.bandColour(): Color? = when (this) {
    GooseTone.Good -> GooseTheme.tokens.good
    GooseTone.Middle -> GooseTheme.tokens.middle
    GooseTone.Low -> GooseTheme.tokens.low
    GooseTone.None -> null
}
