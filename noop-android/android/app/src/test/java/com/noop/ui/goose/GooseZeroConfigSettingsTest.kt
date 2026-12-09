package com.noop.ui.goose


import com.noop.ui.device.GoosePrimarySettingId
import com.noop.ui.device.GooseWelcomeExitMode
import com.noop.ui.device.GooseWelcomeHandoff
import com.noop.ui.device.shouldConnectAfterBlePermissionResult
import com.noop.ui.sleep.sleepNeedMinutes
import android.content.Context
import android.provider.Settings
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.analytics.ClockFormatPreference
import com.noop.analytics.DayCycleMode
import com.noop.analytics.SkinTempDisplay
import com.noop.analytics.StrainScorer
import com.noop.ble.PuffinExperiment
import com.noop.data.GooseBackupPrefsCodec
import com.noop.data.WorkoutRow
import com.noop.prefs.EffortScale
import com.noop.prefs.HrvWindow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.SleepChartStyle
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.TrendChartStyle
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.ClockPrefs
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
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/**
 * Automated anti-regression ratchet for RC-H7 Phase A2 (Zero-Config Auto-Inference,
 * `NoopPrefs` Elimination `<= 10` Primary Settings & `<= 3`-Tap Onboarding):
 *
 * 1. Primary Settings choice count `<= 10` (hard ceiling `<= 12`).
 * 2. Zero algorithm, BLE-tuning, or Forge-chrome preferences referenced in primary Goose Settings UI,
 *    and zero hidden "Advanced" / "Developer / Legacy" accordions.
 * 3. Zero raw `Color(0x...)` / `Color.White` literals and zero `fontSize = ...sp` overrides in all
 *    touched/new Phase A2 Goose UI screens.
 * 4. OS / Locale / Strap / History auto-inference for [UnitPrefs], [ClockPrefs], [ProfileStore],
 *    [WindDownStore], and [NoopPrefs] canonical self-regulating defaults.
 * 5. All 4 BLE safety gates strictly default-OFF (`false`), plus [PuffinExperiment] probes default-OFF.
 * 6. Cold-start `TermsGate` + `OnboardingScreen` delegate to `GooseWelcomeScreen` (`<= 3` taps).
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
        GooseWelcomeHandoff.clear()
    }

    private fun locateMainJavaDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop"),
            File("app/src/main/java/com/noop"),
            File("android/app/src/main/java/com/noop"),
            File("noop-android/android/app/src/main/java/com/noop"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate src/main/java/com/noop directory"
        }
    }

    private fun stripComments(source: String): String {
        val blockStripped = source.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        return blockStripped.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    @Test
    fun primarySettingsCatalogEnforcesAtMostTenChoicesAndHardCeilingTwelve() {
        val choices = GoosePrimarySettingId.entries
        assertTrue(
            "Primary Goose Settings must hold <= 10 human choices, found ${choices.size}: $choices",
            choices.size <= 10,
        )
        assertTrue(
            "Primary Goose Settings must stay below hard ceiling 12, found ${choices.size}",
            choices.size <= 12,
        )
        // R5-07: the profile moved to its own page (More › Profile), so Settings holds five.
        assertEquals(5, choices.size)
    }

    @Test
    fun primaryGooseSettingsUiHasZeroAlgorithmBleTuningForgeChromeOrHiddenAdvancedKnobs() {
        val deviceDir = File(locateMainJavaDir(), "ui/device")
        val settingsSource = listOf("SettingsScreen.kt", "SettingsProfile.kt", "SettingsSystemHealth.kt")
            .joinToString("\n") { stripComments(File(deviceDir, it).readText(Charsets.UTF_8)) }

        val bannedTokens = listOf(
            // Algorithm switches (Bucket 2)
            "KEY_DAY_CYCLE_MODE",
            "dayCycleMode",
            "KEY_BANISTER_EFFORT",
            "banisterEffort",
            "KEY_STRESS_PERSONAL_BASELINE",
            "stressPersonalBaseline",
            "KEY_SKIN_TEMP_DISPLAY",
            "skinTempPreferred",
            "KEY_HRV_WINDOW",
            "hrvWindow",
            "KEY_EFFORT_SCALE",
            "effortScale",
            "KEY_SLEEP_STAGER_METHOD",
            "KEY_EXPERIMENTAL_SLEEP_V2",
            // BLE-tuning & power-saving knobs (Bucket 1 & Bucket 3)
            "KEY_POWER_SAVING",
            "powerSaving",
            "KEY_LOW_REFRESH",
            "lowRefresh",
            "KEY_POWER_SAVING_BATTERY_PCT",
            "KEY_PAUSE_HRV_ON_POWER_SAVE",
            "KEY_IDLE_THROTTLE_BATTERY_PCT",
            "KEY_CONTINUOUS_HRV",
            "KEY_CONTINUOUS_HRV_OVERNIGHT",
            "KEY_HISTORY_ACK",
            "historyAckEnabled",
            "KEY_STRAP_SETTING_WRITES",
            "strapSettingWritesEnabled",
            "KEY_FAST_HISTORY_SYNC",
            "KEY_FAST_LINK_PHY",
            // Forge chrome, opacity, background, unit/clock pickers
            "KEY_CARD_OPACITY",
            "KEY_SKY_BEHIND_CARDS",
            "KEY_SHOW_DAY_CYCLE_BACKGROUND",
            "KEY_BACKGROUND_IMAGE_ENABLED",
            "KEY_TODAY_RING_GAUGES",
            "KEY_OVERLAY_BOTTOM_BAR",
            "KEY_BOTTOM_BAR_AUTO_HIDE",
            "KEY_APP_ICON_NAVY",
            "KEY_CLOCK_FORMAT",
            "ClockPrefs",
            "setUnitSystem",
            "setDistanceUnitSystem",
            "setTemperatureUnit",
            "GooseUnitsClockSettingsPanel",
            "GooseDayCycleCalibrationPanel",
            // Anti-gaming: no hidden Advanced / Developer / Legacy accordion in primary Settings
            "DEVELOPER / LEGACY",
            "devLegacyExpanded",
            "GooseSectionHeader(title = \"ADVANCED\")",
        )

        val leaks = bannedTokens.filter { settingsSource.contains(it) }
        assertTrue(
            "Primary Goose Settings (SettingsScreen.kt) leaked banned tokens: $leaks",
            leaks.isEmpty(),
        )
        assertTrue(
            "Primary Goose Settings must open isolated DiagnosticsScreen for Bucket 3 controls",
            settingsSource.contains("DiagnosticsScreen("),
        )
    }

    @Test
    fun touchedAndNewGooseScreensHaveZeroRawColorsAndZeroRawFontSizeOverrides() {
        val uiDir = File(locateMainJavaDir(), "ui")
        val guard = GooseTokenBoundaryTest()
        val a2GooseFiles = listOf(
            "device/SettingsScreen.kt",
            "device/DiagnosticsScreen.kt",
            "device/WelcomeScreen.kt",
            "device/CoachSettingsScreen.kt",
            "goose/GooseFoodSettingsSheet.kt",
            "sleep/SleepPlannerScreen.kt",
            "device/StrapHubScreen.kt",
        )

        val gooseDir = File(uiDir, "goose")
        for (relPath in a2GooseFiles) {
            val src = waveDSource(gooseDir, relPath)
            val colorViolations = guard.scanFileForRawColorViolations(
                fileName = relPath.substringAfterLast('/'),
                source = src,
                allowInsideGoosePrimitives = false,
            )
            assertTrue("Raw color violations in $relPath: $colorViolations", colorViolations.isEmpty())
            val spOverrides = guard.countRawFontSizeSpOverrides(src, allowInsideGooseType = false)
            assertEquals("Expected zero raw fontSize = ...sp overrides in $relPath", 0, spOverrides)
        }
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
    fun clockPrefsAutoInfersFromAndroidSystemClockFormatWhenUnset() {
        val c = ctx()
        assertEquals(ClockFormatPreference.SYSTEM, ClockPrefs.preference(c))

        // Pure resolver respects OS 12h/24h when unset
        assertTrue(ClockPrefs.resolveUses24Hour(storedPref = null, systemUses24Hour = true))
        assertFalse(ClockPrefs.resolveUses24Hour(storedPref = null, systemUses24Hour = false))
        assertTrue(ClockPrefs.resolveUses24Hour(storedPref = "system", systemUses24Hour = true))
        assertFalse(ClockPrefs.resolveUses24Hour(storedPref = "system", systemUses24Hour = false))

        // Live OS setting under Robolectric
        Settings.System.putString(c.contentResolver, Settings.System.TIME_12_24, "24")
        assertTrue(ClockPrefs.uses24Hour(c))
        Settings.System.putString(c.contentResolver, Settings.System.TIME_12_24, "12")
        assertFalse(ClockPrefs.uses24Hour(c))

        // Explicit override works and clearing back to SYSTEM resumes OS inference
        ClockPrefs.setPreference(c, ClockFormatPreference.TWENTY_FOUR_HOUR)
        assertTrue(ClockPrefs.uses24Hour(c))
        ClockPrefs.setPreference(c, ClockFormatPreference.SYSTEM)
        assertFalse(ClockPrefs.uses24Hour(c))
    }

    @Test
    fun profileStoreAndWindDownStoreAutoInferHrMaxAndSleepNeedFromHistory() {
        val c = ctx()
        val profile = ProfileStore.from(c)
        profile.setAge(35)
        val tanaka = profile.hrMaxAuto
        assertEquals(ProfileStore.inferHrMax(35, null), tanaka)

        // Observed sustained peak HR above Tanaka elevates auto HRmax and zones cleanly
        profile.recordObservedSustainedPeakHr(198.4)
        assertEquals(198, profile.hrMaxAuto)
        assertEquals(198, profile.hrMax)
        // Clamped within [120, 225]
        assertEquals(225, ProfileStore.inferHrMax(22, 260.0))
        assertTrue(ProfileStore.inferHrMax(95, 90.0) in ProfileStore.HR_MAX_INFER_MIN..ProfileStore.HR_MAX_INFER_MAX)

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
        assertFalse(NoopPrefs.polarDebugLogging(c))
        assertFalse(NoopPrefs.ouraOnsetKeying(c))
        assertFalse(NoopPrefs.ouraNotifyMaskFull(c))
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
        assertFalse(puffin.ppgHrSubLagInterp)
        assertFalse(puffin.hrvReadiness)
        assertFalse(puffin.motionAwareWake)
        assertEquals("v3", puffin.sleepStagerMethod)
    }

    @Test
    fun coldStartOnboardingDelegatesToGooseWelcomeScreenWithSingleUseHandoff() {
        val uiDir = File(locateMainJavaDir(), "ui")
        val termsSrc = stripComments(File(uiDir, "device/TermsGate.kt").readText(Charsets.UTF_8))
        val onboardingSrc = stripComments(File(uiDir, "device/OnboardingScreen.kt").readText(Charsets.UTF_8))

        assertTrue("TermsGate.kt must delegate to GooseWelcomeScreen", termsSrc.contains("GooseWelcomeScreen("))
        assertTrue("OnboardingScreen.kt must delegate to GooseWelcomeScreen", onboardingSrc.contains("GooseWelcomeScreen("))
        assertFalse("OnboardingScreen.kt must not contain legacy 12-page OnboardingPage wizard", onboardingSrc.contains("enum class OnboardingPage"))

        // Handoff is single-use
        assertNull(GooseWelcomeHandoff.consume())
        GooseWelcomeHandoff.set(GooseWelcomeExitMode.CONNECT_AND_ENTER)
        assertEquals(GooseWelcomeExitMode.CONNECT_AND_ENTER, GooseWelcomeHandoff.consume())
        assertNull(GooseWelcomeHandoff.consume())

        // [M2] Onboarding BLE permission gate connects ONLY when all requested permissions are granted
        assertTrue(
            shouldConnectAfterBlePermissionResult(
                mapOf(
                    android.Manifest.permission.BLUETOOTH_SCAN to true,
                    android.Manifest.permission.BLUETOOTH_CONNECT to true,
                ),
            ),
        )
        assertFalse(
            shouldConnectAfterBlePermissionResult(
                mapOf(
                    android.Manifest.permission.BLUETOOTH_SCAN to true,
                    android.Manifest.permission.BLUETOOTH_CONNECT to false,
                ),
            ),
        )
        assertFalse(
            shouldConnectAfterBlePermissionResult(
                mapOf(
                    android.Manifest.permission.BLUETOOTH_SCAN to false,
                    android.Manifest.permission.BLUETOOTH_CONNECT to false,
                ),
            ),
        )
        assertFalse(shouldConnectAfterBlePermissionResult(emptyMap()))
        assertTrue(
            "OnboardingScreen must guard connect() behind shouldConnectAfterBlePermissionResult(grants)",
            onboardingSrc.contains("if (shouldConnectAfterBlePermissionResult(grants))"),
        )
        assertTrue(
            "OnboardingScreen must render GooseTheme canvas backdrop during handoff",
            onboardingSrc.contains("GooseTheme.tokens.surfaceCanvas"),
        )
    }

    @Test
    fun m1_wiredAutoInferenceForWorkoutPeakHrEffectiveCoreHrMaxAndHabitualMidsleep() {
        val c = ctx()
        val profile = ProfileStore.from(c)
        profile.setAge(35) // Tanaka = 184

        // Fresh install: no override -> effectiveHrMaxForCore == 0
        assertEquals(0, profile.effectiveHrMaxForCore)

        // Short spike (<60s) must be ignored; sustained workout (>=60s) elevates observedPeakHrBpm & Core HRmax
        val workouts = listOf(
            WorkoutRow(deviceId = "d", startTs = 1000L, endTs = 1030L, sport = "run", source = "strap", durationS = 30.0, maxHr = 215),
            WorkoutRow(deviceId = "d", startTs = 2000L, endTs = 5600L, sport = "run", source = "strap", durationS = 3600.0, maxHr = 197),
            WorkoutRow(deviceId = "d", startTs = 6000L, endTs = 7800L, sport = "ride", source = "strap", durationS = 1800.0, maxHr = 182),
        )
        assertEquals(197, profile.recordObservedPeakHrFromWorkouts(workouts))
        assertEquals(197, profile.hrMaxAuto)
        assertEquals(197, profile.hrMax)
        // The core resolves its own measured level; only a manual setting is forwarded (R5-11).
        assertEquals(0, profile.effectiveHrMaxForCore)

        // Explicit legacy/restored user override still takes precedence over auto-inferred peak
        profile.hrMaxOverride = 190
        assertEquals(190, profile.hrMax)
        assertEquals(190, profile.effectiveHrMaxForCore)
        profile.hrMaxOverride = 0
        assertEquals(0, profile.effectiveHrMaxForCore)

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

        // Source-level wiring verification across production callers
        val mainDir = locateMainJavaDir()
        val appVmSrc = stripComments(File(mainDir, "ui/AppViewModel.kt").readText(Charsets.UTF_8))
        assertTrue(appVmSrc.contains("updateInferredSleepNeed("))
        assertTrue(appVmSrc.contains("inferHabitualMidsleepMinutes("))
        assertTrue(appVmSrc.contains("recordObservedPeakHrFromWorkouts("))
        assertTrue(appVmSrc.contains("profileStore.effectiveHrMaxForCore"))

        for (rel in listOf("core/CoreWorkoutEffort.kt", "ble/StrapMaintenanceHost.kt", "ble/WhoopHistoryStore.kt")) {
            val src = stripComments(File(mainDir, rel).readText(Charsets.UTF_8))
            assertTrue("$rel must pass effectiveHrMaxForCore", src.contains("effectiveHrMaxForCore"))
        }
    }

    @Test
    fun r511_workoutPeakIsNotForwardedToTheCoreAsAManualHrMax() {
        val profile = ProfileStore.from(ctx())
        profile.setAge(31) // Gellish 185, the core's own yardstick without a setting
        // One old imported workout with a 205 bpm peak (synthetic), the kind a restored history carries.
        profile.recordObservedPeakHrFromWorkouts(listOf(
            WorkoutRow(deviceId = "d", startTs = 0L, endTs = 3600L, sport = "run", source = "whoop", durationS = 3600.0, maxHr = 205),
        ))
        // Only the wearer's own setting goes to the core; the core resolves a measured level itself.
        assertEquals(0, profile.effectiveHrMaxForCore)
        assertTrue(profile.hrMaxNeverManual)
        assertEquals(true, org.json.JSONObject(extras(profile)).getBoolean("hrMaxNeverManual"))
        profile.hrMaxOverride = 200
        assertEquals(200, profile.effectiveHrMaxForCore)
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
        ctx(), profile, dismissedSleep = emptyList(), dismissedWorkouts = emptyList(), spo2CandidateDisplay = false,
    )

    @Test
    fun l1ToL3_hcWeightNotLockedOutWritebackSyncedAndStrapHubObservesNoopPrefs() {
        val mainDir = locateMainJavaDir()
        val settingsSrc = listOf("ui/device/SettingsScreen.kt", "ui/device/SettingsProfile.kt")
            .joinToString("\n") { stripComments(File(mainDir, it).readText(Charsets.UTF_8)) }
        val foodSrc = stripComments(waveDSource(File(mainDir, "ui/goose"), "GooseFoodSettingsSheet.kt"))
        val strapHubSrc = stripComments(File(mainDir, "ui/device/StrapHubState.kt").readText(Charsets.UTF_8))

        // [L1] Weight stepper is never locked out when useHealthConnectWeight is true
        assertFalse("Weight stepper must not disable editing when fromHc is true", settingsSrc.contains("enabled = !fromHc"))
        assertTrue("Manual weight edit clears useHealthConnectWeight and marks manualWeightOverride", settingsSrc.contains("profile.manualWeightOverride = true"))
        // [L1] Food settings writeback stays synchronized with NoopPrefs.hcWriteback
        assertTrue("GooseFoodSettingsSheet must mirror NoopPrefs.setHcWriteback", foodSrc.contains("NoopPrefs.setHcWriteback("))
        // [L3] StrapHub observes NoopPrefs live for ACK 23 and Strap Setting Writes updates
        assertTrue("GooseStrapHubScreen must register NoopPrefs listener", strapHubSrc.contains("noopSp.registerOnSharedPreferenceChangeListener(listener)"))
    }
}
