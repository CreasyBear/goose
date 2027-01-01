package com.noop.core

import com.noop.data.GoldenSnapshotContract
import com.noop.data.TrendsDto
import java.util.Collections
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Runtime half of review R6-02c-1 F-1 (the static half is `p07_main_thread.py`): each of the five `CoreGoose` entry points,
 * called from a single-threaded dispatcher standing in for main, reaches its JNI call on a different thread, because its
 * own `withContext(Dispatchers.IO)` really switches. The seam answers in place of `CoreRuntime.call` on the thread that
 * call would run on, and records that thread.
 */
@RunWith(RobolectricTestRunner::class)
class CoreGooseDispatcherTest {
    private val calls = Collections.synchronizedList(mutableListOf<Pair<String, Thread>>())

    @After
    fun clearSeam() {
        CoreGoose.callSeam = null
    }

    private val answers = mapOf(
        CoreGoose.TODAY_CORE to CoreGooseWire.encode(
            CoreGooseWire.CoreTodaySnapshot("1970-01-01", 0, 86_400, 0, 0, emptyList(), emptyList(), null, 0.0, 0.0, 0, false, 0, emptyList(), 0, 0, 0, emptyList()),
        ),
        CoreGoose.SUBSTANCES_CORE to CoreGooseWire.encode(
            CoreGooseWire.CoreSubstancesSnapshot(0, 0, 0, emptyList(), emptyList(), 0.0, emptyList(), emptyList(), emptyList()),
        ),
        CoreGoose.FOOD_DAY to CoreGooseWire.encode(
            CoreGooseWire.FoodDaySnapshot(
                "2026-03-10", 0, 0, Float32Samples(FloatArray(0)), Float32Samples(FloatArray(0)), emptyList(),
                CoreGooseWire.FoodDaySnapshot.Totals(0.0, 0.0, 0.0, 0.0, 0.0, 0.0), emptyList(), null,
            ),
        ),
        CoreGoose.TRENDS to org.json.JSONObject(
            GoldenSnapshotContract.json.encodeToString(
                TrendsDto.serializer(),
                TrendsDto("2026-03-10", emptyList(), emptyList(), emptyList(), null, null, emptyList(), emptyList()),
            ),
        ),
    )

    @Test
    fun everyEntryPointReachesJniOffTheCallersThread() {
        CoreGoose.callSeam = { op, _ ->
            calls.add(op to Thread.currentThread())
            answers.getValue(op).toString()
        }
        val single = Executors.newSingleThreadExecutor { r -> Thread(r, "caller-main-stand-in") }
        val dispatcher = single.asCoroutineDispatcher()
        try {
            val zone = CoreGooseWire.ZoneRecord.UTC
            val caller = runBlocking {
                withContext(dispatcher) {
                    CoreGoose.todayCore(CoreGooseWire.TodayInputs(zone = zone, nowEpochSec = 0, doses = emptyList()))
                    CoreGoose.substancesCore(CoreGooseWire.SubstancesInputs(zone, 0, 86_400, 0, null, emptyList()))
                    CoreGoose.foodDay(CoreGooseWire.FoodDayArgs("2026-03-10", 0, emptyList()))
                    CoreGoose.trends(CoreGooseWire.TrendsInputs(zone, "2026-03-10", emptyList()))
                    Thread.currentThread()
                }
            }
            assertEquals("caller-main-stand-in", caller.name)
            assertEquals(
                listOf(CoreGoose.TODAY_CORE, CoreGoose.SUBSTANCES_CORE, CoreGoose.FOOD_DAY, CoreGoose.TRENDS),
                calls.map { it.first },
            )
            for ((op, thread) in calls) assertNotEquals("$op ran JNI on the caller's thread", caller, thread)
        } finally {
            dispatcher.close()
        }
    }
}
