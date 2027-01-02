package com.noop.readmodel

/**
 * Exhaustive domain failure classifications surfaced across `:core-bridge` and `:readmodel`
 * without leaking native handles, `org.json`, SQLite exceptions, or Android `Context`.
 */
enum class FailureReason {
    Unavailable,
    Invalid,
    Refused,
    Stale,
    Decode,
    Storage,
    UnknownCommit,
}

/**
 * Immutable tri-state screen/route read container (`DC-COREDB-2094`).
 *
 * Callers bind a concrete `val` snapshot before entering row lambdas so no delegated
 * `MutableState`, `Context`, core entity, or untyped map crosses the `:ui` boundary.
 */
sealed interface LoadState<out T> {
    data object Loading : LoadState<Nothing>
    data class Unavailable(val reason: FailureReason) : LoadState<Nothing>
    data class Loaded<out T>(val rows: T) : LoadState<T>
}
