package com.noop.ui.biohack

import com.noop.biohack.MetabolicDayLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes read-modify-write mutations against [MetabolicDayLog] through [mutex] so concurrent
 * confounder, electrolyte, and meal-timing updates never clobber each other.
 */
internal suspend fun applySerializedMetabolicMutation(
    mutex: Mutex,
    readLatest: suspend () -> MetabolicDayLog,
    writeUpdated: suspend (MetabolicDayLog) -> Unit,
    transform: (MetabolicDayLog) -> MetabolicDayLog,
): MetabolicDayLog = mutex.withLock {
    val current = readLatest()
    val updated = transform(current)
    writeUpdated(updated)
    updated
}
