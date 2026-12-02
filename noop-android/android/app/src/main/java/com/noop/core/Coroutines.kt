package com.noop.core

import kotlinx.coroutines.CancellationException

/**
 * Cancellation-safe replacement for Kotlin's stdlib [runCatching] inside `suspend` functions
 * and coroutine scopes.
 *
 * Kotlin's stdlib `runCatching` catches `Throwable`, which swallows [CancellationException] and
 * breaks structured concurrency. This helper always rethrows [CancellationException] while still
 * capturing every other [Throwable] in [Result.failure].
 */
inline fun <R> runCatchingCancellable(block: () -> R): Result<R> =
    try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
