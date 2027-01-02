package com.noop.core

import kotlinx.coroutines.CancellationException

/**
 * Cancellation-safe replacement for Kotlin's stdlib [runCatching] inside `suspend` functions
 * and coroutine scopes.
 *
 * Kotlin's stdlib `runCatching` catches `Throwable`, which swallows [CancellationException] and
 * breaks structured concurrency. This helper always rethrows [CancellationException] while still
 * capturing every other [Throwable] in [kotlin.Result.failure].
 */
inline fun <R> runCatchingCancellable(block: () -> R): kotlin.Result<R> =
    try {
        kotlin.Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        kotlin.Result.failure(t)
    }
