package com.noop.ble.offload

/**
 * Tri-state empirical latch answering whether a strap firmware actually serves stored history.
 */
enum class HistoryServedVerdict(val wireName: String) {
    UNKNOWN("unknown"),
    YES("yes"),
    NO("no"),
    ;

    companion object {
        fun fromWireName(name: String?): HistoryServedVerdict =
            entries.firstOrNull { it.wireName == name } ?: UNKNOWN
    }
}

data class HistoryServedLatchState(
    val deviceKey: String,
    val firmware: String,
    val verdict: HistoryServedVerdict,
    val sinceMs: Long?,
    val qualifyingAttempts: Int,
)

/**
 * Pure reducer for the per-`(deviceKey, firmware)` `history_served` latch:
 * - Transitions to `NO` ONLY after 3 consecutive qualifying attempts (`no_start`, or
 *   `recordsDecoded == 0 && backlogPagesBefore > 6`) with live HR seen and a structured range,
 *   stamping `sinceMs`.
 * - Clears immediately to `YES` on any attempt that decodes >= 1 record.
 * - Resets to `UNKNOWN` whenever the firmware string changes.
 */
object HistoryServedLatch {
    const val NO_THRESHOLD = 3
    const val COMPLETE_FLOOR_PAGES = 6L

    fun isQualifyingNoAttempt(
        end: OffloadEnd,
        recordsDecoded: Int,
        backlogPagesBefore: Long?,
        liveHrSeen: Boolean,
        rangeBeforeStructured: Boolean,
    ): Boolean {
        if (end == OffloadEnd.HEAD_DEFERRED || !liveHrSeen || !rangeBeforeStructured) return false
        if (recordsDecoded != 0 || backlogPagesBefore == null || backlogPagesBefore <= COMPLETE_FLOOR_PAGES) return false
        if (end == OffloadEnd.ABORTED || end == OffloadEnd.LINK_LOST || end == OffloadEnd.STORE_FAILURE || end == OffloadEnd.ORPHANED) {
            return false
        }
        return true
    }

    fun evaluate(
        previous: HistoryServedLatchState?,
        deviceKey: String,
        firmware: String,
        attemptEndedAtMs: Long,
        end: OffloadEnd,
        recordsDecoded: Int,
        backlogPagesBefore: Long?,
        liveHrSeen: Boolean,
        rangeBeforeStructured: Boolean,
    ): HistoryServedLatchState {
        val base = if (previous != null && previous.deviceKey == deviceKey && previous.firmware == firmware) {
            previous
        } else {
            HistoryServedLatchState(
                deviceKey = deviceKey,
                firmware = firmware,
                verdict = HistoryServedVerdict.UNKNOWN,
                sinceMs = null,
                qualifyingAttempts = 0,
            )
        }

        if (end == OffloadEnd.HEAD_DEFERRED) return base
        if (recordsDecoded > 0) {
            return base.copy(
                verdict = HistoryServedVerdict.YES,
                sinceMs = attemptEndedAtMs,
                qualifyingAttempts = 0,
            )
        }

        if (firmware.isBlank() || firmware == "unknown" ||
            !isQualifyingNoAttempt(end, recordsDecoded, backlogPagesBefore, liveHrSeen, rangeBeforeStructured)
        ) {
            return base.copy(qualifyingAttempts = 0)
        }

        val nextCount = base.qualifyingAttempts.coerceIn(0, NO_THRESHOLD - 1) + 1
        return if (nextCount >= NO_THRESHOLD) {
            val latchedSince = if (base.verdict == HistoryServedVerdict.NO) {
                base.sinceMs ?: attemptEndedAtMs
            } else {
                attemptEndedAtMs
            }
            base.copy(
                verdict = HistoryServedVerdict.NO,
                sinceMs = latchedSince,
                qualifyingAttempts = nextCount,
            )
        } else {
            base.copy(qualifyingAttempts = nextCount)
        }
    }
}
