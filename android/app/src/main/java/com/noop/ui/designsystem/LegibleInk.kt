package com.noop.ui.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * An ink that reads as small text, the twin of iOS `DosesLegibleInk.ink(_:on:)`. A compound's ink stays as it is when it
 * already reads 4.5:1 on every ground it can sit on; otherwise it is mixed toward white (toward black on light grounds)
 * in 2 % steps until it reads on the ground it reads worst on. The arithmetic is iOS's, channel by channel on 8-bit
 * sRGB with half-up rounding, so both phones lift a shared palette ink to the same hex.
 *
 * Which grounds a caption meets is the screen's to say; [washedCardGrounds] gives them for a Core-14 card with a wash.
 */
object LegibleInk {
    const val MINIMUM_CONTRAST = 4.5

    /** WCAG relative luminance of an opaque 8-bit sRGB colour. */
    fun luminance(color: Color): Double {
        val argb = color.toArgb()
        fun linear(channel: Int): Double {
            val x = channel / 255.0
            return if (x <= 0.04045) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(argb shr 16 and 0xFF) + 0.7152 * linear(argb shr 8 and 0xFF) + 0.0722 * linear(argb and 0xFF)
    }

    fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** [ink] as text on [ground]: unchanged when it already reads, else the least mix that does. */
    fun ink(ink: Color, ground: Color): Color = ink(ink, listOf(ground))

    /**
     * [ink] as text on every one of [grounds]: unchanged when it reads on all of them, else the least mix (toward white
     * when every ground is dark) that reads on the one it reads worst on. No grounds: [ink] itself.
     */
    fun ink(ink: Color, grounds: List<Color>): Color {
        if (grounds.isEmpty()) return ink
        val target = if (grounds.all { luminance(it) < 0.18 }) 255.0 else 0.0
        fun worst(color: Color) = grounds.minOf { contrast(color, it) }
        val argb = ink.toArgb()
        val alpha = argb ushr 24
        var mixed = ink
        var t = 0.0
        while (worst(mixed) < MINIMUM_CONTRAST && t < 1) {
            t = minOf(1.0, t + 0.02)
            fun channel(shift: Int): Int {
                val v = (argb shr shift and 0xFF).toDouble()
                return Math.round(v + (target - v) * t).toInt()
            }
            mixed = Color((alpha shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0))
        }
        return mixed
    }

    /**
     * The grounds a lane caption can sit on in a Core-14 card of [tier] with [wash]: the bare surface, and an upper bound
     * on the surface with the most wash light that reaches [captionClearance] or more above the card's foot. The bound
     * is for a caption anywhere across the card (the widest a lane can carry), so it holds at any x; give it the card's
     * own size, in one unit, so it holds on any phone. Pure OLED and an unwashed card have one ground, the surface.
     *
     * The light is the card's own: its peak from [safeWashOpacity] at the wash's [GooseCore21Tokens] alpha, spread as
     * [coreHorologyGlow] spreads it (the [GlowShape] ellipse centered at `(1.02W, 0)` with radii `0.77W x 1.08H`, fading
     * linearly through stop `0.45` at `42 %` peak to transparent at `0.82`). Because the wash peaks at the top-right,
     * the brightest point in `[0, cardWidth] x [0, cardHeight - captionClearance]` lies at `(cardWidth, 0)`.
     */
    fun washedCardGrounds(
        colors: GooseTokens,
        wash: Wash,
        cardWidth: Float,
        cardHeight: Float,
        captionClearance: Float,
        tier: Tier = Tier.Instrument,
        pureOled: Boolean = false,
    ): List<Color> {
        val fill = colors.ground(tier)
        val (signal, alpha) = when (wash) {
            Wash.None -> return listOf(fill)
            is Wash.Hero -> wash.signal to GooseCore21Tokens.HERO_WASH_ALPHA
            is Wash.Active -> wash.signal to GooseCore21Tokens.BENTO_WASH_ALPHA
        }
        if (pureOled || alpha == 0f || max(cardWidth, cardHeight) <= 0f) return listOf(fill)
        val tint = colors.signal(signal)
        val peak = safeWashOpacity(fill, tint, alpha, colors).toDouble()
        val rx = max(cardWidth.toDouble() * GlowShape.RADIUS_X, 1.0)
        val ry = max(cardHeight.toDouble() * GlowShape.RADIUS_Y, 1.0)
        val cx = cardWidth.toDouble() * GlowShape.CENTER_X
        val cy = cardHeight.toDouble() * GlowShape.CENTER_Y
        val bottom = (cardHeight.toDouble() - captionClearance.toDouble()).coerceIn(0.0, cardHeight.toDouble())
        val closestX = cx.coerceIn(0.0, cardWidth.toDouble())
        val closestY = cy.coerceIn(0.0, bottom)
        val nx = (closestX - cx) / rx
        val ny = (closestY - cy) / ry
        val r = sqrt(nx * nx + ny * ny)
        val bloom = when {
            r <= GlowShape.MID_STOP -> peak * (1.0 - (1.0 - GlowShape.MID_SHARE) * (r / GlowShape.MID_STOP))
            r < GlowShape.END_STOP -> peak * GlowShape.MID_SHARE * (1.0 - (r - GlowShape.MID_STOP) / (GlowShape.END_STOP - GlowShape.MID_STOP))
            else -> 0.0
        }
        return listOf(fill, over(tint, bloom, fill))
    }

    /**
     * The shape [coreHorologyGlow] gives a card's Slava wash (`GooseCore14SurfaceAndType.kt`): an upper-right ellipse
     * centered at `(CENTER_X * W, CENTER_Y * H)` with radii `(RADIUS_X * W, RADIUS_Y * H)`, fading linearly from peak
     * through [MID_SHARE] at [MID_STOP] to transparent at [END_STOP]. A change to the surface file's literals must be
     * mirrored here as well.
     */
    object GlowShape {
        const val CENTER_X = 1.02
        const val CENTER_Y = 0.0
        const val RADIUS_X = 0.77
        const val RADIUS_Y = 1.08
        const val MID_STOP = 0.45
        const val MID_SHARE = 0.42
        const val END_STOP = 0.82
    }

    /** [tint] at [alpha] over [ground], per 8-bit channel, rounded half up. */
    private fun over(tint: Color, alpha: Double, ground: Color): Color {
        val t = tint.toArgb()
        val g = ground.toArgb()
        fun channel(shift: Int): Int {
            val a = (t shr shift and 0xFF).toDouble()
            val b = (g shr shift and 0xFF).toDouble()
            return Math.round(a * alpha + b * (1 - alpha)).toInt().coerceIn(0, 255)
        }
        return Color((0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0))
    }
}
