package com.noop.ui.designsystem

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import com.noop.domain.ChartHapticKind
import com.noop.domain.HapticTickPolicy
import com.noop.domain.ScrubArbiter
import com.noop.ui.HapticPrefs
import kotlin.math.floor
import kotlin.math.hypot

/*
 * How a GoosePlot scrub feels under the finger. Every field is off by default: a plot that sets no [ScrubFeel] scrubs,
 * steps and stays silent exactly as GoosePlot always has. The two day charts (the strain week and the Day timeline's day
 * profile) set it, so they feel as the chart engine they used to draw with felt.
 */

/**
 * Where TalkBack's Previous ([direction] -1) or Next (+1) time moves the cursor from [fraction] (null: none yet).
 * GoosePlot's own step is 5 % of the domain from the cursor, or from the middle. With [ScrubFeel.slotSteps] it is the
 * middle of the neighbouring slot, clamped to the first and last; from no cursor, Previous goes to the last slot and
 * Next to the first, as the old chart stepped.
 */
internal fun scrubStep(fraction: Double?, direction: Int, feel: ScrubFeel): Double {
    val slots = feel.slots
    if (!feel.slotSteps || slots <= 0) return (fraction ?: .5) + direction * .05
    val from = fraction?.let { scrubSlot(it, slots) }
    val to = if (from == null) (if (direction < 0) slots - 1 else 0) else from + direction
    return (to.coerceIn(0, slots - 1) + .5) / slots
}

/**
 * Whether a tap at [fraction] of the domain unpins rather than pins: with [ScrubFeel.tapAgainUnpins] and slots, when it
 * lands in the slot of the pinned cursor at [pinnedFraction] (null: nothing is pinned).
 */
internal fun scrubTapUnpins(feel: ScrubFeel, fraction: Double, pinnedFraction: Double?): Boolean {
    if (!feel.tapAgainUnpins || pinnedFraction == null) return false
    val tapped = scrubSlot(fraction, feel.slots) ?: return false
    return tapped == scrubSlot(pinnedFraction, feel.slots)
}

/** How long a still finger is held before [ScrubFeel.holdToScrub] starts the scrub (the old chart's 140 ms). */
internal const val SCRUB_HOLD_MS: Long = ScrubArbiter.HOLD_ENGAGE_MS

/** What a finger that has moved from where it went down does to a scrub that has not started yet. */
internal enum class ScrubEngage { Wait, Scrub, Leave }

/**
 * The engage rule for a finger [dx], [dy] px (absolute) from where it went down, with [slop] the touch slop. GoosePlot's
 * own: wait inside the slop, then scrub if the move is more sideways than upright, else leave the finger to the page.
 * With [ScrubFeel.holdToScrub], the old chart's: scrub once the move is past half the slop sideways and 1.25 times more
 * sideways than upright; leave once it is past the slop upright (the page scrolls); otherwise wait.
 */
internal fun scrubEngage(dx: Float, dy: Float, slop: Float, feel: ScrubFeel): ScrubEngage = when {
    !feel.holdToScrub -> when {
        hypot(dx, dy) <= slop -> ScrubEngage.Wait
        dx > dy -> ScrubEngage.Scrub
        else -> ScrubEngage.Leave
    }
    dx > slop * ScrubArbiter.HORIZONTAL_SLOP_FACTOR && dx > ScrubArbiter.HORIZONTAL_AXIS_RATIO * dy -> ScrubEngage.Scrub
    dy > slop -> ScrubEngage.Leave
    else -> ScrubEngage.Wait
}

/** Whether a finger [dx], [dy] px from where it went down still counts as held: within half the slop both ways. */
internal fun scrubStillHeld(dx: Float, dy: Float, slop: Float): Boolean =
    dx <= slop * ScrubArbiter.HORIZONTAL_SLOP_FACTOR && dy <= slop * ScrubArbiter.HORIZONTAL_SLOP_FACTOR

/** The slot [fraction] of the domain falls in, of [slots] even slots (the last holds the domain's end); null without slots. */
internal fun scrubSlot(fraction: Double, slots: Int): Int? =
    if (slots <= 0 || fraction.isNaN()) null else floor(fraction * slots).toInt().coerceIn(0, slots - 1)

/**
 * Whether slot [slot] of [slots] over [domain] holds a finite reading of [samples]: a sample at or after the slot's start
 * and before its end (the last slot's end, the domain's end, included).
 */
internal fun slotHasReading(samples: List<PlotSpec.Sample>, slot: Int, slots: Int, domain: LongRange): Boolean {
    if (slots <= 0 || slot !in 0 until slots) return false
    val span = domain.last.toDouble() - domain.first
    val start = domain.first + span * slot / slots
    val end = domain.first + span * (slot + 1) / slots
    val last = slot == slots - 1
    return samples.any { s -> s.value?.isFinite() == true && s.epochMs >= start && (s.epochMs < end || (last && s.epochMs <= end)) }
}

/**
 * Plays a plot's scrub haptics: on every scrub the slot the needle stood on and the slot it moves to go through the old
 * chart's [HapticTickPolicy] (a tick per new slot with a reading, firm on a pin and at either end, at most one per 28 ms).
 * [allowed] reads the user's setting; [clock] is the uptime the 28 ms are counted on.
 */
internal class ScrubTicker(
    private val haptic: HapticFeedback,
    private val allowed: () -> Boolean,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private var lastTickMs = 0L

    /**
     * A scrub of [spec] to [fraction] of its domain (null: the cursor cleared); [pin] when a tap pinned it. [shown] is
     * where the plot's needle stood before this scrub (its finger or its pinned cursor, as a fraction of the domain;
     * null: no needle), so a pin the screen cleared (Back, Clear, a new dataset) is no previous slot. A slot counts as
     * read when the series its first lane reads has a reading there. Without [ScrubFeel.haptics], or with [play] false
     * (a TalkBack step), nothing is played.
     */
    fun scrub(spec: CompositePlotSpec, fraction: Double?, pin: Boolean, shown: Double?, play: Boolean = true) {
        val feel = spec.scrubFeel
        val previous = shown?.let { scrubSlot(it, feel.slots) }
        val next = fraction?.let { scrubSlot(it, feel.slots) }
        if (!feel.haptics || !play) return
        val read = spec.lanes.firstOrNull()?.let { lane -> lane.series.getOrNull(lane.readSeries) ?: lane.series.firstOrNull() }?.samples.orEmpty()
        val now = clock()
        val kind = HapticTickPolicy.decide(
            prevIndex = previous,
            nextIndex = next,
            totalCount = feel.slots,
            isGap = next == null || !slotHasReading(read, next, feel.slots, spec.domain),
            isPinEvent = pin,
            meaningfulTransition = true,
            nowMs = now,
            lastTickMs = lastTickMs,
            hapticsEnabled = allowed(),
        )
        when (kind) {
            ChartHapticKind.TICK -> haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            ChartHapticKind.FIRM -> haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            ChartHapticKind.NONE -> return
        }
        lastTickMs = now
    }
}

/** One plot's [ScrubTicker], reading the user's live-session haptics setting each time it would play. */
@Composable
internal fun rememberScrubTicker(): ScrubTicker {
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    return remember(haptic, context) { ScrubTicker(haptic, { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }) }
}
