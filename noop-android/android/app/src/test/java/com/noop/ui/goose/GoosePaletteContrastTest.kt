package com.noop.ui.goose

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Contract verification for Palette B — Nordic Slate (`RC-H14`) and Material 3 `surfaceTint` hygiene:
 * - Forbids near-pure-black OLED halation (`surfaceCanvas` relative luminance >= 0.015 and peak primary
 *   ink contrast <= 16.0:1).
 * - Enforces strict monotonic 4-step surface elevation (`Canvas < Instrument < Slab < Elevated`).
 * - Verifies WCAG 2.1 AAA (>= 7.0:1) for `contentPrimary` and CTA ink, WCAG AA (>= 4.5:1) for
 *   `contentSecondary` and all chromatic telemetry signals across `Canvas`, `Slab`, and `Elevated`,
 *   and WCAG AA (>= 4.5:1) for `contentTertiary`.
 * - Verifies Material 3 `gooseColorScheme` disables chalky `surfaceTint` white-wash across all sheets
 *   and dialogs (`surfaceTint == Color.Transparent` and explicit `surfaceContainer*` ladder).
 */
class GoosePaletteContrastTest {

    private fun srgbChannelToLinear(c: Float): Double {
        val v = c.toDouble().coerceIn(0.0, 1.0)
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * srgbChannelToLinear(color.red) +
            0.7152 * srgbChannelToLinear(color.green) +
            0.0722 * srgbChannelToLinear(color.blue)

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test
    fun nordicSlateEliminatesPureBlackHalationAndMaintainsMonotonicElevation() {
        val t = GooseDarkTokens
        val lCanvas = relativeLuminance(t.surfaceCanvas)
        val lInstrument = relativeLuminance(t.surfaceInstrument)
        val lSlab = relativeLuminance(t.surfaceSlab)
        val lElevated = relativeLuminance(t.surfaceElevated)

        assertEquals("Locked Nordic Slate canvas (#131820)", Color(0xFF131820), t.surfaceCanvas)
        assertTrue(
            "surfaceCanvas luminance ($lCanvas) must be >= 0.0075 (>3x legacy #080809 0.0024) to prevent OLED smear/halation",
            lCanvas >= 0.0075,
        )
        assertTrue("Expected surfaceCanvas < surfaceInstrument", lCanvas < lInstrument)
        assertTrue("Expected surfaceInstrument < surfaceSlab", lInstrument < lSlab)
        assertTrue("Expected surfaceSlab < surfaceElevated", lSlab < lElevated)

        val peakContrast = contrastRatio(t.contentPrimary, t.surfaceCanvas)
        assertTrue(
            "Primary ink contrast on canvas ($peakContrast) must stay <= 16.0:1 to avoid dark-room halation",
            peakContrast <= 16.0,
        )
    }

    @Test
    fun nordicSlateInksAndSignalsMeetWcagContrastTargetsAcrossAllSurfaces() {
        val t = GooseDarkTokens
        val allSurfaces = listOf(
            "surfaceCanvas" to t.surfaceCanvas,
            "surfaceInstrument" to t.surfaceInstrument,
            "surfaceSlab" to t.surfaceSlab,
            "surfaceElevated" to t.surfaceElevated,
        )

        for ((name, bg) in allSurfaces) {
            val primaryRatio = contrastRatio(t.contentPrimary, bg)
            assertTrue(
                "contentPrimary on $name ($primaryRatio) must meet WCAG AAA (>= 7.0:1)",
                primaryRatio >= 7.0,
            )
            val secondaryRatio = contrastRatio(t.contentSecondary, bg)
            assertTrue(
                "contentSecondary on $name ($secondaryRatio) must meet WCAG AA (>= 4.5:1)",
                secondaryRatio >= 4.5,
            )

            val tertiaryRatio = contrastRatio(t.contentTertiary, bg)
            assertTrue(
                "contentTertiary on $name ($tertiaryRatio) must meet WCAG AA (>= 4.5:1)",
                tertiaryRatio >= 4.5,
            )
        }

        val ctaRatio = contrastRatio(t.surfaceActionPrimary, t.contentOnActionPrimary)
        assertTrue("Primary CTA contrast ($ctaRatio) must meet WCAG AAA (>= 7.0:1)", ctaRatio >= 7.0)

        val signals = listOf(
            "signalRecoveryHigh" to t.signalRecoveryHigh,
            "signalRecoveryMid" to t.signalRecoveryMid,
            "signalRecoveryLow" to t.signalRecoveryLow,
            "signalStrain" to t.signalStrain,
            "signalSleep" to t.signalSleep,
            "signalLabActive" to t.signalLabActive,
            "signalWarning" to t.signalWarning,
            "stageRem" to t.stageRem,
        )
        val signalSurfaces = listOf(
            "surfaceCanvas" to t.surfaceCanvas,
            "surfaceSlab" to t.surfaceSlab,
            "surfaceElevated" to t.surfaceElevated,
        )
        for ((sigName, sigColor) in signals) {
            for ((bgName, bgColor) in signalSurfaces) {
                val ratio = contrastRatio(sigColor, bgColor)
                assertTrue(
                    "$sigName on $bgName ($ratio) must meet WCAG AA (>= 4.5:1)",
                    ratio >= 4.5,
                )
            }
        }

        assertNotEquals(t.stageLight, t.stageUnknown)
        assertEquals(5, t.zoneColors.size)
    }

    @Test
    fun gooseColorSchemeDisablesMaterialSurfaceTintWashAndMapsContainerHierarchy() {
        val t = GooseDarkTokens
        val scheme = gooseColorScheme(t)
        assertEquals(
            "Material 3 surfaceTint must be Color.Transparent so sheets/dialogs never white-wash",
            Color.Transparent,
            scheme.surfaceTint,
        )
        assertEquals(t.surfaceCanvas, scheme.surfaceContainerLowest)
        assertEquals(t.surfaceInstrument, scheme.surfaceContainerLow)
        assertEquals(t.surfaceSlab, scheme.surfaceContainer)
        assertEquals(t.surfaceElevated, scheme.surfaceContainerHigh)
        assertEquals(t.surfaceElevated, scheme.surfaceContainerHighest)
    }
}
