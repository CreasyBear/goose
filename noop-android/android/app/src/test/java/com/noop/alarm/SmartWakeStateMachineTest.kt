package com.noop.alarm

import com.noop.data.GravitySample
import com.noop.data.StepSample
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two smart-wake promises, over every order of a night's events: the user is never woken later than the
 * deadline, and never woken twice for one schedule. The night runs the production rules ([SmartWake.onSample],
 * [SmartWake.fireVerdict], [SleepWindowWatcher]); only the OS alarm slot and the two persisted keys are modelled.
 */
class SmartWakeStateMachineTest {

    private val min = 60_000L
    private val day = 24 * 60 * min
    private val windowStart = 1_000L * day + 6 * 60 * min + 30 * min   // 06:30
    private val deadline = windowStart + 30 * min                       // 07:00
    private val schedule = SmartAlarmSchedule(enabled = true, windowStartMs = windowStart, deadlineMs = deadline)

    private enum class Event { LOW, RISE, NONE, PROCESS_DEATH, DUPLICATE_BROADCAST }

    /** One night: the AlarmManager slot and the persisted store keys survive process death; the watcher does not. */
    private inner class Night(private val motion: SmartWake.Motion) {
        var live = schedule
        var storedWindowStart = windowStart
        var storedDeadline = deadline
        var advancedKey = 0L
        var lastFiredKey = 0L
        var osAlarmAt = deadline
        var watcher = newWatcher()
        val rings = mutableListOf<Long>()
        var advances = 0

        fun newWatcher() = SleepWindowWatcher(riseBpm = 6, minSamples = 3, troughCeilingBpm = 90)

        fun sample(now: Long, bpm: Int) = runBlocking {
            val step = SmartWake.onSample(live, now, bpm, watcher, advancedKey == live.deadlineMs) { motion }
            if (step is SmartWake.Step.Advance) {
                advances++
                advancedKey = live.deadlineMs
                osAlarmAt = step.atMs // advanceTo re-schedules the same slot
            }
        }

        /** The OS fires the slot at its own time once the clock passes it. */
        fun clockTo(now: Long) {
            val at = osAlarmAt
            if (at in 1..now) fire(at)
        }

        /** SmartAlarmReceiver: a refused fire changes nothing; a ring records its key and re-arms the next morning. */
        fun fire(at: Long) {
            if (SmartWake.fireVerdict(at, storedWindowStart, storedDeadline, lastFiredKey) != SmartWake.FireVerdict.RING) return
            if (storedDeadline > 0L) lastFiredKey = storedDeadline
            rings += at
            storedWindowStart += day
            storedDeadline += day
            live = SmartAlarmSchedule(true, storedWindowStart, storedDeadline)
            osAlarmAt = storedDeadline // arm(afterFire) replaces the one slot
        }

        fun apply(event: Event, now: Long) {
            clockTo(now)
            when (event) {
                Event.LOW -> repeat(4) { sample(now + it * 1_000L, 50) }
                Event.RISE -> repeat(2) { sample(now + it * 1_000L, 62) }
                Event.NONE -> Unit
                Event.PROCESS_DEATH -> watcher = newWatcher()
                // A re-delivery of the broadcast that already rang, if one has.
                Event.DUPLICATE_BROADCAST -> if (rings.isNotEmpty()) fire(now)
            }
        }
    }

    @Test
    fun everyEventOrderWakesExactlyOnceAndNeverAfterTheDeadline() {
        val slots = listOf(
            windowStart - 40 * min, // before the watch: dormant
            windowStart - 20 * min, // pre-window: trough only
            windowStart + 5 * min,
            windowStart + 15 * min,
            deadline - min,
            deadline + min,
        )
        val events = Event.entries
        var runs = 0
        for (motion in SmartWake.Motion.entries) {
            val combos = Math.pow(events.size.toDouble(), slots.size.toDouble()).toInt()
            for (code in 0 until combos) {
                var c = code
                val night = Night(motion)
                val order = slots.map { val e = events[c % events.size]; c /= events.size; e }
                order.zip(slots).forEach { (e, t) -> night.apply(e, t) }
                night.clockTo(deadline + 10 * min)
                val ctx = "motion=$motion order=$order"
                assertEquals(ctx, 1, night.rings.size)
                assertTrue(ctx, night.rings.single() in windowStart..deadline)
                assertTrue(ctx, night.advances <= 1)
                if (motion == SmartWake.Motion.VETO) assertEquals(ctx, deadline, night.rings.first())
                if (Event.RISE !in order.subList(2, 5)) assertEquals(ctx, deadline, night.rings.first())
                runs++
            }
        }
        assertEquals(3 * 15_625, runs)
    }

    @Test
    fun aRestartedProcessCannotAdvanceTheSameScheduleTwice() = runBlocking {
        val first = SleepWindowWatcher(minSamples = 3)
        repeat(4) { SmartWake.onSample(schedule, windowStart + it * 1_000L, 50, first, false) { SmartWake.Motion.UNKNOWN } }
        val step = SmartWake.onSample(schedule, windowStart + 10_000L, 60, first, false) { SmartWake.Motion.UNKNOWN }
        assertTrue(step is SmartWake.Step.Advance)
        // Process death: a fresh watcher, but the persisted key says this schedule already moved.
        val second = SleepWindowWatcher(minSamples = 3)
        repeat(4) { SmartWake.onSample(schedule, windowStart + 60_000L + it * 1_000L, 50, second, true) { SmartWake.Motion.UNKNOWN } }
        val again = SmartWake.onSample(schedule, windowStart + 70_000L, 60, second, true) { error("motion is not read") }
        assertEquals(SmartWake.Step.Declined(SmartWake.Motion.UNKNOWN, alreadyAdvanced = true), again)
    }

    @Test
    fun watchBoundsAreTheThirtyMinutesBeforeTheWindowThroughTheDeadline() {
        val watchStart = windowStart - 30 * min
        assertEquals(watchStart, SmartWake.watchStartMs(schedule))
        assertEquals(SmartWake.Phase.DORMANT, SmartWake.phase(schedule, watchStart - 1))
        assertEquals(SmartWake.Phase.PRE_WINDOW, SmartWake.phase(schedule, watchStart))
        assertEquals(SmartWake.Phase.WINDOW, SmartWake.phase(schedule, windowStart))
        assertEquals(SmartWake.Phase.WINDOW, SmartWake.phase(schedule, deadline - 1))
        assertEquals(SmartWake.Phase.PAST, SmartWake.phase(schedule, deadline))
        assertEquals(SmartWake.Phase.DORMANT, SmartWake.phase(schedule.copy(enabled = false), windowStart))
    }

    @Test
    fun dormantSamplesAreNotCollectedAndPreWindowSamplesCannotFire() = runBlocking {
        val w = SleepWindowWatcher(minSamples = 3)
        SmartWake.onSample(schedule, windowStart - 31 * min, 50, w, false) { SmartWake.Motion.UNKNOWN }
        assertEquals(0, w.samples)
        repeat(4) { SmartWake.onSample(schedule, windowStart - 10 * min, 50, w, false) { SmartWake.Motion.UNKNOWN } }
        val pre = SmartWake.onSample(schedule, windowStart - 5 * min, 70, w, false) { SmartWake.Motion.UNKNOWN }
        assertEquals(SmartWake.Step.Quiet, pre)
        assertEquals(50, w.trough)
        // The trough learned before the window is what the first in-window rise is measured against.
        val step = SmartWake.onSample(schedule, windowStart, 57, w, false) { SmartWake.Motion.UNKNOWN }
        assertEquals(SmartWake.Step.Advance(windowStart, 7, SmartWake.Motion.UNKNOWN), step)
    }

    @Test
    fun aMotionVetoRearmsTheDetectorAndALaterStirStillWakesEarly() = runBlocking {
        val w = SleepWindowWatcher(minSamples = 3)
        repeat(4) { SmartWake.onSample(schedule, windowStart + it * 1_000L, 50, w, false) { SmartWake.Motion.UNKNOWN } }
        val vetoed = SmartWake.onSample(schedule, windowStart + 5_000L, 60, w, false) { SmartWake.Motion.VETO }
        assertEquals(SmartWake.Step.Declined(SmartWake.Motion.VETO, alreadyAdvanced = false), vetoed)
        val confirmed = SmartWake.onSample(schedule, windowStart + 9 * min, 61, w, false) { SmartWake.Motion.CONFIRM }
        assertEquals(SmartWake.Step.Advance(windowStart + 9 * min, 11, SmartWake.Motion.CONFIRM), confirmed)
    }

    @Test
    fun anAdvanceIsAlwaysClampedIntoTheWindow() {
        assertEquals(deadline, SmartWake.clampAdvance(deadline + 5 * min, windowStart, deadline))
        assertEquals(windowStart, SmartWake.clampAdvance(windowStart - 5 * min, windowStart, deadline))
    }

    @Test
    fun theReceiverRingsUnknownSchedulesButNeverARepeatOrAStaleBroadcast() {
        assertEquals(SmartWake.FireVerdict.RING, SmartWake.fireVerdict(deadline, windowStart, deadline, 0L))
        assertEquals(SmartWake.FireVerdict.DUPLICATE, SmartWake.fireVerdict(deadline, windowStart, deadline, deadline))
        // A late fire for today's alarm after the receiver re-armed tomorrow lands long before tomorrow's window.
        assertEquals(SmartWake.FireVerdict.STALE, SmartWake.fireVerdict(deadline + min, windowStart + day, deadline + day, deadline))
        // Within the clock slop of the window edge it still rings.
        assertEquals(SmartWake.FireVerdict.RING, SmartWake.fireVerdict(windowStart - min, windowStart, deadline, 0L))
        assertEquals(SmartWake.FireVerdict.RING, SmartWake.fireVerdict(5L, 0L, 0L, deadline))
    }

    @Test
    fun theReadBackNeverClaimsAnEarlyWakeWithoutLiveHr() {
        val clock = { ms: Long -> if (ms == deadline) "7:00" else "6:41" }
        assertEquals(
            "Woken 6:41 · HR rising +9 bpm over trough · deadline 7:00",
            WakeReadback(deadline - 19 * min, deadline, 9, motionConfirmed = false, liveHr = true).line(clock),
        )
        assertEquals(
            "Woken 6:41 · HR rising +9 bpm over trough · moving · deadline 7:00",
            WakeReadback(deadline - 19 * min, deadline, 9, motionConfirmed = true, liveHr = true).line(clock),
        )
        assertEquals(
            "Alarm at deadline 7:00 · live HR not available",
            WakeReadback(deadline, deadline, null, motionConfirmed = false, liveHr = false).line(clock),
        )
        assertEquals(
            "Alarm at deadline 7:00 · no lighter phase seen in live HR",
            WakeReadback(deadline, deadline, null, motionConfirmed = false, liveHr = true).line(clock),
        )
        val r = WakeReadback(1L, 2L, 3, motionConfirmed = true, liveHr = true)
        assertEquals(r, WakeReadback.decode(r.encode()))
        assertEquals(null, WakeReadback.decode("garbage"))
    }

    @Test
    fun motionAtTheWindowEdgeConfirmsStirringVetoesStillnessAndIsSilentWhenSparse() {
        val to = 1_000_000L * 60L
        val from = to - SmartWake.MOTION_LOOKBACK_SEC
        val stillGrav = (from until to step 20L).map { GravitySample("d", it, 0.0, 0.0, 1.0) }
        val stillSteps = (from until to step 30L).map { StepSample("d", it, 100, activityClass = 0) }
        assertEquals(SmartWake.Motion.VETO, SmartWake.motion(from, to, stillGrav, stillSteps))

        var counter = 0
        val walking = (from until to step 30L).map { counter += 30; StepSample("d", it, counter and 0xFFFF, activityClass = 1) }
        assertEquals(SmartWake.Motion.CONFIRM, SmartWake.motion(from, to, stillGrav, walking))

        val turning = (from until to step 20L).map { GravitySample("d", it, if (it % 40L == 0L) 1.0 else -1.0, 0.0, 0.0) }
        assertEquals(SmartWake.Motion.CONFIRM, SmartWake.motion(from, to, turning, stillSteps))

        // A 4.0 night: no step stream at all, so motion says nothing and HR decides alone.
        assertEquals(SmartWake.Motion.UNKNOWN, SmartWake.motion(from, to, stillGrav, emptyList()))
        assertFalse(SmartWake.mayAdvance(SmartWake.Phase.WINDOW, SmartWake.Motion.VETO, alreadyAdvanced = false))
        assertTrue(SmartWake.mayAdvance(SmartWake.Phase.WINDOW, SmartWake.Motion.UNKNOWN, alreadyAdvanced = false))
    }
}
