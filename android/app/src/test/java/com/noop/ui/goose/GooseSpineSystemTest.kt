package com.noop.ui.goose

import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.SpineSpacing
import com.noop.ui.designsystem.SpineType
import com.noop.ui.designsystem.components.keepTogether
import com.noop.ui.designsystem.field.PkFieldBuilder

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.ui.designsystem.GooseCompoundColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The design system's frozen contract (R5 spine): the type floor, the spacing steps, one colour per compound,
 * three visibly separate greys, one meaning per hue, and one clock that follows the phone.
 */
class GooseSpineSystemTest {
    private val MIN_DELTA_E = 10.0

    @Test
    fun noTypeRoleIsUnder12spExceptCoordinateRole() {
        val tokens = SpineType.roles
        assertTrue("roles are listed", tokens.size >= 19)
        val allowedSmallRoles = setOf("Coordinate")
        for ((name, style) in tokens) {
            val size = style.fontSize.value
            if (name in allowedSmallRoles) {
                assertEquals("$name is a 12 sp coordinate role", 12f, size, 0.0f)
            } else {
                assertTrue("$name is $size sp, under the ${SpineType.MIN_READABLE_SP} sp floor", size >= SpineType.MIN_READABLE_SP)
            }
        }
        assertEquals(
            "no role may sit under the 12 sp floor",
            0,
            tokens.values.count { it.fontSize.value < SpineType.MIN_READABLE_SP },
        )
    }

    @Test
    fun retiredMonoRolesAreDeletedAndTnumIsScopedToNumericRoles() {
        val tokens = SpineType.roles
        val retiredNames = setOf(
            "MonoMetric", "MonoValue", "MonoValueStrong", "MonoLabel", "MonoCaption", "MonoTick",
            "HeroNumber", "MonoHero", "MonoHeroLarge", "MonoLabelSmall", "MonoCaptionSmall",
        )
        assertTrue(retiredNames.none { it in tokens.keys })
        assertTrue("DiagnosticsMono" in tokens.keys)
        assertEquals(null, GooseType.Coordinate.fontFeatureSettings)
        assertEquals(null, GooseType.Overline.fontFeatureSettings)
        assertEquals(null, GooseType.Caption.fontFeatureSettings)
        assertEquals(null, SpineType.HeroMedium.fontFeatureSettings)
        assertEquals("tnum", GooseType.Monument.fontFeatureSettings)
        assertEquals("tnum", GooseType.TabularSmall.fontFeatureSettings)
    }

    /** `type.md`, "Breaks": each piece stays on one line, and a line may break only between pieces. */
    @Test
    fun numbersDatesAndNamesStayWholeWhenALineBreaks() {
        fun pieces(text: String) = keepTogether(text).split(' ').map { it.replace('\u00A0', ' ') }
        assertEquals(listOf("0.25 mg", "Semaglutide", "(SC Weekly),", "now"), pieces("0.25 mg Semaglutide (SC Weekly), now"))
        assertEquals(listOf("Delete", "Sat 19 Dec,", "21:00"), pieces("Delete Sat 19 Dec, 21:00"))
        assertEquals(listOf("Vitamin", "D3", "(Cholecalciferol)"), pieces("Vitamin D3 (Cholecalciferol)"))
        assertEquals(listOf("83 mg est."), pieces("83 mg est."))
        // A line could break after a hyphen, and after the slash of a unit, without a space.
        assertEquals("BPC-\u2060157", keepTogether("BPC-157"))
        assertEquals("mg/\u2060mL", keepTogether("mg/mL"))
        // A sentence in brackets is not a name. It breaks as usual.
        assertEquals("(it started an hour after dinner)", keepTogether("(it started an hour after dinner)"))
    }

    @Test
    fun theSpacingScaleIsTheListedSteps() {
        // The Goose UI system's seven steps, and 32 for the screens not rebuilt yet.
        assertEquals(listOf(4.dp, 8.dp, 12.dp, 16.dp, 20.dp, 24.dp, 32.dp, 40.dp), SpineSpacing.steps)
        assertEquals(SpineSpacing.steps, listOf(
            SpineSpacing.S4, SpineSpacing.S8, SpineSpacing.S12, SpineSpacing.S16, SpineSpacing.S20, SpineSpacing.S24,
            SpineSpacing.S32, SpineSpacing.S40,
        ))
        assertEquals(20.dp, SpineSpacing.PageMargin)
        // The group gap is at least 16 dp, and every named token lands on a step.
        assertTrue(SpineSpacing.Group >= 16.dp)
        listOf(SpineSpacing.Group, SpineSpacing.Section, SpineSpacing.PageEdge, SpineSpacing.PanelGap,
            SpineSpacing.PanelInsetH, SpineSpacing.PanelInsetV).forEach { assertTrue(it in SpineSpacing.steps) }
        // The retired steps are remapped onto the scale, never kept off it.
        @Suppress("DEPRECATION")
        listOf(SpineSpacing.S6, SpineSpacing.S10, SpineSpacing.S14).forEach { assertTrue(it in SpineSpacing.steps) }
    }

    @Test
    fun eachCompoundResolvesToOneColourWhateverItIsCalled() {
        val palette = GooseDarkTokens.compoundPalette
        val unplaced = GooseDarkTokens.core21.textTertiary
        for (spec in ClinicalCatalog.ALL) {
            val byId = GooseCompoundColors.forCompound(spec.id, GooseDarkTokens)
            val forms = buildList {
                add(spec.id)
                add(spec.id.uppercase(Locale.US))
                add(spec.id.replace('_', ' '))
                add(" ${spec.id} ")
                addAll(spec.aliases)
                add(spec.name)
            }
            for (form in forms) {
                assertEquals("'$form' must resolve like ${spec.id}", byId, GooseCompoundColors.forCompound(form, GooseDarkTokens))
            }
            if (PkFieldBuilder.isKineticModelSupported(spec.model)) {
                assertTrue("${spec.id} has a curve, so a place", byId in palette)
            } else {
                assertEquals("${spec.id} has no curve, so no place", unplaced, byId)
            }
        }
        // A compound the catalogue does not know has no place until the store gives it one, so its name gives it no colour.
        assertEquals(unplaced, GooseCompoundColors.forCompound("Ibuprofen", GooseDarkTokens))
    }

    @Test
    fun todaySubstancesDoseLoggerAndWaterfallEmitIdenticalColourPerCompound() {
        val tokens = GooseDarkTokens
        for (compoundId in listOf(ClinicalCatalog.CAFFEINE.id, ClinicalCatalog.TIRZEPATIDE_SC.id, ClinicalCatalog.L_THEANINE.id)) {
            val todayRowColor = GooseCompoundColors.forCompound(compoundId, tokens)
            val loggerColor = GooseCompoundColors.forCompound(compoundId.uppercase(Locale.US), tokens)
            val substancesLegendColor = GooseCompoundColors.forCompound(
                com.noop.ui.glossary.GooseGlossary.resolveCanonicalCompoundId(compoundId)!!,
                tokens,
            )
            assertEquals("Today vs Logger mismatch for $compoundId", todayRowColor, loggerColor)
            assertEquals("Today vs Substances mismatch for $compoundId", todayRowColor, substancesLegendColor)
        }
        assertNotEquals(
            GooseCompoundColors.forCompound(ClinicalCatalog.CAFFEINE.id, tokens),
            GooseCompoundColors.forCompound(ClinicalCatalog.TIRZEPATIDE_SC.id, tokens),
        )
    }

    @Test
    fun oneHuePerMeaning() {
        val t = GooseDarkTokens
        assertNotEquals("destructive is not the warning colour", t.signalWarning, t.signalDestructive)
        assertNotEquals("a door is not a signal", t.contentDoor, t.signalStrain)
        val stages = listOf(t.stageAwake, t.stageRem, t.stageLight, t.stageDeep)
        val nonSleepSignals = listOf(t.signalStrain, t.signalWarning, t.signalRecoveryHigh, t.signalRecoveryMid, t.signalRecoveryLow)
        for (c in stages) for (x in nonSleepSignals) assertTrue("a sleep stage is too close to a signal hue", deltaE(c, x) >= MIN_DELTA_E)
        val allSignals = nonSleepSignals + t.signalSleep
        for (c in t.zoneColors) for (x in allSignals + stages + listOf(t.contentDoor, t.signalDestructive))
            assertTrue("an HR zone is too close to another meaning", deltaE(c, x) >= MIN_DELTA_E)
        assertTrue("destructive is not a compound", t.compoundPalette.all { it != t.signalDestructive })
        assertEquals(5, t.zoneColors.toSet().size)
        assertEquals("the dock's inactive ink is the tertiary grey, not a third grey", t.contentTertiary, t.contentDockInactive)
    }

    /** CIE76 distance in Lab; under 10 two hues read as the same colour at chart sizes. */
    private fun deltaE(a: Color, b: Color): Double {
        fun lab(c: Color): DoubleArray {
            fun lin(x: Float): Double { val v = x.toDouble(); return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4) }
            val r = lin(c.red); val g = lin(c.green); val bl = lin(c.blue)
            fun f(t: Double) = if (t > 0.008856) Math.cbrt(t) else 7.787 * t + 16.0 / 116.0
            val x = f((0.4124 * r + 0.3576 * g + 0.1805 * bl) / 0.95047)
            val y = f(0.2126 * r + 0.7152 * g + 0.0722 * bl)
            val z = f((0.0193 * r + 0.1192 * g + 0.9505 * bl) / 1.08883)
            return doubleArrayOf(116 * y - 16, 500 * (x - y), 200 * (y - z))
        }
        val p = lab(a); val q = lab(b)
        return kotlin.math.sqrt((p[0] - q[0]).pow(2) + (p[1] - q[1]).pow(2) + (p[2] - q[2]).pow(2))
    }

    private fun lum(c: Color): Double {
        fun f(x: Float): Double { val v = x.toDouble(); return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * f(c.red) + 0.7152 * f(c.green) + 0.0722 * f(c.blue)
    }
    private fun ratio(a: Color, b: Color): Double = (max(lum(a), lum(b)) + 0.05) / (min(lum(a), lum(b)) + 0.05)

    @Test
    fun threeGreysAreVisiblyApartAndAllReadable() {
        val t = GooseDarkTokens
        val canvas = t.surfaceCanvas
        val ink = ratio(t.contentPrimary, canvas)
        val secondary = ratio(t.contentSecondary, canvas)
        val tertiary = ratio(t.contentTertiary, canvas)
        assertTrue("Ink100 ~17.8:1 on void canvas ($ink)", ink in 17.0..18.5)
        assertTrue("Ink300 ~9.9:1 on void canvas ($secondary)", secondary in 9.0..10.5)
        assertTrue("Ink500 ~8.0:1 on void canvas ($tertiary) and clearly below Ink300", tertiary in 7.5..8.5 && secondary - tertiary >= 1.8)
        for (s in listOf(t.surfaceVoid, t.surfaceCanvas, t.surfaceInstrument, t.surfaceSlab, t.surfaceElevated)) {
            assertTrue("tertiary on $s must stay at or above 4.5:1", ratio(t.contentTertiary, s) >= 4.5)
        }
    }

    @Test
    fun theClockIsTwentyFourHourInEveryLocale() {
        for (locale in listOf(Locale.US, Locale("en", "AU"))) {
            val dates = GooseDateFormats(locale)
            assertEquals("14:05", dates.time(LocalTime.of(14, 5)))
            assertEquals("00:00", dates.time(LocalTime.MIDNIGHT))
            assertEquals("23:08 to 06:38", dates.timeRange(LocalTime.of(23, 8), LocalTime.of(6, 38)))
            assertEquals("14:05", dates.time(Instant.parse("2026-12-05T14:05:00Z"), ZoneId.of("UTC")))
            assertEquals("14", dates.hourTick(14))
            assertEquals(listOf("06:00", "12:00", "23:00"), listOf(6, 12, 23).map(dates::hourLabel))
        }
        assertEquals("21:07", com.noop.domain.GooseClockText.of(21, 7))
    }
}
