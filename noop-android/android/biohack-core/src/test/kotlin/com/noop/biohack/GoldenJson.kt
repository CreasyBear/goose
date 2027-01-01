package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.File
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max

/**
 * Writer, reader and by-value comparison for the Kotlin-generated Swift golden fixtures (`Tools/parity_cases/biohack_*`).
 *
 * Doubles are JSON numbers (`Double.toString`, which round-trips) or "NaN"/"Infinity"/"-Infinity"; `Float`s are their raw
 * IEEE bits (`toRawBits()`). [assertSameValues] parses both texts and compares by value: integers, strings, booleans,
 * nulls, key order and list order exactly, doubles to the R6 §1.6 H7 tolerance (`|Δ| < 5e-7` or relative `<= 1e-12`),
 * so a JDK's `Double.toString` digit choice never matters but any engine drift does.
 */
internal object GoldenJson {

    fun j(v: Any?): String = when (v) {
        null -> "null"
        is Boolean, is Int, is Long -> v.toString()
        is Double -> when {
            v.isNaN() -> "\"NaN\""
            v == Double.POSITIVE_INFINITY -> "\"Infinity\""
            v == Double.NEGATIVE_INFINITY -> "\"-Infinity\""
            else -> v.toString()
        }
        is Float -> v.toRawBits().toString()
        is String -> quote(v)
        is Enum<*> -> quote(v.name)
        is LocalDate -> quote(v.toString())
        is FloatArray -> v.joinToString(",", "[", "]") { it.toRawBits().toString() }
        is DoubleArray -> v.joinToString(",", "[", "]") { j(it) }
        is IntArray -> v.joinToString(",", "[", "]")
        is LongArray -> v.joinToString(",", "[", "]")
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { quote(it.key.toString()) + ":" + j(it.value) }
        is Iterable<*> -> v.joinToString(",", "[", "]") { j(it) }
        is Pair<*, *> -> "[" + j(v.first) + "," + j(v.second) + "]"
        else -> error("unsupported ${v::class}")
    }

    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    /** One case per line, so a regenerated fixture diffs readably. */
    fun doc(sections: Map<String, Any?>): String = sections.entries.joinToString(",\n", "{\n", "\n}\n") { (k, v) ->
        if (v is List<*>) quote(k) + ":[\n" + v.joinToString(",\n") { j(it) } + "\n]" else quote(k) + ":" + j(v)
    }

    /** Fixture directory under `noop-android/Tools/parity_cases/`, from either the module or the repo root. */
    fun dir(name: String): File = listOf("../../Tools/parity_cases/$name", "noop-android/Tools/parity_cases/$name")
        .map(::File).firstOrNull { it.parentFile?.isDirectory == true } ?: File("../../Tools/parity_cases/$name")

    /** Writes the fixtures when [writeEnv] is `1`; otherwise checks every committed fixture by parsed value. */
    fun writeOrVerify(dir: File, writeEnv: String, files: Map<String, String>) {
        if (System.getenv(writeEnv) == "1") {
            dir.mkdirs()
            for ((name, text) in files) File(dir, name).writeText(text)
            return
        }
        for ((name, text) in files) {
            val committed = File(dir, name)
            assertTrue("missing ${committed.path}; regenerate with $writeEnv=1", committed.isFile)
            assertSameValues(name, committed.readText(), text)
        }
    }

    fun assertSameValues(name: String, committed: String, generated: String) {
        compare("$name:$", parse(committed), parse(generated))
    }

    private fun close(a: Double, b: Double): Boolean {
        if (a == b) return true
        val d = abs(a - b)
        return d < 5e-7 || d <= 1e-12 * max(abs(a), abs(b))
    }

    private fun compare(path: String, committed: Any?, generated: Any?) {
        when {
            committed is Double && generated is Double ->
                if (!close(committed, generated)) fail("$path: committed $committed vs Kotlin now $generated (beyond H7)")
            committed is Map<*, *> && generated is Map<*, *> -> {
                assertEquals("$path: keys", committed.keys.toList(), generated.keys.toList())
                for (k in committed.keys) compare("$path.$k", committed[k], generated[k])
            }
            committed is List<*> && generated is List<*> -> {
                assertEquals("$path: length", committed.size, generated.size)
                for (i in committed.indices) compare("$path[$i]", committed[i], generated[i])
            }
            else -> assertEquals(path, committed, generated)
        }
    }

    /** Minimal JSON reader: objects keep key order; integer tokens are `Long`, other numbers `Double`. */
    fun parse(text: String): Any? {
        var i = 0
        fun ws() { while (i < text.length && text[i].isWhitespace()) i++ }
        lateinit var value: () -> Any?
        fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (text[i] == '}') { i++; return out }
            while (true) {
                ws()
                val k = value() as String
                ws(); check(text[i] == ':') { "expected : at $i" }; i++
                out[k] = value()
                ws()
                if (text[i++] == '}') return out
            }
        }
        fun arr(): List<Any?> {
            val out = ArrayList<Any?>()
            ws()
            if (text[i] == ']') { i++; return out }
            while (true) {
                out.add(value())
                ws()
                if (text[i++] == ']') return out
            }
        }
        value = {
            ws()
            when (val c = text[i]) {
                '{' -> { i++; obj() }
                '[' -> { i++; arr() }
                '"' -> {
                    i++
                    val sb = StringBuilder()
                    while (text[i] != '"') {
                        if (text[i] == '\\') {
                            i++
                            when (val e = text[i]) {
                                'u' -> { sb.append(text.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                                'n' -> sb.append('\n')
                                't' -> sb.append('\t')
                                'r' -> sb.append('\r')
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                else -> sb.append(e)
                            }
                        } else {
                            sb.append(text[i])
                        }
                        i++
                    }
                    i++
                    sb.toString()
                }
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> {
                    val start = i
                    while (i < text.length && (text[i].isDigit() || text[i] in "+-.eE")) i++
                    val token = text.substring(start, i)
                    check(token.isNotEmpty()) { "unexpected '$c' at $start" }
                    if (token.any { it in ".eE" }) token.toDouble() else token.toLong()
                }
            }
        }
        return value()
    }
}
