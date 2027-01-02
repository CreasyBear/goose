package com.noop.domain

import android.content.Context
import com.noop.prefs.NoopPrefs
import org.json.JSONArray
import org.json.JSONObject

sealed class JournalKind {
    object Bool : JournalKind()
    data class Numeric(val unit: String?) : JournalKind()

    val isNumeric: Boolean get() = this is Numeric
    val unitLabel: String? get() = (this as? Numeric)?.unit
}

enum class JournalGroup(val title: String) {
    Supplements("Supplements"),
    Nutrition("Nutrition"),
    Lifestyle("Lifestyle"),
    Health("Health"),
    Behaviour("Behaviour"),
    Other("Other");

    companion object {
        val displayOrder: List<JournalGroup> =
            listOf(Nutrition, Supplements, Lifestyle, Health, Behaviour, Other)

        fun fromKey(key: String): JournalGroup =
            entries.firstOrNull { it.name == key } ?: Other
    }
}

data class JournalCatalogItem(
    val canonical: String,
    val displayName: String? = null,
    val kind: JournalKind = JournalKind.Bool,
    val group: JournalGroup = JournalGroup.Other,
    val sortIndex: Int = 0,
    val hidden: Boolean = false,
    val custom: Boolean = false,
    val aliases: List<String> = emptyList(),
) {
    internal fun matches(key: String): Boolean =
        normJournalKey(canonical) == key || aliases.any { normJournalKey(it) == key }

    val display: String get() = displayName ?: canonical
}

object JournalCatalog {
    val starterGroups: Map<String, JournalGroup> = mapOf(
        "Did you eat breakfast?" to JournalGroup.Nutrition,
        "Did you meet your protein goal?" to JournalGroup.Nutrition,
        "Did you get daylight before noon?" to JournalGroup.Lifestyle,
        "Did you drink any alcohol?" to JournalGroup.Nutrition,
        "Did you have caffeine late in the day?" to JournalGroup.Nutrition,
        "Did you view a screen in bed?" to JournalGroup.Lifestyle,
        "Did you eat close to bedtime?" to JournalGroup.Nutrition,
        "Did you feel stressed?" to JournalGroup.Behaviour,
        "Did you use a sauna?" to JournalGroup.Lifestyle,
        "Did you share your bed?" to JournalGroup.Lifestyle,
        "Did you feel sick or ill?" to JournalGroup.Health,
        "Did you take magnesium?" to JournalGroup.Supplements,
        "Did you read before bed?" to JournalGroup.Lifestyle,
    )

    val starterQuestions: List<String> = starterGroups.keys.toList()

    fun resolve(
        imported: List<String>,
        savedItems: List<JournalCatalogItem>,
        includeHidden: Boolean = false,
        starter: List<String> = starterQuestions,
    ): List<JournalCatalogItem> {
        val aliases = savedItems.flatMap { item -> item.aliases.map { normJournalKey(it) to item.canonical } }.toMap()
        val byKey = HashMap<String, JournalCatalogItem>()
        for (it in savedItems) byKey[normJournalKey(it.canonical)] = it

        val out = ArrayList<JournalCatalogItem>()
        val seen = HashSet<String>()
        var fallbackIndex = (savedItems.maxOfOrNull { it.sortIndex } ?: -1) + 1
        for (q in imported + starter) {
            val t = aliases[normJournalKey(q)] ?: q.trim()
            val key = normJournalKey(t)
            if (t.isEmpty() || !seen.add(key)) continue
            val saved = byKey[key]
            if (saved != null) {
                out.add(saved)
            } else {
                out.add(JournalCatalogItem(canonical = t, kind = JournalKind.Bool,
                    group = starterGroups[t] ?: JournalGroup.Other,
                    sortIndex = fallbackIndex, hidden = false, custom = false))
                fallbackIndex++
            }
        }
        for (it in savedItems) {
            if (it.custom && normJournalKey(it.canonical) !in seen && normJournalKey(it.canonical) !in aliases) {
                seen.add(normJournalKey(it.canonical))
                out.add(it)
            }
        }
        return if (includeHidden) out else out.filterNot { it.hidden }
    }
}

fun migrateLegacyJournalCatalog(custom: List<String>, hidden: List<String>): List<JournalCatalogItem> {
    val out = ArrayList<JournalCatalogItem>()
    val seen = HashSet<String>()
    var i = 0
    for (q in custom) {
        val t = q.trim()
        val key = normJournalKey(q)
        if (t.isEmpty() || !seen.add(key)) continue
        out.add(JournalCatalogItem(canonical = t, kind = JournalKind.Bool, group = JournalGroup.Other,
            sortIndex = i, hidden = false, custom = true))
        i++
    }
    for (q in hidden) {
        val t = q.trim()
        val key = normJournalKey(q)
        if (t.isEmpty()) continue
        val idx = out.indexOfFirst { normJournalKey(it.canonical) == key }
        if (idx >= 0) {
            out[idx] = out[idx].copy(hidden = true)
        } else if (seen.add(key)) {
            out.add(JournalCatalogItem(canonical = t, kind = JournalKind.Bool,
                group = JournalCatalog.starterGroups[t] ?: JournalGroup.Other,
                sortIndex = i, hidden = true, custom = false))
            i++
        }
    }
    return out
}

fun encodeJournalCatalog(items: List<JournalCatalogItem>): String {
    val arr = JSONArray()
    for (it in items) {
        val o = JSONObject()
        o.put("canonical", it.canonical)
        it.displayName?.let { d -> o.put("displayName", d) }
        o.put("kind", if (it.kind.isNumeric) "numeric" else "bool")
        it.kind.unitLabel?.let { u -> o.put("unitLabel", u) }
        o.put("group", it.group.name)
        o.put("sortIndex", it.sortIndex)
        o.put("hidden", it.hidden)
        o.put("custom", it.custom)
        o.put("aliases", JSONArray(it.aliases))
        arr.put(o)
    }
    return arr.toString()
}

fun decodeJournalCatalog(json: String): List<JournalCatalogItem> {
    if (json.isBlank()) return emptyList()
    val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
    return decodeJournalCatalog(arr)
}

private fun decodeJournalCatalog(arr: JSONArray): List<JournalCatalogItem> {
    val out = ArrayList<JournalCatalogItem>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val canonical = o.optString("canonical", "")
        if (canonical.isEmpty()) continue
        val kind = if (o.optString("kind", "bool") == "numeric") {
            JournalKind.Numeric(if (o.has("unitLabel")) o.optString("unitLabel") else null)
        } else JournalKind.Bool
        out.add(
            JournalCatalogItem(
                canonical = canonical,
                displayName = if (o.has("displayName")) o.optString("displayName") else null,
                kind = kind,
                group = JournalGroup.fromKey(o.optString("group", "Other")),
                sortIndex = o.optInt("sortIndex", i),
                hidden = o.optBoolean("hidden", false),
                custom = o.optBoolean("custom", false),
                aliases = o.optJSONArray("aliases")?.let { list ->
                    (0 until list.length()).mapNotNull { list.opt(it) as? String }
                }.orEmpty(),
            ),
        )
    }
    return out
}

private const val JOURNAL_CATALOG_V2_KEY = "noop.journalCatalogV2"

fun loadJournalCatalogItems(context: Context): List<JournalCatalogItem> {
    val prefs = NoopPrefs.of(context)
    val blob = prefs.getString(JOURNAL_CATALOG_V2_KEY, null)
    val items = if (blob != null) decodeJournalCatalog(blob) else migrateJournalCatalog(context)
    return withStoredCustomBehaviours(context, items)
}

internal class CorruptJournalCatalog : Exception("Unreadable saved journal catalog")

internal fun loadStrictJournalCatalogItems(context: Context): List<JournalCatalogItem> {
    val prefs = NoopPrefs.of(context)
    if (!prefs.contains(JOURNAL_CATALOG_V2_KEY)) return migrateJournalCatalog(context)
    val raw = prefs.all[JOURNAL_CATALOG_V2_KEY] as? String ?: throw CorruptJournalCatalog()
    return withStoredCustomBehaviours(context, StrictCatalogReader(raw).catalog())
}

private class StrictCatalogReader(private val source: String) {
    private var pos = 0
    private val current: Char get() = source.getOrNull(pos) ?: '\u0000'

    fun catalog(): List<JournalCatalogItem> {
        val rows = mutableListOf<JournalCatalogItem>()
        val keys = mutableSetOf<String>()
        whitespace()
        expect('[')
        entries(']') {
            val item = row(rows.size)
            if (!keys.add(normJournalKey(item.canonical))) invalid()
            rows.add(item)
        }
        whitespace()
        if (pos != source.length) invalid()
        return rows
    }

    private fun row(index: Int): JournalCatalogItem {
        var canonical: String? = null
        var kind: String? = null
        var hidden: Boolean? = null
        val aliases = mutableListOf<String>()
        var custom: Boolean? = null
        var display: String? = null
        var unit: String? = null
        var group = JournalGroup.Other
        var order = index
        members { name ->
            when (name) {
                "canonical" -> canonical = string()
                "kind" -> kind = string()
                "hidden" -> hidden = boolean()
                "custom" -> custom = boolean()
                "aliases" -> {
                    expect('[')
                    entries(']') { aliases.add(string().takeIf { normJournalKey(it).isNotEmpty() } ?: invalid()) }
                }
                "displayName" -> display = string()
                "unitLabel" -> unit = string()
                "group" -> group = JournalGroup.fromKey(string())
                "sortIndex" -> order = sortIndex()
                else -> skipValue(depth = 2)
            }
        }
        return JournalCatalogItem(
            canonical = canonical?.takeIf { normJournalKey(it).isNotEmpty() } ?: invalid(),
            displayName = display,
            kind = when (kind) {
                "bool" -> JournalKind.Bool
                "numeric" -> JournalKind.Numeric(unit)
                else -> invalid()
            },
            group = group, sortIndex = order,
            hidden = hidden ?: invalid(), custom = custom ?: invalid(), aliases = aliases,
        )
    }

    private fun members(read: (String) -> Unit) {
        expect('{')
        val seen = mutableSetOf<String>()
        entries('}') {
            val name = string()
            if (!seen.add(name)) invalid()
            whitespace()
            expect(':')
            whitespace()
            read(name)
        }
    }

    private fun entries(close: Char, read: () -> Unit) {
        whitespace()
        if (take(close)) return
        do {
            whitespace()
            read()
            whitespace()
        } while (take(','))
        expect(close)
    }

    private fun skipValue(depth: Int) {
        if (depth >= 64 && (current == '{' || current == '[')) invalid()
        when (current) {
            '{' -> members { skipValue(depth + 1) }
            '[' -> {
                expect('[')
                entries(']') { skipValue(depth + 1) }
            }
            '"' -> string()
            'n' -> literal("null")
            't', 'f' -> boolean()
            else -> number()
        }
    }

    private fun string(): String {
        expect('"')
        return buildString {
            while (!take('"')) {
                val escaped = take('\\')
                val ch = if (escaped) escape() else next().also { if (it < ' ') invalid() }
                if (ch.isLowSurrogate()) invalid()
                append(ch)
                if (ch.isHighSurrogate()) {
                    val low = if (escaped) {
                        expect('\\')
                        expect('u')
                        hexUnit()
                    } else next()
                    if (!low.isLowSurrogate()) invalid()
                    append(low)
                }
            }
        }
    }

    private fun escape(): Char = when (val ch = next()) {
        '"', '\\', '/' -> ch
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> hexUnit()
        else -> invalid()
    }

    private fun hexUnit(): Char {
        var value = 0
        repeat(4) {
            val digit = when (val ch = next()) {
                in '0'..'9' -> ch - '0'
                in 'A'..'F' -> ch - 'A' + 10
                in 'a'..'f' -> ch - 'a' + 10
                else -> invalid()
            }
            value = value * 16 + digit
        }
        return value.toChar()
    }

    private fun sortIndex(): Int {
        val start = pos
        number()
        val value = source.substring(start, pos).toBigDecimalOrNull() ?: invalid()
        return try {
            value.intValueExact()
        } catch (_: ArithmeticException) {
            invalid()
        }
    }

    private fun number() {
        take('-')
        if (!take('0')) digits()
        if (take('.')) digits()
        if (take('e') || take('E')) {
            if (!take('+')) take('-')
            digits()
        }
    }

    private fun digits() {
        if (current !in '0'..'9') invalid()
        do { pos++ } while (current in '0'..'9')
    }

    private fun boolean(): Boolean {
        val value = current == 't'
        literal(if (value) "true" else "false")
        return value
    }

    private fun literal(text: String) {
        if (!source.startsWith(text, pos)) invalid()
        pos += text.length
    }

    private fun whitespace() {
        while (current == ' ' || current == '\t' || current == '\r' || current == '\n') pos++
    }

    private fun take(ch: Char): Boolean {
        if (current != ch) return false
        pos++
        return true
    }

    private fun expect(ch: Char) {
        if (!take(ch)) invalid()
    }

    private fun next(): Char = source.getOrNull(pos++) ?: invalid()

    private fun invalid(): Nothing = throw CorruptJournalCatalog()
}

private fun migrateJournalCatalog(context: Context): List<JournalCatalogItem> {
    val migrated = migrateLegacyJournalCatalog(
        custom = loadCustomJournalQuestions(context),
        hidden = loadHiddenJournalQuestions(context),
    )
    saveJournalCatalogItems(context, migrated)
    return migrated
}

/**
 * Saves the catalogue. The wearer's own (custom) behaviours live in SQLite (`pk_custom_behaviours`, schema v6, the
 * table Swift's store reads too); the preferences blob keeps only the starter questions' rename / regroup / hide
 * state. When the store cannot be opened the whole catalogue stays in preferences, so nothing is ever dropped.
 */
fun saveJournalCatalogItems(context: Context, items: List<JournalCatalogItem>) {
    val stored = customBehaviourStore(context)?.let { store ->
        runCatching { store.replaceCustomBehaviours(customBehaviourRecords(items, store.listCustomBehaviours())) }.isSuccess
    } == true
    val prefsItems = if (stored) items.filterNot { it.custom } else items
    NoopPrefs.of(context)
        .edit().putString(JOURNAL_CATALOG_V2_KEY, encodeJournalCatalog(prefsItems)).apply()
}

private fun customBehaviourStore(context: Context): com.noop.biohack.BiohackStore? =
    com.noop.biohack.BiohackStoreProvider.openOrNull(context.applicationContext ?: context, "the journal catalogue")

/** Custom catalogue items as SQLite rows, keeping each existing row's creation time. */
internal fun customBehaviourRecords(
    items: List<JournalCatalogItem>,
    existing: List<com.noop.biohack.CustomBehaviourRecord>,
    nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
): List<com.noop.biohack.CustomBehaviourRecord> {
    val created = existing.associate { it.id to it.createdAtEpochSec }
    return items.filter { it.custom }.distinctBy { normJournalKey(it.canonical) }.map { item ->
        val id = com.noop.biohack.CustomBehaviourRecord.idFor(item.canonical)
        com.noop.biohack.CustomBehaviourRecord(
            id = id,
            title = item.display,
            prompt = item.canonical,
            answerKind = if (item.kind.isNumeric) com.noop.biohack.BehaviourAnswerKind.COUNT else com.noop.biohack.BehaviourAnswerKind.TOGGLE,
            active = !item.hidden,
            createdAtEpochSec = created[id] ?: nowEpochSec,
            updatedAtEpochSec = nowEpochSec,
            group = item.group.name,
            unit = item.kind.unitLabel,
            sortIndex = item.sortIndex,
            aliases = item.aliases,
        )
    }
}

/** A stored custom behaviour back as a catalogue item. */
internal fun journalItemOf(record: com.noop.biohack.CustomBehaviourRecord): JournalCatalogItem = JournalCatalogItem(
    canonical = record.prompt,
    displayName = record.title.takeIf { it != record.prompt },
    kind = if (record.answerKind == com.noop.biohack.BehaviourAnswerKind.TOGGLE) JournalKind.Bool else JournalKind.Numeric(record.unit),
    group = record.group?.let(JournalGroup::fromKey) ?: JournalGroup.Other,
    sortIndex = record.sortIndex,
    hidden = !record.active,
    custom = true,
    aliases = record.aliases,
)

/**
 * The catalogue with its custom behaviours read from SQLite. A catalogue saved before custom behaviours moved to
 * SQLite still carries them in preferences: they are copied into the table once, then preferences keep the rest.
 */
private fun withStoredCustomBehaviours(context: Context, prefsItems: List<JournalCatalogItem>): List<JournalCatalogItem> {
    // Closed startup barrier: defer seed/prefs migration until pre-recovery releases the barrier.
    if (com.noop.NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context)?.isStartupBarrierOpen == false) {
        return prefsItems
    }
    val store = customBehaviourStore(context) ?: return prefsItems
    val rows = runCatching { store.listCustomBehaviours() }.getOrNull() ?: return prefsItems
    val legacyCustom = prefsItems.filter { it.custom }
    if (rows.isEmpty() && legacyCustom.isNotEmpty()) {
        saveJournalCatalogItems(context, prefsItems)
        return prefsItems
    }
    val stored = rows.map(::journalItemOf)
    val storedKeys = stored.map { normJournalKey(it.canonical) }.toSet()
    return (prefsItems.filterNot { it.custom || normJournalKey(it.canonical) in storedKeys } + stored).sortedBy { it.sortIndex }
}
