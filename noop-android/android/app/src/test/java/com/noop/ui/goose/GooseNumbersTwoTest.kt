package com.noop.ui.goose

import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.domain.EpochWindow
import com.noop.domain.TimedDatum
import com.noop.readmodel.FoodEnergyRequest
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.data.DailyMetric
import com.noop.data.DemoSeeder
import com.noop.data.WorkoutRow
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseNumbersTwoTest {
    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }
    private val window = EpochWindow(0L, 86_400L)
    private fun row(zones: String?, start: Long = 1_000L, minutes: Int = 60) = WorkoutRow(
        deviceId = "d", startTs = start, endTs = start + minutes * 60L, sport = "Run", source = "import",
        durationS = minutes * 60.0, zonesJSON = zones,
    )

    // 1. Imported day: no heart rate, stored zones carry it.
    @Test fun importedDayZonesAreSessionPercentOfEachWorkoutDuration() {
        val a = row("""{"z1":10,"z2":20,"z3":15,"z4":5,"z5":0}""", minutes = 60) // sums to 50 %
        val b = row("""{"z1":50,"z2":0,"z3":0,"z4":0,"z5":0}""", start = 9_000L, minutes = 30)
        val zones = strainDayZones(null, window, com.noop.ui.strain.CannedZones.OF_190, listOf(a, b)) { emptyList() }
        assertEquals(listOf(6.0 + 15.0, 12.0, 9.0, 3.0, 0.0), zones.map { it.minutes })
        assertEquals(45.0, zones.sumOf { it.minutes }, 1e-9)
    }

    @Test fun importedDayWithNothingStoredStaysEmptyForTheNoDataText() {
        val zones = strainDayZones(null, window, com.noop.ui.strain.CannedZones.OF_190, listOf(row(null))) { emptyList() }
        assertTrue(zones.none { it.minutes > 0.0 })
        assertNull(GooseWorkoutHrMath.storedZoneMinutes("""{"z1":0}""", 30.0))
        assertNull(GooseWorkoutHrMath.storedZoneMinutes("not json", 30.0))
    }

    @Test fun legacyZoneKeysReadAsPercentAndNeverNormalise() {
        val m = GooseWorkoutHrMath.storedZoneMinutes("""{"zone1":10,"zone2":30}""", 40.0)!!
        assertEquals(listOf(4.0, 12.0, 0.0, 0.0, 0.0), m)
    }

    // Food & Energy and the Strain day share one burn rule, including a day older than the 30-day Energy reads.
    @Test fun oldDayBurnReadsTheSameOnFoodAndStrainAndNoneSaysNoData() = runBlocking {
        val day = java.time.LocalDate.now().minusDays(60).toString()
        suspend fun readOldBurn(burnsJson: String): Double? {
            FoodAdapter.runtimeAvailable = { true }
            FoodAdapter.runtimeCall = { op, _ ->
                when (op) {
                    "food.day" -> """{"day":"$day","meals":[],"totals":{}}"""
                    "energy.detail" -> """{"today":"2026-12-20","day":"$day","summaries":[]}"""
                    "energy.plan" -> """{"available":true,"today":"2026-12-20","burnedByDay":{}}"""
                    "energy.burns" -> burnsJson
                    else -> """{}"""
                }
            }
            val res = FoodAdapter.foodEnergy(
                FoodEnergyRequest(
                    generation = 1L,
                    sessionId = "live:1",
                    sourceRevision = 1L,
                    nowSec = 1_766_220_000L,
                    dayISO = day,
                    zoneID = "UTC",
                    profileId = "default",
                    comparisonDayISO = null,
                ),
            )
            assertTrue(res is Result.Ok)
            return (res as Result.Ok).value.expendedKcal
        }

        assertEquals(2410.0, readOldBurn("""{"burns":[{"day":"$day","total":2410.0,"active":900.0}]}""")!!, 0.0)
        assertNull(readOldBurn("""{"burns":[{"day":"$day"}]}"""))
        assertNull(readOldBurn("""{"burns":[{"day":"$day","total":0.0}]}"""))
        assertNull(readOldBurn("""{"burns":[]}"""))
    }

    // 3. One source for header and readout.
    @Test fun windowStatsIgnoreThePostWorkoutTail() {
        val s = listOf(100.0, 140.0, 120.0, 60.0, 60.0).mapIndexed { i, v -> TimedDatum(1_000L + i * 60L, v) }
        val stats = GooseWorkoutHrMath.windowStats(s, 1_000L, 1_000L + 120L)!!
        assertEquals(120.0, stats.avg, 1e-9)
        assertEquals(140.0, stats.max, 1e-9)
        assertNull(GooseWorkoutHrMath.windowStats(s, 5_000L, 6_000L))
    }

    // 5. Every seeded day has heart rate.
    @Test fun demoHeartRateCoversEveryDayGiven() {
        val days = (0 until 20).map { DailyMetric(deviceId = "d", day = LocalDate.of(2026, 1, 1).plusDays(it.toLong()).toString()) }
        val hr = DemoSeeder.buildDemoHeartRateSamples("hr", days, emptyList(), emptyList(), ZoneOffset.UTC)
        val covered = hr.map { java.time.Instant.ofEpochSecond(it.ts).atZone(ZoneOffset.UTC).toLocalDate().toString() }.toSet()
        assertEquals(days.map { it.day }.toSet(), covered)
        assertNotNull(hr.firstOrNull())
    }

    // 3. Stored first for strap/imported rows, derived for manual rows and missing values.
    @Test fun headerAvgMaxPrefersStoredExceptForManualRows() {
        val st = HrWindowStats(100.0, 120.0, 140.0, 3)
        assertEquals(150 to 180, GooseWorkoutHrMath.headerAvgMax(150, 180, false, st).let { it.first to it.second })
        assertEquals(120 to 140, GooseWorkoutHrMath.headerAvgMax(150, 180, true, st).let { it.first to it.second })
        assertEquals(150 to 140, GooseWorkoutHrMath.headerAvgMax(150, null, false, st).let { it.first to it.second })
        assertEquals(150 to 180, GooseWorkoutHrMath.headerAvgMax(150, 180, true, null).let { it.first to it.second })
    }
}
