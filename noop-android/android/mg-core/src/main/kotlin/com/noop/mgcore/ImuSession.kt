package com.noop.mgcore

import kotlin.math.*
import java.util.concurrent.atomic.AtomicLongArray

/** CORRUPT is an OPEN payload whose header failed recovery. It stays on disk until the wearer deletes it. */
enum class ImuStage { OPEN, SEALED, EXPORTED, PRUNED, CORRUPT }
enum class Manoeuvre { TACK, GYBE, MARK, HEEL, NOTE }
data class ImuMarker(val elapsedMs: Long, val kind: Manoeuvre) {
    internal fun json() = """{"elapsedMs":$elapsedMs,"kind":"${kind.name}"}"""
}

object ImuLedger {
    private val sha256 = Regex("[0-9a-f]{64}")
    fun permits(from: ImuStage, to: ImuStage, digest: String?, receipt: String?) = when (from) {
        ImuStage.OPEN -> to == ImuStage.SEALED && digest?.matches(sha256) == true
        ImuStage.SEALED -> to == ImuStage.EXPORTED && digest?.matches(sha256) == true && receipt == digest
        ImuStage.EXPORTED -> to == ImuStage.PRUNED && digest?.matches(sha256) == true && receipt == digest
        ImuStage.PRUNED, ImuStage.CORRUPT -> false
    }
    fun manifest(frames: Int, dropped: Int, partial: Boolean, digest: String?, markers: List<ImuMarker>): String {
        val sha = digest?.let { "\"$it\"" } ?: "null"
        return """{"schema":1,"format":"NOOPIMU2","sampleRateHz":100,"axes":6,"frames":$frames,"dropped":$dropped,"partial":$partial,"sha256":$sha,"markers":[${markers.joinToString(","){ it.json() }}]}"""
    }
}

object ImuSafety {
    val minutes = listOf(30, 120, 240, 360)
    fun reason(seconds: Long, durationMinutes: Int, strap: Int?, phone: Int?, freeBytes: Long): String? = when {
        seconds >= durationMinutes * 60L -> "Duration reached"
        strap != null && strap in 0..14 -> "Strap battery below 15%"
        phone != null && phone in 0..14 -> "Phone battery below 15%"
        freeBytes < 200_000_000 -> "Storage below 200 MB"
        else -> null
    }
}

enum class ImuPhase { IDLE, ARMING, RECORDING, STOP_PENDING }

/** Quiet-window evidence at one instant. Any later packet, reply, stop attempt or link makes it stale. */
data class ImuStopReceipt(val attempt: Long, val generation: Int, val evidence: Long)

/** Only accepted OFF writes and their positive echoed replies on this link can start the quiet clock. */
class ImuCaptureStopLatch(recovered: Boolean = false) {
    @Volatile var phase = if (recovered) ImuPhase.STOP_PENDING else ImuPhase.IDLE
        private set
    val imuMayBeRunning get() = phase != ImuPhase.IDLE
    @Synchronized fun arm() {
        check(phase == ImuPhase.IDLE)
        phase = ImuPhase.ARMING; link = null; dispatched.clear(); acked.clear()
    }
    @Synchronized fun recording() { check(phase == ImuPhase.ARMING); phase = ImuPhase.RECORDING }
    @Synchronized fun cancelBeforeWire() { check(phase != ImuPhase.RECORDING); phase = ImuPhase.IDLE }
    @Synchronized fun pending() { phase = ImuPhase.STOP_PENDING }
    /** For an owner with no crash record whose link reset before its stop could be verified. */
    @Synchronized fun abandon() { phase = ImuPhase.IDLE }

    @Synchronized fun verified(generation: Int, now: Long): ImuStopReceipt? =
        if (phase == ImuPhase.STOP_PENDING && quiet(generation, now)) ImuStopReceipt(attempt, generation, evidence) else null

    /**
     * Commits cessation in one step, and only under a receipt nothing has made stale. There is no
     * provisional phase between STOP_PENDING and IDLE, so nothing durable may depend on one.
     */
    @Synchronized fun commit(receipt: ImuStopReceipt): Boolean {
        if (phase != ImuPhase.STOP_PENDING || receipt != ImuStopReceipt(attempt, link ?: return false, evidence)) return false
        phase = ImuPhase.IDLE
        return true
    }

    private var sequenceLink: Int? = null
    private val used = mutableSetOf<Pair<Int, Int>>()
    @Synchronized fun allocate(generation: Int, op: Int, next: () -> Int): Int? {
        if (generation != sequenceLink) { used.clear(); sequenceLink = generation }
        repeat(256) {
            val candidate = next() and 255
            if (used.add(op to candidate)) return candidate
        }
        return null
    }
    private var link: Int? = null
    private val dispatched = mutableMapOf<Int, MutableSet<Int>>()
    private val acked = mutableSetOf<Int>()
    private var lastEvidence = 0L
    private var evidence = 0L
    private var attempt = 0L

    /**
     * Opens a stop attempt and returns the OFF opcodes it still owes. Positive replies already held on this
     * link stay valid. A full pair that never went quiet is discarded, so the retry sends both again.
     */
    @Synchronized fun stop(generation: Int): List<Int> {
        pending(); attempt++
        if (generation != link || acked.size == 2) { link = generation; dispatched.clear(); acked.clear(); lastEvidence = 0 }
        return listOf(82, 106) - acked
    }
    @Synchronized fun dispatched(generation: Int, op: Int, seq: Int) {
        if (generation == link && (op == 82 || op == 106)) dispatched.getOrPut(op, ::mutableSetOf).add(seq)
    }
    @Synchronized fun reply(generation: Int, op: Int, seq: Int, success: Boolean, now: Long) {
        if (generation != link || dispatched[op]?.contains(seq) != true) return
        if (success) acked.add(op) else acked.remove(op)
        lastEvidence = max(lastEvidence, now); evidence++
    }
    @Synchronized fun packet(generation: Int, now: Long) {
        if (generation != link) return
        lastEvidence = max(lastEvidence, now); evidence++
    }
    @Synchronized fun quiet(generation: Int, now: Long) =
        generation == link && acked.size == 2 && now - lastEvidence >= 2000
}

data class ImuReading(val enmoMg: Double?, val cadencePerMin: Double?, val rates: List<Int>) {
    companion object {
        const val CEILING_HZ = 120
        val NONE = ImuReading(null, null, emptyList())
    }
}

/**
 * Thirty completed arrival seconds plus the current bin. BLE never waits for a reader or disk.
 * Readings stop at the trace ceiling, so the number beside the trace is the value the trace draws.
 */
internal class ImuRateWindow(private val began: Long) {
    private val bins = AtomicLongArray(31)
    fun received(now: Long) {
        val slot = ((now-began)/1000).coerceAtLeast(0)
        val i = (slot % 31).toInt()
        val tag = (slot+1) shl 32
        while (true) {
            val old = bins.get(i)
            if ((old ushr 32) > slot+1) return
            val next = if ((old ushr 32) == slot+1) old+100 else tag+100
            if (bins.compareAndSet(i,old,next)) return
        }
    }
    fun window(now: Long): List<Int> {
        val end = (now-began)/1000
        return (max(0L,end-30) until end).map { slot ->
            val value = bins.get((slot%31).toInt())
            if ((value ushr 32) == slot+1) min(value.toInt(), ImuReading.CEILING_HZ) else 0
        }
    }
}

/** Arrival-time sample rate and thresholded positive acceleration excursions per minute. */
class ImuInstrument(private val beganMs: Long) {
    private val rates = ImuRateWindow(beganMs)
    private val peaks = ArrayDeque<Long>()
    private var lastSecond: Long? = null
    private var previousAbove = false
    private var lastPeak = Long.MIN_VALUE
    private var cadenceStart = 0L
    private var enmo: Double? = null
    fun received(now: Long) = rates.received(now)
    private var lastProcessed = -1L
    @Synchronized fun frame(now: Long, second: Long, columns: ShortArray) {
        lastProcessed = now
        if (lastSecond != second - 1) {
            peaks.clear(); previousAbove = false; lastPeak = Long.MIN_VALUE; cadenceStart = second * 1000
        }
        lastSecond = second
        var sum = 0.0
        for (i in 0 until 100) {
            val norm = sqrt((0..2).sumOf { columns[100*it+i].toDouble().pow(2) }) / 4096.0
            sum += max(0.0, norm-1.0)
            val above = norm > 1.10
            val ms = second * 1000 + i * 10
            if (above && !previousAbove && (lastPeak == Long.MIN_VALUE || ms-lastPeak >= 250)) {
                peaks.addLast(ms); lastPeak = ms
            }
            previousAbove = above
        }
        while (peaks.isNotEmpty() && peaks.first() < (second+1)*1000-10000) peaks.removeFirst()
        enmo = sum * 10.0
    }
    @Synchronized fun read(now: Long): ImuReading {
        val window = lastSecond?.let { min(10000L, (it+1)*1000-cadenceStart) } ?: 0
        val fresh = lastProcessed >= 0 && now-lastProcessed < 2000
        return ImuReading(enmo.takeIf { fresh }, if (fresh && window >= 5000) peaks.size*60000.0/window else null, rates.window(now))
    }
}
