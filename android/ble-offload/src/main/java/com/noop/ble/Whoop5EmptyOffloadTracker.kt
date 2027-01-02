package com.noop.ble

/**
 * Consecutive empty 5/MG offload tracker (#580). Module-internal in `:ble-offload` (`RC-H4 Wave 2`).
 */
internal class Whoop5EmptyOffloadTracker(
    private val quietThreshold: Int = 2,
) {
    var consecutiveEmpty = 0
        private set

    var historyEmpty = false
        private set

    fun recordOffload(bankedRecords: Boolean): Boolean {
        if (bankedRecords) {
            consecutiveEmpty = 0
            historyEmpty = false
            return false
        }
        consecutiveEmpty++
        if (!historyEmpty && consecutiveEmpty >= quietThreshold) {
            historyEmpty = true
            return true
        }
        return false
    }

    fun reset() {
        consecutiveEmpty = 0
        historyEmpty = false
    }
}
