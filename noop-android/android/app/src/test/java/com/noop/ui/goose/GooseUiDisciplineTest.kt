// The lazy-key check is a lightweight text ratchet for common positional keys.
// Reviewers still check the identity behind each key because this scan cannot prove stability.
package com.noop.ui.goose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private data class UiDebt(val io: Int, val unnamedCatch: Int, val plainFlow: Int, val positionalKey: Int) {
    fun entries() = mapOf("Dispatchers.IO" to io, "unnamed catch" to unnamedCatch,
        "collectAsState" to plainFlow, "positional key" to positionalKey)
}

private val ioAccess = Regex("""\bDispatchers\s*\.\s*IO\b""")
private val unnamedCatch = Regex("""\bcatch\s*\(\s*_\s*:\s*Exception\s*\)""")
private val plainFlow = Regex("""\bcollectAsState\s*\(""")
private val lazyCall = Regex("""\b(itemsIndexed|items)\s*\(""")
private val namedKey = Regex("""^\s*key\s*=""")
private val namedItems = Regex("""^\s*(items|count)\s*=""")
private val keyLambda = Regex("""^\s*(?:key\s*=\s*)?\{\s*(?:(\()?\s*(\w+)(?:\s*:\s*[\w.<>?]+)?(?:\s*,\s*\w+(?:\s*:\s*[\w.<>?]+)?)?\s*\)?\s*->)?""")
private val countArgument = Regex("""^\s*(?:count\s*=|\d[\d_]*\s*$|count\s*$)|\.\s*(?:size|count\s*\(\s*\))\s*$""")
private val indexedType = Regex("""\bIndexedValue\s*<""")
private val indexGetter = Regex("""(?:key\s*=\s*)?(?:kotlin\.collections\.)?IndexedValue(?:\s*<[^>]+>)?\s*::\s*index""")
private val indexedValues = Regex("""\bwithIndex\s*\(""")
private val declaredType = Regex("""\b(\w+)\s*:\s*([\w.]+)(?:\s*<\s*([\w.]+))?""")
private val assignedList = Regex("""\bval\s+(\w+)\s*=\s*(?:remember\s*\([^)]*\)\s*\{\s*)?[\w.()\s]*?\.withIndex\s*\(""")
private val ordinalPairList = Regex(
    """\bval\s+(\w+)\s*=\s*[\w.]+\.mapIndexed\s*\{\s*(\w+)\s*,\s*(\w+)\s*->\s*\2\s+to\s+\3\s*\}"""
)
private val template = Regex("""(?s)//[^\n]*|/\*.*?\*/|"{3}(.*?)"{3}|"(\\.|[^"\\])*"|'(?:\\.|[^'\\])'""")

private fun closing(code: String, open: Int, left: Char, right: Char): Int {
    var depth = 0
    for (i in open until code.length) {
        if (code[i] == left) depth++
        if (code[i] == right && --depth == 0) return i
    }
    error("Unclosed $left at offset $open")
}

private fun usesPosition(expression: String, name: String, member: String): Boolean {
    val suffix = if (member.isEmpty()) "" else """\s*\.\s*$member\b"""
    val identifier = Regex("""(?<![\w.])""" + Regex.escape(name) + """\b""" + suffix)
    if (identifier.containsMatchIn(stripCommentsAndStringsPreservingLines(expression))) return true
    for (literal in template.findAll(expression)) {
        if (!literal.value.startsWith('"')) continue
        val raw = literal.value.startsWith("\"\"\"")
        val text = literal.value
        var i = if (raw) 3 else 1
        while (i < text.length) {
            if (!raw && text[i] == '\\') { i += 2; continue }
            if (text[i++] != '$') continue
            if (text.startsWith("{", i)) {
                val end = closing(text, i, '{', '}')
                if (usesPosition(text.substring(i + 1, end), name, member)) return true
                i = end + 1
            } else if (member.isEmpty() && text.startsWith(name, i) && text.getOrNull(i + name.length)?.let { it == '_' || it.isLetterOrDigit() } != true) {
                return true
            }
        }
    }
    return false
}

private fun arguments(code: String, open: Int, close: Int): List<IntRange> {
    val result = mutableListOf<IntRange>()
    var start = open + 1
    var depth = 0
    for (i in start until close) {
        when (code[i]) {
            '(', '[', '{' -> depth++
            ')', ']', '}' -> depth--
            ',' -> if (depth == 0) {
                result += start until i
                start = i + 1
            }
        }
    }
    result += start until close
    return result
}

private fun positionalKeys(source: String, code: String): Int {
    val declarations = declaredType.findAll(code).groupBy { it.groupValues[1] }
    val indexedLists = assignedList.findAll(code).map { it.groupValues[1] }.toSet()
    val ordinalPairs = ordinalPairList.findAll(code).map { it.groupValues[1] }.toSet()
    return lazyCall.findAll(code).count { call ->
        val open = call.range.last
        val args = arguments(code, open, closing(code, open, '(', ')'))
        val keyArg = args.find { namedKey.containsMatchIn(code.substring(it)) }
            ?: args.getOrNull(1) ?: return@count false
        val keyCode = code.substring(keyArg)
        if (indexGetter.matches(keyCode.trim())) return@count true
        val key = keyLambda.find(keyCode) ?: return@count false
        val position = key.groupValues[2].ifEmpty { "it" }
        if (position == "_") return@count false
        val itemsArg = args.find { namedItems.containsMatchIn(code.substring(it)) } ?: args.first()
        val items = code.substring(itemsArg)
        val argumentName = namedItems.replaceFirst(items, "").trim()
        val type = declarations[argumentName]?.lastOrNull { it.range.first < open }?.groupValues
        val typeName = type?.get(2)?.substringAfterLast('.')
        val indexedCollection = typeName in setOf("List", "MutableList", "Array") &&
            type?.get(3)?.substringAfterLast('.') == "IndexedValue"
        val member = when {
            call.groupValues[1] == "itemsIndexed" || countArgument.containsMatchIn(items) || typeName == "Int" -> ""
            argumentName in ordinalPairs -> if (key.groupValues[1] == "(") "" else "first"
            indexedCollection || indexedValues.containsMatchIn(items) || indexedType.containsMatchIn(key.value) ||
                indexedLists.any { Regex("""\b""" + it + """\b""").containsMatchIn(items) } ->
                if (key.groupValues[1] == "(") "" else "index"
            else -> return@count false
        }
        val bodyStart = keyArg.first + key.range.last + 1
        val end = closing(code, code.indexOf('{', keyArg.first), '{', '}')
        usesPosition(source.substring(bodyStart, end), position, member)
    }
}

private fun measure(source: String): UiDebt {
    val code = stripCommentsAndStringsPreservingLines(source)
    return UiDebt(ioAccess.findAll(code).count(), unnamedCatch.findAll(code).count(),
        plainFlow.findAll(code).count(), positionalKeys(source, code))
}

private fun physicalLines(source: String) = source.count { it == '\n' } + if (source.isEmpty() || source.endsWith('\n')) 0 else 1

private fun lineLimit(legacy: UiDebt?) = if (legacy == null) 799 else 3386

internal typealias GooseBudgets = Map<String, Map<String, Int>>

private fun readGooseBudget(text: String): GooseBudgets {
    val lines = text.trimEnd().lines()
    val columns = lines.first().split('\t').drop(1)
    return lines.drop(1).associate { line ->
        val values = line.split('\t')
        require(values.size == columns.size + 1) { "Malformed Goose budget: $line" }
        values.first() to columns.zip(values.drop(1).map(String::toInt)).toMap()
    }
}

internal fun currentGooseBudget(): GooseBudgets {
    val resource = requireNotNull(GooseUiDisciplineTest::class.java.getResource("/goose-ui-discipline.tsv"))
    return readGooseBudget(resource.readText())
}

private fun ceilingIncreases(before: GooseBudgets, after: GooseBudgets): List<String> = buildList {
    for ((path, current) in after) {
        val previous = before[path]
        if (previous == null) {
            add("$path: cannot add a legacy path")
            continue
        }
        for ((metric, cap) in previous) {
            val count = current.getValue(metric)
            if (count > cap) add("$path: $metric $count exceeds recorded $cap")
        }
    }
}

class GooseUiDisciplineTest {
    @Test
    fun filesStayWithinPinnedDebtAndNewFilesStartAtZero() {
        val pinned = currentGooseBudget().mapValues { (_, row) ->
            UiDebt(row.getValue("io"), row.getValue("unnamedCatch"), row.getValue("plainFlow"), row.getValue("positionalKey"))
        }
        val dir = locateGooseDir()
        val zero = UiDebt(0, 0, 0, 0)
        val totals = mutableMapOf<String, Int>()
        val violations = mutableListOf<String>()
        val missing = pinned.keys.toMutableSet()
        for (file in dir.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val path = file.relativeTo(dir).invariantSeparatorsPath
            missing.remove(path)
            val historical = pinned[path]
            val limits = (historical ?: zero).entries()
            val source = file.readText()
            val maxLines = lineLimit(historical)
            val lines = physicalLines(source)
            if (lines > maxLines) violations += "$path: $lines lines (maximum $maxLines)"
            for ((kind, count) in measure(source).entries()) {
                val cap = limits.getValue(kind)
                if (count > cap) violations += "$path: $kind $count exceeds $cap"
                if (count < cap) violations += "$path: lower $kind ceiling from $cap to $count"
                totals[kind] = totals.getOrDefault(kind, 0) + count
            }
        }
        for (path in missing) violations += "$path: remove the deleted file from the legacy budget"
        for ((kind, cap) in UiDebt(203, 49, 0, 39).entries()) {
            if (totals.getValue(kind) > cap) violations += "$kind total ${totals[kind]} exceeds $cap"
        }
        assertTrue(violations.joinToString("\n"), violations.isEmpty())
    }

    @Test
    fun currentBudgetCannotRaiseRecordedFileCeilings() {
        val current = currentGooseBudget()
        val revisions = requireNotNull(System.getProperty("noop.gooseBudgetRevisions")).lineSequence().filter { it.isNotBlank() }
        for (revision in revisions) {
            val fixture = "noop-android/android/app/src/test/resources/goose-ui-discipline.tsv"
            val git = ProcessBuilder("git", "show", "$revision:$fixture").directory(locateGooseDir()).start()
            val old = git.inputStream.bufferedReader().use { it.readText() }
            check(git.waitFor() == 0) { "Could not read Goose UI ceilings at $revision" }
            val violations = ceilingIncreases(readGooseBudget(old), current)
            assertTrue("Against $revision:\n" + violations.joinToString("\n"), violations.isEmpty())
        }
    }

    @Test
    fun recordedCeilingsCanOnlyFallWithinEachLegacyFile() {
        fun budget(vararg rows: String) = readGooseBudget((listOf("path\tio\trawFont") + rows).joinToString("\n"))
        val base = budget("A.kt\t2\t1", "B.kt\t0\t1")
        assertTrue(ceilingIncreases(base, budget("A.kt\t1\t0")).isEmpty())
        assertEquals(listOf("B.kt: rawFont 2 exceeds recorded 1"),
            ceilingIncreases(base, budget("A.kt\t2\t0", "B.kt\t0\t2")))
        assertEquals(listOf("A.kt: io 3 exceeds recorded 2"), ceilingIncreases(base, budget("A.kt\t3\t1")))
        assertEquals(listOf("New.kt: cannot add a legacy path"), ceilingIncreases(base, budget("New.kt\t0\t0")))
    }

    @Test
    fun keysUseTheBoundPositionOnlyInsideTheKey() {
        val d = '$'
        fun keys(body: String) = measure(body).positionalKey
        assertEquals(1, keys("itemsIndexed(\n rows,\nkey = { ordinal, row ->\n \"\"\"row_${d}ordinal\"\"\" }) { _, _ -> }"))
        assertEquals(1, keys("itemsIndexed(rows, key = { n, row -> \"${d}{row.id ?: n}\" })"))
        assertEquals(1, keys("items(rows.withIndex().toList(), key = { (slot, row) -> row.id to slot })"))
        assertEquals(1, keys("val pairs = remember(rows) { rows.withIndex().toList() }\n items(pairs, key = { (n, v) -> n })"))
        assertEquals(1, keys("itemsIndexed(rows, { pos, item -> pos })"))
        assertEquals(1, keys("items(key = { (i, row) -> i }, items = rows.withIndex().toList())"))
        assertEquals(0, keys("items(rows, key = { (id, value) -> id })"))
        assertEquals(0, keys("itemsIndexed(rows, key = { n, row -> \"n ${d}{row.n}\" /* n */ }) { n, row -> color(n) }"))
        assertEquals(0, keys("itemsIndexed(rows, key = { _, row -> row.id }) { idx, row -> color(idx) }"))
        assertEquals(0, keys("// itemsIndexed(xs, key = { pos, item -> pos })"))
    }

    @Test
    fun indexedValueKeysRejectPositionAndAllowDomainIdentity() {
        val rows = "rows.withIndex().toList()"
        assertEquals(1, measure("items(rows.withIndex().toList(), key = { entry -> entry.index })").positionalKey)
        assertEquals(1, measure("items($rows, key = { it.index })").positionalKey)
        assertEquals(1, measure("items($rows, key = { e -> \"row_\${e.index}\" })").positionalKey)
        assertEquals(1, measure("items($rows, key = { (index, _) -> index })").positionalKey)
        assertEquals(1, measure("itemsIndexed(rows, key = { index, row -> index })").positionalKey)
        assertEquals(1, measure("items(count = rows.size, key = { index -> index })").positionalKey)
        assertEquals(1, measure("items(records, key = { entry: IndexedValue<Row> -> entry.index })").positionalKey)
        assertEquals(1, measure("items($rows, key = IndexedValue<Row>::index)").positionalKey)
        assertEquals(0, measure("items($rows, key = { e -> e.value.id /* e.index */ })").positionalKey)
        assertEquals(1, measure("fun rows(entries: List<IndexedValue<Row>>) { items(entries, key = { it.index }) }").positionalKey)
        assertEquals(1, measure("fun rows(total: Int) { items(total, key = { position -> position }) }").positionalKey)
        assertEquals(0, measure("fun rows(entries: List<Row>) { items(entries, key = { it.index }) }").positionalKey)
        assertEquals(1, measure("fun a(entries: List<IndexedValue<Row>>) { items(entries, key = { it.index }) } " +
            "fun b(entries: List<Row>) { items(entries, key = { it.index }) }").positionalKey)
        assertEquals(0, measure("items($rows, key = { entry -> entry.value.id })").positionalKey)
        assertEquals(0, measure("items(rows, key = { entry -> entry.index })").positionalKey)
        assertEquals(0, measure("items($rows, key = { e -> e.value.index })").positionalKey)
    }

    @Test
    fun mappedOrdinalPairMustUseTheRecordIdentity() {
        val rows = "val keyedRecords = records.mapIndexed { ordinal, record -> ordinal to record }"
        assertEquals(1, measure("$rows\nLazyColumn { items(keyedRecords, key = { it.first }) { } }").positionalKey)
        assertEquals(0, measure("$rows\nLazyColumn { items(keyedRecords, key = { it.second.id }) { } }").positionalKey)
    }

    @Test
    fun aNewFileMayHave799PhysicalLines() {
        assertTrue(physicalLines("x\n".repeat(799)) <= lineLimit(null))
        assertFalse(physicalLines("x\n".repeat(799) + "x") <= lineLimit(null))
        assertFalse(physicalLines("x\n".repeat(800)) <= lineLimit(null))
    }
}
