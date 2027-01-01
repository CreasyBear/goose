package com.noop.biohack

import android.app.Application
import com.noop.core.CoreBiohack
import com.noop.core.CoreRuntime
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `goose_biohack.sqlite` is never open in Android's SQLite and the Swift core's SQLite at once: the gate as a type, then its
 * wiring into [CoreBiohackStore], [BiohackStoreProvider] and every `biohack.*` op ([CoreBiohack.callSeam] stands in for JNI).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackFileGateTest {

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
    }

    private fun thread(name: String, body: () -> Unit): Thread = Thread(body, name).apply { isDaemon = true; start() }

    /** Waits until [t] is parked on a gate's lock (not on a test latch); fails after two seconds. */
    private fun awaitParked(t: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (LockSupport.getBlocker(t)?.javaClass?.name?.contains("ReentrantReadWriteLock") != true) {
            check(System.nanoTime() < deadline) { "${t.name} never waited on the gate (state ${t.state})" }
            Thread.sleep(5)
        }
    }

    // ---- The gate as a type ----

    @Test
    fun manyKotlinUsesHoldTheGateTogether() {
        val gate = BiohackFileGate(strict = true)
        val users = 6
        val allInside = CountDownLatch(users)
        val release = CountDownLatch(1)
        val threads = List(users) { i ->
            thread("kotlin-$i") {
                gate.kotlinSide {
                    allInside.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
        }
        assertTrue("every Kotlin use was inside at once", allInside.await(2, TimeUnit.SECONDS))
        release.countDown()
        threads.forEach { it.join(2_000) }
        threads.forEach { assertFalse(it.isAlive) }
    }

    /** It was let in for the file before. The door has not opened the one that a restore put there meanwhile. */
    @Test
    fun aSwiftOpThatWaitedWhileAnotherFileWasPutThereDoesNotRun() {
        val gate = BiohackFileGate(strict = true)
        val waited = AtomicReference<Result<Int>>()
        lateinit var op: Thread
        gate.kotlinSide {
            op = thread("swift") { waited.set(runCatching { gate.swiftSide { 1 } }) }
            awaitParked(op)
            gate.anotherFile()
        }
        op.join(2_000)
        assertTrue("${waited.get()}", waited.get().exceptionOrNull() is IllegalStateException)
        assertEquals("the next one is for the new file", 2, gate.swiftSide { 2 })
    }

    @Test
    fun aSwiftOpWaitsForEveryKotlinUseAndRunsAlone() {
        val gate = BiohackFileGate(strict = true)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val kotlinInside = CountDownLatch(1)
        val releaseKotlin = CountDownLatch(1)
        val kotlin = thread("kotlin") {
            gate.kotlinSide {
                kotlinInside.countDown()
                releaseKotlin.await(5, TimeUnit.SECONDS)
                events += "kotlin-end"
            }
        }
        assertTrue(kotlinInside.await(2, TimeUnit.SECONDS))
        val swiftInside = CountDownLatch(1)
        val releaseSwift = CountDownLatch(1)
        val swift = thread("swift") {
            gate.swiftSide {
                events += "swift-start"
                swiftInside.countDown()
                releaseSwift.await(5, TimeUnit.SECONDS)
                events += "swift-end"
            }
        }
        awaitParked(swift)
        assertTrue("the op did not start under a Kotlin use", events.isEmpty())
        releaseKotlin.countDown()
        assertTrue(swiftInside.await(2, TimeUnit.SECONDS))
        val lateKotlin = thread("late-kotlin") { gate.kotlinSide { events += "late-kotlin" } }
        awaitParked(lateKotlin)
        assertFalse("a Kotlin use did not start under the op", "late-kotlin" in events)
        releaseSwift.countDown()
        listOf(kotlin, swift, lateKotlin).forEach { it.join(2_000) }
        assertEquals(listOf("kotlin-end", "swift-start", "swift-end", "late-kotlin"), events.toList())
    }

    @Test
    fun aSwiftOpStartsOnlyAfterEveryRegisteredConnectionClosed() {
        val gate = BiohackFileGate(strict = true)
        val open = AtomicBoolean(true)
        val connection = AutoCloseable { open.set(false) }
        gate.register(connection)
        val sawOpen = AtomicReference<Boolean>()
        gate.swiftSide { sawOpen.set(open.get()) }
        assertEquals(false, sawOpen.get())
    }

    @Test
    fun aWaitingSwiftOpIsNotStarvedByAStreamOfKotlinUses() {
        val gate = BiohackFileGate(strict = true)
        val stop = AtomicBoolean(false)
        // Four readers that overlap without pause: without a fair lock the op would never find the gate free.
        val readers = List(4) { i ->
            thread("reader-$i") {
                while (!stop.get()) gate.kotlinSide { Thread.sleep(2) }
            }
        }
        Thread.sleep(50)
        val ran = CountDownLatch(1)
        thread("swift") { gate.swiftSide { ran.countDown() } }
        val done = ran.await(5, TimeUnit.SECONDS)
        stop.set(true)
        readers.forEach { it.join(2_000) }
        assertTrue("the op ran while Kotlin uses kept arriving", done)
    }

    @Test
    fun aWaitingKotlinUseIsNotStarvedByAStreamOfSwiftOps() {
        val gate = BiohackFileGate(strict = true)
        val stop = AtomicBoolean(false)
        val ops = List(3) { i ->
            thread("swift-$i") {
                while (!stop.get()) gate.swiftSide { Thread.sleep(2) }
            }
        }
        Thread.sleep(50)
        val ran = CountDownLatch(1)
        thread("kotlin") { gate.kotlinSide { ran.countDown() } }
        val done = ran.await(5, TimeUnit.SECONDS)
        stop.set(true)
        ops.forEach { it.join(2_000) }
        assertTrue("the Kotlin use ran while ops kept arriving", done)
    }

    @Test
    fun aKotlinUseInsideAKotlinUseIsAllowedEvenWithAnOpWaiting() {
        val gate = BiohackFileGate(strict = true)
        val outerInside = CountDownLatch(1)
        val opQueued = CountDownLatch(1)
        val result = AtomicReference<String>()
        val kotlin = thread("kotlin") {
            result.set(
                gate.kotlinSide {
                    outerInside.countDown()
                    opQueued.await(5, TimeUnit.SECONDS)
                    gate.kotlinSide { "inner" }
                },
            )
        }
        assertTrue(outerInside.await(2, TimeUnit.SECONDS))
        val swift = thread("swift") { gate.swiftSide { } }
        awaitParked(swift)
        opQueued.countDown()
        kotlin.join(2_000)
        swift.join(2_000)
        assertEquals("inner", result.get())
        assertFalse(swift.isAlive)
    }

    @Test
    fun everyOtherNestingIsRefusedAtOnceAndLeavesTheGateUsable() {
        for (strict in listOf(true, false)) {
            val gate = BiohackFileGate(strict = strict)
            val expected = if (strict) BiohackFileGate.Misuse::class.java else IllegalStateException::class.java
            fun refused(body: () -> Unit) {
                val thrown = AtomicReference<Throwable>()
                val t = thread("nest") { try { body() } catch (e: Throwable) { thrown.set(e) } }
                t.join(2_000)
                assertFalse("refused, not waited for", t.isAlive)
                assertTrue("strict=$strict threw ${thrown.get()}", expected.isInstance(thrown.get()))
            }
            refused { gate.kotlinSide { gate.swiftSide { } } }
            refused { gate.swiftSide { gate.kotlinSide { } } }
            refused { gate.swiftSide { gate.swiftSide { } } }
            // Every side was let go: both sides still open at once from a fresh thread.
            val ok = AtomicBoolean(false)
            thread("after") { gate.kotlinSide { }; gate.swiftSide { }; ok.set(true) }.join(2_000)
            assertTrue(ok.get())
        }
    }

    @Test
    fun theConnectionCheckRefusesAnAccessOutsideTheKotlinSideOnlyInAStrictGate() {
        val strict = BiohackFileGate(strict = true)
        assertThrows(BiohackFileGate.Misuse::class.java) { strict.checkKotlinSideHeld() }
        strict.kotlinSide { strict.checkKotlinSideHeld() }
        BiohackFileGate(strict = false).checkKotlinSideHeld()
    }

    @Test
    fun aMixedLoadNeverOverlapsAndNeverDeadlocks() {
        val gate = BiohackFileGate(strict = true)
        val kotlinActive = AtomicInteger(0)
        val swiftActive = AtomicBoolean(false)
        val violations = AtomicInteger(0)
        val swiftRuns = AtomicInteger(0)
        val kotlinRuns = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) {
            pool.execute {
                repeat(400) {
                    if (ThreadLocalRandom.current().nextInt(4) == 0) {
                        gate.swiftSide {
                            if (kotlinActive.get() != 0 || !swiftActive.compareAndSet(false, true)) violations.incrementAndGet()
                            swiftRuns.incrementAndGet()
                            swiftActive.set(false)
                        }
                    } else {
                        gate.kotlinSide {
                            kotlinActive.incrementAndGet()
                            if (swiftActive.get()) violations.incrementAndGet()
                            gate.kotlinSide { if (swiftActive.get()) violations.incrementAndGet() }
                            kotlinRuns.incrementAndGet()
                            kotlinActive.decrementAndGet()
                        }
                    }
                }
            }
        }
        pool.shutdown()
        assertTrue("no deadlock: every task finished", pool.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(0, violations.get())
        assertEquals(8 * 400, swiftRuns.get() + kotlinRuns.get())
    }

    // ---- The wiring ----

    private class FakeGatedStore(private val gate: BiohackFileGate) : AutoCloseable {
        @Volatile var isConnectionOpen: Boolean = false
        private val items = mutableListOf<StackCompound>()
        private val conn = AutoCloseable {
            isConnectionOpen = false
            gate.unregister(this.connRef())
        }
        private fun connRef(): AutoCloseable = conn
        private fun openIfNeeded() {
            gate.checkKotlinSideHeld()
            if (!isConnectionOpen) {
                isConnectionOpen = true
                gate.register(conn)
            }
        }
        fun upsertStackCompound(c: StackCompound) = gate.kotlinSide { openIfNeeded(); items += c }
        fun listStack(): List<StackCompound> = gate.kotlinSide { openIfNeeded(); items.toList() }
        override fun close() {
            isConnectionOpen = false
            gate.unregister(conn)
        }
    }

    private fun store(@Suppress("UNUSED_PARAMETER") name: String, gate: BiohackFileGate = BiohackFileGate.journal): FakeGatedStore =
        FakeGatedStore(gate)

    private val compound = StackCompound("gate_probe", "Gate probe", 100.0, 5.0, "test")

    @Test
    fun aStoreMethodHoldsTheKotlinSideAndAStoreIsClosedForEveryOp() {
        val gate = BiohackFileGate(strict = true)
        val store = store("gate-store.sqlite", gate)
        store.upsertStackCompound(compound)
        assertTrue(store.isConnectionOpen)
        val sawOpen = AtomicReference<Boolean>()
        gate.swiftSide {
            sawOpen.set(store.isConnectionOpen)
            // A store method inside an op would reopen the file under it.
            assertThrows(BiohackFileGate.Misuse::class.java) { store.listStack() }
        }
        assertEquals(false, sawOpen.get())
        assertFalse("the refused call opened nothing", store.isConnectionOpen)
        assertEquals(listOf(compound), store.listStack())
        assertTrue("reopened on its next use", store.isConnectionOpen)
        store.close()
    }

    @Test
    fun aStoreIsRegisteredFromItsFirstOpenUntilItCloses() {
        val gate = BiohackFileGate(strict = true)
        val store = store("gate-registry.sqlite", gate)
        assertEquals("constructing opens nothing", 0, gate.registeredCount)
        store.listStack()
        assertEquals(1, gate.registeredCount)
        store.listStack()
        assertEquals("registered once", 1, gate.registeredCount)
        gate.swiftSide { }
        assertEquals("the op closed it, and a closed store leaves the registry", 0, gate.registeredCount)
        store.listStack()
        assertEquals(1, gate.registeredCount)
        store.close()
        assertEquals(0, gate.registeredCount)
        // A store left open and dropped by its owner stays registered (held strongly), so the next op still closes it.
        store("gate-registry-dropped.sqlite", gate).listStack()
        System.gc()
        assertEquals(1, gate.registeredCount)
        gate.swiftSide { }
        assertEquals(0, gate.registeredCount)
    }

    @Test
    fun aBiohackOpRunsWithTheStoreClosedAndNoStoreCallOverlapsIt() {
        val store = store("gate-op.sqlite")
        store.upsertStackCompound(compound)
        assertTrue(store.isConnectionOpen)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val sawOpen = AtomicReference<Boolean>()
        val opRunning = CountDownLatch(1)
        val kotlinThread = AtomicReference<Thread>()
        CoreBiohack.callSeam = { op, _ ->
            events += "op-start"
            sawOpen.set(store.isConnectionOpen)
            opRunning.countDown()
            // A store call made now must wait for the op.
            awaitParked(kotlinThread.get())
            if (store.isConnectionOpen) events += "reopened-under-op"
            events += "op-end"
            """{"error":"$op answered by the test"}"""
        }
        val kotlin = Thread({
            opRunning.await(5, TimeUnit.SECONDS)
            store.listStack()
            events += "store-call"
        }, "kotlin-store").apply { isDaemon = true }
        kotlinThread.set(kotlin)
        kotlin.start()
        val failure = runCatching { runBlocking { CoreBiohack.dueGroups(CoreBiohack.DueGroupsArgs(nowEpochSec = 0L)) } }
        kotlin.join(5_000)
        assertTrue(failure.exceptionOrNull()?.message.orEmpty().contains("answered by the test"))
        assertEquals(false, sawOpen.get())
        assertEquals(listOf("op-start", "op-end", "store-call"), events.toList())
        assertEquals(listOf(compound), store.listStack())
        store.close()
    }

    @Test
    fun aKotlinUseHoldsOffEveryBiohackOp() {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val kotlin = thread("kotlin") {
            BiohackFileGate.journal.kotlinSide {
                inside.countDown()
                release.await(5, TimeUnit.SECONDS)
                events += "kotlin-end"
            }
        }
        assertTrue(inside.await(2, TimeUnit.SECONDS))
        CoreBiohack.callSeam = { _, _ -> events += "op"; """{"error":"done"}""" }
        val op = thread("op") { runCatching { runBlocking { CoreBiohack.vialLots(CoreBiohack.VialLotsArgs(nowEpochSec = 0L)) } } }
        // The op hops to a Dispatchers.IO thread before the gate, so its own thread cannot be named: wait until some
        // thread is queued on the journal gate, which only the op can be (the Kotlin use already holds its side).
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!BiohackFileGate.journal.hasQueuedThreads) {
            check(System.nanoTime() < deadline) { "the op never reached the gate" }
            Thread.sleep(5)
        }
        assertTrue("no op ran under a Kotlin use", events.isEmpty())
        release.countDown()
        kotlin.join(2_000)
        op.join(5_000)
        assertEquals(listOf("kotlin-end", "op"), events.toList())
    }

    @Test
    fun theCoreRefusesABiohackOpFromAnyThreadOutsideTheSwiftSide() {
        CoreBiohack.callSeam = null // initialises CoreBiohack, which sets the permit
        val permit = checkNotNull(CoreRuntime.biohackCallPermit)
        assertFalse(permit())
        assertEquals(true, BiohackFileGate.journal.swiftSide { permit() })
        BiohackFileGate.journal.kotlinSide { assertFalse(permit()) }
        // Refused before JNI, by the module that owns the only route to it.
        assertThrows(IllegalStateException::class.java) { CoreRuntime.call("biohack.stackRecipes", "{}") }
        assertThrows(IllegalStateException::class.java) { CoreRuntime.restModeCall("biohack.dueGroups", org.json.JSONObject()) }
        // No permit at all refuses every biohack op too.
        CoreRuntime.biohackCallPermit = null
        try {
            assertThrows(IllegalStateException::class.java) {
                BiohackFileGate.journal.swiftSide { CoreRuntime.call("biohack.vialLots", "{}") }
            }
        } finally {
            CoreRuntime.biohackCallPermit = permit
        }
        // Any other op is not the gate's business: whatever stops it here (no native core in a JVM test), it is not the gate.
        val other = runCatching { CoreRuntime.call("store.meta", "{}") }.exceptionOrNull()
        assertFalse(other?.message.orEmpty().contains("dose journal"))
    }

    @Test
    fun replacingTheMountedDatabaseHoldsTheKotlinSide() {
        val held = AtomicReference<Boolean>()
        BiohackStoreProvider.replaceMountedDatabase { held.set(BiohackFileGate.journal.kotlinSideHeldByCurrentThread) }
        assertEquals(true, held.get())
    }

    @Test
    fun enterKotlinSideAfterSwiftSideRunsReleaseHookAndReallowsConcurrentKotlinReaders() {
        val gate = BiohackFileGate(strict = true)
        gate.swiftSide { /* marks swiftStorePossiblyOpen = true */ }
        // In JVM unit tests libgoose_core.so is unloaded, so releaseBiohackStoreIfLoaded is a safe no-op.
        assertFalse(CoreRuntime.releaseBiohackStoreIfLoaded())
        val nestedOk = AtomicBoolean(false)
        gate.kotlinSide {
            gate.kotlinSide { nestedOk.set(true) }
        }
        assertTrue(nestedOk.get())

        val users = 6
        val allInside = CountDownLatch(users)
        val release = CountDownLatch(1)
        val threads = List(users) { i ->
            thread("kotlin-post-swift-$i") {
                gate.kotlinSide {
                    allInside.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
        }
        assertTrue("all 6 Kotlin threads share gate after swiftSide release", allInside.await(2, TimeUnit.SECONDS))
        release.countDown()
        threads.forEach { it.join(2_000) }
        threads.forEach { assertFalse(it.isAlive) }
    }
}
