package com.noop.alarm

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The persisted half of the smart-wake promises, through the real receiver and store: a schedule that rang never
 * rings again after a restart, and the morning read-back is keyed to the strap that streamed and honest about why.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SmartAlarmSingleFireTest {

    private lateinit var ctx: Context
    private lateinit var nm: NotificationManager
    private val wakeNotif = 4307

    @Before fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        nm = ctx.getSystemService(NotificationManager::class.java)
    }

    private fun armedFor(deadlineMs: Long): SmartAlarmStore = SmartAlarmStore.from(ctx).apply {
        enabled = false // no re-arm, so the persisted edges stay what the test set
        scheduledWindowStartMs = deadlineMs - 30 * 60_000L
        scheduledDeadlineMs = deadlineMs
    }

    private fun fire(smart: Boolean = false) = SmartAlarmReceiver().onReceive(
        ctx,
        Intent(ctx, SmartAlarmReceiver::class.java).setAction(SmartAlarmScheduler.ACTION_FIRE)
            .putExtra(SmartAlarmScheduler.EXTRA_SMART, smart),
    )

    @Test fun aScheduleThatRangDoesNotRingAgainAfterARestart() {
        val deadline = System.currentTimeMillis()
        armedFor(deadline)
        fire()
        assertNotNull(shadowOf(nm).getNotification(wakeNotif))
        nm.cancelAll()

        // A restart restores the same schedule from disk and the same broadcast arrives again.
        armedFor(deadline)
        fire()
        assertNull(shadowOf(nm).getNotification(wakeNotif))
        assertEquals(deadline, SmartAlarmStore.from(ctx).lastFiredDeadlineMs)
    }

    @Test fun theReadBackIsKeyedToTheStrapThatStreamedAndSaysWhatWokeTheUser() {
        val deadline = System.currentTimeMillis() + 60_000L
        val store = armedFor(deadline)
        store.noteLiveHr(deadline, "strap-a")
        store.markAdvanced(deadline, riseBpm = 9, motionConfirmed = true)
        fire(smart = true)

        val r = SmartAlarmStore.from(ctx).readback("strap-a")
        assertEquals(9, r?.riseBpm)
        assertEquals(deadline, r?.deadlineMs)
        assertNull(SmartAlarmStore.from(ctx).readback("strap-b"))
    }

    @Test fun aSmartTagWithoutThisSchedulesAdvanceIsReadBackAsTheDeadline() {
        val deadline = System.currentTimeMillis() + 60_000L
        val store = armedFor(deadline)
        store.noteLiveHr(deadline - 86_400_000L, "strap-a") // yesterday's stream
        store.markAdvanced(deadline - 86_400_000L, riseBpm = 9, motionConfirmed = false)
        val r = store.readbackFor(deadline, deadline, smart = true)
        assertNull(r.riseBpm)
        assertEquals("Alarm at deadline X · live HR not available", r.line { "X" })
        assertNull(store.watchDeviceFor(deadline))
    }
}
