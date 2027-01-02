package com.noop.ble.clock

/**
 * Monotonic elapsed-time clock for BLE deadlines, retry windows, and watchdogs.
 *
 * Distinct from wall/epoch civil time: Android production binds `SystemClock::elapsedRealtime`
 * at the composition root, while JVM/Robolectric tests supply deterministic fakes.
 */
public fun interface LinkClock {
    public fun elapsedMillis(): Long
}
