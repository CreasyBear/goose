package com.noop.ble

import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import java.util.UUID
import kotlin.math.sin

/**
 * Test-only scripted WHOOP 5/MG strap (wo-sim-core). Synthetic: no real identifier, no radio, no network.
 *
 * A Kotlin re-expression of the scenarios in the imported donor simulator
 * (third_party/whoop-rs-sim/src/sim.rs at 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221, Apache-2.0, see its
 * NOTICE and noop-android/PROVENANCE.md): the xorshift `Noise` (sim.rs `Noise`), the resting-rate swing
 * (`heart_rate`) and the R-R spread around 60000/bpm (`realtime_hr_frame`) are ported with the same
 * constants. The donor is Rust and cannot be loaded into JVM unit tests, so nothing is imported.
 *
 * It sits at the GATT boundary: [SyntheticStrapGattOps] (SyntheticStrapGattOps.kt) is a fake [GattOps] that
 * routes the client's writes into [onWrite] and delivers the returned [StrapEvent]s to the client's own
 * `BluetoothGattCallback`. Time is virtual: [advance] moves a clock, nothing sleeps.
 *
 * Scripted behaviour:
 *  - CLIENT_HELLO written to fd4b0002 is accepted ([helloAccepted]); the write it carries asks for the bond,
 *    which is refused: the completion arrives with GATT_INSUFFICIENT_AUTHENTICATION (5), and the link stays
 *    unbonded. Any other write to fd4b0002 completes GATT_SUCCESS.
 *  - Once [enableHeartRate] is called, 0x2A37 notifies every 1000 ms with an 8-bit rate and three R-R
 *    values written as u16 little-endian MILLISECONDS (donor FINDINGS claim F18 for MG; the app's
 *    StandardHeartRate parser exposes them as `rrRawTicks`). A bond is not needed (donor fact F15).
 *
 * Scenarios (wo-sim-scenarios), all off by default; layouts follow docs/donor-facts.md:
 *  - [helloLength] 107 or 109: GET_HELLO (145) is answered with a final reply whose body is that many bytes
 *    (F04/F05: revision, battery tenths u32 at 1, Unix seconds u32 at 6, firmware bytes at 91..93, build u32 at 94,
 *    preparation bits u32 at 103; 107 is the shortest decodable body; F09: the donors do not document 109, so the two
 *    extra bytes are zero). The identity text blocks (F06, offsets 14, 25, 49) are filled with a fixed redacted
 *    placeholder, never a real value.
 *  - [batteryEvents] / [batteryEvent]: a BATTERY_LEVEL (3) event on fd4b0004 (soc tenths u16, mV u16, charger byte,
 *    at the offsets Framing.decodeEventWhoop5 reads) and the standard Battery Service 0x2A19 level (F15): two sources.
 *  - [silentHistory]: SEND_HISTORICAL_DATA (22) gets no reply at all beyond the GATT write completion (a strap with
 *    nothing banked, or one that ignores it), and no HISTORICAL_DATA or METADATA frame ever follows, while live HR keeps
 *    flowing. Without the flag the request is answered with a bare SUCCESS command response, still with no history frames.
 *  - [clockLagSeconds] / [clockSecondsZero]: GET_CLOCK (11) is answered on fd4b0003 with the strap clock
 *    (virtual wall time minus the lag) as a u32 at the first body byte; the zero variant answers seconds 0
 *    (the "no usable time" sentinel of F03).
 * Frames are sealed in the WHOOP 5 envelope without the pad4 step, so a body length is exactly what is declared.
 * Command responses and events are framed as the app's Framing.parseFrame(WHOOP5) reads them.
 *
 * Same seed, same bytes.
 */
internal class SyntheticStrap(
    seed: Long = DEFAULT_SEED,
    private val restingHr: Int = 54,
    private val bondRefused: Boolean = true,
    private val helloLength: Int? = null,
    private val silentHistory: Boolean = false,
    private val clockLagSeconds: Long = 0L,
    private val clockLagMs: Long = 0L,
    private val clockSubseconds: Boolean = false,
    private val clockSecondsZero: Boolean = false,
    private val wallStartUnix: Long = DEFAULT_WALL_START_UNIX,
    /** Command opcodes whose ATT write completion (and reply) the strap never delivers. */
    private val withheldResponses: Set<Int> = emptySet(),
    /** Optional scripted GET_DATA_RANGE (34) reply scenario; null leaves cmd 34 unanswered as before. */
    private val dataRange: DataRangeScenario? = null,
    /** When set, 0x2A37 emits beat-accurate paced R-R words summing to `rrRatio * elapsedMs`. */
    private val rrRatio: Double? = null,
    /** Flags byte for paced 0x2A37 frames (default 0x10 = 8-bit HR, contact unsupported, R-R present). */
    private val hrContactFlags: Byte = 0x10,
    /** Opt-in live stream simulation (#104): opcode 3 -> type 40 frames; 81+106 -> type 51 frames. Default off. */
    private val simulateStreams: Boolean = false,
    /** Optional stateful history ring & offload scenario (W3.3); null preserves all existing tests unchanged. */
    private val history: HistoryScenario? = null,
) {
    init { require(helloLength == null || helloLength == 107 || helloLength == 109) { "helloLength is 107 or 109" } }

    internal val historyModel: SyntheticStrapHistory? = history?.let { SyntheticStrapHistory(it, seed) }

    sealed class DataRangeScenario {
        /** Two-stage PENDING -> SUCCESS (or single-stage when [sendPending] is false) with [body]. */
        data class Answer(
            val body: ByteArray,
            val pad4: Boolean = true,
            val pendingDelayMs: Long = DEFAULT_PENDING_DELAY_MS,
            val sendPending: Boolean = true,
            val responseType: Int = TYPE_COMMAND_RESPONSE,
        ) : DataRangeScenario()

        /** Delivers only the PENDING(2) ack and never sends the final SUCCESS reply. */
        data class PendingOnly(val pad4: Boolean = true) : DataRangeScenario()

        /** F01 failure/timeout shape: PENDING then SUCCESS carrying revision 1 + 64 zero bytes. */
        data class ZeroBody(
            val pad4: Boolean = true,
            val pendingDelayMs: Long = DEFAULT_PENDING_DELAY_MS,
            val sendPending: Boolean = true,
        ) : DataRangeScenario()

        /** Non-success status (e.g. FAILURE=0, UNSUPPORTED=3, unknown=0xEE). */
        data class Fail(
            val resultCode: Byte = RESULT_FAILURE,
            val body: ByteArray = ByteArray(DATA_RANGE_BODY_LENGTH).also { it[0] = 1 },
            val pad4: Boolean = true,
        ) : DataRangeScenario()

        /** Alternate revision body (e.g. rev 2, 69 B) routed to HeuristicFallback. */
        data class AlternateRevision(
            val body: ByteArray,
            val pad4: Boolean = false,
            val pendingDelayMs: Long = DEFAULT_PENDING_DELAY_MS,
            val sendPending: Boolean = true,
        ) : DataRangeScenario()
    }

    sealed class StrapEvent {
        abstract val atMs: Long
        /** `onCharacteristicWrite` completion for [charUuid]. */
        data class WriteCompleted(override val atMs: Long, val charUuid: UUID, val status: Int) : StrapEvent()
        /** `onCharacteristicChanged` for [charUuid]. */
        class Notification(override val atMs: Long, val charUuid: UUID, val value: ByteArray) : StrapEvent()
    }

    private var noise = seed or 1L
    private var nowMs = 0L
    val currentTimeMs: Long get() = nowMs
    private var nextHrAtMs: Long? = null
    private var phase = 0
    private var nextBeatAtMs: Double? = null
    private var rrCarry: Double = 0.0

    var helloAccepted = false
        private set
    var bonded = false
        private set
    var realtimeHrArmed = false
        private set
    var rawDataArmed = false
        private set
    var realtimeImuArmed = false
        private set

    fun onWrite(charUuid: UUID, value: ByteArray): List<StrapEvent> {
        if (charUuid != WHOOP5_CMD_CHAR) return listOf(StrapEvent.WriteCompleted(nowMs, charUuid, GATT_WRITE_NOT_PERMITTED))
        if (!value.contentEquals(DeviceFamily.WHOOP5.clientHello)) {
            if (value.size >= 12 && value[0] == 0xAA.toByte() && (value[10].toInt() and 0xFF) in withheldResponses) return emptyList()
            val done = StrapEvent.WriteCompleted(nowMs, charUuid, GATT_SUCCESS)
            return listOf<StrapEvent>(done) + commandReply(value)
        }
        // The hello frame is understood (accepted). Its confirmed write is what asks for the encrypted bond, and
        // the strap answers that on the write completion: refused is GATT_INSUFFICIENT_AUTHENTICATION, the
        // status the client's onCharacteristicWrite counts as a bond refusal.
        helloAccepted = true
        return listOf(StrapEvent.WriteCompleted(nowMs, charUuid, if (bondRefused) GATT_INSUFFICIENT_AUTHENTICATION else GATT_SUCCESS))
    }

    /** The scripted answer to a command frame the host wrote; empty when the scenario says nothing. */
    private fun commandReply(frame: ByteArray): List<StrapEvent> {
        if (frame.size < 12 || frame[0] != 0xAA.toByte()) return emptyList()
        val hostSeq = frame[9].toInt() and 0xFF
        val opcode = frame[10].toInt() and 0xFF
        val payloadLimit = com.noop.protocol.Framing.payloadLimit(frame, DeviceFamily.WHOOP5)
        val cmdPayload = if (payloadLimit > 11) frame.copyOfRange(11, payloadLimit) else ByteArray(0)
        return when (opcode) {
            CMD_GET_HELLO -> if (helloLength == null) emptyList() else listOf(response(CMD_GET_HELLO, hostSeq, helloBody(helloLength)))
            CMD_GET_CLOCK -> listOf(response(CMD_GET_CLOCK, hostSeq, getClockBody()))
            CMD_SEND_HISTORICAL -> historyModel?.onSendHistorical(hostSeq, nowMs)
                ?: if (silentHistory) emptyList() else listOf(response(CMD_SEND_HISTORICAL, hostSeq, ByteArray(0)))
            SyntheticStrapHistory.CMD_HISTORICAL_DATA_RESULT -> historyModel?.onHistoryAck(hostSeq, cmdPayload, nowMs) ?: emptyList()
            SyntheticStrapHistory.CMD_ABORT_HISTORICAL -> historyModel?.onAbort(hostSeq, nowMs) ?: emptyList()
            CMD_GET_DATA_RANGE -> historyModel?.dataRangeReply(hostSeq, nowMs) ?: dataRangeReply(hostSeq)
            CMD_TOGGLE_REALTIME_HR -> if (!simulateStreams) emptyList() else {
                val arg = if (frame.size > 15) frame[11].toInt() and 0xFF else 0
                realtimeHrArmed = (arg == 1)
                listOf(response(CMD_TOGGLE_REALTIME_HR, hostSeq, ByteArray(0)))
            }
            CMD_START_RAW_DATA, CMD_STOP_RAW_DATA -> if (!simulateStreams) emptyList() else {
                val accepted = cmdPayload.contentEquals(byteArrayOf(1))
                if (accepted) rawDataArmed = opcode == CMD_START_RAW_DATA
                listOf(response(opcode, hostSeq, ByteArray(0), if (accepted) RESULT_SUCCESS else RESULT_FAILURE))
            }
            CMD_TOGGLE_IMU_MODE -> if (!simulateStreams) emptyList() else {
                val mode = if (frame.size > 16) frame[11].toInt() and 0xFF else 0
                val on = if (frame.size > 16) frame[12].toInt() and 0xFF else 0
                if (mode == 1) realtimeImuArmed = (on == 1)
                listOf(response(CMD_TOGGLE_IMU_MODE, hostSeq, ByteArray(0)))
            }
            else -> emptyList()
        }
    }

    private fun dataRangeReply(hostSeq: Int): List<StrapEvent> = when (val s = dataRange) {
        null -> emptyList()
        is DataRangeScenario.Answer -> buildList {
            if (s.sendPending) {
                add(response(CMD_GET_DATA_RANGE, hostSeq, ByteArray(0), result = RESULT_PENDING, pad4 = true, atMs = nowMs))
            }
            add(
                response(
                    cmd = CMD_GET_DATA_RANGE,
                    hostSeq = hostSeq,
                    body = s.body,
                    result = RESULT_SUCCESS,
                    pad4 = s.pad4,
                    atMs = nowMs + if (s.sendPending) s.pendingDelayMs else 0L,
                    type = s.responseType,
                ),
            )
        }
        is DataRangeScenario.PendingOnly -> listOf(
            response(CMD_GET_DATA_RANGE, hostSeq, ByteArray(0), result = RESULT_PENDING, pad4 = s.pad4, atMs = nowMs),
        )
        is DataRangeScenario.ZeroBody -> buildList {
            if (s.sendPending) {
                add(response(CMD_GET_DATA_RANGE, hostSeq, ByteArray(0), result = RESULT_PENDING, pad4 = true, atMs = nowMs))
            }
            val zeroBody = ByteArray(DATA_RANGE_BODY_LENGTH).also { it[0] = 1 }
            add(
                response(
                    cmd = CMD_GET_DATA_RANGE,
                    hostSeq = hostSeq,
                    body = zeroBody,
                    result = RESULT_SUCCESS,
                    pad4 = s.pad4,
                    atMs = nowMs + if (s.sendPending) s.pendingDelayMs else 0L,
                ),
            )
        }
        is DataRangeScenario.Fail -> listOf(
            response(CMD_GET_DATA_RANGE, hostSeq, s.body, result = s.resultCode, pad4 = s.pad4, atMs = nowMs),
        )
        is DataRangeScenario.AlternateRevision -> buildList {
            if (s.sendPending) {
                add(response(CMD_GET_DATA_RANGE, hostSeq, ByteArray(0), result = RESULT_PENDING, pad4 = true, atMs = nowMs))
            }
            add(
                response(
                    cmd = CMD_GET_DATA_RANGE,
                    hostSeq = hostSeq,
                    body = s.body,
                    result = RESULT_SUCCESS,
                    pad4 = s.pad4,
                    atMs = nowMs + if (s.sendPending) s.pendingDelayMs else 0L,
                ),
            )
        }
    }

    private fun strapClockTotalMs(): Long =
        wallStartUnix * 1_000L + nowMs - clockLagSeconds * 1_000L - clockLagMs

    private fun getClockBody(): ByteArray {
        if (clockSecondsZero) {
            return if (clockSubseconds) u32(0L) + u16(16_384) else u32(0L)
        }
        val totalMs = strapClockTotalMs()
        val sec = Math.floorDiv(totalMs, 1_000L)
        if (!clockSubseconds) return u32(sec)
        val remMs = Math.floorMod(totalMs, 1_000L)
        val ticks = ((remMs * 32_768L) / 1_000L).toInt().coerceIn(0, 32_767)
        return u32(sec) + u16(ticks)
    }

    private fun u16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private var strapSeq = 0

    private fun response(
        cmd: Int,
        hostSeq: Int,
        body: ByteArray,
        result: Byte = RESULT_SUCCESS,
        pad4: Boolean = false,
        atMs: Long = nowMs,
        type: Int = TYPE_COMMAND_RESPONSE,
    ): StrapEvent = StrapEvent.Notification(
        atMs,
        WHOOP5_RESPONSE_CHAR,
        seal(type, cmd, byteArrayOf(hostSeq.toByte(), result) + body, pad4 = pad4),
    )

    /** BATTERY_LEVEL event (fd4b0004) plus the standard 0x2A19 level, at the current virtual time. */
    fun batteryEvent(percentTenths: Int, millivolts: Int, charging: Boolean): List<StrapEvent> {
        require(percentTenths in 0..1000 && millivolts in 3000..4500)
        val body = ByteArray(19)   // frame offsets 11.. : ts u32 at 12, soc u16 at 21, mV u16 at 25, charger at 29
        u32(wallStartUnix + nowMs / 1000).copyInto(body, 1)
        body[10] = (percentTenths and 0xFF).toByte(); body[11] = (percentTenths shr 8).toByte()
        body[14] = (millivolts and 0xFF).toByte(); body[15] = (millivolts shr 8).toByte()
        body[18] = if (charging) 1 else 0
        return listOf(
            StrapEvent.Notification(nowMs, WHOOP5_EVENT_CHAR, seal(TYPE_EVENT, EVENT_BATTERY_LEVEL, body)),
            StrapEvent.Notification(nowMs, BATTERY_LEVEL_CHAR, byteArrayOf((percentTenths / 10).toByte())),
        )
    }

    private fun helloBody(length: Int): ByteArray {
        val b = ByteArray(length)
        b[0] = 1                                                  // revision (F04)
        u32(850).copyInto(b, 1)                                   // battery tenths of a percent
        u32(wallStartUnix).copyInto(b, 6)                         // Unix seconds
        for (off in intArrayOf(14, 25, 49)) "REDACTED".toByteArray().copyInto(b, off)   // F06 identity blocks
        b[91] = 50; b[92] = 0; b[93] = 0                          // firmware major, minor, patch (synthetic)
        u32(1).copyInto(b, 94)                                    // build
        u32(0).copyInto(b, 103)                                   // preparation bits
        return b
    }

    private fun u32(v: Long) = ByteArray(4) { ((v shr (8 * it)) and 0xFF).toByte() }

    /** WHOOP 5 envelope (optional pad4): `AA 01 declLen(2) 00 01 crc16(2) [type seq cmd payload (pad4)] crc32`. */
    private fun seal(type: Int, cmd: Int, payload: ByteArray, pad4: Boolean = false): ByteArray =
        sealWhoop5Frame(
            type = type,
            strapSeq = strapSeq++ and 0xFF,
            cmd = cmd,
            payload = payload,
            pad4 = pad4,
            header = byteArrayOf(0, 1),
        )

    /**
     * One framed packet of any outer [type] (#100), on any of the four notify characteristics. The inner
     * record is `[type, rev, body...]`: the byte after the type is the 5/MG record revision.
     */
    fun packet(type: Int, rev: Int = 0, body: ByteArray = ByteArray(8), charUuid: UUID = WHOOP5_RESPONSE_CHAR): StrapEvent.Notification =
        StrapEvent.Notification(nowMs, charUuid, sealInner(byteArrayOf(type.toByte(), rev.toByte()) + body))

    fun enableHeartRate() {
        if (nextHrAtMs == null) nextHrAtMs = nowMs + TICK_MS
    }

    /** Move virtual time forward; returns every event that falls due, in order. */
    fun advance(ms: Long): List<StrapEvent> {
        require(ms >= 0)
        val end = nowMs + ms
        val out = ArrayList<StrapEvent>()
        while (true) {
            val hrDue = nextHrAtMs
            val histDue = historyModel?.nextDueMs()
            val due = listOfNotNull(hrDue, histDue).minOrNull() ?: break
            if (due > end) break
            nowMs = due
            if (hrDue != null && hrDue == due) {
                out += StrapEvent.Notification(due, HR_MEASUREMENT_CHAR, heartRateFrame())
                if (simulateStreams && realtimeHrArmed) {
                    out += StrapEvent.Notification(
                        due,
                        WHOOP5_DATA_CHAR,
                        realtimeHrFrame(unixSec = wallStartUnix + due / 1_000L, bpm = restingHr, seq = strapSeq++ and 0xFF),
                    )
                }
                if (simulateStreams && rawDataArmed && realtimeImuArmed) {
                    out += StrapEvent.Notification(
                        due,
                        WHOOP5_DATA_CHAR,
                        realtimeImuFrame(seq = strapSeq++ and 0xFF),
                    )
                }
                phase++
                nextHrAtMs = due + TICK_MS
            }
            if (histDue != null && histDue == due) {
                out += historyModel?.onTick(due).orEmpty()
            }
        }
        nowMs = end
        return out
    }

    private fun next(): Long {   // sim.rs Noise::next, xorshift64
        var x = noise
        x = x xor (x shl 13)
        x = x xor (x ushr 7)
        x = x xor (x shl 17)
        noise = x
        return x
    }

    private fun spread(range: Long): Long =
        if (range == 0L) 0L else java.lang.Long.remainderUnsigned(next(), range * 2 + 1) - range

    private fun heartRateFrame(): ByteArray {
        val ratio = rrRatio
        if (ratio != null) return pacedHeartRateFrame(ratio)
        val bpm = (restingHr + sin(phase / 18.0) * 6.0 + spread(2)).coerceIn(35.0, 200.0).toInt()
        val nominal = 60_000L / maxOf(bpm, 30)
        val rr = LongArray(3) { (nominal + spread(25)).coerceIn(300L, 2000L) }
        val out = ByteArray(2 + rr.size * 2)
        out[0] = 0x10                     // 8-bit HR, no contact bits, R-R present
        out[1] = bpm.toByte()
        rr.forEachIndexed { i, ms ->
            out[2 + i * 2] = (ms and 0xFF).toByte()
            out[3 + i * 2] = ((ms shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun pacedHeartRateFrame(scale: Double): ByteArray {
        val bpm = restingHr.coerceIn(30, 220)
        val beatPeriodMs = 60_000.0 / bpm.toDouble()
        val rr = ArrayList<Int>(4)
        if (nextBeatAtMs == null) {
            val exact = beatPeriodMs * scale + rrCarry
            val word = kotlin.math.round(exact).toInt().coerceIn(200, 3000)
            rrCarry = exact - word
            rr.add(word)
            nextBeatAtMs = nowMs.toDouble() + beatPeriodMs
        } else {
            var due = nextBeatAtMs!!
            while (due <= nowMs.toDouble() + 1e-6) {
                val exact = beatPeriodMs * scale + rrCarry
                val word = kotlin.math.round(exact).toInt().coerceIn(200, 3000)
                rrCarry = exact - word
                rr.add(word)
                due += beatPeriodMs
            }
            nextBeatAtMs = due
        }
        val out = ByteArray(2 + rr.size * 2)
        out[0] = if (rr.isEmpty()) (hrContactFlags.toInt() and 0xEF).toByte() else hrContactFlags
        out[1] = bpm.toByte()
        rr.forEachIndexed { i, raw ->
            out[2 + i * 2] = (raw and 0xFF).toByte()
            out[3 + i * 2] = ((raw shr 8) and 0xFF).toByte()
        }
        return out
    }

    companion object {
        /** WHOOP 5 envelope around a ready inner record, no pad4. */
        fun sealInner(inner: ByteArray): ByteArray {
            fun u32(v: Long) = ByteArray(4) { ((v shr (8 * it)) and 0xFF).toByte() }
            val declLen = inner.size + 4
            val head = byteArrayOf(0xAA.toByte(), 1, (declLen and 0xFF).toByte(), (declLen shr 8).toByte(), 0, 1)
            val c16 = Crc.crc16Modbus(head)
            return head + byteArrayOf((c16 and 0xFF).toByte(), (c16 ushr 8).toByte()) + inner + u32(Crc.crc32(inner))
        }

        /** The same frame with its payload CRC32 trailer broken; the header checksum still holds. */
        fun corruptPayloadCrc(frame: ByteArray): ByteArray =
            frame.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x5A).toByte() }

        /** The same frame with its header checksum broken. */
        fun corruptHeaderCrc(frame: ByteArray): ByteArray =
            frame.copyOf().also { it[6] = (it[6].toInt() xor 0x5A).toByte() }

        /** A structurally valid R17 inner record (type 43 live, 47 stored) declaring [samples] samples. */
        fun r17Inner(type: Int = 43, samples: Int = 10, present: Int = samples): ByteArray =
            ByteArray(26 + present * 2).also {
                it[0] = type.toByte(); it[1] = 17
                it[24] = (samples and 0xFF).toByte(); it[25] = (samples shr 8).toByte()
            }

        /** A structurally valid R16 inner record: type 47, revision 16, 1572 bytes, [samples] declared. */
        fun r16Inner(samples: Int = 500): ByteArray =
            ByteArray(1572).also {
                it[0] = 47; it[1] = 16
                it[24] = (samples and 0xFF).toByte(); it[25] = (samples shr 8).toByte()
            }

        /** Valid WHOOP 5 REALTIME_DATA (type 40) frame carrying one HR sample + one 1000 ms R-R interval. */
        fun realtimeHrFrame(unixSec: Long = DEFAULT_WALL_START_UNIX, bpm: Int = 60, seq: Int = 0): ByteArray {
            val inner = ByteArray(12)
            inner[0] = TYPE_REALTIME_DATA.toByte()
            inner[1] = (seq and 0xFF).toByte()
            putU32LE(inner, 2, unixSec)
            inner[6] = 0; inner[7] = 0            // subseconds
            inner[8] = bpm.coerceIn(30, 220).toByte()
            inner[9] = 1                          // rr_count = 1
            inner[10] = 0xE8.toByte(); inner[11] = 0x03 // 1000 ms
            return sealInner(inner)
        }

        /** WHOOP 5 realtime IMU frame with both 100-sample blocks. */
        fun realtimeImuFrame(seq: Int = 0): ByteArray {
            val inner = ByteArray(1232)
            inner[0] = TYPE_REALTIME_IMU.toByte()
            inner[1] = (seq and 0xFF).toByte()
            putU32LE(inner, 7, DEFAULT_WALL_START_UNIX)
            inner[16] = 100 // frame byte 24
            inner[622] = 100 // frame byte 630
            return sealInner(inner)
        }

        val WHOOP5_DATA_CHAR: UUID = UUID.fromString("fd4b0005-cce1-4033-93ce-002d5875f58a")
        val WHOOP5_AUX_CHAR: UUID = UUID.fromString("fd4b0007-cce1-4033-93ce-002d5875f58a")
        const val DEFAULT_SEED = 0x5EED_1234_ABCD_0001L
        const val DEFAULT_WALL_START_UNIX = 1_800_000_000L
        const val CMD_TOGGLE_REALTIME_HR = 3
        const val CMD_GET_CLOCK = 11
        const val CMD_SEND_HISTORICAL = 22
        const val CMD_GET_DATA_RANGE = 34
        const val CMD_START_RAW_DATA = 81
        const val CMD_STOP_RAW_DATA = 82
        const val CMD_TOGGLE_IMU_MODE = 106
        const val CMD_GET_HELLO = 145
        const val EVENT_BATTERY_LEVEL = 3
        const val TYPE_COMMAND_RESPONSE = 36
        const val TYPE_PUFFIN_COMMAND_RESPONSE = 38
        const val TYPE_REALTIME_DATA = 40
        const val TYPE_EVENT = 48
        const val TYPE_REALTIME_IMU = 51
        const val RESULT_FAILURE: Byte = 0
        const val RESULT_SUCCESS: Byte = 1
        const val RESULT_PENDING: Byte = 2
        const val RESULT_UNSUPPORTED: Byte = 3
        const val DATA_RANGE_BODY_LENGTH = 65
        const val DEFAULT_PENDING_DELAY_MS = 500L
        const val TICK_MS = 1000L
        const val GATT_SUCCESS = 0
        const val GATT_WRITE_NOT_PERMITTED = 3
        const val GATT_INSUFFICIENT_AUTHENTICATION = 5
        val WHOOP5_CMD_CHAR: UUID = UUID.fromString("fd4b0002-cce1-4033-93ce-002d5875f58a")
        val WHOOP5_RESPONSE_CHAR: UUID = UUID.fromString("fd4b0003-cce1-4033-93ce-002d5875f58a")
        val WHOOP5_EVENT_CHAR: UUID = UUID.fromString("fd4b0004-cce1-4033-93ce-002d5875f58a")
        val BATTERY_LEVEL_CHAR: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val HR_MEASUREMENT_CHAR: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")

        private fun putU32LE(dst: ByteArray, offset: Int, value: Long) {
            for (k in 0..3) dst[offset + k] = ((value shr (8 * k)) and 0xFFL).toByte()
        }

        /**
         * Pure deterministic 65-byte `GET_DATA_RANGE` body generator (`revision` + 16 u32 LE words).
         * [clocks] must contain exactly 4 `(seconds, rawFraction)` pairs; index 3 is `newestPageClock`.
         */
        fun dataRangeBody(
            readPage: Long,
            writePage: Long,
            trimPage: Long,
            wrapState: Long,
            capacityPages: Long,
            recordEstimate: Long,
            clocks: List<Pair<Long, Long>>,
            boundaryPage: Long = 0L,
            derivedWord: Long = 0L,
            revision: Int = 1,
        ): ByteArray {
            require(clocks.size == 4) { "GET_DATA_RANGE body requires exactly 4 clock pairs" }
            val b = ByteArray(DATA_RANGE_BODY_LENGTH)
            b[0] = (revision and 0xFF).toByte()
            putU32LE(b, 1, boundaryPage)
            putU32LE(b, 5, readPage)
            putU32LE(b, 9, writePage)
            putU32LE(b, 13, trimPage)
            putU32LE(b, 17, wrapState)
            putU32LE(b, 21, capacityPages)
            putU32LE(b, 25, recordEstimate)
            putU32LE(b, 29, derivedWord)
            for (i in 0 until 4) {
                putU32LE(b, 33 + i * 8, clocks[i].first)
                putU32LE(b, 37 + i * 8, clocks[i].second)
            }
            return b
        }

        /** Seal a WHOOP 5/MG frame with explicit [pad4] and 2-byte direction [header]. */
        fun sealWhoop5Frame(
            type: Int,
            strapSeq: Int,
            cmd: Int,
            payload: ByteArray,
            pad4: Boolean = false,
            header: ByteArray = byteArrayOf(1, 0),
        ): ByteArray {
            val rawInner = byteArrayOf(type.toByte(), (strapSeq and 0xFF).toByte(), (cmd and 0xFF).toByte()) + payload
            val pad = if (pad4) (4 - rawInner.size % 4) % 4 else 0
            val inner = if (pad == 0) rawInner else rawInner + ByteArray(pad)
            val declLen = inner.size + 4
            val head = byteArrayOf(
                0xAA.toByte(), 1,
                (declLen and 0xFF).toByte(), ((declLen ushr 8) and 0xFF).toByte(),
                header[0], header[1],
            )
            val c16 = Crc.crc16Modbus(head)
            val c32 = Crc.crc32(inner)
            val crc32Bytes = ByteArray(4).also { putU32LE(it, 0, c32) }
            return head + byteArrayOf((c16 and 0xFF).toByte(), (c16 ushr 8).toByte()) + inner + crc32Bytes
        }

        /** Seal a WHOOP 5/MG command response frame with explicit [pad4] and packet [type]. */
        fun sealWhoop5Response(
            strapSeq: Int,
            cmd: Int,
            hostSeq: Int,
            result: Int,
            body: ByteArray,
            pad4: Boolean = false,
            type: Int = TYPE_COMMAND_RESPONSE,
            header: ByteArray = byteArrayOf(1, 0),
        ): ByteArray = sealWhoop5Frame(
            type = type,
            strapSeq = strapSeq,
            cmd = cmd,
            payload = byteArrayOf((hostSeq and 0xFF).toByte(), (result and 0xFF).toByte()) + body,
            pad4 = pad4,
            header = header,
        )

        /** Seal a WHOOP 4.0 command response frame. */
        fun sealWhoop4Response(
            strapSeq: Int,
            cmd: Int,
            hostSeq: Int,
            result: Int,
            body: ByteArray,
            trailingPadZeroBytes: Int = 0,
            type: Int = TYPE_COMMAND_RESPONSE,
        ): ByteArray {
            val inner = byteArrayOf(
                type.toByte(), (strapSeq and 0xFF).toByte(), (cmd and 0xFF).toByte(),
                (hostSeq and 0xFF).toByte(), (result and 0xFF).toByte(),
            ) + body + ByteArray(trailingPadZeroBytes)
            val len = inner.size + 4
            val out = ByteArray(inner.size + 8)
            out[0] = 0xAA.toByte()
            out[1] = (len and 0xFF).toByte()
            out[2] = ((len ushr 8) and 0xFF).toByte()
            out[3] = Crc.crc8(byteArrayOf(out[1], out[2])).toByte()
            inner.copyInto(out, 4)
            putU32LE(out, len, Crc.crc32(inner))
            return out
        }
    }
}
