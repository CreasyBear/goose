package com.noop.alarm

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** B6: after a restart re-armed the deadline, the morning read-back says the smart wake was paused, not "no lighter phase". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WakeReadbackRebootTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val clock = { ms: Long -> if (ms == 2_000L) "07:00" else "06:41" }

    @Test fun everyCaseHasItsOwnLine() {
        assertEquals("Woken 06:41 · HR rising +9 bpm over trough · moving · deadline 07:00",
            WakeReadback(1_000L, 2_000L, 9, motionConfirmed = true, liveHr = true).line(clock))
        assertEquals("Alarm at deadline 07:00 · no lighter phase seen in live HR",
            WakeReadback(2_000L, 2_000L, null, motionConfirmed = false, liveHr = true).line(clock))
        assertEquals("Alarm at deadline 07:00 · live HR not available",
            WakeReadback(2_000L, 2_000L, null, motionConfirmed = false, liveHr = false).line(clock))
        assertEquals("Alarm at deadline 07:00 · phone restarted overnight, smart wake paused",
            WakeReadback(2_000L, 2_000L, null, motionConfirmed = false, liveHr = true, rearmedAfterBoot = true).line(clock))
    }

    @Test fun theRecordReadsFiveAndSixFields() {
        val old = WakeReadback.decode("1000;2000;;false;true")!!
        assertFalse("a record written before B6 is not a restart", old.rearmedAfterBoot)
        assertEquals(WakeReadback(1_000L, 2_000L, null, motionConfirmed = false, liveHr = true), old)
        val now = WakeReadback(1_000L, 2_000L, 9, motionConfirmed = true, liveHr = true, rearmedAfterBoot = true)
        assertEquals("1000;2000;9;true;true;true", now.encode())
        assertEquals(now, WakeReadback.decode(now.encode()))
        assertNull(WakeReadback.decode("1000;2000;;false"))
        assertNull(WakeReadback.decode("1000;2000;;false;true;true;x"))
    }

    @Test fun aRestartFlagsOnlyItsOwnDeadlineAndNeverAMoveMadeAfterIt() {
        val store = SmartAlarmStore.from(ctx)
        val deadline = 1_900_000_000_000L
        store.markRearmedAfterBoot(deadline)
        assertTrue(store.readbackFor(deadline, deadline, smart = false).rearmedAfterBoot)
        assertFalse("tomorrow's alarm is not today's restart", store.readbackFor(deadline + 86_400_000L, 0L, smart = false).rearmedAfterBoot)
        store.markAdvanced(deadline, riseBpm = 7, motionConfirmed = false)
        val moved = store.readbackFor(deadline, deadline - 60_000L, smart = true)
        assertFalse("a move after the restart is a real smart wake", moved.rearmedAfterBoot)
        assertEquals(7, moved.riseBpm)
    }

    /** B4: restart, unlock, then live HR through the window: the watcher ran, so the line is the live-HR one. */
    @Test fun aRestartFollowedByLiveHrIsNotCalledPaused() {
        val store = SmartAlarmStore.from(ctx)
        val deadline = 1_900_000_500_000L
        store.markRearmedAfterBoot(deadline)
        store.noteLiveHr(deadline, "strap-a")
        val r = store.readbackFor(deadline, deadline, smart = false)
        assertFalse(r.rearmedAfterBoot)
        assertEquals("Alarm at deadline 07:00 · no lighter phase seen in live HR", r.line { "07:00" })
    }

    @Test fun theBootReArmMarksTheDeadline() {
        val store = SmartAlarmStore.from(ctx).apply {
            enabled = true
            scheduledDeadlineMs = System.currentTimeMillis() + 3_600_000L
        }
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        SmartAlarmScheduler.rearmPersisted(ctx, store)
        assertTrue(store.readbackFor(store.scheduledDeadlineMs, store.scheduledDeadlineMs, smart = false).rearmedAfterBoot)
    }
}
