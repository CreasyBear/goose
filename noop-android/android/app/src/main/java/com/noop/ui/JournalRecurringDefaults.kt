package com.noop.ui

import android.content.Context
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import com.noop.core.CoreUserInputs
import com.noop.core.CoreUserInputs.JournalWriteScope
import com.noop.prefs.NoopPrefs
import org.json.JSONException

internal object JournalRecurringDefaults {
    private const val KEY = "noop.journalRecurringDefaults.v1"

    fun load(context: Context): Map<String, Boolean> {
        val raw = NoopPrefs.of(context).all[KEY] as? String
            ?: return emptyMap()
        val json = try {
            JSONObject(raw)
        } catch (_: JSONException) {
            return emptyMap()
        }
        return buildMap {
            for (key in json.keys()) (json.opt(key) as? Boolean)?.let { put(normJournalKey(key), it) }
        }
    }

    fun set(context: Context, question: String, answer: Boolean?): Map<String, Boolean> {
        val values = load(context).toMutableMap()
        val key = normJournalKey(question)
        if (answer == null) values.remove(key) else values[key] = answer
        val json = JSONObject()
        values.forEach { (id, value) -> json.put(id, value) }
        NoopPrefs.of(context)
            .edit().putString(KEY, json.toString()).apply()
        return values
    }

    fun pending(
        defaults: Map<String, Boolean>,
        visible: List<JournalCatalogItem>,
        answered: Collection<String>,
    ): Map<String, Boolean> {
        val existing = answered.mapTo(HashSet(), ::normJournalKey)
        return buildMap {
            for (item in visible) {
                val key = normJournalKey(item.canonical)
                if (!item.hidden && item.kind == JournalKind.Bool && existing.none(item::matches)) {
                    defaults[key]?.let { put(item.canonical, it) }
                }
            }
        }
    }
}

internal data class JournalAnswer(val yes: Boolean, val numericValue: Double? = null)

/** One pinned check-in day. Reads always include native overrides and underlying imports. */
internal class JournalCheckInDay(
    private val day: String,
    private val read: suspend (String) -> Map<String, JournalAnswer>,
    private val write: suspend JournalWriteScope.(String, String, Boolean?) -> Unit,
    private val insert: suspend JournalWriteScope.(String, JournalCatalogItem, Boolean) -> Unit = { d, item, value -> write(d, item.canonical, value) },
) {
    data class Snapshot(val answers: Map<String, JournalAnswer>, val writeFailed: Boolean)

    suspend fun answers() = read(day)

    inner class Edit internal constructor(private val scope: JournalWriteScope) {
        suspend fun setBooleanAnswer(question: String, value: Boolean?, catalog: List<JournalCatalogItem>) {
            val key = normJournalKey(question)
            val item = catalog.firstOrNull { !it.hidden && it.kind == JournalKind.Bool && normJournalKey(it.canonical) == key } ?: return
            val existing = answers().entries.firstOrNull { item.matches(normJournalKey(it.key)) }
            if (existing?.value?.numericValue != null) return
            scope.write(day, existing?.key ?: question, value)
        }

        suspend fun applyDefaults(
            requested: Map<String, Boolean>,
            currentDefaults: Map<String, Boolean>,
            currentCatalog: List<JournalCatalogItem>,
        ) {
            val current = JournalRecurringDefaults.pending(currentDefaults, currentCatalog, emptyList())
            for ((question, value) in requested) {
                if (current[question] != value) continue
                val item = currentCatalog.first { it.canonical == question }
                if (answers().keys.none { item.matches(normJournalKey(it)) }) scope.insert(day, item, value)
            }
        }
    }

    suspend fun update(operation: suspend Edit.() -> Unit): Snapshot = CoreUserInputs.withJournalWriteLock { scope ->
        val failed = try {
            Edit(scope).operation()
            false
        } catch (e: CorruptJournalCatalog) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            true
        }
        Snapshot(answers(), failed)
    }
}

internal sealed interface JournalCheckInState {
    data object Loading : JournalCheckInState
    data class Ready(val snapshot: JournalCheckInDay.Snapshot, val catalog: List<JournalCatalogItem>) : JournalCheckInState
    data class Failed(val message: String) : JournalCheckInState

    companion object {
        suspend fun load(read: suspend () -> Ready): JournalCheckInState = try {
            read()
        } catch (_: CorruptJournalCatalog) {
            Failed("Saved journal catalog is unreadable.")
        } catch (e: CoreUserInputs.RestartRequired) {
            Failed(e.message.orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Failed("Couldn’t load this day.")
        }
    }
}
