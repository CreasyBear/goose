package com.noop.ui.goose

import com.noop.data.GOOSE_PREWARM_SETTLE_MS
import com.noop.data.GoosePrewarmStep
import com.noop.data.GoosePrewarmValue
import com.noop.data.GooseScreenSnapshotCache
import com.noop.data.GooseSnapshotKeyInputs
import com.noop.data.GooseSnapshotKeys
import com.noop.data.buildGoosePrewarmSteps
import com.noop.data.runGoosePrewarm


import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GooseSnapshotPrewarmTest {
    private val inputs = GooseSnapshotKeyInputs("UTC", "scope", 1, 0, 0, 0)
    private val sleep = GooseSnapshotKeys.sleep(inputs, 1, 2, false)
    private val trends = GooseSnapshotKeys.trends(inputs, 1, 2, "Charge", "D7", false)
    private val cache = GooseScreenSnapshotCache()
    private data class Snapshot(val name: String)
    private fun step(key: GooseScreenSnapshotCache.Key, beforeReturn: suspend () -> Unit = {}) =
        GoosePrewarmStep(key) {
            beforeReturn()
            GoosePrewarmValue(Snapshot(key.route), 1)
        }

    @Test fun stepsRunSeriallyInOrder() = runTest {
        val calls = mutableListOf<String>()
        runGoosePrewarm(listOf(step(sleep) { calls += "sleep" }, step(trends) {
            assertNotNull(cache.peek<Snapshot>(sleep))
            calls += "trends"
        }), cache)
        assertEquals(listOf("sleep", "trends"), calls)
    }

    @Test fun freshStepIsSkippedWithZeroLoaderCalls() = runTest {
        cache.put(sleep, Snapshot("seed"), 1)
        runGoosePrewarm(listOf(step(sleep) { error("fresh step was called") }), cache)
        assertEquals("seed", cache.peek<Snapshot>(sleep)!!.value.name)
    }

    @Test fun cancelDuringLoadPutsNothingAndStartsNoFurtherStep() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = launch {
            runGoosePrewarm(listOf(step(sleep) {
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    release.await()
                }
            }, step(trends) { error("cancelled job loaded trends") }), cache)
        }
        entered.await()
        job.cancel()
        release.complete(Unit)
        job.join()
        assertNull(cache.peek<Snapshot>(sleep))
        assertNull(cache.peek<Snapshot>(trends))
    }

    @Test fun noLoaderCallAfterCancel() = runTest {
        val job = launch {
            delay(GOOSE_PREWARM_SETTLE_MS)
            runGoosePrewarm(listOf(step(sleep) { error("loaded after cancellation") }), cache)
        }
        runCurrent()
        job.cancelAndJoin()
        assertNull(cache.peek<Snapshot>(sleep))
    }

    @Test fun restartAfterCancelRunsOnlyMissingSteps() = runTest {
        var sleepLoads = 0
        val entered = CompletableDeferred<Unit>()
        val pause = CompletableDeferred<Unit>()
        val job = launch {
            runGoosePrewarm(listOf(step(sleep) { sleepLoads++ }, step(trends) {
                entered.complete(Unit)
                pause.await()
            }), cache)
        }
        entered.await()
        job.cancelAndJoin()
        runGoosePrewarm(listOf(step(sleep) { sleepLoads++ }, step(trends)), cache)
        assertEquals(1, sleepLoads)
        assertNotNull(cache.peek<Snapshot>(trends))
    }

    @Test fun prewarmStepsAreExactlySleepAndTrends() {
        assertEquals(listOf("sleep", "trends.explorer"), buildGoosePrewarmSteps(step(sleep), step(trends)).map { it.key.route })
        assertEquals(listOf("trends.explorer"), buildGoosePrewarmSteps(null, step(trends)).map { it.key.route })
    }

    @Test fun nullAndFailedLoadsAreNotCached() = runTest {
        runGoosePrewarm(listOf(GoosePrewarmStep(sleep) { null }), cache)
        assertNull(cache.peek<Snapshot>(sleep))
        val failure = IllegalStateException("fixture")
        val result = runCatching { runGoosePrewarm(listOf(step(sleep) { throw failure }), cache) }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
        assertNull(cache.peek<Snapshot>(sleep))
    }
}
