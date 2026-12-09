package com.noop.biohack

import android.app.Application
import com.noop.biohack.pk.DoseNightOnsetSource
import com.noop.biohack.pk.PkBodyContext
import com.noop.core.CoreRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** One night per dose: the loader's numbers and the page's links come from the same wake date. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseNightResolutionTest {
    private val perth = ZoneId.of("Australia/Perth")
    private val sunday = LocalDate.of(2026, 11, 29)
    private val monday = sunday.plusDays(1)

    private val telemetry = object : PkTelemetrySource {
        override fun readBodyContext() = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String) = emptyMap<String, Double>()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
        override fun readDailySummaries(fromDayIso: String, toDayIso: String) = mapOf(
            // Day D's summary holds the night ending on the morning of D.
            sunday.toString() to PkDaySummaryRaw(sunday.toString(), asleepMinutes = 390.0, restingHrBpm = 53.0, recoveryPct = 46.0),
            monday.toString() to PkDaySummaryRaw(monday.toString(), asleepMinutes = 437.0, restingHrBpm = 49.0, recoveryPct = 37.0),
        )
    }

    private fun load(hour: Int, minute: Int, day: LocalDate = sunday): PkDoseNightContext = runBlocking {
        val store = InMemoryBiohackStore()
        val at = LocalDateTime.of(day, java.time.LocalTime.of(hour, minute)).atZone(perth).toEpochSecond()
        store.logDose(DoseEvent("dose-$hour", "caffeine", "Caffeine", 100.0, at, 5.0))
        PkSnapshotLoader(store = store, telemetry = telemetry, ioDispatcher = Dispatchers.Unconfined)
            .loadDoseActivityDetail("dose-$hour", day, zone = perth)!!.thatNight
    }

    @Test
    fun sunday0200ReadsAndLinksTheNightEndingSunday() {
        val night = load(2, 0)
        assertEquals(sunday, night.wakeDate)
        assertEquals(390.0, night.asleepMinutes!!, 0.0)
        assertEquals(53.0, night.restingHrBpm!!, 0.0)
        assertEquals(46.0, night.recoveryPct!!, 0.0)
    }

    @Test
    fun sundayEveningDoseBelongsToTheNightEndingMonday() {
        val night = load(21, 0)
        assertEquals(monday, night.wakeDate)
        assertEquals(437.0, night.asleepMinutes!!, 0.0)
        assertEquals(37.0, night.recoveryPct!!, 0.0)
    }

    @Test
    fun aPlannedBedtimeIsNotAMeasuredOnset() {
        assertEquals(DoseNightOnsetSource.PLANNED, load(21, 0).onsetSource)
    }
}
