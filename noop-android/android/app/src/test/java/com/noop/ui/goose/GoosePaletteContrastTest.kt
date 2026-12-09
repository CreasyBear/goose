package com.noop.ui.goose

import androidx.compose.ui.graphics.Color
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.ui.designsystem.GooseCompoundColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Contract verification for Neural-Cortex `#030406` OLED void (`surfaceVoid == surfaceCanvas`) and
 * Material 3 `surfaceTint` hygiene:
 * - Enforces `#030406` void (`surfaceVoid == surfaceCanvas == Color(0xFF030406)`).
 * - Verifies `Ink100` (`>= 17.0:1`), `Ink300` (`>= 9.0:1`), `Ink500` (`>= 6.0:1`), and
 *   `Ink500HC` (`>= 8.0:1`) contrast against `#030406` void.
 * - Verifies all §1.4 signals meet WCAG AA (`>= 4.5:1`) on void.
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
    fun neuralCortexUsesOledVoidAndMeetsInkRampContrastTargets() {
        val t = GooseDarkTokens
        val expectedVoid = Color(0xFF030406)

        assertEquals("Locked OLED void surfaceVoid (#030406)", expectedVoid, t.surfaceVoid)
        assertEquals("surfaceCanvas must equal surfaceVoid (#030406)", expectedVoid, t.surfaceCanvas)
        assertEquals("surfaceVoid == surfaceCanvas", t.surfaceVoid, t.surfaceCanvas)

        val ink100Ratio = contrastRatio(t.contentPrimary, t.surfaceVoid)
        val ink300Ratio = contrastRatio(t.contentSecondary, t.surfaceVoid)
        val ink500Ratio = contrastRatio(t.contentTertiary, t.surfaceVoid)
        val ink500HcRatio = contrastRatio(t.contentTertiaryHighContrast, t.surfaceVoid)

        assertTrue("Ink100 on void ($ink100Ratio) must be >= 17.0:1", ink100Ratio >= 17.0)
        assertTrue("Ink300 on void ($ink300Ratio) must be >= 9.0:1", ink300Ratio >= 9.0)
        assertTrue("Ink500 on void ($ink500Ratio) must be >= 6.0:1", ink500Ratio >= 6.0)
        assertTrue("Ink500HC on void ($ink500HcRatio) must be >= 8.0:1", ink500HcRatio >= 8.0)

        val ctaRatio = contrastRatio(t.surfaceActionPrimary, t.contentOnActionPrimary)
        assertTrue("Primary CTA contrast ($ctaRatio) must meet WCAG AAA (>= 7.0:1)", ctaRatio >= 7.0)
    }

    @Test
    fun neuralCortexSignalsMeetWcagContrastTargetsOnVoid() {
        val t = GooseDarkTokens
        val bg = t.surfaceVoid

        val signals = listOf(
            "signalRecoveryHigh" to t.signalRecoveryHigh,
            "signalRecoveryMid" to t.signalRecoveryMid,
            "signalRecoveryLow" to t.signalRecoveryLow,
            "signalAmber" to t.signalAmber,
            "signalNeutralSilver" to t.signalNeutralSilver,
            "signalFoodWarm" to t.signalFoodWarm,
            "signalBurnCool" to t.signalBurnCool,
            "signalProtein" to t.signalProtein,
            "signalStrain" to t.signalStrain,
            "signalSleep" to t.signalSleep,
            "signalLabActive" to t.signalLabActive,
            "signalWarning" to t.signalWarning,
            "signalDestructive" to t.signalDestructive,
            "contentDoor" to t.contentDoor,
            "stageRem" to t.stageRem,
        )
        for ((sigName, sigColor) in signals) {
            val ratio = contrastRatio(sigColor, bg)
            assertTrue(
                "$sigName on surfaceVoid ($ratio) must meet WCAG AA (>= 4.5:1)",
                ratio >= 4.5,
            )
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

    @Test
    fun pureOledModeOverridesAllSurfacesToTrueBlack() {
        val t = resolveGooseTokens(pureOled = true, highContrast = true)
        val pureBlack = Color(0xFF000000)
        assertEquals(pureBlack, t.surfaceCanvas)
        assertEquals(pureBlack, t.surfaceVoid)
        assertEquals(pureBlack, t.surfaceInstrument)
        assertEquals(pureBlack, t.surfaceSlab)
        assertEquals(pureBlack, t.surfaceElevated)
        assertEquals(pureBlack, t.surfaceDock)
        assertEquals(pureBlack, t.surfaceScrimBottomSolid)
        assertEquals(pureBlack, t.chartHaloKnockout)
        assertEquals(Color(0xEB000000), t.surfaceScrimBottomMid)
        assertTrue(contrastRatio(t.contentTertiary, t.surfaceCanvas) >= 8.0)
    }

    private fun hueDegrees(c: Color): Double {
        val r = c.red.toDouble()
        val g = c.green.toDouble()
        val b = c.blue.toDouble()
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        if (delta == 0.0) return 0.0
        val raw = when (maxC) {
            r -> ((g - b) / delta) % 6.0
            g -> ((b - r) / delta) + 2.0
            else -> ((r - g) / delta) + 4.0
        }
        return ((raw * 60.0) + 360.0) % 360.0
    }

    private fun hueSeparation(a: Color, b: Color): Double {
        val d = abs(hueDegrees(a) - hueDegrees(b)) % 360.0
        return min(d, 360.0 - d)
    }

    private fun oklabDeltaE(a: Color, b: Color): Double {
        fun oklab(c: Color): DoubleArray {
            val r = srgbChannelToLinear(c.red)
            val g = srgbChannelToLinear(c.green)
            val bl = srgbChannelToLinear(c.blue)
            val l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * bl)
            val m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * bl)
            val s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * bl)
            return doubleArrayOf(
                0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
                1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
                0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
            )
        }
        val p = oklab(a)
        val q = oklab(b)
        return sqrt((p[0] - q[0]).pow(2) + (p[1] - q[1]).pow(2) + (p[2] - q[2]).pow(2))
    }

    @Test
    fun caffeineAndTirzepatideMeetContrastHueAndOklabSeparationContracts() {
        val t = GooseDarkTokens
        val pureBlack = Color(0xFF000000)
        val caffeine = GooseCompoundColors.forCompound(PkCompoundCatalog.CAFFEINE.id, t)
        val tirzepatide = GooseCompoundColors.forCompound(PkCompoundCatalog.TIRZEPATIDE_SC.id, t)
        val lTheanine = GooseCompoundColors.forCompound(PkCompoundCatalog.L_THEANINE.id, t)
        val ethanol = GooseCompoundColors.forCompound(PkCompoundCatalog.ETHANOL.id, t)

        for ((name, color) in listOf("Caffeine" to caffeine, "Tirzepatide" to tirzepatide)) {
            val voidRatio = contrastRatio(color, t.surfaceVoid)
            val pureRatio = contrastRatio(color, pureBlack)
            assertTrue("$name contrast on #030406 ($voidRatio) must be >= 4.5:1", voidRatio >= 4.5)
            assertTrue("$name contrast on #000000 ($pureRatio) must be >= 4.5:1", pureRatio >= 4.5)
        }

        val distinctFromCaffeine = listOf(
            "signalRecoveryHigh" to t.signalRecoveryHigh,
            "signalRecoveryMid" to t.signalRecoveryMid,
            "signalRecoveryLow" to t.signalRecoveryLow,
            "signalAmber" to t.signalAmber,
            "Ethanol" to ethanol,
            "signalStrain" to t.signalStrain,
            "signalLabActive" to t.signalLabActive,
            "contentDoor" to t.contentDoor,
            "L-Theanine" to lTheanine,
            "Tirzepatide" to tirzepatide,
        )
        for ((peerName, peer) in distinctFromCaffeine) {
            val dHue = hueSeparation(caffeine, peer)
            val dE = oklabDeltaE(caffeine, peer)
            assertTrue("Caffeine vs $peerName hue sep ($dHue deg) must be >= 30 deg", dHue >= 30.0)
            assertTrue("Caffeine vs $peerName OKLab deltaE ($dE) must be >= 0.08", dE >= 0.08)
        }

        val tirzHueVsLTheanine = hueSeparation(tirzepatide, lTheanine)
        val tirzDeVsLTheanine = oklabDeltaE(tirzepatide, lTheanine)
        assertTrue("Tirzepatide vs L-Theanine hue sep ($tirzHueVsLTheanine deg) must be >= 30 deg", tirzHueVsLTheanine >= 30.0)
        assertTrue("Tirzepatide vs L-Theanine OKLab deltaE ($tirzDeVsLTheanine) must be >= 0.08", tirzDeVsLTheanine >= 0.08)

        for (i in t.compoundPalette.indices) {
            for (j in i + 1 until t.compoundPalette.size) {
                val dE = oklabDeltaE(t.compoundPalette[i], t.compoundPalette[j])
                assertTrue("compoundPalette[$i] vs [$j] OKLab deltaE ($dE) must be >= 0.08", dE >= 0.08)
            }
        }
    }

    @Test
    fun typographyZeroTrackingUnder18SpAndCoordinateMeets12SpFloor() {
        assertTrue(
            "Coordinate fontSize (${GooseType.Coordinate.fontSize.value}) must meet >= ${GooseType.MIN_READABLE_SP}",
            GooseType.Coordinate.fontSize.value >= GooseType.MIN_READABLE_SP,
        )
        for ((role, style) in GooseType.roles) {
            if (style.fontSize.value <= 18f) {
                assertEquals(
                    "$role (${style.fontSize}) must use zero letterSpacing",
                    0f,
                    style.letterSpacing.value,
                    0.001f,
                )
            }
        }
        assertEquals(0f, GooseType.Title.letterSpacing.value, 0.001f)
        assertEquals(0f, GooseType.Headline.letterSpacing.value, 0.001f)
    }
}
