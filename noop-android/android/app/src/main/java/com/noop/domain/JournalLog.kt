package com.noop.domain

import android.content.Context
import com.noop.data.JournalEntry
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs

const val JOURNAL_DEVICE_ID = "noop-journal"
const val DAILY_NOTE_CANONICAL = "Daily note"

fun isDailyNoteQuestion(question: String): Boolean =
    normJournalKey(question) == normJournalKey(DAILY_NOTE_CANONICAL)

internal fun normJournalKey(s: String): String =
    buildString {
        var prevSpace = true
        for (c in s) {
            if (c.isWhitespace()) {
                if (!prevSpace) append(' ')
                prevSpace = true
            } else {
                append(c)
                prevSpace = false
            }
        }
    }.trim().lowercase()

internal fun mergeJournalEntries(
    imported: List<JournalEntry>,
    native: List<JournalEntry>,
): List<JournalEntry> {
    val byKey = LinkedHashMap<Pair<String, String>, JournalEntry>()
    for (e in imported) byKey[e.day to e.question] = e
    for (e in native) {
        val key = e.day to e.question
        val before = byKey[key]?.notes?.trim().orEmpty()
        val own = e.notes?.trim().orEmpty()
        // An answer takes the place of the imported one. A note does not: the words of both are the day's, as when the core joins two.
        val takesPlace = !isDailyNoteQuestion(e.question) || before.isEmpty() || "\n$own\n".contains("\n$before\n")
        byKey[key] = if (takesPlace) e else e.copy(notes = if (own.isEmpty()) before else "$before\n$own")
    }
    return byKey.values.sortedWith(compareBy({ it.day }, { it.question }))
}

internal object JournalIsolation {
    suspend fun readMerged(
        activeStrapId: String,
        from: String,
        to: String,
        readByDevice: suspend (deviceId: String, from: String, to: String) -> List<JournalEntry>,
    ): List<JournalEntry> {
        val importedIds = WhoopRepository.importedSourceIdsFor(activeStrapId)
            .filter { it.isNotBlank() && it != JOURNAL_DEVICE_ID }
            .distinct()
        val imported = buildList {
            for (id in importedIds) {
                addAll(readByDevice(id, from, to))
            }
        }
        val native = readByDevice(JOURNAL_DEVICE_ID, from, to)
        return mergeJournalEntries(imported, native)
    }

    suspend fun writeNativeAnswer(
        dayKey: String,
        question: String,
        answeredYes: Boolean,
        upsert: suspend (List<JournalEntry>) -> Unit,
    ) {
        upsert(
            listOf(
                JournalEntry(
                    deviceId = JOURNAL_DEVICE_ID,
                    day = dayKey,
                    question = question,
                    answeredYes = answeredYes,
                ),
            ),
        )
    }

    suspend fun clearNativeOverride(
        dayKey: String,
        question: String,
        delete: suspend (deviceId: String, day: String, question: String) -> Unit,
    ) {
        delete(JOURNAL_DEVICE_ID, dayKey, question)
    }
}

internal suspend fun readMergedJournal(
    repo: WhoopRepository,
    activeStrapId: String,
    from: String,
    to: String,
): List<JournalEntry> = JournalIsolation.readMerged(
    activeStrapId = activeStrapId,
    from = from,
    to = to,
    readByDevice = { dev, f, t -> repo.journal(dev, f, t) },
)

internal suspend fun writeNativeJournalAnswer(
    repo: WhoopRepository,
    dayKey: String,
    question: String,
    answeredYes: Boolean,
) = JournalIsolation.writeNativeAnswer(
    dayKey = dayKey,
    question = question,
    answeredYes = answeredYes,
    upsert = { rows -> repo.upsertJournal(rows) },
)

internal const val JOURNAL_BACKFILL_DAYS = 6

internal fun journalDayChipLabel(offset: Long): String = when (offset) {
    -1L -> "Tomorrow"
    0L -> "Today"
    1L -> "Yesterday"
    else -> "$offset days ago"
}

private const val JOURNAL_CUSTOM_KEY = "noop.journalCustomQuestions"
private const val JOURNAL_HIDDEN_KEY = "noop.journalHiddenQuestions"

private fun loadJournalList(context: Context, key: String): List<String> =
    (NoopPrefs.of(context)
        .getString(key, "") ?: "")
        .split('\n').map { it.trim() }.filter { it.isNotEmpty() }

internal fun loadCustomJournalQuestions(context: Context): List<String> =
    loadJournalList(context, JOURNAL_CUSTOM_KEY)

internal fun loadHiddenJournalQuestions(context: Context): List<String> =
    loadJournalList(context, JOURNAL_HIDDEN_KEY)
