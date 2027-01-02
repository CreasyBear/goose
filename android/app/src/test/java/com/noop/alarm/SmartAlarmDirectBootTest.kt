package com.noop.alarm

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.util.Calendar
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A9: the smart alarm survives a reboot that is not followed by an unlock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SmartAlarmDirectBootTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun credential() = ctx.getSharedPreferences("noop_smart_alarm", Context.MODE_PRIVATE)
    private fun device() = ctx.createDeviceProtectedStorageContext().getSharedPreferences("noop_smart_alarm", Context.MODE_PRIVATE)

    @Test fun onlyTheScheduleMovesToDeviceProtectedStorage() {
        val readback = WakeReadback(firedAtMs = 2L, deadlineMs = 1L, riseBpm = 9, motionConfirmed = true, liveHr = true)
        credential().edit()
            .putBoolean("alarm.enabled", true).putInt("alarm.targetMinutes", 345)
            .putLong("alarm.scheduledDeadlineMs", 1_900_000_000_000L)
            .putString("alarm.watchDeviceId", "strap-x").putString("alarm.readback.strap-x", readback.encode())
            .commit()
        SmartAlarmStore.scheduleMoveAttempted = false

        val store = SmartAlarmStore.from(ctx)

        assertTrue(store.enabled)
        assertEquals(345, store.targetMinutes)
        assertEquals(1_900_000_000_000L, store.scheduledDeadlineMs)
        assertEquals(readback, store.readback("strap-x"))
        assertEquals(setOf("alarm.enabled", "alarm.targetMinutes", "alarm.scheduledDeadlineMs"), device().all.keys)
        assertEquals("strap id and read-backs never leave credential-encrypted storage",
            setOf("alarm.watchDeviceId", "alarm.readback.strap-x"), credential().all.keys)
    }

    @Test fun aStaleOldScheduleNeverOverwritesALaterEdit() {
        // A move whose removal failed leaves the old key behind; the newer device-protected value must win.
        credential().edit().putInt("alarm.targetMinutes", 300).putInt("alarm.windowMinutes", 20).commit()
        device().edit().putInt("alarm.targetMinutes", 420).commit()

        SmartAlarmStore.moveSchedule(credential(), device())

        assertEquals(420, device().getInt("alarm.targetMinutes", 0))
        assertEquals(20, device().getInt("alarm.windowMinutes", 0))
        assertTrue(credential().all.isEmpty())
    }

    @Test fun lockedBootRearmsThePersistedDeadline() {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val store = SmartAlarmStore.from(ctx)
        store.enabled = true
        val deadline = checkNotNull(dueBy(store)).timeInMillis
        store.scheduledDeadlineMs = deadline
        assertNull(am.nextAlarmClock)

        SmartAlarmBootReceiver().onReceive(ctx, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))

        assertNotNull(am.nextAlarmClock)
        assertEquals(deadline, am.nextAlarmClock.triggerTime)
    }

    private fun dueBy(store: SmartAlarmStore, now: Calendar = Calendar.getInstance(), afterFire: Boolean = false) =
        SmartAlarmScheduler.nextDeadline(now, store.weekdays, store.windowMinutes, afterFire) { store.targetFor(it) }

    /** The process died between the saved setting and the alarm: the new time stood on the page, and the old one rang. */
    @Test fun aSettingWhoseAlarmWasNeverSetIsCaughtUpAtTheNextStart() {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val store = SmartAlarmStore.from(ctx)
        store.enabled = true
        store.targetMinutes = 420
        SmartAlarmScheduler.arm(ctx, store)
        assertFalse(SmartAlarmScheduler.followSettings(ctx, store))
        store.targetOverrides = (1..7).associateWith { 300 }

        assertTrue(SmartAlarmScheduler.followSettings(ctx, store))
        assertEquals(checkNotNull(dueBy(store)).timeInMillis, am.nextAlarmClock.triggerTime)
        assertEquals(am.nextAlarmClock.triggerTime, store.scheduledDeadlineMs)
        assertFalse(SmartAlarmScheduler.followSettings(ctx, store))
    }

    @Test fun oneThatRangEarlyDoesNotRingAgainOnTheSameMorning() {
        val store = SmartAlarmStore.from(ctx)
        store.enabled = true
        store.targetMinutes = 420
        val now = Calendar.getInstance().apply { set(2030, Calendar.JANUARY, 7, 7, 5, 0) }
        store.lastFiredDeadlineMs = checkNotNull(dueBy(store, now)).timeInMillis
        store.scheduledDeadlineMs = checkNotNull(dueBy(store, now, afterFire = true)).timeInMillis
        assertFalse(SmartAlarmScheduler.followSettings(ctx, store, now))
    }

    @Test fun lockedBootLeavesADisabledAlarmAlone() {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val store = SmartAlarmStore.from(ctx)
        store.enabled = false
        store.scheduledDeadlineMs = System.currentTimeMillis() + 3_600_000L

        SmartAlarmBootReceiver().onReceive(ctx, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))

        assertFalse(am.nextAlarmClock != null)
    }
}
