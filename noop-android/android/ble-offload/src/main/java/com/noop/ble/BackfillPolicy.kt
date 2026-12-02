package com.noop.ble

import kotlin.math.min
import kotlin.math.pow

/**
 * What prompted a historical-offload attempt. Public in `:ble-offload` because it is part of
 * [WhoopBleClient.requestSync].
 */
enum class BackfillTrigger {
    PERIODIC,
    CONNECT,
    FOREGROUND,
    MANUAL,
    STRAP,
    AUTO_CONTINUE,
}

/**
 * Pure rate-limiter for historical-offload kicks. Module-internal in `:ble-offload` (`RC-H4 Wave 2`).
 */
internal object BackfillPolicy {
    const val PERIODIC_FLOOR_SECONDS = 900.0
    const val EVENT_FLOOR_SECONDS = 90.0
    const val FOREGROUND_FLOOR_SECONDS = 600.0
    const val EMPTY_BACKOFF_THRESHOLD = 3
    const val MAX_EMPTY_BACKOFF = 4.0

    fun shouldRun(
        trigger: BackfillTrigger,
        nowSeconds: Double,
        lastBackfillAtSeconds: Double?,
        emptyStreak: Int = 0,
        clockUntrusted: Boolean = false,
    ): Boolean {
        val last = lastBackfillAtSeconds ?: return true
        val elapsed = nowSeconds - last
        val backoff: Double = if (emptyStreak >= EMPTY_BACKOFF_THRESHOLD) {
            min(2.0.pow((emptyStreak - EMPTY_BACKOFF_THRESHOLD + 1).toDouble()), MAX_EMPTY_BACKOFF)
        } else {
            1.0
        }
        return when (trigger) {
            BackfillTrigger.MANUAL, BackfillTrigger.AUTO_CONTINUE -> true
            BackfillTrigger.CONNECT -> elapsed >= EVENT_FLOOR_SECONDS
            BackfillTrigger.FOREGROUND -> elapsed >= FOREGROUND_FLOOR_SECONDS
            BackfillTrigger.STRAP -> !clockUntrusted && elapsed >= EVENT_FLOOR_SECONDS * backoff
            BackfillTrigger.PERIODIC -> !clockUntrusted && elapsed >= PERIODIC_FLOOR_SECONDS * backoff
        }
    }
}
