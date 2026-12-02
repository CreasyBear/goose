package com.noop.ble

/**
 * #971: paces the WHOOP 4.0 bond-handshake watchdog (#50). Module-internal in `:ble-link` (`RC-H4 Wave 2`).
 */
internal class BondWatchdogBackoff(
    private val baseWindowMs: Long = 7_000L,
    private val stepMs: Long = 3_000L,
    private val maxWindowMs: Long = 16_000L,
    private val giveUpThreshold: Int = 4,
) {
    var consecutiveBounces = 0
        private set

    var attributableBounces = 0
        private set

    var gaveUp = false
        private set

    fun currentWindowMs(): Long = windowMsForAttempt(consecutiveBounces)

    fun windowMsForAttempt(priorBounces: Int): Long {
        val n = priorBounces.coerceAtLeast(0)
        val window = baseWindowMs + stepMs * n
        return window.coerceAtMost(maxWindowMs)
    }

    fun recordBounce(attributable: Boolean): Boolean {
        consecutiveBounces += 1
        if (!attributable) return false
        attributableBounces += 1
        if (!gaveUp && attributableBounces >= giveUpThreshold) {
            gaveUp = true
            return true
        }
        return false
    }

    fun shouldGiveUp(): Boolean = gaveUp

    val unattributableBounces: Int get() = consecutiveBounces - attributableBounces

    fun shouldStopBouncingWithoutCommandChannel(): Boolean = unattributableBounces >= giveUpThreshold

    fun reset() {
        consecutiveBounces = 0
        attributableBounces = 0
        gaveUp = false
    }
}
