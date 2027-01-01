package com.noop.biohack

import android.app.Application
import com.noop.biohack.pk.PkBodyContext
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The live PK day summary carries WHOOP's 0–21 Strain. The store holds the day's load as a 0–100 Effort
 * (`CoreRead.Day.effort`, `DailyMetric.strain`); [pkDaySummaryOf] converts it once, and the summary's readers
 * (`HIGH_STRAIN` at 16 or more, the 7-day mean, the day outcome) compare on 0–21.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PkDayStrainScaleTest {

    private val anchorDay = LocalDate.of(2026, 12, 1)
    private val zone = ZoneOffset.UTC

    private fun coreDay(iso: String, effort: Double?) = CoreRead.Day(
        day = iso,
        charge = 62.0, effort = effort, rest = 80.0,
        sleepMinutes = 450.0, deepMinutes = 80.0, remMinutes = 95.0, lightMinutes = 275.0,
        efficiency = 91.0, restingHr = 52, hrv = 61.0, respRate = 14.5, spo2 = 97.0,
        skinTempDev = 0.1, steps = 8000,
    )

    private fun dailyRow(iso: String, effort: Double?) = DailyMetric(
        deviceId = "strap",
        day = iso,
        totalSleepMin = 450.0,
        restingHr = 52,
        avgHrv = 61.0,
        recovery = 62.0,
        strain = effort,
    )

    @Test
    fun `the day read and the daily rows hand the summary the 0 to 21 strain`() {
        val iso = anchorDay.toString()
        assertEquals(12.6, pkDaySummaryOf(coreDay(iso, 60.0)).dayStrain!!, 1e-9)
        assertEquals(16.8, pkDaySummaryOf(coreDay(iso, 80.0)).dayStrain!!, 1e-9)
        assertEquals(21.0, pkDaySummaryOf(coreDay(iso, 100.0)).dayStrain!!, 1e-9)
        assertNull(pkDaySummaryOf(coreDay(iso, null)).dayStrain)

        assertEquals(12.6, pkDaySummaryOf(dailyRow(iso, 60.0)).dayStrain!!, 1e-9)
        assertEquals(16.8, pkDaySummaryOf(dailyRow(iso, 80.0)).dayStrain!!, 1e-9)
        assertNull(pkDaySummaryOf(dailyRow(iso, null)).dayStrain)
    }

    @Test
    fun `a stored Effort of 60 is strain 12_6 and not a high strain day, 80 is 16_8 and is`() = runBlocking {
        for ((effort, strain, high) in listOf(Triple(60.0, 12.6, false), Triple(80.0, 16.8, true))) {
            // Through the day read (`readDaySummary`).
            val viaDay = doseDayOutcome(daySummary = pkDaySummaryOf(coreDay(anchorDay.toString(), effort)), rows = emptyMap())
            assertEquals("day read, Effort $effort", strain, viaDay.dayStrain!!, 1e-9)
            assertEquals("day read, Effort $effort", high, PkDayContextTag.HIGH_STRAIN in viaDay.confounders)

            // Through the daily rows (`readDailySummaries`), the path the 180-day history takes.
            val row = pkDaySummaryOf(dailyRow(anchorDay.toString(), effort))
            val viaRows = doseDayOutcome(daySummary = null, rows = mapOf(anchorDay.toString() to row))
            assertEquals("daily rows, Effort $effort", strain, viaRows.dayStrain!!, 1e-9)
            assertEquals("daily rows, Effort $effort", high, PkDayContextTag.HIGH_STRAIN in viaRows.confounders)
        }
    }

    @Test
    fun `an ordinary week of real days is not high strain every day`() = runBlocking {
        // Seven days at Effort 55 (strain 11.55) and the dose day at 60 (12.6): 12.6 < 16 and 12.6 < 1.3 × 11.55.
        val rows = (0L..7L).associate { off ->
            val iso = anchorDay.minusDays(off).toString()
            iso to pkDaySummaryOf(dailyRow(iso, if (off == 0L) 60.0 else 55.0))
        }
        val outcome = doseDayOutcome(daySummary = null, rows = rows)
        assertEquals(12.6, outcome.dayStrain!!, 1e-9)
        assertFalse(PkDayContextTag.HIGH_STRAIN in outcome.confounders)

        // A real hard day against that week: Effort 90 (18.9) is high.
        val hard = rows + (anchorDay.toString() to pkDaySummaryOf(dailyRow(anchorDay.toString(), 90.0)))
        assertTrue(PkDayContextTag.HIGH_STRAIN in doseDayOutcome(daySummary = null, rows = hard).confounders)
    }

    private suspend fun doseDayOutcome(
        daySummary: PkDaySummaryRaw?,
        rows: Map<String, PkDaySummaryRaw>,
    ): com.noop.biohack.pk.PkDayBodyOutcome {
        val store = InMemoryBiohackStore()
        val doseId = "strain_scale_caffeine"
        store.logDose(
            DoseEvent(
                id = doseId,
                compoundId = "caffeine",
                compoundName = "Caffeine",
                doseMg = 100.0,
                takenAtEpochSec = anchorDay.atTime(9, 0).toEpochSecond(zone),
                halfLifeHours = 5.5,
                utcOffsetSeconds = 0,
            ),
        )
        val telemetry = object : PkTelemetrySource {
            override fun readBodyContext(): PkBodyContext = PkBodyContext()
            override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
            override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
            override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
            override fun readDaySummary(dayIso: String): PkDaySummaryRaw? =
                daySummary?.takeIf { it.dayIso == dayIso }
            override fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> =
                rows.filterKeys { it in fromDayIso..toDayIso }
        }
        return PkSnapshotLoader(store = store, telemetry = telemetry)
            .loadDoseActivityDetail(doseId, anchorDay, zone = zone)!!
            .thisDayOutcome
    }
}
