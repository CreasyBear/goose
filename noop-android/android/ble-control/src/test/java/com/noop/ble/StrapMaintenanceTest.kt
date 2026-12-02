package com.noop.ble

import com.noop.ble.control.StrapMaintenance
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class StrapMaintenanceTest {
    @Test fun round2K6M3_fullRequestSurvivesCancellationUntilCommit() = runBlocking {
        val eligible = kotlinx.coroutines.flow.MutableStateFlow(true)
        val owner = java.util.concurrent.atomic.AtomicReference("A")
        val attempts = kotlinx.coroutines.channels.Channel<Pair<String, Boolean>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val result = kotlinx.coroutines.channels.Channel<Boolean>()
        val cancelled = CompletableDeferred<Unit>()
        val runner = StrapMaintenance(owner::get) { id, full ->
            attempts.send(id to full)
            try { result.receive() } finally { cancelled.complete(Unit) }
        }
        runner.scoreNow()
        val job = runner.start(this, eligible)
        try {
            withTimeout(5000) { assertEquals("A" to true, attempts.receive()) }
            eligible.value = false
            withTimeout(5000) { cancelled.await() }
            runner.wake()
            eligible.value = true
            withTimeout(5000) {
                assertEquals("Full request must survive cancelled pass", "A" to true, attempts.receive())
                result.send(false) // The timestamp heal re-armed during this pass.
                runner.completed.first { it == 1L }
                owner.set("B")
                runner.wake()
                assertEquals("B" to false, attempts.receive())
                result.send(true)
                runner.completed.first { it == 2L }
                owner.set("A")
                runner.wake()
                assertEquals("A" to true, attempts.receive())
                result.send(true)
                runner.completed.first { it == 3L }
                runner.wake()
                assertEquals("Committed full request is settled", "A" to false, attempts.receive())
            }
        } finally { job.cancelAndJoin() }
    }

    @Test fun losingTheLastEligibleOwnerCancelsAnInFlightPass() = runBlocking {
        val eligible = kotlinx.coroutines.flow.MutableStateFlow(false)
        val active = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val runner = StrapMaintenance({ "A" }) { _, _ ->
            active.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val job = runner.start(this, eligible)
        try {
            runner.wake()
            eligible.value = true
            withTimeout(5000) { active.await() }
            eligible.value = false
            withTimeout(5000) { cancelled.await() }
            assertEquals(0L, runner.completed.value)
        } finally { job.cancelAndJoin() }
    }

    @Test fun resumeDuringAHeadlessPassCoalescesAndCancellationEndsTheRunner() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val passes = AtomicInteger()
        val runner = StrapMaintenance({ "A" }) { _, _ ->
            passes.incrementAndGet()
            entered.countDown()
            release.await()
            true
        }
        val job = runner.start(this)
        runner.wake()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(10) { runner.wake() }
            release.complete(Unit)
            withTimeout(5000) { runner.completed.first { it > 0 } }
            runner.wake()
            withTimeout(5000) { runner.completed.first { it == 2L } }
        } finally { job.cancelAndJoin() }
        runner.wake()
        assertEquals(2, passes.get())
    }
}
