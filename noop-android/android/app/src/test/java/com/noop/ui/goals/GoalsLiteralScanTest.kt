package com.noop.ui.goals

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every word `ui/goals` and `ui/healthspan` show comes from `R.string.*` (`strings_goals.xml`): no string literal in
 * their sources reads as English. Core raw values ("onTrack"), tags and format patterns pass; a capitalised word, an
 * all-caps word or two words in a row fail.
 */
class GoalsLiteralScanTest {
    private val english = listOf(
        Regex("""[A-Za-z]{2,}\s+[A-Za-z]{2,}"""),
        Regex("""^\s*[A-Z][a-z]+"""),
        Regex("""\b[A-Z]{3,}\b"""),
    )

    /** The 1-based line and body of each string literal outside comments, `${…}` templates removed. */
    private fun literals(src: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        var i = 0
        var line = 1
        while (i < src.length) {
            val c = src[i]
            when {
                c == '\n' -> { line++; i++ }
                src.startsWith("//", i) -> while (i < src.length && src[i] != '\n') i++
                src.startsWith("/*", i) -> {
                    val end = src.indexOf("*/", i + 2).let { if (it < 0) src.length else it + 2 }
                    line += src.substring(i, end).count { it == '\n' }; i = end
                }
                c == '\'' -> { i++; while (i < src.length && src[i] != '\'') { if (src[i] == '\\') i++; i++ }; i++ }
                c == '"' -> {
                    val start = line
                    val body = StringBuilder()
                    i++
                    var depth = 0
                    while (i < src.length && (src[i] != '"' || depth > 0)) {
                        if (src.startsWith("\${", i)) { depth++; i += 2; continue }
                        if (depth > 0 && src[i] == '}') { depth--; i++; continue }
                        if (src[i] == '\\') i++ else if (depth == 0) body.append(src[i])
                        i++
                    }
                    i++
                    out += start to body.toString()
                }
                else -> i++
            }
        }
        return out
    }

    private fun violations(name: String, src: String) =
        literals(src).filter { (_, s) -> english.any { it.containsMatchIn(s) } }.map { (l, s) -> "$name:$l \"$s\"" }

    private fun uiDir(): File {
        val rel = "src/main/java/com/noop/ui"
        return generateSequence(File(System.getProperty("user.dir")!!).absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, rel), File(it, "app/$rel"), File(it, "android/app/$rel")) }
            .first { File(it, "goals").isDirectory }
    }

    @Test
    fun theScannerCatchesEnglishAndPassesCoreValues() {
        assertEquals(3, violations("x", """Text("Edit"); GooseTextDoor("Not today"); kicker = "LATEST"""").size)
        assertEquals(1, violations("x", "label = \"Week ending \${d}\"").size)
        assertTrue(violations("x", """when (s) { "onTrack" -> 1; "limitReached" -> 2 }; "%.1f"; " · "; "goals_major" // "Comment words"""").isEmpty())
    }

    @Test
    fun goalsAndHealthspanCarryNoHardCodedEnglish() {
        val ui = uiDir()
        val files = listOf("goals", "healthspan").flatMap { File(ui, it).walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        assertTrue("both packages are scanned", files.size >= 6)
        val found = files.flatMap { violations(it.relativeTo(ui).path, it.readText()) }
        assertEquals("move these to res/values/strings_goals.xml:\n" + found.joinToString("\n"), emptyList<String>(), found)
    }
}
