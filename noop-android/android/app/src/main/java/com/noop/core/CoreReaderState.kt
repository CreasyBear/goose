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
}
