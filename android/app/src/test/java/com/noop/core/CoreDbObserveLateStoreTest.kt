package com.noop.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Every observed query (`StorePort.observe`, behind each `dao.*Flow` a screen collects) while the core's store has not
 * opened. Plain JVM: the real `observe` over an injected revision. The read runs on `Dispatchers.IO` as in the app, so
 * each step waits on what the read itself signals, never on a sleep.
 */
class CoreDbObserveLateStoreTest {

    @Test
    fun aReadWithNoStoreIsSkippedAndTheNextRevisionReadsAgain() = runBlocking {
        val revision = MutableStateFlow(0L)
        val open = AtomicBoolean(false)
        val reads = AtomicInteger(0)
        val firstReadMade = CompletableDeferred<Unit>()
        val value = async {
            StorePort.observe(revision) {
                reads.incrementAndGet()
                // Decided before the test is told, so the first read is always the one with no store.
                val storeOpen = open.get()
                firstReadMade.complete(Unit)
                if (!storeOpen) throw StoreUnavailable("the shared core is not available")
                "rows"
            }.first()
        }
        firstReadMade.await()
        // The store opens, and its open ticks the revision. With `map` (the code before the change) the first read's
        // throw had already failed the flow, and `value` threw instead of answering.
        open.set(true)
        revision.value = 1L
        assertEquals("rows", value.await())
        assertEquals("one skipped read, one that answered", 2, reads.get())
    }

    @Test
    fun aRealStoreErrorStillFailsTheFlow() = runBlocking {
        val revision = MutableStateFlow(0L)
        try {
            StorePort.observe<String>(revision) { throw StoreFailure(CoreStoreError.Storage, "sql: no such column: day") }.first()
            fail("a real SQL error was hidden")
        } catch (expected: StoreFailure) {
            assertEquals("sql: no such column: day", expected.message)
            assertTrue(expected !is StoreUnavailable)
        }
    }

    @Test
    fun unavailableIsAStoreFailureSoEveryExistingCatchStillMatches() {
        val thrown: Throwable = StoreUnavailable("Store not initialised")
        assertTrue(thrown is StoreFailure)
        assertTrue(thrown is RuntimeException)
    }
}
