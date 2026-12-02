package com.noop.ble.link

import com.noop.ble.clock.LinkClock

/**
 * Module-internal discovery and liveness timing coordinator in `:ble-link`.
 *
 * Uses [LinkClock] exclusively for monotonic intervals so wall-clock jumps cannot distort
 * link discovery or keep-alive deadlines.
 */
internal class LinkDiscovery(
    private val clock: LinkClock,
) {
    var lastConnectedElapsedMs: Long = 0L
        private set

    var lastInboundElapsedMs: Long = 0L
        private set

    fun noteConnected() {
        val now = clock.elapsedMillis()
        lastConnectedElapsedMs = now
        lastInboundElapsedMs = now
    }

    fun noteInbound() {
        lastInboundElapsedMs = clock.elapsedMillis()
    }

    fun silenceMillis(): Long {
        val last = lastInboundElapsedMs
        return if (last == 0L) 0L else (clock.elapsedMillis() - last).coerceAtLeast(0L)
    }

    fun reset() {
        lastConnectedElapsedMs = 0L
        lastInboundElapsedMs = 0L
    }
}
