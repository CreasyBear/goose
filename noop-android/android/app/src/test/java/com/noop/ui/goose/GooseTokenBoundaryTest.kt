package com.noop.ui.goose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

internal fun locateGooseDir(): File {
    val candidateDirs = listOf(
        File("src/main/java/com/noop/ui/goose"),
        File("app/src/main/java/com/noop/ui/goose"),
        File("android/app/src/main/java/com/noop/ui/goose"),
        File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
    )
    val gooseDir = candidateDirs.firstOrNull { it.isDirectory }
    assertNotNull("Unable to locate com/noop/ui/goose directory", gooseDir)
    return gooseDir!!
}

/** Replaces comments and string literals with spaces while preserving newlines/line numbers. */
internal fun stripCommentsAndStringsPreservingLines(source: String): String {
    val out = StringBuilder(source.length)
    var i = 0
    val n = source.length
    while (i < n) {
        val c = source[i]
        val next = if (i + 1 < n) source[i + 1] else '\u0000'
        when {
            c == '/' && next == '/' -> {
                out.append("  ")
                i += 2
                while (i < n && source[i] != '\n') {
                    out.append(' ')
                    i++
                }
            }
            c == '/' && next == '*' -> {
                out.append("  ")
                i += 2
                var depth = 1
                while (i < n && depth > 0) {
                    if (source[i] == '/' && i + 1 < n && source[i + 1] == '*') {
                        depth++
                        out.append("  ")
                        i += 2
                    } else if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                        depth--
                        out.append("  ")
                        i += 2
                    } else {
                        out.append(if (source[i] == '\n') '\n' else ' ')
                        i++
                    }
                }
            }
            c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"' -> {
                out.append("   ")
                i += 3
                while (i < n) {
                    if (source[i] == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                        out.append("   ")
                        i += 3
                        break
                    }
                    out.append(if (source[i] == '\n') '\n' else ' ')
                    i++
                }
            }
            c == '"' -> {
                out.append(' ')
                i++
                while (i < n && source[i] != '"') {
                    if (source[i] == '\\' && i + 1 < n) {
                        out.append("  ")
                        i += 2
                    } else {
                        out.append(if (source[i] == '\n') '\n' else ' ')
                        i++
                    }
                }
                if (i < n) {
                    out.append(' ')
                    i++
                }
            }
            else -> {
                out.append(c)
                i++
            }
        }
    }
    return out.toString()
}

/**
 * Strengthened token boundary guard (`C14` + Round 8 UI hygiene):
 * - Recursively scans every Kotlin file under `com/noop/ui/goose` using a lexical scanner that
 *   skips comments and strings and allows raw `Color(0x...)` literals ONLY inside the balanced
 *   braces of `private object GoosePrimitives { ... }` in `GooseTheme.kt` (no whole-file exemption!),
 *   with zero hardcoded `Color.White/Black/Red/...` literals anywhere.
 * - Enforces a monotonic ceiling (`RAW_FONT_SIZE_SP_CEILING`) on raw `fontSize = ...sp` overrides
 *   outside `object GooseType` so ad-hoc typography overrides can never silently grow.
 * - Enforces single canonical [GooseLiveStatusPill] (preventing `GooseClaspLivePill` and
 *   `GooseCaptureLivePill` from reappearing) and verifies the [GooseShapes] token set.
 */
class GooseTokenBoundaryTest {

    companion object {
        /**
         * Monotonic ceiling of raw `fontSize = ...sp` overrides across Kotlin files under
         * `com/noop/ui/goose` outside `object GooseType` in `GooseTheme.kt` (R5 spine ceiling: 160).
         */
        const val RAW_FONT_SIZE_SP_CEILING = 160
    }

    private val rawColorRegex = Regex("""(?<![A-Za-z0-9_])(?:[A-Za-z_][A-Za-z0-9_.]*\.)?Color\s*\(\s*0[xX][0-9A-Fa-f_]+\s*\)""")
    private val hardcodedNamedColorRegex = Regex(
        """(?<![A-Za-z0-9_])Color\.(White|Black|Red|Green|Blue|Yellow|Gray|DarkGray|LightGray|Cyan|Magenta)\b""",
    )
    private val rawFontSizeSpRegex = Regex("""\bfontSize\s*=\s*[^\n,]*\.sp\b""")
    private val legacyLivePillRegex = Regex("""\b(GooseClaspLivePill|GooseCaptureLivePill)\b""")

    /** Finds the exact character range `[openBrace, closeBrace]` of an object declaration body. */
    private fun findObjectBodyRange(stripped: String, headerRegex: Regex): IntRange? {
        val header = headerRegex.find(stripped) ?: return null
        var idx = header.range.last + 1
        while (idx < stripped.length && stripped[idx] != '{') idx++
        if (idx >= stripped.length) return null
        val start = idx
        var depth = 0
        while (idx < stripped.length) {
            when (stripped[idx]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return start..idx
                }
            }
            idx++
        }
        return null
    }

    /** Finds the exact character range `[openBrace, closeBrace]` of `private object GoosePrimitives { ... }`. */
    private fun findGoosePrimitivesBodyRange(stripped: String): IntRange? =
        findObjectBodyRange(stripped, Regex("""private\s+object\s+GoosePrimitives\b"""))

    /** Finds the exact character range `[openBrace, closeBrace]` of `object GooseType { ... }`. */
    private fun findGooseTypeBodyRange(stripped: String): IntRange? =
        findObjectBodyRange(stripped, Regex("""\bobject\s+GooseType\b"""))

    private fun lineNumberAt(source: String, offset: Int): Int {
        var line = 1
        for (k in 0 until offset.coerceAtMost(source.length)) {
            if (source[k] == '\n') line++
        }
        return line
    }

    internal fun scanFileForRawColorViolations(
        fileName: String,
        source: String,
        allowInsideGoosePrimitives: Boolean,
    ): List<String> {
        val stripped = stripCommentsAndStringsPreservingLines(source)
        val allowedRange = if (allowInsideGoosePrimitives) findGoosePrimitivesBodyRange(stripped) else null
        val violations = mutableListOf<String>()

        for (m in rawColorRegex.findAll(stripped)) {
            if (allowedRange != null && m.range.first in allowedRange && m.range.last in allowedRange) {
                continue
            }
            val line = lineNumberAt(source, m.range.first)
            violations += "$fileName:$line raw hex color outside GoosePrimitives: ${m.value}"
        }

        for (m in hardcodedNamedColorRegex.findAll(stripped)) {
            val line = lineNumberAt(source, m.range.first)
            violations += "$fileName:$line hardcoded named color: ${m.value}"
        }

        if (!allowInsideGoosePrimitives) {
            val primRegex = Regex("""\bGoosePrimitives\b""")
            for (m in primRegex.findAll(stripped)) {
                val line = lineNumberAt(source, m.range.first)
                violations += "$fileName:$line references GoosePrimitives directly"
            }
        }
        return violations
    }

    internal fun countRawFontSizeSpOverrides(
        source: String,
        allowInsideGooseType: Boolean,
    ): Int {
        val stripped = stripCommentsAndStringsPreservingLines(source)
        val allowedRange = if (allowInsideGooseType) findGooseTypeBodyRange(stripped) else null
        var count = 0
        for (m in rawFontSizeSpRegex.findAll(stripped)) {
            if (allowedRange != null && m.range.first in allowedRange && m.range.last in allowedRange) {
                continue
            }
            count++
        }
        return count
    }

    internal fun scanFileForLegacyLivePills(
        fileName: String,
        source: String,
    ): List<String> {
        val stripped = stripCommentsAndStringsPreservingLines(source)
        val violations = mutableListOf<String>()
        for (m in legacyLivePillRegex.findAll(stripped)) {
            val line = lineNumberAt(source, m.range.first)
            violations += "$fileName:$line legacy duplicate live pill '${m.value}' must use GooseLiveStatusPill"
        }
        return violations
    }

    @Test
    fun c14_rawColorsAreAllowedOnlyInsideGoosePrimitives() {
        val gooseDir = locateGooseDir()
        val ktFiles = gooseDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("Expected Goose Kotlin files under ${gooseDir.path}", ktFiles.isNotEmpty())

        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            val text = file.readText(Charsets.UTF_8)
            violations += scanFileForRawColorViolations(
                fileName = file.name,
                source = text,
                allowInsideGoosePrimitives = (file.name == "GooseTheme.kt"),
            )
        }

        assertTrue(
            "Found raw hex or GoosePrimitives violations outside GoosePrimitives:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
        assertNotEquals(
            "stageUnknown token must be visually distinct from stageLight",
            GooseDarkTokens.stageLight,
            GooseDarkTokens.stageUnknown,
        )
        assertNotNull(GooseDarkTokens.chartCrosshair)
        assertNotNull(GooseDarkTokens.chartHaloKnockout)
    }

    @Test
    fun c14_inMemoryFixturesEnforceExactPrimitivesBoundaryAndSkipCommentsStrings() {
        val validPrimitivesFixture = """
            package com.noop.ui.goose
            private object GoosePrimitives {
                val Test = Color(0xFF123456)
            }
            // Comment quoting Color(0xFFABCDEF) is not executable
            val note = "Color(0xFF000000) in string"
            val role = GooseTheme.tokens.chartCrosshair
        """.trimIndent()
        assertTrue(scanFileForRawColorViolations("GooseTheme.kt", validPrimitivesFixture, true).isEmpty())

        val leakInTokensFixture = """
            private object GoosePrimitives {
                val Safe = Color(0xFF123456)
            }
            val GooseDarkTokens = GooseTokens(bad = Color(0xFF123456))
        """.trimIndent()
        val themeViolations = scanFileForRawColorViolations("GooseTheme.kt", leakInTokensFixture, true)
        assertFalse("Raw literal in GooseTokens must fail", themeViolations.isEmpty())
        assertTrue(themeViolations.first().contains("GooseTheme.kt:4"))

        val leakInChartFixture = """
            val c = androidx.compose.ui.graphics.Color(
                0XFF112233
            )
        """.trimIndent()
        val chartViolations = scanFileForRawColorViolations("GooseChartPrimitives.kt", leakInChartFixture, false)
        assertFalse("Raw literal in chart file must fail", chartViolations.isEmpty())
        assertTrue(chartViolations.first().contains("GooseChartPrimitives.kt:1"))

        val namedColorFixture = """
            val a = Color.White
            val b = Color.Red
            // Color.Black in comment is ignored
            val ok = Color.Transparent
        """.trimIndent()
        val namedViolations = scanFileForRawColorViolations("Fixture.kt", namedColorFixture, false)
        assertEquals("Expected exactly 2 hardcoded named color violations", 2, namedViolations.size)
        assertTrue(namedViolations[0].contains("Color.White"))
        assertTrue(namedViolations[1].contains("Color.Red"))
    }

    @Test
    fun r8_rawFontSizeSpOverridesRespectMonotonicCeiling() {
        val gooseDir = locateGooseDir()
        val ktFiles = gooseDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("Expected Goose Kotlin files under ${gooseDir.path}", ktFiles.isNotEmpty())

        val pinned = currentGooseBudget()
        val fileViolations = mutableListOf<String>()
        var totalOverrides = 0
        val breakdown = mutableListOf<String>()
        for (file in ktFiles) {
            val count = countRawFontSizeSpOverrides(
                source = file.readText(Charsets.UTF_8),
                allowInsideGooseType = (file.name == "GooseTheme.kt"),
            )
            val path = file.relativeTo(gooseDir).invariantSeparatorsPath
            val cap = pinned[path]?.getValue("rawFont") ?: 0
            if (count != cap) fileViolations += "$path: $count raw font overrides, recorded $cap"
            if (count > 0) {
                totalOverrides += count
                breakdown += "${file.name}=$count"
            }
        }

        assertTrue(
            "Raw `fontSize = ...sp` overrides outside GooseType ($totalOverrides) exceeded monotonic ceiling " +
                "$RAW_FONT_SIZE_SP_CEILING. Use GooseType tokens instead of raw fontSize overrides.\n" +
                "Per-file counts: ${breakdown.joinToString(", ")}",
            totalOverrides <= RAW_FONT_SIZE_SP_CEILING,
        )

        assertTrue(fileViolations.joinToString("\n"), fileViolations.isEmpty())

        // In-memory fixture verification: GooseType allowed, leaks & conditionals counted, comments/strings ignored.
        val themeFixture = """
            object GooseType {
                val Body = TextStyle(fontSize = 14.sp)
            }
            // fontSize = 99.sp in comment
            val note = "fontSize = 88.sp in string"
            val leaked = TextStyle(fontSize = 12.sp)
        """.trimIndent()
        assertEquals(1, countRawFontSizeSpOverrides(themeFixture, allowInsideGooseType = true))

        val screenFixture = """
            val a = GooseType.Caption.copy(fontSize = 11.sp)
            val b = GooseType.Body.copy(fontSize = if (quiet) 15.sp else 17.sp)
        """.trimIndent()
        assertEquals(2, countRawFontSizeSpOverrides(screenFixture, allowInsideGooseType = false))
    }

    @Test
    fun r8_singleCanonicalLiveStatusPillAndGooseShapesContract() {
        val gooseDir = locateGooseDir()
        val ktFiles = gooseDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("Expected Goose Kotlin files under ${gooseDir.path}", ktFiles.isNotEmpty())

        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            violations += scanFileForLegacyLivePills(file.name, file.readText(Charsets.UTF_8))
        }
        assertTrue(
            "Legacy duplicate live pills must not reappear:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )

        val componentsSrc = File(gooseDir, "GooseComponents.kt").readText(Charsets.UTF_8)
        assertTrue("GooseComponents.kt must declare canonical GooseLiveStatusPill", componentsSrc.contains("fun GooseLiveStatusPill("))
        val liveStatusBody = componentsSrc.substringAfter("fun GooseLiveStatusPill(").substringBefore("internal fun formatUsualRangeBound")
        assertFalse("GooseLiveStatusPill is a plain choice now: no capsule shape", liveStatusBody.contains("GooseShapes.Pill"))

        val deviceDir = File(gooseDir.parentFile, "device")
        val ecgSrc = File(deviceDir, "EcgCaptureSheet.kt").readText(Charsets.UTF_8)
        assertTrue("EcgCaptureSheet.kt must call GooseStatusStrip", ecgSrc.contains("GooseStatusStrip("))
        assertTrue(scanFileForLegacyLivePills("EcgCaptureSheet.kt", ecgSrc).isEmpty())

        val imuSrc = File(deviceDir, "ImuSessionScreen.kt").readText(Charsets.UTF_8)
        assertTrue("ImuSessionScreen.kt must call GooseStatusStrip", imuSrc.contains("GooseStatusStrip("))
        assertTrue(scanFileForLegacyLivePills("ImuSessionScreen.kt", imuSrc).isEmpty())

        // Verify all 7 GooseShapes semantic tokens exist and are distinct.
        val shapes = listOf(
            GooseShapes.Hairline,
            GooseShapes.Subtle,
            GooseShapes.Control,
            GooseShapes.Card,
            GooseShapes.Panel,
            GooseShapes.Sheet,
            GooseShapes.Pill,
        )
        assertEquals("Expected 7 distinct GooseShapes tokens", 7, shapes.toSet().size)

        // Negative fixture proves legacy pill scanner catches reintroductions and ignores comments/strings.
        val badPillFixture = """
            // GooseClaspLivePill in comment is ignored
            val s = "GooseCaptureLivePill in string is ignored"
            fun a() = GooseClaspLivePill(ble)
            fun b() = GooseCaptureLivePill(ble)
        """.trimIndent()
        val pillViolations = scanFileForLegacyLivePills("Fixture.kt", badPillFixture)
        assertEquals(2, pillViolations.size)
        assertTrue(pillViolations[0].contains("GooseClaspLivePill"))
        assertTrue(pillViolations[1].contains("GooseCaptureLivePill"))
    }
}
