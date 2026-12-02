package com.noop.ble.offload

import com.noop.protocol.DataRangeReply

/**
 * Detects whether another BLE central (e.g. the official app) advanced the strap's `trimPage`
 * between two Goose offload attempts while Goose itself sent zero ACK 23 frames.
 *
 * Wrap-aware arithmetic: `(currentTrim - previousTrim) mod capacityPages`.
 * Fails closed (`null`) if Goose sent ACKs, either range is missing/heuristic/ring-faulted,
 * capacity changed, or either pointer is out of bounds.
 */
object ExternalTrimDetector {

    fun detectDeltaPages(
        previousRangeAfter: RangeSnapshot?,
        previousRangeBefore: RangeSnapshot?,
        currentRangeBefore: RangeSnapshot?,
        acksSentSincePrevious: Int,
    ): Long? {
        val baseline = previousRangeAfter?.takeIf { it.isValidStructuredRing() }
            ?: previousRangeBefore?.takeIf { it.isValidStructuredRing() }
            ?: return null
        val current = currentRangeBefore?.takeIf { it.isValidStructuredRing() } ?: return null
        return detectDeltaPages(
            previousTrimPage = baseline.trimPage!!,
            previousCapacityPages = baseline.capacityPages!!,
            currentTrimPage = current.trimPage!!,
            currentCapacityPages = current.capacityPages!!,
            acksSentSincePrevious = acksSentSincePrevious,
        )
    }

    fun detectDeltaPages(
        previousRange: DataRangeReply.Result.Structured?,
        currentRangeBefore: DataRangeReply.Result.Structured?,
        acksSentSincePrevious: Int,
    ): Long? {
        if (previousRange == null || currentRangeBefore == null) return null
        if (previousRange.ringFault != null || currentRangeBefore.ringFault != null) return null
        return detectDeltaPages(
            previousTrimPage = previousRange.trimPage,
            previousCapacityPages = previousRange.capacityPages,
            currentTrimPage = currentRangeBefore.trimPage,
            currentCapacityPages = currentRangeBefore.capacityPages,
            acksSentSincePrevious = acksSentSincePrevious,
        )
    }

    fun detectDeltaPages(
        previousTrimPage: Long,
        previousCapacityPages: Long,
        currentTrimPage: Long,
        currentCapacityPages: Long,
        acksSentSincePrevious: Int,
    ): Long? {
        if (acksSentSincePrevious != 0) return null
        if (previousCapacityPages <= 0L || previousCapacityPages != currentCapacityPages) return null
        val cap = currentCapacityPages
        if (previousTrimPage < 0L || currentTrimPage < 0L || previousTrimPage >= cap || currentTrimPage >= cap) {
            return null
        }
        return if (currentTrimPage >= previousTrimPage) {
            currentTrimPage - previousTrimPage
        } else {
            (cap - previousTrimPage) + currentTrimPage
        }
    }
}
