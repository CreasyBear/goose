package com.noop.widget

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot

/**
 * Why a running Glance session redraws. `updateAll` on a live session recomposes it without calling `provideGlance`
 * again, and a plain prefs read inside `provideContent` is not state, so the recomposition would skip it and keep
 * what the session started with. A widget reads its store through [read], which also reads this counter; a writer
 * calls [bump] before `updateAll`, so every session that read the store re-reads it. [DosesWidgetLive] is the same
 * idea for the doses widget, which publishes its whole model instead.
 */
internal object WidgetRevision {
    val value = mutableIntStateOf(0)

    fun bump() = Snapshot.withMutableSnapshot { value.intValue++ }

    fun <T> read(load: () -> T): T {
        value.intValue
        return load()
    }
}
