package com.noop.ui.goose


import android.content.Context
import android.provider.Settings
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.analytics.DayCycleMode
import com.noop.analytics.SkinTempDisplay
import com.noop.analytics.StrainScorer
import com.noop.ble.PuffinExperiment
import com.noop.data.GooseBackupPrefsCodec
import com.noop.prefs.EffortScale
import com.noop.prefs.HrvWindow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.SleepChartStyle
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.TrendChartStyle
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/**
 * What the app works out for itself, so that the user does not have to choose it: units from the phone's region, the sleep need and
 * the usual bedtime from history, and the settings that have one fixed answer. And every switch that writes to the strap is off
 * until the user turns it on.
 */
@RunWith(RobolectricTestRunner::class)
class GooseZeroConfigSettingsTest {

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        val c = ctx()
        NoopPrefs.of(c).edit().clear().commit()
        c.getSharedPreferences(ProfileStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        c.getSharedPreferences("noop_wind_down", Context.MODE_PRIVATE).edit().clear().commit()
        c.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun unitPrefsAutoInfersFromLocaleWhenUnsetAndRespectsExplicitOverride() {
        val c = ctx()

        // Pure locale inference rules
        assertEquals(UnitSystem.IMPERIAL, UnitPrefs.inferBodySystem(Locale.US))
        assertEquals(UnitSystem.IMPERIAL, UnitPrefs.inferDistanceSystem(Locale.US))
        assertEquals(TemperatureUnit.FAHRENHEIT, UnitPrefs.inferTemperatureUnit(Locale.US))

        // UK: metric body, imperial distance (miles), Celsius
        assertEquals(UnitSystem.METRIC, UnitPrefs.inferBodySystem(Locale.UK))
        assertEquals(UnitSystem.IMPERIAL, UnitPrefs.inferDistanceSystem(Locale.UK))
        assertEquals(TemperatureUnit.CELSIUS, UnitPrefs.inferTemperatureUnit(Locale.UK))

        // Germany / Australia / Japan: metric body, metric distance, Celsius
        for (metricLocale in listOf(Locale.GERMANY, Locale.JAPAN, Locale("en", "AU"))) {
            assertEquals(UnitSystem.METRIC, UnitPrefs.inferBodySystem(metricLocale))
            assertEquals(UnitSystem.METRIC, UnitPrefs.inferDistanceSystem(metricLocale))
            assertEquals(TemperatureUnit.CELSIUS, UnitPrefs.inferTemperatureUnit(metricLocale))
        }

        // Unset prefs resolve from passed Locale
        assertEquals(UnitSystem.IMPERIAL, UnitPrefs.system(c, Locale.US))
        assertEquals(UnitSystem.METRIC, UnitPrefs.system(c, Locale.GERMANY))
        assertEquals(UnitSystem.IMPERIAL, UnitPrefs.distanceSystem(c, Locale.UK))
        assertEquals(TemperatureUnit.CELSIUS, UnitPrefs.temperature(c, Locale.UK))
        assertEquals(TemperatureUnit.FAHRENHEIT, UnitPrefs.temperature(c, Locale.US))

        // Explicit user override is respected over Locale
        NoopPrefs.setUnitSystem(c, UnitSystem.METRIC)
        assertEquals(UnitSystem.METRIC, UnitPrefs.system(c, Locale.US))
        assertEquals(UnitSystem.METRIC, UnitPrefs.distanceSystem(c, Locale.US))
        assertEquals(TemperatureUnit.CELSIUS, UnitPrefs.temperature(c, Locale.US))

        NoopPrefs.setDistanceUnitSystem(c, UnitSystem.IMPERIAL)
        NoopPrefs.setTemperatureUnit(c, TemperatureUnit.FAHRENHEIT)
        assertEquals(UnitSystem.IMPERIAL, UnitPrefs.distanceSystem(c, Locale.GERMANY))
        assertEquals(TemperatureUnit.FAHRENHEIT, UnitPrefs.temperature(c, Locale.GERMANY))

        // Bucket 2 canonical defaults stay locked
        assertEquals(EffortScale.WHOOP, UnitPrefs.effortScale(c))
        assertEquals(HrvWindow.WHOLE_NIGHT, UnitPrefs.hrvWindow(c))
        assertEquals(TrendChartStyle.LINE, UnitPrefs.trendChartStyle(c))
        assertEquals(SleepChartStyle.CLASSIC, UnitPrefs.sleepChartStyle(c))
        assertEquals(SkinTempDisplay.Kind.DEVIATION, UnitPrefs.skinTempPreferred(c))
    }

    @Test
    fun profileStoreAndWindDownStoreAutoInferHrMaxAndSleepNeedFromHistory() {
        val c = ctx()
        val profile = ProfileStore.from(c)
        profile.setAge(35)
        // Only the core works one out: here there is no core, so there is none.
        assertNull(profile.hrMax)

        // WindDownStore follows the core ledger's need (fallback 480m)
        val windDown = WindDownStore.from(c)
        assertTrue(windDown.isSleepNeedAutoInferred)
        assertEquals(WindDownStore.DEFAULT_SLEEP_NEED, windDown.sleepNeedMinutes)
        assertEquals(45, WindDownStore.DEFAULT_LEAD)
        assertEquals(45, windDown.leadMinutes)

        val inferred = windDown.updateInferredSleepNeed(450.0)
        assertEquals(450, inferred)
        assertEquals(450, windDown.sleepNeedMinutes)
    }

    @Test
    fun bucket1AndBucket2DefaultsAreSelfRegulatingAndCanonical() {
        val c = ctx()
        // Power saving self-regulating hysteresis
        assertTrue(NoopPrefs.powerSaving(c))
        assertEquals(20, NoopPrefs.powerSavingBatteryPct(c))
        assertTrue(NoopPrefs.pauseHrvOnPowerSave(c))
        assertFalse(NoopPrefs.lowRefresh(c))
        assertEquals(0, NoopPrefs.idleThrottleBatteryPct(c))

        // Continuous HRV follows background connection & overnight-only window
        assertTrue(NoopPrefs.backgroundConnection(c))
        assertTrue(NoopPrefs.continuousHrv(c))
        assertTrue(NoopPrefs.continuousHrvOvernight(c))
        NoopPrefs.setBackgroundConnection(c, false)
        assertFalse(NoopPrefs.continuousHrv(c))

        // Canonical algorithm & calm notification defaults
        assertEquals(DayCycleMode.SLEEP_ONSET, NoopPrefs.dayCycleMode(c))
        assertFalse(NoopPrefs.banisterEffort(c))
        assertEquals(StrainScorer.Method.EDWARDS, NoopPrefs.effortMethod(c))
        assertFalse(NoopPrefs.stressPersonalBaseline(c))
        assertTrue(NoopPrefs.autoDetectWorkouts(c))
        assertFalse(NoopPrefs.morningReportEnabled(c))
        assertFalse(NoopPrefs.postWorkoutReportEnabled(c))
        assertFalse(NoopPrefs.strainTargetEnabled(c))
        assertEquals(12, NoopPrefs.hcSyncHours(c))

        // Caffeine cutoff auto-inferred from Smart Alarm wake - sleep need (fallback 23:00)
        assertTrue(NoopPrefs.caffeineCutoffEnabled(c))
        assertEquals(23 * 60, NoopPrefs.caffeineBedtimeMinutes(c))
        val alarm = SmartAlarmStore.from(c)
        alarm.enabled = true
        alarm.targetMinutes = 6 * 60 + 30 // 06:30 wake - 8h sleep -> 22:30 bedtime
        assertEquals(22 * 60 + 30, NoopPrefs.caffeineBedtimeMinutes(c))

        // Clean Goose backup whitelist excludes deleted Bucket 1/2 keys
        assertFalse(GooseBackupPrefsCodec.WHITELIST.containsKey(NoopPrefs.KEY_POWER_SAVING))
        assertFalse(GooseBackupPrefsCodec.WHITELIST.containsKey(NoopPrefs.KEY_BANISTER_EFFORT))
        assertFalse(GooseBackupPrefsCodec.WHITELIST.containsKey(NoopPrefs.KEY_STRESS_PERSONAL_BASELINE))
        assertFalse(GooseBackupPrefsCodec.WHITELIST.containsKey(NoopPrefs.KEY_CONTINUOUS_HRV))
        assertTrue(GooseBackupPrefsCodec.WHITELIST.containsKey(NoopPrefs.KEY_BACKGROUND_CONNECTION))
    }

    @Test
    fun allFourBleSafetyGatesAndPuffinProbesAreStrictlyDefaultOff() {
        val c = ctx()

        // All 4 BLE safety gates strictly default-OFF
        assertFalse("BLE Safety Gate #1 (ACK 23) must default OFF", NoopPrefs.historyAckEnabled(c))
        assertFalse("BLE Safety Gate #2 (Strap Setting Writes) must default OFF", NoopPrefs.strapSettingWritesEnabled(c))
        assertFalse("BLE Safety Gate #3 (Fast History Sync) must default OFF", NoopPrefs.fastHistorySync(c))
        assertFalse("BLE Safety Gate #4 (Fast Link PHY) must default OFF", NoopPrefs.fastLinkPhy(c))

        // Bucket 3 diagnostics & unverified signals strictly default-OFF
        assertFalse(NoopPrefs.debugLogging(c))
        assertFalse(NoopPrefs.detailedCapture(c))
        assertFalse(NoopPrefs.spo2CandidateDisplay(c))
        assertFalse("KEY_COLD_TIER_COMPACTION seam must remain untouched/OFF", NoopPrefs.coldTierCompactionEnabled(c))

        // PuffinExperiment hardware probes strictly default-OFF
        val puffin = PuffinExperiment.from(c)
        assertFalse(puffin.isEnabled)
        assertFalse(puffin.isCaptureEnabled)
        assertFalse(puffin.isDeepDataEnabled)
        assertFalse(puffin.broadcastHr)
        assertFalse(puffin.standardHrService)
        assertFalse(puffin.ecgEnabled)
        assertFalse(puffin.ecgRawData)
        assertFalse(puffin.imuEnabled)
        assertFalse(puffin.explicitBond)
        assertFalse(puffin.clearStaleBond)
        assertFalse(puffin.unbondedOffload)
        assertFalse(puffin.helloDespiteBondRefusal)
        assertFalse(puffin.hrvReadiness)
        assertFalse(puffin.motionAwareWake)
        assertEquals("v3", puffin.sleepStagerMethod)
    }

    @Test
    fun m1_wiredAutoInferenceForWorkoutPeakHrEffectiveCoreHrMaxAndHabitualMidsleep() {
        val c = ctx()
        val profile = ProfileStore.from(c)
        profile.setAge(35)

        // Only the wearer's own setting goes to the core, which resolves the HRmax itself.
        assertNull(profile.entered().maxHeartRate)
        profile.hrMaxOverride = 190
        assertEquals(190, profile.entered().maxHeartRate)
        profile.hrMaxOverride = 0
        assertNull(profile.entered().maxHeartRate)

        // Habitual midsleep inference requires >= 7 valid nights; wraps cleanly across midnight
        val utc = ZoneOffset.UTC
        val baseDay = LocalDate.of(2026, 11, 1)
        val sixNights = (0 until 6).map { d ->
            val start = baseDay.plusDays(d.toLong()).atTime(23, 30).toEpochSecond(utc)
            val end = baseDay.plusDays(d.toLong() + 1).atTime(7, 30).toEpochSecond(utc) // midpoint 03:30 = 210m
            start to end
        }
        assertNull(WindDownStore.inferHabitualMidsleepMinutes(sixNights, utc))

        val eightNights = (0 until 8).map { d ->
            val start = baseDay.plusDays(d.toLong()).atTime(23, 30).toEpochSecond(utc)
            val end = baseDay.plusDays(d.toLong() + 1).atTime(7, 30).toEpochSecond(utc) // midpoint 03:30 = 210m
            start to end
        }
        val midsleep = WindDownStore.inferHabitualMidsleepMinutes(eightNights, utc)
        assertEquals(210, midsleep)

        // Wired into NoopPrefs.caffeineBedtimeMinutes when Smart Alarm is OFF
        NoopPrefs.setHabitualMidsleepMinutes(c, midsleep)
        assertEquals(23 * 60 + 30, NoopPrefs.caffeineBedtimeMinutes(c)) // 03:30 - 4h = 23:30

        // Explicit WindDownStore sleepNeedMinutes override is respected over inferred history
        val windDown = WindDownStore.from(c)
        windDown.updateInferredSleepNeed(420.0)
        assertEquals(420, windDown.sleepNeedMinutes)
        assertEquals(0, NoopPrefs.caffeineBedtimeMinutes(c)) // 03:30 - 3h30 = 00:00 (0m)
        windDown.sleepNeedMinutes = 540
        assertFalse(windDown.isSleepNeedAutoInferred)
        windDown.updateInferredSleepNeed(420.0)
        assertEquals(540, windDown.sleepNeedMinutes)
    }

    @Test
    fun r511_workoutPeakIsNotForwardedToTheCoreAsAManualHrMax() {
        val profile = ProfileStore.from(ctx())
        profile.setAge(31)
        // Only the wearer's own setting goes to the core; the core resolves a measured level itself.
        assertNull(profile.entered().maxHeartRate)
        assertTrue(profile.hrMaxNeverManual)
        assertEquals(true, org.json.JSONObject(extras(profile)).getBoolean("hrMaxNeverManual"))
        profile.hrMaxOverride = 200
        assertEquals(200, profile.entered().maxHeartRate)
        assertFalse(profile.hrMaxNeverManual)
        assertEquals(false, org.json.JSONObject(extras(profile)).getBoolean("hrMaxNeverManual"))
        // Cleared back to automatic: the journal may hold the wearer's own past values, so it stays.
        profile.hrMaxOverride = 0
        assertFalse(profile.hrMaxNeverManual)
    }

    @Test
    fun r511_hrMaxNeverManualFollowsTheRestoredBackup() {
        val c = ctx()
        val profile = ProfileStore.from(c)
        profile.applyBackup(mapOf("profile.age" to 31))
        assertTrue(profile.hrMaxNeverManual)
        profile.applyBackup(mapOf("profile.hrMax" to 0))
        assertFalse(profile.hrMaxNeverManual)
    }

    private fun extras(profile: ProfileStore): String = com.noop.core.CoreAnalysis.extras(
        ctx(), profile, spo2CandidateDisplay = false,
    )
}
