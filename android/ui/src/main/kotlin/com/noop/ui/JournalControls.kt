package com.noop.ui

import com.noop.readmodel.JournalIntent
import com.noop.readmodel.JournalItemKind
import com.noop.readmodel.JournalRowState
import com.noop.readmodel.JournalState

/** A second tap on the selected answer clears it. A missing answer is distinct from "No". */
internal fun JournalRowState.choice(selected: Boolean): JournalIntent.SetBool =
    JournalIntent.SetBool(canonical, selected.takeUnless { it == answeredYes })

internal fun JournalState.accepts(row: JournalRowState, intent: JournalIntent): Boolean {
    if (!canEdit || isLoading || errorMessage != null || row.hidden) return false
    return when (intent) {
        is JournalIntent.SetBool -> row.kind == JournalItemKind.Bool && row.canonical == intent.canonical
        is JournalIntent.SetNumeric -> row.kind == JournalItemKind.Numeric && row.canonical == intent.canonical
        is JournalIntent.SetNote, JournalIntent.OpenManage -> false
    }
}
