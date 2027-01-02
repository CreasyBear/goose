package com.noop.ui.goose

import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.presentFoodWeek
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodEnergyWindow
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class FoodEnergyHistoryTest {
    // 03:30 on the morning after the clocks go back. The logical day still starts on 31 October.
    private val now = Instant.parse("2026-11-01T10:30:00Z").epochSecond
    private val end = LocalDate.of(2026, 10, 31)
    private val request = FoodEnergyRequest(1, "sample", 1, now, end.toString(), "America/Denver", "default", null)
    private val calls = mutableListOf<Pair<String, JSONObject>>()
    private var generation = 1L

    @Before fun install() {
        FoodAdapter.resetForTest()
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostGenerationProvider = { generation }
    }

    @After fun clear() = FoodAdapter.resetForTest()

    private fun answer(burns: String, afterRead: () -> Unit = {}) {
        FoodAdapter.runtimeCall = { op, raw ->
            val args = JSONObject(raw)
            calls += op to args
            val day = args.optString("day")
            when (op) {
                "energy.burns" -> burns
                "food.day" -> {
                    afterRead()
                    when (day) {
                        end.toString() -> """{"day":"$day","totals":{"energy_kcal":1000},"meals":[{"entries":[
                            {"id":"first","loggedAt":${now - 10800},"totals":{"energy_kcal":210}},
                            {"id":"second","loggedAt":${now - 7200},"totals":{"energy_kcal":90}},
                            {"id":"at-cutoff","loggedAt":$now,"totals":{"energy_kcal":50}},
                            {"id":"later","loggedAt":${now + 1},"totals":{"energy_kcal":650}}]}]}"""
                        end.minusDays(1).toString() -> """{"day":"$day","totals":{"energy_kcal":800}}"""
                        else -> """{"day":"$day","meals":[],"totals":{}}"""
                    }
                }
                "energy.plan" -> """{"burnedByDay":{"$end":2100}}"""
                else -> null
            }
        }
    }

    @Test fun autumnBeforeFourKeepsBothOccurrencesAndStopsAtTheNativeCutoff() = runBlocking<Unit> {
        answer("""{"today":"$end","cutoffSec":$now,"burns":[
            {"day":"$end","total":300},{"day":"2026-10-29","total":600},{"day":"2026-11-01","total":900}]}""")
        val history = presentFoodWeek((FoodAdapter.foodEnergyHistory(request, FoodEnergyWindow.Month) as Result.Ok).value)
        val dates = List(30) { end.minusDays(29L - it).toString() }
        assertEquals(dates, history.days)
        assertEquals(dates, calls.filter { it.first == "food.day" }.map { it.second.getString("day") })
        val query = calls.single { it.first == "energy.burns" }.second
        assertEquals("2026-10-02", query.getString("from"))
        assertEquals("2026-10-31", query.getString("to"))
        assertEquals("sample", history.source)
        assertEquals(end.toString(), history.openDayISO)
        assertEquals(now, history.cutoffSec)
        assertEquals(listOf(null, null, 800.0, 350.0), history.kcal.takeLast(4))
        assertEquals(listOf(null, 600.0, null, 300.0), history.burnKcal.takeLast(4))
        assertEquals(1, history.pairedCount)
        assertEquals(350.0, requireNotNull(history.meanPairedIntake), 0.0)
        assertEquals(300.0, requireNotNull(history.meanPairedBurn), 0.0)
        assertEquals(50.0, requireNotNull(history.meanPairedNet), 0.0)
    }

    @Test fun missingCutoffDoesNotPairOpenDayOrFillAGapWithThePlan() = runBlocking<Unit> {
        answer("""{"today":"$end","burns":[{"day":"$end","total":500},{"day":"2026-10-29","total":900}]}""")
        val history = presentFoodWeek((FoodAdapter.foodEnergyHistory(request, FoodEnergyWindow.Week) as Result.Ok).value)
        assertEquals(350.0, requireNotNull(history.kcal.last()), 0.0)
        assertEquals(listOf(900.0, null, null), history.burnKcal.takeLast(3))
        assertEquals(0, history.pairedCount)
        assertNull(history.meanPairedNet)
    }

    @Test fun staleRevisionChangedOwnerAndRolloverRejectTheWindow() = runBlocking<Unit> {
        answer("""{"today":"$end","cutoffSec":$now,"burns":[]}""") { generation++ }
        val stale = Result.Err(CoreStoreError.Stale)
        assertEquals(stale, FoodAdapter.foodEnergyHistory(request.copy(sourceRevision = 0), FoodEnergyWindow.Month))
        assertEquals(0, calls.size)
        assertEquals(stale, FoodAdapter.foodEnergyHistory(request, FoodEnergyWindow.Month))
        assertEquals(1, calls.count { it.first == "food.day" })
        answer("""{"today":"2026-11-01","cutoffSec":${now + 1800},"burns":[]}""")
        assertEquals(stale, FoodAdapter.foodEnergyHistory(request.copy(generation = generation), FoodEnergyWindow.Week))
        assertEquals(1, calls.count { it.first == "food.day" })
    }
}
