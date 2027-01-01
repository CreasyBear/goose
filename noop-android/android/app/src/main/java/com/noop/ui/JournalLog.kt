package com.noop.ui

import android.content.Context
import com.noop.data.JournalEntry
import com.noop.data.WhoopRepository

const val JOURNAL_DEVICE_ID = com.noop.domain.JOURNAL_DEVICE_ID
const val DAILY_NOTE_CANONICAL = com.noop.domain.DAILY_NOTE_CANONICAL

fun isDailyNoteQuestion(question: String): Boolean = com.noop.domain.isDailyNoteQuestion(question)

internal fun normJournalKey(s: String): String = com.noop.domain.normJournalKey(s)

internal fun mergeJournalEntries(
    imported: List<JournalEntry>,
    native: List<JournalEntry>,
): List<JournalEntry> = com.noop.domain.mergeJournalEntries(imported, native)

internal typealias JournalIsolation = com.noop.domain.JournalIsolation

internal suspend fun readMergedJournal(
    repo: WhoopRepository,
    activeStrapId: String,
    from: String,
    to: String,
): List<JournalEntry> = com.noop.domain.readMergedJournal(repo, activeStrapId, from, to)

internal suspend fun writeNativeJournalAnswer(
    repo: WhoopRepository,
    dayKey: String,
    question: String,
    answeredYes: Boolean,
) = com.noop.domain.writeNativeJournalAnswer(repo, dayKey, question, answeredYes)

internal const val JOURNAL_BACKFILL_DAYS = com.noop.domain.JOURNAL_BACKFILL_DAYS

internal fun journalDayChipLabel(offset: Long): String = com.noop.domain.journalDayChipLabel(offset)

internal fun loadCustomJournalQuestions(context: Context): List<String> =
    com.noop.domain.loadCustomJournalQuestions(context)

internal fun loadHiddenJournalQuestions(context: Context): List<String> =
    com.noop.domain.loadHiddenJournalQuestions(context)
