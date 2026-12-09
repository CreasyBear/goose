package com.noop.core

import kotlinx.coroutines.flow.StateFlow

/**
 * Typed app-level read-model facade over native reader scope and revision state (`RC-H4 Wave 2`).
 *
 * UI screens and ViewModels read [dataRevision], [readerScope], [coreAvailable], and scope
 * snapshots here rather than referencing `:ble-native` internals directly.
 */
object CoreReaderState {
    val coreAvailable: Boolean
        get() = CoreRuntime.available

    val dataRevision: StateFlow<Long>
        get() = CoreRuntime.dataRevision

    val readerScope: CoreReaderScope
        get() = CoreRuntime.readerScope

    fun readerScopeToken(): String = CoreRuntime.readerScopeToken()

    internal fun readerScopeSnapshot(): CoreReaderSnapshot = CoreRuntime.readerScopeSnapshot()

    internal fun <T> withReaderScope(block: (CoreReaderSnapshot) -> T): T =
        CoreRuntime.withReaderScope(block)

    fun noteDataChanged() = CoreRuntime.noteDataChanged()

    /**
     * F3: [dataRevision] without the dose-journal writes. A dose lives only in the biohack store, so a page whose
     * snapshot reads nothing from it (Trends, Health) keys on this and stays warm across a dose log.
     */
    val storeRevision: StateFlow<Long>
        get() = CoreRuntime.storeRevision

    /**
     * A write to the dose journal only (goose_biohack.sqlite, never the core store). Moves [dataRevision] like
     * [noteDataChanged], so every reader refreshes as before, but not [storeRevision].
     */
    fun noteDoseJournalChanged() = CoreRuntime.noteDoseJournalChanged()
}
