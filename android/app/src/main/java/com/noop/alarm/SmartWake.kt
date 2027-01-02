package com.noop.alarm

import com.noop.analytics.WakeMotionRefinement
import com.noop.data.GravitySample
import com.noop.data.StepSample

/**
 * The smart-wake rules every caller shares, kept pure so one exhaustive test can prove the two promises:
 * the user is never woken later than the deadline, and never woken twice for one schedule.
 *
 * The FGS block in `WhoopConnectionService` and [SmartAlarmReceiver] call these; neither owns a rule of its own.
 */
internal object SmartWake {
    /** Live HR counts from this long before the window opens, so the trough is known when it does. */
    const val PRE_WINDOW_MS = 30 * 60_000L

    /** A fire this far before the window can only be a stale broadcast for a schedule already handled. */
    const val CLOCK_SLOP_MS = 2 * 60_000L

    /** Motion is read over the minutes just before an HR trigger. */
    const val MOTION_LOOKBACK_SEC = 5 * 60L

    enum class Phase { DORMANT, PRE_WINDOW, WINDOW, PAST }

    /** Motion at the window edge: [CONFIRM] moving, [VETO] perfectly still, [UNKNOWN] too little data to say. */
    enum class Motion { CONFIRM, VETO, UNKNOWN }

    enum class FireVerdict { RING, DUPLICATE, STALE }

    /** When live-HR samples start to count. Earlier samples are dropped: the detector sees only the night's last stretch. */
    fun watchStartMs(s: SmartAlarmSchedule): Long = s.windowStartMs - PRE_WINDOW_MS

    fun phase(s: SmartAlarmSchedule, nowMs: Long): Phase = when {
        !s.isArmed || nowMs < watchStartMs(s) -> Phase.DORMANT
        nowMs >= s.deadlineMs -> Phase.PAST
        nowMs < s.windowStartMs -> Phase.PRE_WINDOW
        else -> Phase.WINDOW
    }

    /** Where an early wake may be scheduled: inside the window, never after the deadline. */
    fun clampAdvance(fireAtMs: Long, windowStartMs: Long, deadlineMs: Long): Long =
        fireAtMs.coerceIn(windowStartMs, deadlineMs)

    /**
     * Whether an HR trigger may move the alarm earlier. Only inside the window, once per schedule (the key is
     * persisted, so a restarted process cannot advance it again), and never against a still wrist.
     */
    fun mayAdvance(phase: Phase, motion: Motion, alreadyAdvanced: Boolean): Boolean =
        phase == Phase.WINDOW && !alreadyAdvanced && motion != Motion.VETO

    sealed interface Step {
        /** Nothing to do: outside the window, or the detector did not fire. */
        data object Quiet : Step
        /** Move the alarm to [atMs], which is inside the window and never after the deadline. */
        data class Advance(val atMs: Long, val riseBpm: Int, val motion: Motion) : Step
        /** The detector fired but the move is refused: a still wrist, or this schedule already moved. */
        data class Declined(val motion: Motion, val alreadyAdvanced: Boolean) : Step
    }

    /**
     * One live-HR sample. Pre-window samples only teach the trough; in the window a detector fire asks [motion] (read
     * only then) and either advances or is declined. A motion veto re-arms the detector, so a later stir can still
     * wake early; the deadline stands either way.
     */
    suspend fun onSample(
        s: SmartAlarmSchedule,
        nowMs: Long,
        bpm: Int,
        watcher: SleepWindowWatcher,
        alreadyAdvanced: Boolean,
        motion: suspend () -> Motion,
    ): Step {
        when (phase(s, nowMs)) {
            Phase.PRE_WINDOW -> { watcher.observe(bpm); return Step.Quiet }
            Phase.WINDOW -> Unit
            else -> return Step.Quiet
        }
        if (!watcher.shouldWake(bpm)) return Step.Quiet
        if (alreadyAdvanced) return Step.Declined(Motion.UNKNOWN, alreadyAdvanced = true)
        val m = motion()
        if (!mayAdvance(Phase.WINDOW, m, alreadyAdvanced = false)) {
            watcher.rearm()
            return Step.Declined(m, alreadyAdvanced = false)
        }
        return Step.Advance(clampAdvance(nowMs, s.windowStartMs, s.deadlineMs), bpm - (watcher.trough ?: bpm), m)
    }

    /**
     * Whether a fired alarm rings. Unknown schedules (deadline 0) ring: a missed alarm is worse than a repeat.
     * A schedule that already rang does not ring again, and a fire long before its window is a stale broadcast.
     */
    fun fireVerdict(nowMs: Long, windowStartMs: Long, deadlineMs: Long, lastFiredDeadlineMs: Long): FireVerdict = when {
        deadlineMs <= 0L -> FireVerdict.RING
        deadlineMs == lastFiredDeadlineMs -> FireVerdict.DUPLICATE
        nowMs < windowStartMs - CLOCK_SLOP_MS -> FireVerdict.STALE
        else -> FireVerdict.RING
    }

    /**
     * Motion over `[fromSec, toSec)` through [WakeMotionRefinement]'s own gates, called read-only. Walking or posture
     * bursts confirm a stirring wearer; a dense, perfectly still wrist vetoes an HR-only rise (the hot-but-asleep
     * case that file documents). A sparse stream, which every WHOOP 4.0 night is, says nothing.
     */
    fun motion(fromSec: Long, toSec: Long, grav: List<GravitySample>, steps: List<StepSample>): Motion {
        if (!WakeMotionRefinement.isMotionDense(fromSec, toSec, grav, steps)) return Motion.UNKNOWN
        val mins = WakeMotionRefinement.minutes(fromSec, toSec)
        if (WakeMotionRefinement.hasLocomotion(mins, WakeMotionRefinement.walkClassTicksPerMinute(steps))) return Motion.CONFIRM
        val bursts = WakeMotionRefinement.stableBurstMinutes(mins, WakeMotionRefinement.bucketByMinute(grav) { it.ts })
        return if (bursts != null && bursts.isEmpty()) Motion.VETO else Motion.CONFIRM
    }
}
