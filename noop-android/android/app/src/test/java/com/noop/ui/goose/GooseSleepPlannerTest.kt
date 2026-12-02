package com.noop.ui.goose

import android.content.Context
import android.net.Uri
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.analytics.Baselines
import com.noop.analytics.ClockFormatPreference
import com.noop.analytics.DayCycleMode
import com.noop.analytics.SkinTempDisplay
import com.noop.ui.BackupSync
import com.noop.ui.BackupSyncPrefs
import com.noop.ui.ClockPrefs
import com.noop.prefs.EffortScale
import com.noop.prefs.HrvWindow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Calendar
import java.util.Locale

/**
 * Unit tests for Phase 2 Wave P2-B native Goose absorptions:
 * - [GooseSleepPlannerLogic], [SmartAlarmStore], [SmartAlarmScheduler], [WindDownStore]
 * - Native Scheduled Folder Backup prefs ([BackupSyncPrefs], [BackupSync], [gooseFolderLabel])
 * - Native Settings preferences ([ProfileStore], [UnitPrefs], [ClockPrefs], [NoopPrefs], [Baselines])
 * - Route serialization & Forge burn-down lock (`N = 8 -> N = 4`).
 */
@RunWith(RobolectricTestRunner::class)
class GooseSleepPlannerTest {

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun clockFormattingHandles24hAnd12hAndMidnightWrap() {
        assertEquals("00:00", GooseSleepPlannerLogic.formatClockMinutes(0, use24Hour = true))
        assertEquals("06:30", GooseSleepPlannerLogic.formatClockMinutes(6 * 60 + 30, use24Hour = true))
        assertEquals("23:59", GooseSleepPlannerLogic.formatClockMinutes(23 * 60 + 59, use24Hour = true))
        assertEquals("00:15", GooseSleepPlannerLogic.formatClockMinutes(24 * 60 + 15, use24Hour = true))

        assertEquals("12:00 AM", GooseSleepPlannerLogic.formatClockMinutes(0, use24Hour = false))
        assertEquals("6:30 AM", GooseSleepPlannerLogic.formatClockMinutes(6 * 60 + 30, use24Hour = false))
        assertEquals("12:00 PM", GooseSleepPlannerLogic.formatClockMinutes(12 * 60, use24Hour = false))
        assertEquals("10:15 PM", GooseSleepPlannerLogic.formatClockMinutes(22 * 60 + 15, use24Hour = false))
    }

    @Test
    fun weekdayTogglePreservesEmptyEveryDaySemanticsAndSummaries() {
        // Empty set = every day
        assertTrue(GooseSleepPlannerLogic.isWeekdaySelected(Calendar.MONDAY, emptySet()))
        assertEquals("Every day", GooseSleepPlannerLogic.weekdaySummary(emptySet()))

        // Pulling Sunday out of implicit every-day expands to the other 6
        val withoutSunday = GooseSleepPlannerLogic.toggleWeekday(Calendar.SUNDAY, emptySet())
        assertEquals(6, withoutSunday.size)
        assertFalse(Calendar.SUNDAY in withoutSunday)
        assertTrue(Calendar.MONDAY in withoutSunday)

        // Adding Sunday back collapses to emptySet ("Every day")
        assertEquals(emptySet<Int>(), GooseSleepPlannerLogic.toggleWeekday(Calendar.SUNDAY, withoutSunday))

        // Named summaries
        assertEquals("Weekdays", GooseSleepPlannerLogic.weekdaySummary(setOf(2, 3, 4, 5, 6)))
        assertEquals("Weekends", GooseSleepPlannerLogic.weekdaySummary(setOf(1, 7)))
        assertEquals("Mon, Wed, Fri", GooseSleepPlannerLogic.weekdaySummary(setOf(Calendar.FRIDAY, Calendar.MONDAY, Calendar.WEDNESDAY)))
    }

    @Test
    fun resolveNextWindowHonorsPerWeekdayOverridesAndUnarmedHonestyGate() {
        // Fixed Wednesday 2026-11-25 22:00 local
        val wedNight = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 25, 22, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val thursdayOverride = 5 * 60 + 15 // 05:15 earliest -> 05:45 deadline (7h 45m away)
        val overrides = mapOf(Calendar.THURSDAY to thursdayOverride)

        val armed = GooseSleepPlannerLogic.resolveNextWindow(
            nowMs = wedNight.timeInMillis,
            armed = true,
            weekdays = emptySet(),
            targetMinutes = 6 * 60 + 30,
            windowMinutes = 30,
            overrides = overrides,
            locale = Locale.US,
        )
        assertEquals(thursdayOverride, armed.startMinutes)
        assertEquals(5 * 60 + 45, armed.deadlineMinutes)
        assertEquals("In 7h 45m", armed.countdownLabel)
        assertEquals("Thu 26 Nov", armed.dayLabel)

        // Unarmed / missing permission must NOT emit a countdown promise
        val unarmed = GooseSleepPlannerLogic.resolveNextWindow(
            nowMs = wedNight.timeInMillis,
            armed = false,
            weekdays = emptySet(),
            targetMinutes = 6 * 60 + 30,
            windowMinutes = 30,
            overrides = overrides,
            locale = Locale.US,
        )
        assertEquals(thursdayOverride, unarmed.startMinutes)
        assertEquals(5 * 60 + 45, unarmed.deadlineMinutes)
        assertNull(unarmed.countdownLabel)
        assertNull(unarmed.dayLabel)
    }

    @Test
    fun smartAlarmStoreAndWindDownStoreRoundTripAndClampSafely() {
        val context = ctx()
        val alarmStore = SmartAlarmStore.from(context)
        assertFalse("Smart alarm must default OFF", alarmStore.enabled)
        alarmStore.targetMinutes = 6 * 60 + 15
        alarmStore.windowMinutes = 999 // clamped to 60
        assertEquals(SmartAlarmStore.WINDOW_MAX, alarmStore.windowMinutes)
        alarmStore.windowMinutes = 1 // clamped to 5
        assertEquals(SmartAlarmStore.WINDOW_MIN, alarmStore.windowMinutes)
        alarmStore.weekdays = setOf(Calendar.MONDAY, Calendar.WEDNESDAY, 99)
        assertEquals(setOf(Calendar.MONDAY, Calendar.WEDNESDAY), alarmStore.weekdays)
        alarmStore.targetOverrides = mapOf(Calendar.MONDAY to 5 * 60, 0 to 100, Calendar.FRIDAY to 2000)
        assertEquals(mapOf(Calendar.MONDAY to 5 * 60), alarmStore.targetOverrides)
        assertEquals(5 * 60, alarmStore.targetFor(Calendar.MONDAY))
        assertEquals(6 * 60 + 15, alarmStore.targetFor(Calendar.TUESDAY))

        // Wind-down derivation for early 03:30 wake with 8h sleep + 30m lead -> 19:00 previous evening
        val earlyWindDown = GooseSleepPlannerLogic.derivedWindDown(
            wakeMinutes = 3 * 60 + 30,
            sleepNeedMinutes = 8 * 60,
            leadMinutes = 30,
            use24Hour = true,
        )
        assertEquals(19 * 60, earlyWindDown.minuteOfDay)
        assertEquals("19:00", earlyWindDown.formattedTime)
        assertEquals(-1, earlyWindDown.dayShift)

        val windDownStore = WindDownStore.from(context)
        assertFalse("Wind-down nudge must default OFF", windDownStore.enabled)
        windDownStore.sleepNeedMinutes = GooseSleepPlannerLogic.stepSleepNeedMinutes(8 * 60, -30)
        assertEquals(7 * 60 + 30, windDownStore.sleepNeedMinutes)
        windDownStore.leadMinutes = GooseSleepPlannerLogic.stepLeadMinutes(30, 15)
        assertEquals(45, windDownStore.leadMinutes)
        assertEquals("7h 30m", GooseSleepPlannerLogic.formatDurationHoursMinutes(windDownStore.sleepNeedMinutes))
    }

    @Test
    fun nativeFolderBackupPrefsAndHelpersPreserveContracts() {
        val context = ctx()
        assertFalse("Daily folder auto-backup must default OFF", BackupSyncPrefs.autoEnabled(context))
        assertNull(BackupSyncPrefs.treeUri(context))
        assertEquals(BackupSync.DEFAULT_KEEP, BackupSyncPrefs.keepCount(context))
        assertEquals(BackupSync.BACKUP_MINUTE_OF_DAY, BackupSyncPrefs.backupMinute(context))

        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FGooseBackups")
        BackupSyncPrefs.setTreeUri(context, uri)
        assertEquals(uri, BackupSyncPrefs.treeUri(context))
        assertEquals("Documents/GooseBackups", gooseFolderLabel(uri))
        assertEquals("No folder selected", gooseFolderLabel(null))

        BackupSyncPrefs.setAutoEnabled(context, true)
        assertTrue(BackupSyncPrefs.autoEnabled(context))
        BackupSyncPrefs.setKeepCount(context, 10)
        assertEquals(10, BackupSyncPrefs.keepCount(context))
        BackupSyncPrefs.setKeepCount(context, 0) // clamped to >= 1
        assertEquals(1, BackupSyncPrefs.keepCount(context))
        BackupSyncPrefs.setBackupMinute(context, 2 * 60 + 45)
        assertEquals(2 * 60 + 45, BackupSyncPrefs.backupMinute(context))

        val nowMs = 1_760_000_000_000L
        assertFalse(BackupSync.isBackupStale(nowMs - 24L * 3600_000L, nowMs))
        assertTrue(BackupSync.isBackupStale(nowMs - BackupSync.STALE_MS, nowMs))
    }

    @Test
    fun nativeSettingsPreferencesRoundTripWithoutLegacyHub() {
        val context = ctx()
        val profile = ProfileStore.from(context)
        profile.sex = "female"
        profile.heightCm = 172.0
        profile.weightKg = 64.5
        profile.hrMaxOverride = 192
        assertEquals("female", profile.sex)
        assertEquals(172.0, profile.heightCm, 1e-6)
        assertEquals(64.5, profile.weightKg, 1e-6)
        assertEquals(192, profile.hrMax)
        profile.hrMaxOverride = 0
        assertEquals(profile.hrMaxAuto, profile.hrMax)

        NoopPrefs.setUnitSystem(context, UnitSystem.IMPERIAL)
        NoopPrefs.setDistanceUnitSystem(context, UnitSystem.METRIC)
        NoopPrefs.setTemperatureUnit(context, TemperatureUnit.CELSIUS)
        NoopPrefs.setSkinTempDisplay(context, SkinTempDisplay.Kind.DEVIATION)
        ClockPrefs.setPreference(context, ClockFormatPreference.TWENTY_FOUR_HOUR)
        UnitPrefs.setEffortScale(context, EffortScale.WHOOP)
        UnitPrefs.setHrvWindow(context, HrvWindow.DEEP_SLEEP)
        NoopPrefs.setDayCycleMode(context, DayCycleMode.MIDNIGHT)

        assertEquals(UnitSystem.IMPERIAL, UnitPrefs.system(context))
        assertEquals(UnitSystem.METRIC, UnitPrefs.distanceSystem(context))
        assertEquals(TemperatureUnit.CELSIUS, UnitPrefs.temperature(context))
        assertEquals(SkinTempDisplay.Kind.DEVIATION, UnitPrefs.skinTempPreferred(context))
        assertEquals(ClockFormatPreference.TWENTY_FOUR_HOUR, ClockPrefs.preference(context))
        assertTrue(ClockPrefs.uses24Hour(context))
        // Bucket 2 canonical defaults remain locked regardless of legacy setters
        assertEquals(EffortScale.WHOOP, UnitPrefs.effortScale(context))
        assertEquals(HrvWindow.WHOLE_NIGHT, UnitPrefs.hrvWindow(context))
        assertEquals(DayCycleMode.SLEEP_ONSET, NoopPrefs.dayCycleMode(context))

        val epochSec = 1_760_000_123L
        NoopPrefs.of(context).edit().apply {
            Baselines.recalibrateRecoveryBaselines(this, epochSec)
            apply()
        }
        assertEquals(epochSec, NoopPrefs.of(context).getLong(Baselines.hrvBaselineEpochKey, 0L))
        assertEquals(epochSec, NoopPrefs.of(context).getLong(Baselines.recoveryBaselineEpochKey, 0L))
    }

    @Test
    fun sleepPlannerRouteSerializesNativelyAndRetiredUtilityRoutesAreAbsent() {
        val encoded = encodeRoute(GooseRoute.SleepPlanner)
        assertEquals("sleep_planner", encoded)
        assertEquals(GooseRoute.SleepPlanner, decodeRoute(encoded!!, emptyList()))

        // Monotonic burn-down N = 4 -> N = 0 locked in; native routes round-trip cleanly.
        assertEquals(GooseRoute.Devices, decodeRoute(encodeRoute(GooseRoute.Devices)!!, emptyList()))
        assertEquals(GooseRoute.DataSources, decodeRoute(encodeRoute(GooseRoute.DataSources)!!, emptyList()))
        assertEquals(GooseRoute.HardwareLab, decodeRoute(encodeRoute(GooseRoute.HardwareLab)!!, emptyList()))

        assertNull(decodeRoute("utility\u001FDevices", emptyList()))
        assertNull(decodeRoute("utility\u001FDataSources", emptyList()))
        assertNull(decodeRoute("utility\u001FForgeExtras", emptyList()))
        assertNull(decodeRoute("utility\u001FTestCentre", emptyList()))
        assertNull(decodeRoute("utility\u001FSmartAlarm", emptyList()))
        assertNull(decodeRoute("utility\u001FBackupSync", emptyList()))
        assertNull(decodeRoute("utility\u001FForgeSettingsHub", emptyList()))
        assertNull(decodeRoute("utility\u001FClassicSettings", emptyList()))
    }
}
