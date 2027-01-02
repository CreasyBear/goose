package com.noop.ble

import com.noop.core.CoreLiveStore
import com.noop.core.LiveRows
import com.noop.core.LiveWaiting
import com.noop.core.StrapReadings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The readings of a heart-rate strap or a band on their way to the store. Their source has emptied its buffer and may
 * have been stopped, so this is the only place that still has them. It keeps each batch, with its own times and its own
 * device, and offers it again until the store takes it. Batches are stored in the order they came. From the moment a
 * reading comes it stands on the disk too ([keep]), for the next start of the app ([offerLeft]).
 */
internal class SourceReadings(
    private val insert: suspend (StrapReadings) -> LiveRows,
    private val log: (String) -> Unit,
    private val retryMs: Long = 30_000L,
    private val waiting: LiveWaiting? = null,
) {
    private val inOrder = Mutex()

    /** Held while the store is asked. Whoever deletes the data of a device holds it too ([deleting]). */
    private val asking = Mutex()

    /** Guarded by asking. Memory-only readings use the monotonic arrival clock. */
    private val deletedAt = mutableMapOf<String, LiveWaiting.Cutoff>()
    private var lastFailureLogMs = 0L

    /** Writes a reading down as it comes, before its batch is full. */
    fun keep(batch: StrapReadings) { waiting?.let { CoreLiveStore.keep(batch, it) } }

    /** Offers what an earlier start of the app left. False when some of it waits still. */
    suspend fun offerLeft(ask: suspend (op: String, args: org.json.JSONObject) -> Boolean): Boolean =
        asking.withLock { waiting?.offerLeft(ask) ?: true }

    /** Keep arrivals flowing while the registry is deciding. A thrown call changes no cutoff. */
    suspend fun <T> deleting(ids: Set<String>, erasure: LiveWaiting.Erasure? = null, delete: suspend () -> T): T = asking.withLock {
        val boundary = waiting?.boundary()
        val cutoff = boundary?.first ?: LiveWaiting.Cutoff(0L, System.nanoTime())
        val drop = boundary?.let { waiting?.prepareDrop(it.second, ids::contains) }
        fun retire() { for (id in ids) deletedAt[id] = cutoff }
        LiveWaiting.Erasure.during(erasure, drop, ::retire, delete)
    }

    private suspend fun ask(batch: StrapReadings): LiveRows {
        val deleted = deletedAt[batch.deviceId] ?: return insert(batch)
        // A reading constructed before rotation may only have entered the queue afterwards.
        val later = batch.readings.filter { row ->
            row.kept?.let { it.generation >= deleted.generation } ?: (row.cameNs - deleted.timeNs > 0)
        }
        return when (later.size) {
            0 -> LiveRows(emptyMap(), emptyMap())
            batch.readings.size -> insert(batch)
            else -> insert(StrapReadings(batch.deviceId, batch.family, batch.connected, later))
        }
    }

    /** Returns once [batch] is stored, however long the store refuses it. */
    suspend fun store(batch: StrapReadings): LiveRows = inOrder.withLock {
        var refusals = 0
        var stored: LiveRows? = null
        while (stored == null) {
            stored = try {
                asking.withLock { ask(batch) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                refusals++
                val nowMs = System.currentTimeMillis()
                if (shouldEmitLiveInsertFailure(lastFailureLogMs, nowMs)) {
                    lastFailureLogMs = nowMs
                    log(liveInsertFailedLine(
                        transport = "standard-hr",
                        throwableName = t.javaClass.simpleName,
                        message = t.message,
                        hrFrames = batch.readings.size,
                        rrFrames = batch.beats,
                        consecutiveFailures = refusals,
                    ))
                }
                delay(retryMs)
                null
            }
        }
        batch.readings.forEach { it.kept?.stored() }
        stored
    }
}
