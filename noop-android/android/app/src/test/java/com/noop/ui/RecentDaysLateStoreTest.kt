package com.noop.ui

import com.noop.core.StoreUnavailable
import com.noop.core.StoreFailure
import com.noop.core.CoreStoreError
import com.noop.core.mapUnlessNoStore
import com.noop.data.DailyMetric
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `recentDays` while the core's store has not opened: its read goes through [loadRecentRawDailyRows], whose base read
 * (`readRoomBase`) is not caught, inside the operator `observeRecentDays` reads with ([mapUnlessNoStore]). Plain JVM,
 * virtual time, the real function and the real operator, driven by a revision as `CoreReaderState.dataRevision` is.
 * The collector runs in `backgroundScope`, so each step is driven with `runCurrent()`: `advanceUntilIdle()` stops at once
 * when only background work is queued, and would never run it. Nothing here waits on time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecentDaysLateStoreTest {

    private val row = DailyMetric(deviceId = "my-whoop", day = "2026-12-18", restingHr = 52)

    private suspend fun read(open: Boolean, failure: Throwable = StoreUnavailable("the shared core is not available")) =
        loadRecentRawDailyRows(
            coreRows = null,
            readRoomBase = { if (open) listOf(row) else throw failure },
            readHealthConnect = { emptyList() },
            readAppleHealth = { emptyList() },
        )

    @Test
    fun aReadWithNoStoreEmitsNothingAndTheFlowReadsAgainOnTheNextRevision() = runTest {
        val revision = MutableStateFlow(0L)
        var open = false
        var reads = 0
        val emitted = mutableListOf<List<DailyMetric>>()
        val failures = mutableListOf<Throwable>()
        backgroundScope.launch {
            try {
                revision.mapUnlessNoStore { reads += 1; read(open) }.collect { emitted += it }
            } catch (failure: Throwable) {
                failures += failure
                throw failure
            }
        }
        runCurrent()
        // Fails with `map` (the code before the change): the throw ends the flow, `failures` holds it, and in the app it
        // ended the process on Main.
        assertEquals("nothing escaped", emptyList<Throwable>(), failures)
        // Fails if the collector never ran (a driver that does not run background work, as `advanceUntilIdle()` here).
        assertEquals("the read was made", 1, reads)
        // Fails if a "no store" read emitted something (an operator that emitted a fallback such as an empty list).
        assertEquals("and emitted nothing", emptyList<List<DailyMetric>>(), emitted)

        // The store opens; its open ticks the revision.
        open = true
        revision.value = 1L
        runCurrent()
        // Both fail with a `.catch` after the operator, or `map` + `.catch`: the flow has ended and never reads again.
        assertEquals(2, reads)
        assertEquals("exactly one emission, the rows", listOf(listOf(row)), emitted)
    }

    @Test
    fun anyOtherFailureStillFailsTheFlow() = runTest {
        val revision = MutableStateFlow(0L)
        val failures = mutableListOf<Throwable>()
        backgroundScope.launch {
            try {
                revision.mapUnlessNoStore { read(open = false, failure = StoreFailure(CoreStoreError.Storage, "sql: no such table: dailyMetric")) }
                    .collect { }
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        runCurrent()
        // Fails if the operator skipped every StoreFailure (or every throw): a real store error must still fail the flow.
        assertEquals(1, failures.size)
        assertTrue(failures.single() is StoreFailure)
        assertTrue("not the no-store kind", failures.single() !is StoreUnavailable)
    }
}
