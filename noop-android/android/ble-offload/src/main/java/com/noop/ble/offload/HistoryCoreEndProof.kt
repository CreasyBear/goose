package com.noop.ble.offload

import java.util.concurrent.atomic.AtomicLong

/** The numbers of the syncs in the core. No two are the same in one process. */
internal object HistoryCoreEndProof {
    private val handles = AtomicLong()

    fun nextHandle(): Long = handles.incrementAndGet().also { check(it > 0) }
}
