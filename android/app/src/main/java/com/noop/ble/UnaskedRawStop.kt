package com.noop.ble

import android.os.SystemClock
import com.noop.mgcore.ImuCaptureStopLatch
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** How long the strap has for its two answers, and how often a stop looks whether the link is free for it. */
private const val ANSWER_WAIT_MS = 10_000L
private const val LINK_WAIT_MS = 1_000L

/**
 * What is known of raw recordings on one strap, in seconds of the phone's clock. [endSec] is when the last one ended: a
 * capture of Goose's, or one that the strap said it had stopped. [rawSec] is the newest raw record after that, and [goesOn]
 * says that nothing has shown yet that it was the last.
 */
internal data class RawRecordingNote(val endSec: Long, val rawSec: Long = 0L, val goesOn: Boolean = false) {
    fun stored() = "$endSec|$rawSec|$goesOn"

    companion object {
        fun parse(stored: String?): RawRecordingNote? {
            val parts = stored?.split("|")?.takeIf { it.size == 3 } ?: return null
            return RawRecordingNote(parts[0].toLongOrNull() ?: return null, parts[1].toLongOrNull() ?: 0L, parts[2] == "true")
        }
    }
}

/** What [UnaskedRawStop] needs of the link and the disk. [behindSec] is how far the strap's clock is behind the phone's. */
internal class RawRecordingWorld(
    val behindSec: () -> Long = { 0L },
    val load: () -> String? = { null },
    val save: (String) -> Unit = {},
    val log: (String) -> Unit = {},
)

/**
 * A raw recording that no capture in Goose asked for. The strap keeps such a recording in its history, second by second, and
 * it fills the strap and then the phone. Goose stops it only when it sees one: a raw packet on the link while no capture runs,
 * or a high-rate record in a sync from after the last capture ended. A connect that shows neither sends nothing. Then it asks
 * again at each connect and after each sync, until a sync brings no new one.
 *
 * It takes no lease and holds nothing back: while a sync or an ECG has the link, the stop waits.
 *
 * [free] is false while a capture of Goose's own has the producer or waits for its own stop, [carries] is true while the link
 * takes the commands. Everything but [record] runs on the BLE looper.
 */
internal class UnaskedRawStop(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val link: () -> Int,
    private val free: () -> Boolean,
    private val carries: () -> Boolean,
    private val world: RawRecordingWorld,
    private val nowSec: () -> Long = { com.noop.domain.GooseSessionClocks.current().nowSec() },
    private val send: (token: Long, attempt: Long, op: Int, body: ByteArray) -> Boolean,
) {
    private val latch = ImuCaptureStopLatch()
    private var asking: Job? = null
    /** The link whose raw packets have already led to a stop. */
    @Volatile private var packetsOn: Int? = null
    @Volatile private var historyOwner: Pair<String, Int>? = null
    private var attempt = 0L
    private val newestRaw = AtomicLong()
    private val newestRecord = AtomicLong()
    private val shown by lazy { MutableStateFlow(RawRecordingNote.parse(world.load())?.goesOn == true) }

    /** True from the first sign of a recording that no capture asked for until a sync that brings no new record of it. */
    val goesOn: StateFlow<Boolean> get() = shown


    /** For a strap that Goose has not looked at before, only what is recorded from now on can be a sign. */
    private fun note() = RawRecordingNote.parse(world.load()) ?: RawRecordingNote(nowSec()).also(::keep)

    private fun keep(note: RawRecordingNote) {
        world.save(note.stored())
        shown.value = note.goesOn
    }

    /** The end of a connect. Without a sign from before, this sends nothing. */
    fun connected() {
        val note = note()
        shown.value = note.goesOn
        if (note.goesOn) ask()
    }

    /** A capture of Goose's own has ended. Its records are no sign, also when they come much later. */
    fun captureEnded() = keep(note().copy(endSec = nowSec()))

    /** A raw packet of the strap's second [sec] on the link. Only the first one on a link leads to a stop. */
    fun packet(sec: Long, now: Long) {
        latch.packet(link(), now)
        if (!free() || packetsOn == link()) return
        packetsOn = link()
        world.log("Raw recording: a raw packet came and no capture is running")
        keep(note().copy(rawSec = sec + world.behindSec(), goesOn = true))
        ask()
    }

    /** History cannot establish that a producer is live on this connection. */
    @Synchronized fun observe(observation: HistoryObservation, device: String, generation: Int) {
        if (observation.source != device || observation.generation != generation) return
        val known = observation.time as? TimeEvidence.Known ?: return
        val owner = device to link()
        if (historyOwner != owner) {
            newestRaw.set(0)
            newestRecord.set(0)
            historyOwner = owner
        }
        if (observation.raw && packetsOn != owner.second) return
        record(known.strapSecond, observation.raw)
    }

    /** A record of a sync, by the strap's clock. From any thread. */
    fun record(sec: Long, raw: Boolean) {
        newestRecord.updateAndGet { maxOf(it, sec) }
        if (raw) newestRaw.updateAndGet { maxOf(it, sec) }
    }

    /** A sync has ended. [complete] when the strap had handed over all that it had for it. */
    @Synchronized fun syncOver(complete: Boolean, device: String? = null) {
        val newest = newestRecord.getAndSet(0L)
        val newestOfRaw = newestRaw.getAndSet(0L)
        val observed = historyOwner
        historyOwner = null
        if (observed != null && (observed.first != device || observed.second != link())) return
        if (newest == 0L || !free()) return
        val record = newest + world.behindSec()
        val raw = if (newestOfRaw == 0L) 0L else newestOfRaw + world.behindSec()
        val note = note()
        when {
            raw > maxOf(note.endSec, note.rawSec) && raw <= nowSec() + 3_600 -> {
                world.log("Raw recording: the sync brought raw records from after the last capture, and no capture is running")
                keep(note.copy(rawSec = raw, goesOn = true))
                ask()
            }
            // Only a sync that came past the last raw record can show that there is no new one.
            note.goesOn && complete && record > note.rawSec -> {
                world.log("Raw recording: the sync brought no new raw record, so it has stopped")
                keep(note.copy(goesOn = false))
            }
        }
    }

    private fun ask() {
        if (asking?.isActive == true) return
        val generation = link()
        asking = scope.launch(dispatcher) {
            fun current() = isActive && free() && link() == generation
            while (current()) {
                if (!carries()) {
                    delay(LINK_WAIT_MS)
                    continue
                }
                world.log("Raw recording: the strap is told to stop it (82, 106)")
                val confirmed = isConfirmed(::current)
                if (!current()) return@launch
                if (confirmed) {
                    packetsOn = null
                    keep(note().copy(endSec = nowSec()))
                    world.log("Raw recording: the strap said yes to both commands")
                } else if (!carries()) {
                    continue   // a sync took the link before the commands were out
                } else {
                    world.log("Raw recording: the strap did not confirm the stop. It is asked again after the next sync")
                }
                return@launch
            }
        }
    }

    /** One stop: both commands, both answers, and then no raw packet for two seconds. */
    private suspend fun isConfirmed(current: () -> Boolean): Boolean {
        val generation = link()
        attempt++
        for (op in latch.stop(generation)) send(TOKEN, attempt, op, if (op == 82) byteArrayOf(1) else byteArrayOf(1, 0))
        val deadline = SystemClock.elapsedRealtime() + ANSWER_WAIT_MS
        while (current() && SystemClock.elapsedRealtime() < deadline) {
            delay(250)
            if (latch.verified(generation, SystemClock.elapsedRealtime())?.let(latch::commit) == true) return true
        }
        return false
    }

    /** Asked once more before a command leaves the queue: a capture or a sync can have started meanwhile. */
    fun mayDispatch(writeAttempt: Long) = writeAttempt == attempt && free() && carries()

    fun accepted(generation: Int, op: Int, seq: Int) = latch.dispatched(generation, op, seq)

    fun reply(op: Int, seq: Int, result: Int, now: Long) {
        if (!latch.imuMayBeRunning || (op != 82 && op != 106)) return
        latch.reply(link(), op, seq, result == 1, now)
        if (result != 1) world.log("Raw recording: the strap answered $result to stop command $op")
    }

    companion object {
        /** Stands on its commands where a capture has its lease token, and is none. */
        const val TOKEN = -1L
    }
}
