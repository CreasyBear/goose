package com.noop.data.mg

import com.noop.data.mg.ClaspEcgRawJournal.Frame
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException

/** One capture, one IO consumer. Only wakeups conflate. The FIFO can hold the entire
 * disk budget, including a terminal behind a stalled sync, without blocking BLE. */
internal class ClaspJournalQueue(
    val entry: JournalEntry,
    private val admission: CaptureJournalAdmission,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val pending = ArrayDeque<Frame>()
    private var remaining = ClaspEcgRawJournal.MAX_BYTES
    private var offset = 0L
    val accepts get() = admission.accepts
    @Volatile var ingressFailure: String? = null
        private set
    // Preserve the reason to stop the strap even if another client drains before the BLE callback.
    @Volatile private var writeFailure: String? = null
    val failure get() = ingressFailure ?: writeFailure
    val hasPending get() = synchronized(this) { pending.isNotEmpty() }

    @Synchronized fun stop() = admission.stop()

    @Synchronized fun close(reason: String? = null) {
        if (ingressFailure == null) ingressFailure = reason
        admission.seal()
        wake.close()
    }

    @Synchronized fun offer(receivedMs: Long, raw: ByteArray): Boolean {
        if (!accepts) return false
        val bytes = raw.size + ClaspEcgRawJournal.OVERHEAD
        if (raw.size !in 1..65535 || bytes > remaining) {
            close("Recording incomplete. The ECG recording limit was reached.")
            return false
        }
        remaining -= bytes
        pending.addLast(Frame(receivedMs, raw.copyOf()))
        wake.trySend(Unit)
        return true
    }

    @Synchronized fun discardDeleted() {
        close("ECG recording deleted")
        pending.clear()
    }

    /** Only the live writer or its successor under the archive lock may drain.
     * A refused head keeps its offset, including when force failed after writing. */
    suspend fun drain(append: suspend (Long, Frame) -> Unit) {
        while (true) {
            val frame = synchronized(this) { pending.firstOrNull() } ?: return
            try {
                append(offset, frame)
            } catch (_: IOException) {
                append(offset, frame)
            }
            synchronized(this) {
                // A tombstone can discard the queue as the append releases the lock.
                if (pending.isEmpty()) return
                offset += frame.raw.size + ClaspEcgRawJournal.OVERHEAD
                pending.removeFirst()
            }
        }
    }

    /** Cancellation of the BLE scope closes ingress too. Keep the head until sync succeeds
     * so even cancellation while awaiting IO cannot take a frame out of the FIFO. */
    suspend fun writeTo(append: suspend (Long, Frame) -> Unit) {
        try {
            try {
                for (signal in wake) withContext(Dispatchers.IO) { drain(append) }
            } catch (e: CancellationException) {
                close()
                withContext(NonCancellable + Dispatchers.IO) { drain(append) }
                throw e
            }
        } catch (e: Exception) {
            if (e !is IOException && e !is SecurityException && e !is android.database.SQLException) throw e
            writeFailure = "Recording incomplete. Could not write ECG data on this phone."
            close()
        }
    }
}
