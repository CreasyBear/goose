package com.noop.ble

import com.noop.ble.gatt.GattQueue

/**
 * When a notify subscribe may be retried, when the 5/MG connect handshake may be called done, and what a
 * link whose handshake never finished is worth. Module-internal in `:ble-link` (`RC-H4 Wave 2`).
 */
internal object CccdDrainPolicy {
    const val MAX_RETRIES_PER_CHARACTERISTIC = 8
    const val BASE_RETRY_DELAY_MS = 60L
    const val MAX_ESCALATION_STEPS = 8
    const val WRITE_TIMEOUT_MS = GattQueue.TIMEOUT_MS

    fun mayRetry(attemptsSoFar: Int): Boolean = attemptsSoFar < MAX_RETRIES_PER_CHARACTERISTIC

    fun retryDelayMs(attemptsSoFar: Int): Long =
        BASE_RETRY_DELAY_MS * minOf(maxOf(attemptsSoFar, 1), MAX_ESCALATION_STEPS)

    fun handshakeMayComplete(confirmedNotifyChars: Int): Boolean = confirmedNotifyChars > 0

    enum class Recovery {
        REDRAIN,
        BOUNCE,
        GIVE_UP,
    }

    fun recovery(attemptsSoFar: Int): Recovery = when (attemptsSoFar) {
        0 -> Recovery.REDRAIN
        1 -> Recovery.BOUNCE
        else -> Recovery.GIVE_UP
    }

    fun countsTowardEmptyStreak(confirmedNotifyChars: Int, totalNotifyChars: Int): Boolean =
        confirmedNotifyChars >= totalNotifyChars

    fun noConfirmedChannelsLine(totalNotifyChars: Int): String =
        "WHOOP 5/MG: none of the $totalNotifyChars notify channels confirmed — not declaring the connect " +
            "handshake done, because a historical offload has nowhere to arrive. The keep-alive will " +
            "re-subscribe, then rebuild the link."

    fun writeTimedOutLine(uuid: String): String =
        "writeDescriptor for $uuid was accepted but never completed within ${WRITE_TIMEOUT_MS}ms — " +
            "retiring this GATT before retry"

    fun emptyOffloadNotChargedLine(confirmedNotifyChars: Int, totalNotifyChars: Int): String =
        "Backfill: the offload was empty, but only $confirmedNotifyChars of $totalNotifyChars notify " +
            "channels were subscribed on this link — not counting it toward the empty-offload streak, " +
            "since the emptiness is as likely ours as the strap's."
}
