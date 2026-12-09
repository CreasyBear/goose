package com.noop.ui.goose

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.PkLuminanceLaneModel
import com.noop.ui.designsystem.PkLuminanceStripModel
import com.noop.ui.designsystem.PkWaterfallEvent
import com.noop.ui.designsystem.PkWaterfallEventKind
import com.noop.ui.designsystem.buildPkLuminanceStripCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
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
    private val MIN_OKLAB_DELTA_E = 0.08

    @Test
    fun noTypeRoleIsUnder12spExceptCoordinateRole() {
        val tokens = GooseType.roles
        assertTrue("roles are listed", tokens.size >= 19)
        val allowedSmallRoles = setOf("Coordinate")
        for ((name, style) in tokens) {
            val size = style.fontSize.value
            if (name in allowedSmallRoles) {
                assertEquals("$name is a 12 sp coordinate role", 12f, size, 0.0f)
            } else {
                assertTrue("$name is $size sp, under the ${GooseType.MIN_READABLE_SP} sp floor", size >= GooseType.MIN_READABLE_SP)
            }
        }
        assertEquals(
            "no role may sit under the 12 sp floor",
            0,
            tokens.values.count { it.fontSize.value < GooseType.MIN_READABLE_SP },
        )
    }

    @Test
    fun retiredMonoRolesAreDeletedAndTnumIsScopedToNumericRoles() {
        val tokens = GooseType.roles
        val retiredNames = setOf(
            "MonoMetric", "MonoValue", "MonoValueStrong", "MonoLabel", "MonoCaption", "MonoTick",
            "HeroNumber", "MonoHero", "MonoHeroLarge", "MonoLabelSmall", "MonoCaptionSmall",
        )
        assertTrue(retiredNames.none { it in tokens.keys })
        assertTrue("DiagnosticsMono" in tokens.keys)
        assertEquals(null, GooseType.Coordinate.fontFeatureSettings)
        assertEquals(null, GooseType.Overline.fontFeatureSettings)
        assertEquals(null, GooseType.Caption.fontFeatureSettings)
        assertEquals(null, GooseType.HeroMedium.fontFeatureSettings)
        assertEquals("tnum", GooseType.Monument.fontFeatureSettings)
        assertEquals("tnum", GooseType.TabularSmall.fontFeatureSettings)
    }

    @Test
    fun theSpacingScaleIsTheListedSteps() {
        assertEquals(listOf(4.dp, 8.dp, 12.dp, 16.dp, 24.dp, 32.dp), GooseSpacing.steps)
        assertEquals(GooseSpacing.steps, listOf(
            GooseSpacing.S4, GooseSpacing.S8, GooseSpacing.S12, GooseSpacing.S16, GooseSpacing.S24, GooseSpacing.S32,
        ))
        // The group gap is at least 16 dp, and every named token lands on a step.
        assertTrue(GooseSpacing.Group >= 16.dp)
        listOf(GooseSpacing.Group, GooseSpacing.Section, GooseSpacing.PageEdge, GooseSpacing.PanelGap,
            GooseSpacing.PanelInsetH, GooseSpacing.PanelInsetV).forEach { assertTrue(it in GooseSpacing.steps) }
        // The retired steps are remapped onto the scale, never kept off it.
        @Suppress("DEPRECATION")
        listOf(GooseSpacing.S6, GooseSpacing.S10, GooseSpacing.S14).forEach { assertTrue(it in GooseSpacing.steps) }
    }

    @Test
    fun eachCompoundResolvesToOneColourWhateverItIsCalled() {
        val palette = GooseDarkTokens.compoundPalette
        val seen = mutableMapOf<String, Color>()
        for (spec in PkCompoundCatalog.ALL) {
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
            assertTrue(byId in palette)
            seen[spec.id] = byId
        }
        // The compounds people see most never share a colour.
        val fixed = GooseCompoundColors.fixedSlots.keys.map { seen.getValue(it) }
        assertEquals(fixed.size, fixed.toSet().size)
        // A compound outside the catalog is placed by a stable hash: the same on every call.
        val ibuprofen = GooseCompoundColors.forCompound("Ibuprofen", GooseDarkTokens)
        repeat(5) { assertEquals(ibuprofen, GooseCompoundColors.forCompound("ibuprofen", GooseDarkTokens)) }
        assertEquals(ibuprofen, GooseCompoundColors.forCompound("IBUPROFEN 200 mg".substringBefore(' '), GooseDarkTokens))
    }

    @Test
    fun todaySubstancesDoseLoggerAndWaterfallEmitIdenticalColourPerCompound() {
        val tokens = GooseDarkTokens
        for (compoundId in listOf(PkCompoundCatalog.CAFFEINE.id, PkCompoundCatalog.TIRZEPATIDE_SC.id, PkCompoundCatalog.L_THEANINE.id)) {
            val todayRowColor = GooseCompoundColors.forCompound(compoundId, tokens)
            val loggerColor = GooseCompoundColors.forCompound(compoundId.uppercase(Locale.US), tokens)
            val substancesLegendColor = GooseCompoundColors.forCompound(
                com.noop.ui.glossary.GooseGlossary.resolveCanonicalCompoundId(compoundId)!!,
                tokens,
            )
            // Waterfall event callout resolves strictly by compoundId, never by formatted "8:15 AM Caffeine" title.
            val calloutEvent = PkWaterfallEvent(
                id = "dose-1",
                kind = PkWaterfallEventKind.DOSE,
                epochSec = 1_760_000_000L,
                title = "8:15 AM ${compoundId.replaceFirstChar { it.uppercase() }} 120 mg",
                compoundId = compoundId,
            )
            val waterfallCalloutColor = GooseCompoundColors.forCompound(requireNotNull(calloutEvent.compoundId), tokens)
            val strip = PkLuminanceStripModel(
                windowStartEpochSec = 0L,
                windowEndEpochSec = 86_400L,
                lanes = listOf(PkLuminanceLaneModel(compoundId, compoundId, FloatArray(96) { 1f })),
                bedtimeFraction = null,
                isBedtimeCaution = false,
            )
            val stripColor = buildPkLuminanceStripCache(strip, tokens, 0f, 0f, 96f, 8f, 1f, 1f)
                .rectangles.last().color.copy(alpha = 1f)

            assertEquals("Today vs Logger mismatch for $compoundId", todayRowColor, loggerColor)
            assertEquals("Today vs Substances mismatch for $compoundId", todayRowColor, substancesLegendColor)
            assertEquals("Today vs Waterfall callout mismatch for $compoundId", todayRowColor, waterfallCalloutColor)
            assertEquals("Today vs Luminance strip mismatch for $compoundId", todayRowColor, stripColor)
        }
        assertNotEquals(
            GooseCompoundColors.forCompound(PkCompoundCatalog.CAFFEINE.id, tokens),
            GooseCompoundColors.forCompound(PkCompoundCatalog.TIRZEPATIDE_SC.id, tokens),
        )
    }

    @Test
    fun compoundPaletteSharesNoColourWithASignalRole() {
        val t = GooseDarkTokens
        val palette = t.compoundPalette
        assertEquals(12, palette.size)
        assertEquals(palette.size, palette.toSet().size)
        for (i in palette.indices) {
            for (j in i + 1 until palette.size) {
                val d = oklabDeltaE(palette[i], palette[j])
                assertTrue("compounds[$i] vs [$j] OKLab dE=$d < $MIN_OKLAB_DELTA_E", d >= MIN_OKLAB_DELTA_E)
            }
        }
        val effectAndEnergySignals = listOf(
            t.signalRecoveryHigh,
            t.signalRecoveryMid,
            t.signalRecoveryLow,
            t.signalAmber,
            t.signalNeutralSilver,
            t.signalFoodWarm,
            t.signalBurnCool,
        )
        for (c in palette) {
            for (s in effectAndEnergySignals) {
                val d = oklabDeltaE(c, s)
                assertTrue("compound colour too close to §1.4 effect/energy signal: OKLab dE=$d", d >= MIN_OKLAB_DELTA_E)
            }
        }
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

    /** OKLab Euclidean distance for §1.3-§1.4 perceptual separation (>= 0.08). */
    private fun oklabDeltaE(a: Color, b: Color): Double {
        fun oklab(c: Color): DoubleArray {
            fun lin(x: Float): Double { val v = x.toDouble(); return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4) }
            val r = lin(c.red); val g = lin(c.green); val bl = lin(c.blue)
            fun cbrtSigned(v: Double) = Math.cbrt(v)
            val l = cbrtSigned(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * bl)
            val m = cbrtSigned(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * bl)
            val s = cbrtSigned(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * bl)
            return doubleArrayOf(
                0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
                1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
                0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
            )
        }
        val p = oklab(a); val q = oklab(b)
        return kotlin.math.sqrt((p[0] - q[0]).pow(2) + (p[1] - q[1]).pow(2) + (p[2] - q[2]).pow(2))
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
        assertTrue("Ink300 ~9.5:1 on void canvas ($secondary)", secondary in 9.0..10.2)
        assertTrue("Ink500 ~6.1:1 on void canvas ($tertiary) and clearly below Ink300", tertiary in 5.8..6.5 && secondary - tertiary >= 3.0)
        for (s in listOf(t.surfaceVoid, t.surfaceCanvas, t.surfaceInstrument, t.surfaceSlab, t.surfaceElevated)) {
            assertTrue("tertiary on $s must stay at or above 4.5:1", ratio(t.contentTertiary, s) >= 4.5)
        }
    }

    @Test
    fun theClockFollowsThePhonesSetting() {
        val at = LocalTime.of(14, 5)
        val h24 = GooseDateFormats(is24Hour = true, locale = Locale.US)
        val h12 = GooseDateFormats(is24Hour = false, locale = Locale.US)
        assertEquals("14:05", h24.time(at))
        assertEquals("2:05\u00A0PM", h12.time(at))
        assertEquals("00:00", h24.time(LocalTime.MIDNIGHT))
        assertEquals("12:00\u00A0AM", h12.time(LocalTime.MIDNIGHT))
        assertEquals("12:00\u00A0PM", h12.time(LocalTime.NOON))
        assertEquals("23:08 – 06:38", h24.timeRange(LocalTime.of(23, 8), LocalTime.of(6, 38)))
        assertEquals("11:08\u00A0PM – 6:38\u00A0AM", h12.timeRange(LocalTime.of(23, 8), LocalTime.of(6, 38)))
        val zone = ZoneId.of("UTC")
        val instant = Instant.parse("2026-12-05T14:05:00Z")
        assertEquals("14:05", h24.time(instant, zone))
        assertEquals("2:05\u00A0PM", h12.time(instant, zone))
        assertEquals("14", h24.hourTick(14))
        assertEquals("2p", h12.hourTick(14))
        assertEquals("12a", h12.hourTick(0))
        assertEquals("06:00", h24.hourLabel(6))
        assertEquals("12:00", h24.hourLabel(12))
        assertEquals("18:00", h24.hourLabel(18))
        assertEquals("23:00", h24.hourLabel(23))
        assertEquals("6 AM", h12.hourLabel(6))
        assertEquals("12 PM", h12.hourLabel(12))
        assertEquals("6 PM", h12.hourLabel(18))
        assertEquals("11 PM", h12.hourLabel(23))
    }

    @Test
    fun theDateOrderFollowsTheLocaleAndNeverMixesOnOnePhone() {
        val day = LocalDate.of(2026, 12, 5)
        val end = LocalDate.of(2026, 12, 12)
        val us = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val au = GooseDateFormats(is24Hour = true, locale = Locale("en", "AU"))
        assertEquals("Dec 5", us.dayMonth(day))
        assertEquals("5 Dec", au.dayMonth(day))
        assertEquals("Dec 5 – Dec 12", us.dateRange(day, end))
        assertEquals("5 Dec – 12 Dec", au.dateRange(day, end))
        assertEquals("Sat, Dec 5", us.weekdayDayMonth(day))
        assertEquals("Sat 5 Dec", au.weekdayDayMonth(day))
    }
}
