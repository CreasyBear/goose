package com.noop.ble

/**
 * Consecutive console-only offload tracker. Module-internal in `:ble-offload` (`RC-H4 Wave 2`).
 */
internal class EmptySyncTracker(
    private val threshold: Int = 3,
) {
    var consecutiveEmptySyncs = 0
        private set

    fun recordCompletedSync(bankedSensorRecords: Boolean, consoleOnly: Boolean, strapOffWrist: Boolean = false): Boolean {
        if (!consoleOnly || bankedSensorRecords) {
            consecutiveEmptySyncs = 0
            return false
        }
        if (strapOffWrist) return consecutiveEmptySyncs >= threshold
        consecutiveEmptySyncs += 1
        return consecutiveEmptySyncs >= threshold
    }
}
