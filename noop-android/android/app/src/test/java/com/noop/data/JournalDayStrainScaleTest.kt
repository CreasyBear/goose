package com.noop.data

import android.app.Application
import com.noop.biohack.PkDayContextTag
import com.noop.core.CoreRead
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Journal's dose detail builds its own day summaries (the day outcome, "That night" and the overlay's day tags).
 * The stored rows and the day read hold the 0–100 Effort; [JournalStore.daySummaryOf] converts it once, and
 * `HIGH_STRAIN` (16 or more) compares on WHOOP's 0–21 Strain.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class JournalDayStrainScaleTest {

    private val iso = "2026-12-01"

    private fun dailyRow(effort: Double?) = DailyMetric(
        deviceId = "strap", day = iso, totalSleepMin = 450.0, restingHr = 52, avgHrv = 61.0, recovery = 62.0, strain = effort,
    )

    private fun coreDay(effort: Double?) = CoreRead.Day(
        day = iso,
        charge = 62.0, effort = effort, rest = 80.0,
        sleepMinutes = 450.0, deepMinutes = 80.0, remMinutes = 95.0, lightMinutes = 275.0,
        efficiency = 91.0, restingHr = 52, hrv = 61.0, respRate = 14.5, spo2 = 97.0,
        skinTempDev = 0.1, steps = 8000,
    )

    private fun highStrain(summary: JournalStore.DaySummaryMetrics): Boolean =
        PkDayContextTag.HIGH_STRAIN in JournalStore.buildSingleDayContextTags(
            daySummary = summary,
            nightSummary = summary,
            metabolic = null,
            dayDoses = emptyList(),
            lastMealEpochSec = null,
            bedtimeEpochSec = null,
        )

    @Test
    fun `a stored Effort of 60 is strain 12_6 and not high strain, 80 is 16_8 and is`() {
        // The daily rows: the live CoreDailyRows path and the sample's DailyMetric rows.
        assertEquals(12.6, JournalStore.daySummaryOf(dailyRow(60.0)).dayStrain!!, 1e-9)
        assertFalse(highStrain(JournalStore.daySummaryOf(dailyRow(60.0))))
        assertEquals(16.8, JournalStore.daySummaryOf(dailyRow(80.0)).dayStrain!!, 1e-9)
        assertTrue(highStrain(JournalStore.daySummaryOf(dailyRow(80.0))))

        // The day read: the night summary's live path.
        assertEquals(12.6, JournalStore.daySummaryOf(coreDay(60.0)).dayStrain!!, 1e-9)
        assertFalse(highStrain(JournalStore.daySummaryOf(coreDay(60.0))))
        assertEquals(16.8, JournalStore.daySummaryOf(coreDay(80.0)).dayStrain!!, 1e-9)
        assertTrue(highStrain(JournalStore.daySummaryOf(coreDay(80.0))))
    }

    @Test
    fun `no stored Effort gives no strain and no tag`() {
        assertNull(JournalStore.daySummaryOf(dailyRow(null)).dayStrain)
        assertNull(JournalStore.daySummaryOf(coreDay(null)).dayStrain)
        assertFalse(highStrain(JournalStore.daySummaryOf(dailyRow(null))))
    }

    @Test
    fun `the summary keeps every other field of the row`() {
        val s = JournalStore.daySummaryOf(dailyRow(60.0))
        assertEquals(iso, s.dayIso)
        assertEquals(450.0, s.asleepMinutes!!, 0.0)
        assertEquals(52.0, s.restingHrBpm!!, 0.0)
        assertEquals(61.0, s.hrvMs!!, 0.0)
        assertEquals(62.0, s.recoveryPct!!, 0.0)
    }
}
