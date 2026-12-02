package com.noop.ble.offload

import java.util.concurrent.atomic.AtomicLong

/**
 * An END offer and its post-commit wait share one process-unique receipt.
 * Module-internal in `:ble-offload` (`RC-H4 Wave 2`).
 */
internal object HistoryCoreEndProof {
    private val handles = AtomicLong()

    fun nextHandle(): Long = handles.incrementAndGet().also { check(it > 0) }

    fun confirm(attempt: Long, offer: (Long) -> Boolean, await: (Long, Long) -> Boolean): Boolean {
        val receipt = nextHandle()
        return offer(receipt) && await(attempt, receipt)
    }
}
