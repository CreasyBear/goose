package com.noop.ble.offload

import com.noop.ble.BackfillPolicy
import com.noop.ble.BackfillTrigger
import com.noop.ble.EmptySyncTracker
import com.noop.ble.Whoop5EmptyOffloadTracker
import com.noop.ble.clock.LinkClock

/**
 * When history is asked for, and how often in a row it came to nothing. What happens within a sync is the core's (`HistorySync` in
 * `:app` hands it the frames and passes its answers on).
 */
interface HistoryController {
    val consecutiveEmptySyncs: Int
    val whoop5ConsecutiveEmpty: Int
    val whoop5HistoryEmpty: Boolean

    fun shouldRunBackfill(
        trigger: BackfillTrigger,
        nowSeconds: Double,
        lastBackfillAtSeconds: Double?,
        emptyStreak: Int = 0,
        clockUntrusted: Boolean = false,
    ): Boolean

    fun recordCompletedSync(
        bankedSensorRecords: Boolean,
        consoleOnly: Boolean,
        strapOffWrist: Boolean = false,
    ): Boolean

    fun recordWhoop5Offload(bankedRecords: Boolean): Boolean
    fun resetWhoop5EmptyOffload()

    companion object {
        const val PERIODIC_FLOOR_SECONDS = BackfillPolicy.PERIODIC_FLOOR_SECONDS
        const val EVENT_FLOOR_SECONDS = BackfillPolicy.EVENT_FLOOR_SECONDS
        const val EMPTY_BACKOFF_THRESHOLD = BackfillPolicy.EMPTY_BACKOFF_THRESHOLD
        const val MAX_EMPTY_BACKOFF = BackfillPolicy.MAX_EMPTY_BACKOFF

        fun create(
            clock: LinkClock,
            emptySyncThreshold: Int = 3,
            whoop5QuietThreshold: Int = 2,
        ): HistoryController = DefaultHistoryController(clock, emptySyncThreshold, whoop5QuietThreshold)

        fun shouldRunBackfill(
            trigger: BackfillTrigger,
            nowSeconds: Double,
            lastBackfillAtSeconds: Double?,
            emptyStreak: Int = 0,
            clockUntrusted: Boolean = false,
        ): Boolean = BackfillPolicy.shouldRun(trigger, nowSeconds, lastBackfillAtSeconds, emptyStreak, clockUntrusted)

        fun nextNativeHandle(): Long = HistoryCoreEndProof.nextHandle()
    }
}

private class DefaultHistoryController(
    @Suppress("unused") private val clock: LinkClock,
    emptySyncThreshold: Int,
    whoop5QuietThreshold: Int,
) : HistoryController {
    private val lock = Any()
    private val emptySync = EmptySyncTracker(emptySyncThreshold)
    private val whoop5Empty = Whoop5EmptyOffloadTracker(whoop5QuietThreshold)

    override val consecutiveEmptySyncs: Int
        get() = synchronized(lock) { emptySync.consecutiveEmptySyncs }

    override val whoop5ConsecutiveEmpty: Int
        get() = synchronized(lock) { whoop5Empty.consecutiveEmpty }

    override val whoop5HistoryEmpty: Boolean
        get() = synchronized(lock) { whoop5Empty.historyEmpty }

    override fun shouldRunBackfill(
        trigger: BackfillTrigger,
        nowSeconds: Double,
        lastBackfillAtSeconds: Double?,
        emptyStreak: Int,
        clockUntrusted: Boolean,
    ): Boolean = BackfillPolicy.shouldRun(trigger, nowSeconds, lastBackfillAtSeconds, emptyStreak, clockUntrusted)

    override fun recordCompletedSync(
        bankedSensorRecords: Boolean,
        consoleOnly: Boolean,
        strapOffWrist: Boolean,
    ): Boolean = synchronized(lock) {
        emptySync.recordCompletedSync(bankedSensorRecords, consoleOnly, strapOffWrist)
    }

    override fun recordWhoop5Offload(bankedRecords: Boolean): Boolean = synchronized(lock) {
        whoop5Empty.recordOffload(bankedRecords)
    }

    override fun resetWhoop5EmptyOffload() = synchronized(lock) { whoop5Empty.reset() }
}
