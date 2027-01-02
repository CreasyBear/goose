package com.noop.ui.designsystem

import android.app.Application
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The caption grounds of a washed card bound the light the card really paints. Each case draws the card's own wash
 * ([coreHorologyGlow] at its [safeWashOpacity] peak) into a bitmap at 1 px per dp and reads every pixel a caption can
 * cover: anywhere across the card, from the top down to [clearance] above the foot.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class WashedCardGroundsTest {
    private val colors = GooseDarkTokens
    private val clearance = 102f

    /** Paints a [width] x [height] card washed in [signal] at [requestedAlpha] into a 1 px/dp bitmap. */
    private fun paintWash(signal: Signal, requestedAlpha: Float, width: Int, height: Int): ImageBitmap {
        val fill = colors.ground(Tier.Instrument)
        val tint = colors.signal(signal)
        val peak = safeWashOpacity(fill, tint, requestedAlpha, colors)
        val bitmap = ImageBitmap(width, height)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(width.toFloat(), height.toFloat())) {
            drawRect(fill)
            val glow = coreHorologyGlow(fill, tint, peak, size, layoutDirection)
            drawRect(glow.edge)
            drawRect(glow.corner)
        }
        return bitmap
    }

    /** The lightest pixel a caption can sit on in a [width] x [height] card washed in [signal]. */
    private fun lightestPainted(signal: Signal, requestedAlpha: Float, width: Int, height: Int): Color {
        val fill = colors.ground(Tier.Instrument)
        val pixels = paintWash(signal, requestedAlpha, width, height).toPixelMap()
        var lightest = fill
        for (y in 0..(height - clearance.toInt())) for (x in 0 until width) {
            val pixel = pixels[x, y]
            if (LegibleInk.luminance(pixel) > LegibleInk.luminance(lightest)) lightest = pixel
        }
        return lightest
    }

    private fun channels(color: Color) = color.toArgb().let { listOf(it shr 16 and 0xFF, it shr 8 and 0xFF, it and 0xFF) }

    @Test
    fun theBoundHoldsOnANarrowAndAWidePhoneAndATallAndAShortCard() {
        // 320 and 411 dp phones less the 16 dp page edges; a one-lane and a three-lane Doses card, for Hero and Active washes.
        val washes = listOf(
            { s: Signal -> Wash.Hero(s) } to GooseCore21Tokens.HERO_WASH_ALPHA,
            { s: Signal -> Wash.Active(s) } to GooseCore21Tokens.BENTO_WASH_ALPHA,
        )
        for ((wrapWash, alpha) in washes) {
            for (signal in listOf(Signal.Caffeine, Signal.Sleep, Signal.Recovery)) {
                for ((width, height) in listOf(288 to 236, 288 to 420, 379 to 236, 379 to 420)) {
                    val grounds = LegibleInk.washedCardGrounds(colors, wrapWash(signal), width.toFloat(), height.toFloat(), clearance)
                    assertEquals(colors.surfaceInstrument, grounds.first())
                    val bound = channels(grounds.last())
                    val painted = channels(lightestPainted(signal, alpha, width, height))
                    // Never lighter than the bound (1 for rounding), and not much darker: the bound is the light at
                    // the top-right corner of the upper-right Slava ellipse, which the card paints.
                    painted.zip(bound).forEach { (p, b) ->
                        assertTrue("$signal $alpha $width x $height: painted $painted over bound $bound", p <= b + 1)
                        assertTrue("$signal $alpha $width x $height: bound $bound far over painted $painted", b <= p + 3)
                    }
                }
            }
        }
    }

    @Test
    fun anUnwashedOrPureOledCardHasOneGround() {
        assertEquals(listOf(colors.surfaceInstrument), LegibleInk.washedCardGrounds(colors, Wash.None, 379f, 420f, clearance))
        assertEquals(
            listOf(colors.surfaceInstrument),
            LegibleInk.washedCardGrounds(colors, Wash.Hero(Signal.Caffeine), 379f, 420f, clearance, pureOled = true),
        )
    }

    @Test
    fun theUpperRightWashPeaksAtTopRightAndFallsTowardTheFoot() {
        val pixels = paintWash(Signal.Caffeine, GooseCore21Tokens.HERO_WASH_ALPHA, 379, 420).toPixelMap()
        val topRight = pixels[378, 0]
        val bottomLeft = pixels[0, 419]
        assertTrue(LegibleInk.luminance(topRight) > LegibleInk.luminance(bottomLeft))
        // Both caption regions extend to y = 0, so both include the top-right peak of the Slava wash.
        val low = LegibleInk.washedCardGrounds(colors, Wash.Hero(Signal.Caffeine), 379f, 420f, 102f).last()
        val high = LegibleInk.washedCardGrounds(colors, Wash.Hero(Signal.Caffeine), 379f, 420f, 300f).last()
        assertEquals(low, high)
    }
}
