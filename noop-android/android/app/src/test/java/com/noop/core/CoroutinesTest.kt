package com.noop.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CoroutinesTest {

    @Test
    fun returnsSuccessValue() {
        val result = runCatchingCancellable { 42 }
        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrNull())
    }

    @Test
    fun capturesRegularExceptionAsFailure() {
        val boom = IllegalStateException("boom")
        val result = runCatchingCancellable<Int> { throw boom }
        assertTrue(result.isFailure)
        assertSame(boom, result.exceptionOrNull())
    }

    @Test
    fun capturesNonCancellationErrorAsFailure() {
        val err = AssertionError("check failed")
        val result = runCatchingCancellable<Int> { throw err }
        assertTrue(result.isFailure)
        assertSame(err, result.exceptionOrNull())
    }

    @Test(expected = CancellationException::class)
    fun rethrowsDirectCancellationException() {
        runCatchingCancellable {
            throw CancellationException("direct cancel")
        }
    }

    @Test
    fun rethrowsCancellationSubclass() {
        class CustomCancel : CancellationException("custom")
        var caught: Throwable? = null
        try {
            runCatchingCancellable { throw CustomCancel() }
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(caught is CustomCancel)
    }

    @Test
    fun rethrowsCancellationInsideCancelledCoroutine() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var swallowedCancellation = false
        var observedCancellation = false

        val job = launch {
            try {
                runCatchingCancellable {
                    started.complete(Unit)
                    delay(60_000L)
                }.onFailure {
                    // Must NEVER run for coroutine cancellation.
                    swallowedCancellation = true
                }
            } catch (ce: CancellationException) {
                observedCancellation = true
                throw ce
            }
        }

        started.await()
        job.cancel()
        job.join()

        assertTrue("Job must end cancelled", job.isCancelled)
        assertTrue("CancellationException must propagate out of runCatchingCancellable", observedCancellation)
        assertTrue("onFailure must never swallow CancellationException", !swallowedCancellation)
    }
}
