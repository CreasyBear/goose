package com.noop.ui.designsystem

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ui.glossary.GooseDataSourceKind
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Android half of the design-token contract. `spec/design-tokens.json` is generated from the Kotlin sources by
 * `tools/gen_design_tokens.py`, which parses text; this test reads the live Kotlin objects instead, so a value the
 * parser reads wrongly, or a token added in Kotlin and missed by the parser, fails here. Each section checks both
 * ways: every JSON entry equals Kotlin, and every Kotlin token has a JSON entry. The Swift half is
 * `DesignTokensParityTests.swift`; both also resolve the same 1,000 synthetic compound names.
 */
class DesignTokensParityTest {
    init {
        // Plain JVM tests have no Application.attachBaseContext to install the bundled faces.
        com.noop.ui.installGooseDesign()
    }

    private fun noopAndroidFile(path: String): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val file = listOf(File(cwd, "../../$path"), File(cwd, "../$path"), File(cwd, path)).firstOrNull(File::isFile)
        assertNotNull("$path not found from $cwd; parity must fail closed", file)
        return file!!
    }

    private val tokens = JSONObject(noopAndroidFile("spec/design-tokens.json").readText())
    private val color = tokens.getJSONObject("color")

    private fun JSONObject.keySet(): Set<String> = keys().asSequence().toSet()
    private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
    private fun JSONArray.doubles(): List<Double> = List(length()) { getDouble(it) }
    private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else getString(key)

    private fun hex(c: Color): String {
        val argb = c.toArgb()
        val rgb = "%06X".format(argb and 0xFFFFFF)
        val a = (argb ushr 24) and 0xFF
        return if (a == 0xFF) "#$rgb" else "#$rgb%02X".format(a)
    }

    private fun lowerFirst(s: String) = s.replaceFirstChar(Char::lowercaseChar)
    private fun screamingToCamel(s: String) =
        s.lowercase().split('_').let { p -> p.first() + p.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } }

    /** Instance fields of a data class / static fields of an object, by declared type. */
    private fun instanceFields(cls: Class<*>, type: Class<*>): List<Field> =
        cls.declaredFields.filter { !Modifier.isStatic(it.modifiers) && it.type == type }.onEach { it.isAccessible = true }

    private fun staticFields(cls: Class<*>, type: Class<*>): List<Field> =
        cls.declaredFields.filter { Modifier.isStatic(it.modifiers) && it.type == type && it.name != "INSTANCE" }
            .onEach { it.isAccessible = true }

    /** Every `Color` role of a [GooseTokens] (including nested [GooseCore21Tokens]), by property name. */
    private fun roleColors(t: GooseTokens): Map<String, String> =
        instanceFields(GooseTokens::class.java, java.lang.Long.TYPE).associate { it.name to hex(Color(it.getLong(t).toULong())) } +
            instanceFields(GooseCore21Tokens::class.java, java.lang.Long.TYPE).associate { it.name to hex(Color(it.getLong(t.core21).toULong())) }

    @Test
    fun formatIsOne() = assertEquals(1, tokens.getInt("tokensFormat"))

    @Test
    fun primitivesMatchKotlinBothWays() {
        // GoosePrimitives is private to GooseTokenDefinitions.kt, so it is read by reflection rather than widened.
        val cls = Class.forName("com.noop.ui.designsystem.GoosePrimitives")
        val kotlin = staticFields(cls, java.lang.Long.TYPE).associate { lowerFirst(it.name) to hex(Color(it.getLong(null).toULong())) }
        val json = color.getJSONObject("primitives")
        assertEquals(kotlin.keys, json.keySet())
        kotlin.forEach { (k, v) -> assertEquals(k, v, json.getString(k)) }
    }

    @Test
    fun rolesMatchKotlinBothWays() {
        val kotlin = roleColors(GooseDarkTokens)
        val json = color.getJSONObject("roles")
        assertEquals(kotlin.keys, json.keySet())
        kotlin.forEach { (k, v) -> assertEquals(k, v, json.getString(k)) }
        assertEquals(GooseDarkTokens.zoneColors.map(::hex), color.getJSONArray("zoneColors").strings())
        assertEquals(GooseDarkTokens.compoundPalette.map(::hex), tokens.getJSONArray("compoundPalette").strings())
        val lists = instanceFields(GooseTokens::class.java, List::class.java).map { it.name }.toSet()
        assertEquals(setOf("zoneColors", "compoundPalette"), lists)
    }

    @Test
    fun variantsMatchResolveGooseTokens() {
        val roles = color.getJSONObject("roles")
        val variants = color.getJSONObject("variants")
        val oled = variants.getJSONObject("pureOled").getJSONObject("set")
        val hc = variants.getJSONObject("highContrast")
        val hcCopies = hc.getJSONObject("copyRole")
        val hcValues = hc.getJSONObject("set")
        val scrim = color.getJSONObject("materialScrim")
        for (pureOled in listOf(false, true)) for (highContrast in listOf(false, true)) {
            val expected = roles.keySet().associateWith { roles.getString(it) }.toMutableMap()
            if (pureOled) oled.keySet().forEach { expected[it] = oled.getString(it) }
            if (highContrast) {
                hcCopies.keySet().forEach { expected[it] = expected.getValue(hcCopies.getString(it)) }
                hcValues.keySet().forEach { expected[it] = hcValues.getString(it) }
            }
            val resolved = resolveGooseTokens(GooseDarkTokens, pureOled, highContrast)
            assertEquals("pureOled=$pureOled highContrast=$highContrast", expected, roleColors(resolved))
            assertEquals(GooseDarkTokens.compoundPalette, resolved.compoundPalette)

            val base = Color(
                instanceFields(GooseTokens::class.java, java.lang.Long.TYPE)
                    .single { it.name == scrim.getString("role") }.getLong(resolved).toULong(),
            )
            val scheme = gooseColorScheme(resolved).scrim
            assertEquals(scrim.getInt("alpha8"), (scheme.toArgb() ushr 24) and 0xFF)
            assertEquals(base.copy(alpha = scrim.getDouble("alpha").toFloat()).toArgb(), scheme.toArgb())
            assertEquals(base.toArgb() and 0xFFFFFF, scheme.toArgb() and 0xFFFFFF)
        }
    }

    /** The roles nested in [GooseCore21Tokens] get their high contrast values too, in Kotlin and in the JSON. */
    @Test
    fun highContrastReachesTheNestedRoles() {
        val expected = mapOf(
            "textSecondary" to "#D3DCE8", "textTertiary" to "#C0C4CB", "line" to "#FFFFFF66", "faintLine" to "#FFFFFF66",
        )
        val json = color.getJSONObject("variants").getJSONObject("highContrast").getJSONObject("set")
        for (pureOled in listOf(false, true)) {
            val base = resolveGooseTokens(GooseDarkTokens, pureOled = pureOled)
            val contrast = resolveGooseTokens(GooseDarkTokens, pureOled = pureOled, highContrast = true)
            val resolved = roleColors(contrast)
            expected.forEach { (role, value) ->
                assertEquals(role, value, json.getString(role))
                assertEquals(role, value, resolved.getValue(role))
            }
            assertEquals(contrast.core21.textSecondary, contrast.textSecondary)
            // Nothing else in the nested palette moves.
            assertEquals(
                base.core21,
                contrast.core21.copy(
                    textSecondary = base.textSecondary, textTertiary = base.textTertiary,
                    line = base.line, faintLine = base.faintLine,
                ),
            )
        }
    }

    @Test
    fun typeMatchesKotlinBothWays() {
        val families: Map<String, FontFamily> = mapOf(
            "SpaceGrotesk" to GooseSpaceGroteskFamily,
            "PlusJakartaSans" to GoosePlusJakartaFamily,
            "Inter" to GooseInterFamily,
            "RobotoMono" to GooseMonoFamily,
        )
        val fonts = tokens.getJSONObject("fonts")
        assertEquals(families.keys, fonts.keySet())
        families.forEach { (name, family) ->
            val weights = (family as FontListFontFamily).fonts.map { it.weight.weight }
            assertEquals(name, fonts.getJSONObject(name).getJSONArray("weights").let { a -> List(a.length()) { a.getInt(it) } }, weights)
        }

        val roleColor = roleColors(GooseDarkTokens)
        val json = tokens.getJSONObject("type")
        assertEquals(SpineType.roles.keys.map(::lowerFirst).toSet(), json.keySet())
        SpineType.roles.forEach { (name, style) ->
            val j = json.getJSONObject(lowerFirst(name))
            assertSame(name, families.getValue(j.getString("family")), style.fontFamily)
            assertEquals(name, j.getInt("weight"), style.fontWeight!!.weight)
            assertEquals(name, j.getDouble("size").toFloat(), style.fontSize.value)
            assertEquals(name, j.getDouble("lineHeight").toFloat(), style.lineHeight.value)
            assertEquals(name, j.getDouble("letterSpacing").toFloat(), style.letterSpacing.value)
            val features = style.fontFeatureSettings?.split(",")?.map(String::trim) ?: emptyList()
            assertEquals(name, j.getJSONArray("features").strings(), features)
            assertEquals(name, roleColor.getValue(j.getString("colorRole")), hex(style.color))
        }
        // Every TextStyle on the spine object is a listed role.
        assertEquals(SpineType.roles.keys, staticFields(SpineType::class.java, TextStyle::class.java).map { it.name }.toSet())

        val public = tokens.getJSONObject("typePublic")
        val dsFields = staticFields(GooseType::class.java, TextStyle::class.java)
        assertEquals(dsFields.map { lowerFirst(it.name) }.toSet(), public.keySet())
        val byRole = SpineType.roles.mapKeys { lowerFirst(it.key) }
        dsFields.forEach { f -> assertSame(f.name, byRole.getValue(public.getString(lowerFirst(f.name))), f.get(null)) }

        assertEquals(MONUMENT_MAX_FONT_SCALE, tokens.getDouble("monumentMaxFontScale").toFloat())
        assertEquals(SpineType.MIN_READABLE_SP, tokens.getDouble("minReadableSp").toFloat())
    }

    @Test
    fun spacingAndRadiusMatchKotlinBothWays() {
        val publicDp = staticFields(GooseSpacing::class.java, java.lang.Float.TYPE).associate { lowerFirst(it.name) to it.getFloat(null) }
        val spacing = tokens.getJSONObject("spacing")
        assertEquals(publicDp.keys, spacing.keySet())
        publicDp.forEach { (k, v) -> assertEquals(k, v, spacing.getDouble(k).toFloat()) }

        val spineDp = staticFields(SpineSpacing::class.java, java.lang.Float.TYPE).associate { lowerFirst(it.name) to it.getFloat(null) }
        val spineOnly = tokens.getJSONObject("spacingSpineOnly")
        val deprecated = tokens.getJSONObject("spacingDeprecated")
        assertEquals(spineDp.keys - publicDp.keys - deprecated.keySet(), spineOnly.keySet())
        spineOnly.keySet().forEach { assertEquals(it, spineDp.getValue(it), spineOnly.getDouble(it).toFloat()) }
        deprecated.keySet().forEach { assertEquals(it, spineDp.getValue(deprecated.getString(it)), spineDp.getValue(it)) }
        (spineDp.keys intersect publicDp.keys).forEach { assertEquals(it, publicDp.getValue(it), spineDp.getValue(it)) }
        assertEquals(SpineSpacing.steps.map { it.value.toDouble() }, tokens.getJSONArray("spacingSteps").doubles())

        val density = Density(1f)
        val radii = staticFields(SpineShapes::class.java, RoundedCornerShape::class.java)
            .associate { lowerFirst(it.name) to (it.get(null) as RoundedCornerShape).topStart.toPx(Size(4096f, 4096f), density) }
        val coreRadii = staticFields(GooseRadius::class.java, java.lang.Float.TYPE)
            .associate { it.name to it.getFloat(null) }
        val radius = tokens.getJSONObject("radius")
        assertEquals(radii.keys + coreRadii.keys, radius.keySet())
        (radii + coreRadii).forEach { (k, v) -> assertEquals(k, v, radius.getDouble(k).toFloat()) }
        val publicShapes = staticFields(GooseShapes::class.java, RoundedCornerShape::class.java)
        assertEquals(publicShapes.map { lowerFirst(it.name) }, tokens.getJSONArray("radiusPublic").strings())
        publicShapes.forEach { assertSame(it.name, SpineShapes::class.java.getDeclaredField(it.name).apply { isAccessible = true }.get(null), it.get(null)) }
    }

    @Test
    fun captureAndVitalsMeetTheTokenContract() {
        assertEquals(30.sp, GooseType.CaptureReadout.fontSize)
        assertEquals("tnum", GooseType.CaptureReadout.fontFeatureSettings)
        assertEquals(18.sp, GooseType.VitalNumber.fontSize)
        assertEquals("tnum", GooseType.VitalNumber.fontFeatureSettings)
        assertEquals(128.dp, GooseDockClearance)
        assertEquals(GooseDockClearance, GooseSpacing.DockClearance)

        val sheet = GooseShapes.Sheet
        val size = Size(360f, 640f)
        val density = Density(1f)
        assertTrue(sheet.topStart.toPx(size, density) >= 24f)
        assertTrue(sheet.topEnd.toPx(size, density) >= 24f)
    }

    @Test
    fun washedSurfaceUsesAVisibleHalfDpRimOverVoid() {
        val void = Color(0xFF030406)
        val instrument = Color(0xFF090C11)
        val slab = Color(0xFF10141C)
        val elevated = Color(0xFF161C27)
        val rim = GooseDarkTokens.surfaceHairlineRim
        assertEquals(void, GooseDarkTokens.surfaceVoid)
        assertEquals(instrument, GooseDarkTokens.surfaceInstrument)
        assertEquals(slab, GooseDarkTokens.surfaceSlab)
        assertEquals(elevated, GooseDarkTokens.surfaceElevated)
        assertEquals(Color(0x12FFFFFF), GooseDarkTokens.surfaceSlabWash)
        assertEquals(Color(0x22FFFFFF), rim)
        assertEquals(Color(0x19FFFFFF), GooseDarkTokens.borderGraticuleFaint)
        assertEquals(0.5.dp, GooseSpacing.SurfaceHairlineWidth)

        val voidContrast = (rim.compositeOver(void).luminance() + 0.05) / (void.luminance() + 0.05)
        val slabContrast = (rim.compositeOver(slab).luminance() + 0.05) / (slab.luminance() + 0.05)
        assertTrue("Surface rim contrast over void: $voidContrast", voidContrast >= 1.15)
        assertTrue("Surface rim contrast over slab: $slabContrast", slabContrast >= 1.15)
    }

    @Test
    fun motionMatchesKotlinBothWays() {
        val motion = tokens.getJSONObject("motion")
        val springs = motion.getJSONObject("springs")
        val tweens = motion.getJSONObject("tweens")
        val springFields = staticFields(GooseMotion::class.java, SpringSpec::class.java)
        val tweenFields = staticFields(GooseMotion::class.java, TweenSpec::class.java)
        assertEquals(springFields.map { it.name }.toSet(), springs.keySet())
        assertEquals(tweenFields.map { it.name }.toSet(), tweens.keySet())
        springFields.forEach { f ->
            val s = f.get(null) as SpringSpec<*>
            val j = springs.getJSONObject(f.name)
            assertEquals(f.name, j.getDouble("dampingRatio").toFloat(), s.dampingRatio)
            assertEquals(f.name, j.getDouble("stiffness").toFloat(), s.stiffness)
        }
        tweenFields.forEach { f ->
            val t = f.get(null) as TweenSpec<*>
            val j = tweens.getJSONObject(f.name)
            assertEquals(f.name, j.getInt("durationMillis"), t.durationMillis)
            assertEquals(f.name, j.getInt("delayMillis"), t.delay)
            assertEquals("FastOutSlowInEasing", j.getString("easing"))
            assertSame(f.name, FastOutSlowInEasing, t.easing)
            val b = j.getJSONArray("cubicBezier").doubles().map(Double::toFloat)
            val fromJson = CubicBezierEasing(b[0], b[1], b[2], b[3])
            for (i in 0..20) assertEquals(f.name, t.easing.transform(i / 20f), fromJson.transform(i / 20f), 0f)
        }
        val consts = staticFields(GooseMotion::class.java, java.lang.Float.TYPE).associate {
            val name = if (it.name == it.name.uppercase()) screamingToCamel(it.name) else it.name
            name to it.getFloat(null)
        }
        assertEquals(consts.keys, motion.keySet() - setOf("springs", "tweens"))
        consts.forEach { (k, v) -> assertEquals(k, v, motion.getDouble(k).toFloat()) }
        assertEquals(0.18f, GooseMotion.FOCUS_PEER_ALPHA)
        assertEquals(0.55f, GooseMotion.RAW_SAMPLE_ALPHA)
        assertEquals(0.32f, GooseMotion.FOVEATED_PERIPHERAL_ALPHA)
        assertEquals(GooseMotion.FOVEATED_HIGH_CONTRAST_ALPHA, GooseMotion.peripheralAlpha(highContrast = true))
    }

    @Test
    fun sourceLabelsMatchKotlinBothWays() {
        val labels = tokens.getJSONObject("sourceLabels")
        assertEquals(GooseDataSourceKind.entries.map { it.name }, labels.getJSONArray("kinds").strings())
        val footer = labels.getJSONObject("footer")
        val ios = labels.getJSONObject("footerIOS")
        val inline = labels.getJSONObject("inlineSuffix")
        GooseDataSourceKind.entries.forEach { kind ->
            assertEquals(kind.name, GooseSourceLabel.footerLabel(kind), footer.optStringOrNull(kind.name))
            assertEquals(kind.name, GooseSourceLabel.inlineSuffix(kind), inline.optStringOrNull(kind.name))
            val expectedIos = if (kind == GooseDataSourceKind.HEALTH_CONNECT) "Apple Health" else GooseSourceLabel.footerLabel(kind)
            assertEquals(kind.name, expectedIos, ios.optStringOrNull(kind.name))
        }
    }

    @Test
    fun glossaryMatchesKotlinBothWays() {
        val kotlin = GooseGlossary::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) && it.type == String::class.java }
            .associate { it.name to it.get(null) as String }
        val json = tokens.getJSONObject("glossary")
        assertEquals(kotlin.keys, json.keySet())
        kotlin.forEach { (k, v) ->
            assertEquals(k, v, json.getString(k))
            assertTrue("$k uses a retired label: $v", isCanonicalLabel(v))
        }
    }

    @Test
    fun phaseLockUsesCanonicalDisplayLabelsAndStableEnumNames() {
        val triggers = PhaseLockTrigger.entries
        assertEquals(
            listOf("Clock", "Sleep Onset", "Dinner", "Last Caffeine", "HR Nadir"),
            triggers.map { it.label },
        )
        assertEquals(listOf("Chrono", "SleepOnset", "Dinner", "LastCaffeine", "HrNadir"), triggers.map { it.name })
        assertTrue(triggers.all { isCanonicalLabel(it.label) })
    }

    private val retiredLabel = Regex("""\b(?:Chrono|Last Caf|MG|Spacetime Seam|Micro Oscilloscope|DUE RIGHT NOW)\b""")

    private fun isCanonicalLabel(label: String): Boolean = !retiredLabel.containsMatchIn(label)

    @Test
    fun labelGuardRejectsRetiredCopyAndAllowsMilligrams() {
        assertFalse(isCanonicalLabel("Chrono"))
        assertFalse(isCanonicalLabel("38 MG"))
        assertFalse(isCanonicalLabel("Last Caf"))
        assertTrue(isCanonicalLabel("38 mg"))
        assertTrue(isCanonicalLabel("Last Caffeine"))
    }

    @Test
    fun compoundSlotsMatchKotlin() {
        val fixed = tokens.getJSONObject("compoundFixedSlots")
        assertEquals(GooseCompoundColors.fixedSlots, fixed.keySet().associateWith { fixed.getInt(it) })
        val hash = tokens.getJSONObject("compoundHash")
        assertEquals("fnv1a32-utf16", hash.getString("algo"))
        assertEquals(0x811C9DC5L.toInt(), hash.getInt("offset"))
        assertEquals("0x811c9dc5", hash.getString("offsetUnsigned"))
        assertEquals(Int.MAX_VALUE, hash.getInt("mask"))
    }

    /** Every way of writing a compound's name lands on the same compound, so on the same place and colour. */
    @Test
    fun thousandNamesLandOnTheSameCompoundAsTheFixture() {
        val cases = JSONObject(noopAndroidFile("testdata/parity_cases/design/compound_slots_1000.json").readText()).getJSONArray("cases")
        assertEquals(1000, cases.length())
        repeat(cases.length()) { i ->
            val c = cases.getJSONObject(i)
            val input = c.getString("input")
            assertEquals(JSONObject.quote(input), c.getString("canonicalKey"), GooseCompoundColors.canonicalKey(input))
        }
    }
}
