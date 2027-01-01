package com.noop.ui.goose

import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.SpineType
import com.noop.ui.designsystem.gooseColorScheme
import com.noop.ui.designsystem.resolveGooseTokens

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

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

    /** `colour.md`, "Text" and "Floors": every text colour reads at 4.5:1 on every surface it can sit on. */
    @Test
    fun gooseUiTextMeetsItsFloorOnTheFourSurfaces() {
        for (highContrast in listOf(false, true)) {
            val t = resolveGooseTokens(highContrast = highContrast)
            val surfaces = listOf("page" to t.page, "sheet" to t.sheet, "raised" to t.raised, "pressed" to t.pressed)
            val texts = listOf(
                "textPrimary" to t.textPrimary, "textSecondary" to t.textSecondary, "textTertiary" to t.textTertiary,
            )
            for ((textName, text) in texts) for ((surfaceName, surface) in surfaces) {
                val ratio = contrastRatio(text, surface)
                assertTrue("$textName on $surfaceName ($ratio) must be >= 4.5:1", ratio >= 4.5)
            }
            assertTrue("textOnMain on the main button", contrastRatio(t.textOnMain, t.textPrimary) >= 4.5)
        }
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
    fun pureOledModeOverridesGroundToTrueBlackAndStepsObsidianSurfaces() {
        val t = resolveGooseTokens(pureOled = true, highContrast = true)
        val pureBlack = Color(0xFF000000)
        assertEquals(pureBlack, t.surfaceCanvas)
        assertEquals(pureBlack, t.surfaceVoid)
        assertEquals(Color(0xFF05070A), t.surfaceInstrument)
        assertEquals(Color(0xFF0B0E14), t.surfaceSlab)
        assertEquals(Color(0x0FFFFFFF), t.surfaceSlabWash)
        assertEquals(Color(0xFF121720), t.surfaceElevated)
        assertEquals(Color(0xEB0D1118), t.surfaceDock)
        assertEquals(Color(0x26FFFFFF), t.surfaceHairlineRim)
        assertEquals(Color(0x26FFFFFF), t.borderHairline)
        assertEquals(Color(0x33FFFFFF), t.borderDock)
        assertEquals(pureBlack, t.surfaceScrimBottomSolid)
        assertEquals(pureBlack, t.chartHaloKnockout)
        assertEquals(pureBlack, t.contentOnActionPrimary)
        assertEquals(Color(0xEB000000), t.surfaceScrimBottomMid)
        assertTrue(contrastRatio(t.contentTertiary, t.surfaceCanvas) >= 8.0)
    }

    @Test
    fun typographyZeroTrackingUnder18SpAndCoordinateMeets12SpFloor() {
        assertTrue(
            "Coordinate fontSize (${GooseType.Coordinate.fontSize.value}) must meet >= ${SpineType.MIN_READABLE_SP}",
            GooseType.Coordinate.fontSize.value >= SpineType.MIN_READABLE_SP,
        )
        for ((role, style) in SpineType.roles) {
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
