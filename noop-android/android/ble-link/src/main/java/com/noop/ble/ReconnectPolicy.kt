package com.noop.ble

/** What the client's disconnect path should do next (wo-reconnect-policy). Module-internal in `:ble-link`. */
internal enum class ReconnectAction {
    DIRECT,
    RESCAN,
}

internal enum class ReconnectBond {
    STALE,
    KNOWN,
    UNKNOWN,
}

internal data class ReconnectDecision(
    val action: ReconnectAction,
    val delayMs: Long,
    val countsAttempt: Boolean,
    val passive: Boolean = false,
)

internal object ReconnectPolicy {
    const val FIXED_DELAY_MS = 3_000L
    const val GATT_CONN_TIMEOUT = 8
    const val DEFAULT_PASSIVE_THRESHOLD = 3
    /** T2-6: For `status == 8` (supervision timeout / out-of-range) when not ACL-held, allow
     *  1 fast direct attempt (attempt 1 -> 3s direct) then escalate straight to passive
     *  `autoConnect=true` from attempt 2 onward instead of 3 direct radio bursts. */
    const val TIMEOUT_PASSIVE_THRESHOLD = 2

    fun passiveThresholdFor(status: Int): Int =
        if (status == GATT_CONN_TIMEOUT) TIMEOUT_PASSIVE_THRESHOLD else DEFAULT_PASSIVE_THRESHOLD

    fun decide(
        status: Int,
        bond: ReconnectBond,
        @Suppress("UNUSED_PARAMETER") silenceMs: Long,
        attempt: Int,
        aclHeld: Boolean = false,
    ): ReconnectDecision {
        val nextAttempt = attempt.coerceAtLeast(0) + 1
        return when (bond) {
            ReconnectBond.STALE ->
                ReconnectDecision(ReconnectAction.RESCAN, FIXED_DELAY_MS, countsAttempt = false, passive = false)
            ReconnectBond.KNOWN ->
                ReconnectDecision(
                    action = ReconnectAction.DIRECT,
                    delayMs = ReconnectBackoff.nextDelayMs(nextAttempt),
                    countsAttempt = true,
                    passive = !aclHeld && nextAttempt >= passiveThresholdFor(status),
                )
            ReconnectBond.UNKNOWN ->
                ReconnectDecision(
                    action = ReconnectAction.RESCAN,
                    delayMs = ReconnectBackoff.nextDelayMs(nextAttempt),
                    countsAttempt = true,
                    passive = false,
                )
        }
    }
}
