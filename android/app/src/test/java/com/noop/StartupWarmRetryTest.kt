package com.noop

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A failed start-up warm read is tried again until the identity is ready ([retryStartupWarmUntilReady]). Plain JVM, the
 * real [StartupDeviceIdentityCoordinator] over in-memory storage, virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupWarmRetryTest {

    private class MemoryStorage : StartupIdentityStorage {
        var saved: StartupDeviceIdentitySnapshot? = null
        override fun read(): StartupDeviceIdentitySnapshot? = saved
        override fun write(snapshot: StartupDeviceIdentitySnapshot) { saved = snapshot }
    }

    @Test
    fun aWarmReadThatFailsTwiceThenCommitsReleasesEveryoneWaitingForTheIdentity() = runTest {
        val identity = StartupDeviceIdentityCoordinator(MemoryStorage(), defaultDeviceId = "my-whoop")
        val waiting = async { identity.awaitAuthoritativeSnapshot() }
        val logged = mutableListOf<Int>()
        val attempts = async {
            retryStartupWarmUntilReady(
                isReady = { identity.readyFlow.value },
                attempt = { n ->
                    val gen = identity.captureGeneration()
                    if (n <= 2) throw IllegalStateException("store not open yet")
                    identity.commitWarmResolution(gen, "whoop-A", resolvedIsWhoop = true, resolvedPeripheralId = null)
                },
                logFailure = { n, _ -> logged += n },
            )
        }
        advanceUntilIdle()
        // Before the retry (one attempt, its failure dropped) the identity never arrived and `waiting` never completed.
        assertTrue("the identity arrived on the third attempt", waiting.isCompleted)
        assertEquals("whoop-A", waiting.await().activeDeviceId)
        assertEquals(3, attempts.await())
        assertEquals("waited 250 ms, then 500 ms", 750L, testScheduler.currentTime)
        assertEquals("only the first failure is logged", listOf(1), logged)
    }

    @Test
    fun aWarmReadThatAlwaysFailsBacksOffAndDoesNotSpin() = runTest {
        val identity = StartupDeviceIdentityCoordinator(MemoryStorage(), defaultDeviceId = "my-whoop")
        val startedAt = mutableListOf<Long>()
        val logged = mutableListOf<Int>()
        val loop = launch {
            retryStartupWarmUntilReady(
                isReady = { identity.readyFlow.value },
                attempt = { startedAt += testScheduler.currentTime; throw IllegalStateException("no store") },
                logFailure = { n, _ -> logged += n },
            )
        }
        advanceTimeBy(105_751L)
        runCurrent()
        // 250, 500, 1,000, 2,000, 4,000, 8,000 ms between attempts, then every 30 s.
        assertEquals(
            listOf(0L, 250L, 750L, 1_750L, 3_750L, 7_750L, 15_750L, 45_750L, 75_750L, 105_750L),
            startedAt,
        )
        assertEquals("the first failure and the tenth", listOf(1, 10), logged)
        assertFalse(identity.readyFlow.value)
        loop.cancel()
        advanceTimeBy(1_000_000L)
        assertEquals("cancelled: no attempt after it", 10, startedAt.size)
        assertTrue(loop.isCancelled)
    }

    @Test
    fun aCancellationThrownByAnAttemptEndsTheLoop() = runTest {
        var attempts = 0
        try {
            retryStartupWarmUntilReady(
                isReady = { false },
                attempt = { attempts += 1; throw kotlinx.coroutines.CancellationException("stopped") },
                logFailure = { _, _ -> fail("a cancellation is not a failure") },
            )
            fail("the cancellation was swallowed")
        } catch (expected: kotlinx.coroutines.CancellationException) {
            assertEquals("stopped", expected.message)
        }
        assertEquals(1, attempts)
    }

    @Test
    fun aStaleWarmReadAfterAnAuthoritativeChangeEndsTheLoopBecauseTheIdentityIsReady() = runTest {
        val identity = StartupDeviceIdentityCoordinator(MemoryStorage(), defaultDeviceId = "my-whoop")
        val attempts = retryStartupWarmUntilReady(
            isReady = { identity.readyFlow.value },
            attempt = {
                val gen = identity.captureGeneration()
                // The person picks a device while the warm read is in flight: the warm read is stale and commits nothing.
                identity.recordAuthoritativeActive("whoop-B", isWhoop = true)
                assertFalse(identity.commitWarmResolution(gen, "whoop-A", resolvedIsWhoop = true, resolvedPeripheralId = null))
            },
            logFailure = { _, _ -> fail("nothing failed") },
        )
        assertEquals(1, attempts)
        assertEquals("whoop-B", identity.awaitAuthoritativeSnapshot().activeDeviceId)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun aRetryNeverOverwritesAnAuthoritativeChangeThatFinishedDuringTheBackoff() = runTest {
        val identity = StartupDeviceIdentityCoordinator(MemoryStorage(), defaultDeviceId = "my-whoop")
        var registryReads = 0
        val loop = async {
            warmStartupIdentityUntilReady(
                identity = identity,
                firstCapturedGen = identity.captureGeneration(),
                readAndCommit = { gen ->
                    registryReads += 1
                    if (registryReads == 1) throw IllegalStateException("store not open yet")
                    // The registry still names the device being retired (retireDevice records first, mutates after).
                    identity.commitWarmResolution(gen, "whoop-RETIRING", resolvedIsWhoop = true, resolvedPeripheralId = null)
                },
                logFailure = { _, _ -> },
            )
        }
        runCurrent()
        assertEquals("the first attempt read and failed", 1, registryReads)
        // During the 250 ms backoff the person retires the device: the default identity is recorded authoritatively.
        advanceTimeBy(100L)
        identity.recordAuthoritativeActive("my-whoop", isWhoop = false)
        advanceUntilIdle()
        // A retry that captured a fresh generation here (the code before this fix) read the registry again and
        // committed whoop-RETIRING over the authoritative choice: both assertions below then fail.
        assertEquals("the retry read nothing", 1, registryReads)
        assertEquals("my-whoop", identity.snapshot()?.activeDeviceId)
        assertEquals("my-whoop", identity.awaitAuthoritativeSnapshot().activeDeviceId)
        assertTrue("the loop ended on the ready flag", loop.isCompleted)
        assertEquals(2, loop.await())
    }

    @Test
    fun theHookBeforeARetryRunsBeforeEachRetrysReadAndNeverBeforeTheFirstOrAfterTheIdentityIsReady() = runTest {
        val identity = StartupDeviceIdentityCoordinator(MemoryStorage(), defaultDeviceId = "my-whoop")
        val events = mutableListOf<String>()
        var reads = 0
        val loop = async {
            warmStartupIdentityUntilReady(
                identity = identity,
                firstCapturedGen = identity.captureGeneration(),
                readAndCommit = { gen ->
                    reads += 1
                    events += "read $reads at ${testScheduler.currentTime}"
                    if (reads <= 2) throw IllegalStateException("no store")
                    identity.commitWarmResolution(gen, "whoop-A", resolvedIsWhoop = true, resolvedPeripheralId = null)
                },
                beforeRetry = { events += "re-open at ${testScheduler.currentTime}" },
                logFailure = { _, _ -> },
            )
        }
        advanceUntilIdle()
        // The app's hook lets the core's store be opened again: just before each retry's read, on the retry's own clock.
        assertEquals(
            listOf("read 1 at 0", "re-open at 250", "read 2 at 250", "re-open at 750", "read 3 at 750"),
            events,
        )
        assertEquals(3, loop.await())

        // A retry that reads nothing (the identity became ready during the wait) does not run it either.
        val ready = StartupDeviceIdentityCoordinator(MemoryStorage(), defaultDeviceId = "my-whoop")
        var hooks = 0
        val stale = async {
            warmStartupIdentityUntilReady(
                identity = ready,
                firstCapturedGen = ready.captureGeneration(),
                readAndCommit = { throw IllegalStateException("no store") },
                beforeRetry = { hooks += 1 },
                logFailure = { _, _ -> },
            )
        }
        runCurrent()
        ready.recordAuthoritativeActive("whoop-B", isWhoop = true)
        advanceUntilIdle()
        assertEquals(2, stale.await())
        assertEquals(0, hooks)
    }

    @Test
    fun aGenerationIsOnlyHandedOutWhileTheIdentityIsNotReady() {
        val identity = StartupDeviceIdentityCoordinator(MemoryStorage(), defaultDeviceId = "my-whoop")
        val gen = identity.captureGenerationUnlessReady()
        assertEquals(identity.captureGeneration(), gen)
        identity.recordAuthoritativeActive("whoop-B", isWhoop = true)
        assertEquals(null, identity.captureGenerationUnlessReady())
    }
}
