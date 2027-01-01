package com.noop.biohack

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Gate check A3 for the dose journal's file gate, on a device with the real JNI core: one thread logs 500 doses
 * through the app's store while another runs 500 Swift `biohack.*` ops on the same `goose_biohack.sqlite`.
 * No write or op may fail, and every dose must still be there in a new process.
 *
 * Run [storeWritesAndCoreOpsOnTwoThreadsLoseNothing] first, then force-stop the app and run
 * [everyDoseSurvivesANewProcess] in a second instrumentation: it reads the count the first one left.
 */
@RunWith(AndroidJUnit4::class)
class JournalGateTwoThreadStressTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val expected get() = File(context.filesDir, "a3-expected-dose-count.txt")

    @Test
    fun storeWritesAndCoreOpsOnTwoThreadsLoseNothing() {
        assertTrue("the real core must be loaded", CoreBiohack.available)
        val store = BiohackStoreProvider.openOrShut(context)
        val before = store.listAllDoses().size
        val path = CoreBiohack.defaultDbPath(context)
        val now = Instant.now()
        val nowSec = now.epochSecond
        val zone = CoreGooseWire.ZoneRecord.of(ZoneId.systemDefault(), now)
        val run = UUID.randomUUID().toString().take(8)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val go = CountDownLatch(1)
        val writer = thread(name = "a3-store") {
            go.await()
            repeat(ROUNDS) { i ->
                try {
                    store.logDose(DoseEvent("a3-$run-$i", "caffeine", "Caffeine", 1.0, nowSec - 60L * i, 5.5))
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }
        val reader = thread(name = "a3-core") {
            go.await()
            repeat(ROUNDS) { i ->
                try {
                    runBlocking {
                        if (i % 2 == 0) {
                            CoreBiohack.stackRecipes(CoreBiohack.StackRecipesArgs(path, activeOnly = true, zone = zone, nowEpochSec = nowSec))
                        } else {
                            CoreBiohack.dueGroups(CoreBiohack.DueGroupsArgs(path, zone, nowSec))
                        }
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }
        go.countDown()
        writer.join(LIMIT_MS)
        reader.join(LIMIT_MS)
        assertFalse("a thread is still running after ${LIMIT_MS / 1000} s", writer.isAlive || reader.isAlive)
        assertTrue("failures: ${failures.take(5)}", failures.isEmpty())
        val after = store.listAllDoses().size
        assertEquals(before + ROUNDS, after)
        expected.writeText(after.toString())
    }

    @Test
    fun everyDoseSurvivesANewProcess() {
        val want = expected.readText().trim().toInt()
        assertEquals(want, BiohackStoreProvider.openOrShut(context).listAllDoses().size)
    }

    private companion object {
        const val ROUNDS = 500
        const val LIMIT_MS = 300_000L
    }
}
