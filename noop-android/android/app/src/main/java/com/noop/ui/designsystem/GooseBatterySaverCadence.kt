package com.noop.ui.designsystem

import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondWorldEngine

/**
 * How the goose and the Pond pace themselves under Battery Saver. Pure; the protected twin files each read it at
 * the one gate they already have. Reduced motion is decided before this and is unchanged.
 *
 * - The twin's shutter (its loop frames) runs as it does for `HONK_JUMP`: a tap's burst still plays, then it stops
 *   and the goose holds frame 0, its still pose. The idle life pulse (blink and bob every `IDLE_LIFE_TICK_MS`,
 *   1.6 s, the slowest cadence the twin has) keeps running, so the goose stays on screen and alive, only slower.
 * - The Pond world steps once a second instead of five times.
 */
internal object GooseBatterySaverCadence {
    const val POND_TICK_PERIOD_SAVER_MS: Long = 1_000L

    /** The loop the twin's shutter runs: the plan's own loop, or under Battery Saver the burst-then-stop loop. */
    fun twinShutterLoop(planLoop: CoreLoopId, batterySaver: Boolean): CoreLoopId =
        if (batterySaver) CoreLoopId.HONK_JUMP else planLoop

    /** True when the shutter, having played any burst, leaves the goose on frame 0. */
    fun holdsTwinStill(batterySaver: Boolean): Boolean = batterySaver

    /** The Pond world's step period. */
    fun pondTickPeriodMs(batterySaver: Boolean): Long =
        if (batterySaver) POND_TICK_PERIOD_SAVER_MS else GoosePondWorldEngine.WORLD_TICK_PERIOD_MS
}
