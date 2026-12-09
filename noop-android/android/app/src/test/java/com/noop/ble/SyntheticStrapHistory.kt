package com.noop.ble

import com.noop.protocol.Crc
import com.noop.protocol.MetadataType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Stateful hardware-free WHOOP 5/MG history ring & offload scenario for [SyntheticStrap] (W3.3 #64).
 *
 * Clean Kotlin port of the Apache-2.0 offload simulator model in
 * `third_party/whoop-rs-sim/src/sim.rs` (commit `36e5be95e67e4f9eb78a1af062ee3fa26bdd8221`,
 * Apache-2.0 — see `third_party/whoop-rs-sim/NOTICE` and `noop-android/PROVENANCE.md`).
 *
 * Synthetic only: deterministic xorshift PRNG, zero personal data, zero real serials or MACs.
 */
internal data class HistoryScenario(
    val capacityPages: Long = 131_072L,
    val initialTrimPage: Long = 1_000L,
    val initialWritePage: Long = 1_030L,
    val pagesPerChunk: Long = 10L,
    val recordsPerChunk: Int = 5,
    val completeFloorPages: Long = 6L,
    val maxEndResends: Int = 4,
    val endRetryIntervalMs: Long = 2_000L,
    val recordIntervalSec: Long = 6L,
    val baseUnix: Long = 1_760_000_000L,
    val restingHr: Int = 56,
    /** When non-null, writes u16 LE expected record count at this absolute frame offset in HISTORY_END. */
    val expectedCountOffset: Int? = null,
    /** Override expected count written into HISTORY_END (for shortfall tests); null uses chunk's actual count. */
    val expectedCountOverride: Int? = null,
    /** 0-based global record indices whose CRC32 trailer will be corrupted. */
    val crcBadAt: Set<Int> = emptySet(),
    /** 0-based global record indices whose unix timestamp is overridden (e.g. lost RTC = 100L). */
    val implausibleRtcAt: Map<Int, Long> = emptyMap(),
    /** Map from 1-based attempt number -> external trim page advance applied after that attempt ends unacked. */
    val externalTrimJumpAfterAttempt: Map<Int, Long> = emptyMap(),
    /** When true, SEND_HISTORICAL_DATA emits nothing (simulates firmware that never starts offload). */
    val silentNoStart: Boolean = false,
    /** Delay between PENDING(2) and SUCCESS(1) on dynamic GET_DATA_RANGE replies. */
    val dataRangePendingDelayMs: Long = 100L,
    val sendDataRangePending: Boolean = true,
)

/**
 * Stateful WHOOP 5/MG history ring state machine embedded in [SyntheticStrap].
 */
internal class SyntheticStrapHistory(
    private val scenario: HistoryScenario,
    @Suppress("UNUSED_PARAMETER") seed: Long = SyntheticStrap.DEFAULT_SEED,
) {
    enum class State { IDLE, AWAITING_ACK }

    private var state: State = State.IDLE
    var trimPage: Long = scenario.initialTrimPage
        private set
    var writePage: Long = scenario.initialWritePage
        private set
    var wrapState: Long = 0L
        private set

    private var attemptCount: Int = 0
    private var strapSeq: Int = 1
    private var activeChunkToken: ByteArray? = null
    private var activeChunkPages: Long = 0L
    private var activeChunkEndUnix: Long = scenario.baseUnix
    private var activeChunkFrames: List<ByteArray> = emptyList()
    private var activeChunkExpectedCount: Int? = null
    private var endResends: Int = 0
    private var nextEndRetryAtMs: Long? = null

    val currentState: State get() = state
    val attemptsStarted: Int get() = attemptCount
    val currentEndResends: Int get() = endResends

    val backlogPages: Long
        get() = if (writePage >= trimPage) {
            writePage - trimPage
        } else {
            (scenario.capacityPages - trimPage) + writePage
        }

    val recordEstimate: Long
        get() {
            val pages = backlogPages
            if (pages <= 0L) return 0L
            return maxOf(1L, (pages * scenario.recordsPerChunk) / maxOf(1L, scenario.pagesPerChunk))
        }

    /** Dynamic 65-byte GET_DATA_RANGE reply reflecting current ring pointers. */
    fun dataRangeReply(hostSeq: Int, nowMs: Long): List<SyntheticStrap.StrapEvent> {
        val newestSec = scenario.baseUnix + maxOf(0L, backlogPages) * scenario.recordIntervalSec
        val body = SyntheticStrap.dataRangeBody(
            readPage = trimPage,
            writePage = writePage,
            trimPage = trimPage,
            wrapState = wrapState,
            capacityPages = scenario.capacityPages,
            recordEstimate = recordEstimate,
            clocks = listOf(
                0L to 0L,
                0L to 0L,
                scenario.baseUnix to 0L,
                newestSec to 16_384L,
            ),
        )
        return buildList {
            if (scenario.sendDataRangePending) {
                add(
                    SyntheticStrap.StrapEvent.Notification(
                        atMs = nowMs,
                        charUuid = SyntheticStrap.WHOOP5_RESPONSE_CHAR,
                        value = SyntheticStrap.sealWhoop5Response(
                            strapSeq = nextSeq(),
                            cmd = SyntheticStrap.CMD_GET_DATA_RANGE,
                            hostSeq = hostSeq,
                            result = SyntheticStrap.RESULT_PENDING.toInt(),
                            body = ByteArray(0),
                            pad4 = true,
                            header = byteArrayOf(0, 1),
                        ),
                    ),
                )
            }
            add(
                SyntheticStrap.StrapEvent.Notification(
                    atMs = nowMs + if (scenario.sendDataRangePending) scenario.dataRangePendingDelayMs else 0L,
                    charUuid = SyntheticStrap.WHOOP5_RESPONSE_CHAR,
                    value = SyntheticStrap.sealWhoop5Response(
                        strapSeq = nextSeq(),
                        cmd = SyntheticStrap.CMD_GET_DATA_RANGE,
                        hostSeq = hostSeq,
                        result = SyntheticStrap.RESULT_SUCCESS.toInt(),
                        body = body,
                        pad4 = true,
                        header = byteArrayOf(0, 1),
                    ),
                ),
            )
        }
    }

    /** Handle `SEND_HISTORICAL_DATA (22)`. */
    fun onSendHistorical(hostSeq: Int, nowMs: Long): List<SyntheticStrap.StrapEvent> {
        attemptCount++
        if (scenario.silentNoStart) {
            state = State.IDLE
            nextEndRetryAtMs = null
            return emptyList()
        }
        val out = ArrayList<SyntheticStrap.StrapEvent>()
        out += SyntheticStrap.StrapEvent.Notification(
            atMs = nowMs,
            charUuid = SyntheticStrap.WHOOP5_RESPONSE_CHAR,
            value = SyntheticStrap.sealWhoop5Response(
                strapSeq = nextSeq(),
                cmd = SyntheticStrap.CMD_SEND_HISTORICAL,
                hostSeq = hostSeq,
                result = SyntheticStrap.RESULT_SUCCESS.toInt(),
                body = ByteArray(0),
                pad4 = false,
                header = byteArrayOf(0, 1),
            ),
        )
        if (backlogPages <= scenario.completeFloorPages) {
            state = State.IDLE
            nextEndRetryAtMs = null
            out += metadataEvent(MetadataType.HISTORY_COMPLETE, scenario.baseUnix, ByteArray(8), null, nowMs)
            return out
        }
        out += metadataEvent(MetadataType.HISTORY_START, scenario.baseUnix, ByteArray(8), null, nowMs)
        out += emitCurrentChunk(nowMs)
        return out
    }

    /** Handle `HISTORICAL_DATA_RESULT (23)` with raw command payload bytes. */
    fun onHistoryAck(hostSeq: Int, payload: ByteArray, nowMs: Long): List<SyntheticStrap.StrapEvent> {
        val out = ArrayList<SyntheticStrap.StrapEvent>()
        out += SyntheticStrap.StrapEvent.Notification(
            atMs = nowMs,
            charUuid = SyntheticStrap.WHOOP5_RESPONSE_CHAR,
            value = SyntheticStrap.sealWhoop5Response(
                strapSeq = nextSeq(),
                cmd = CMD_HISTORICAL_DATA_RESULT,
                hostSeq = hostSeq,
                result = SyntheticStrap.RESULT_SUCCESS.toInt(),
                body = ByteArray(0),
                pad4 = false,
                header = byteArrayOf(0, 1),
            ),
        )
        if (state != State.AWAITING_ACK) return out
        val expectedToken = activeChunkToken ?: return out

        // Failure ACK `[0x00, 0x00]` (unpadded 2 B or WHOOP 5 pad4-padded 5 B all-zero): re-stream
        // the current chunk byte-identically without advancing trim.
        val isFailureAck = (payload.size == 2 || payload.size == 5) && payload.all { it.toInt() == 0 }
        if (isFailureAck) {
            endResends = 0
            out += replayActiveChunk(nowMs)
            return out
        }

        // Positive ACK `[0x01] + exact 8-byte token`: advance trim and stream next chunk or COMPLETE.
        val exactMatch = payload.size == 9 &&
            payload[0].toInt() == 0x01 &&
            payload.copyOfRange(1, 9).contentEquals(expectedToken)
        if (!exactMatch) {
            // Mismatched token (e.g. rebuilt token with wrong secondWord): refuse & resend END without advancing.
            out += metadataEvent(
                MetadataType.HISTORY_END,
                activeChunkEndUnix,
                expectedToken,
                activeChunkExpectedCount,
                nowMs,
            )
            nextEndRetryAtMs = nowMs + scenario.endRetryIntervalMs
            return out
        }

        // Advance trimPage modularly through capacityPages.
        val prevTrim = trimPage
        trimPage = (trimPage + activeChunkPages) % scenario.capacityPages
        if (trimPage < prevTrim) wrapState += 1L
        activeChunkToken = null
        activeChunkFrames = emptyList()
        endResends = 0

        if (backlogPages <= scenario.completeFloorPages) {
            state = State.IDLE
            nextEndRetryAtMs = null
            out += metadataEvent(MetadataType.HISTORY_COMPLETE, activeChunkEndUnix, ByteArray(8), null, nowMs)
        } else {
            out += emitCurrentChunk(nowMs)
        }
        return out
    }

    /** Handle `ABORT_HISTORICAL_TRANSMITS (20)`: stop immediately without advancing trim. */
    fun onAbort(hostSeq: Int, nowMs: Long): List<SyntheticStrap.StrapEvent> {
        state = State.IDLE
        nextEndRetryAtMs = null
        activeChunkToken = null
        activeChunkFrames = emptyList()
        endResends = 0
        return listOf(
            SyntheticStrap.StrapEvent.Notification(
                atMs = nowMs,
                charUuid = SyntheticStrap.WHOOP5_RESPONSE_CHAR,
                value = SyntheticStrap.sealWhoop5Response(
                    strapSeq = nextSeq(),
                    cmd = CMD_ABORT_HISTORICAL,
                    hostSeq = hostSeq,
                    result = SyntheticStrap.RESULT_SUCCESS.toInt(),
                    body = ByteArray(0),
                    pad4 = false,
                    header = byteArrayOf(0, 1),
                ),
            ),
        )
    }

    /** Next virtual timestamp when an END resend is due, or null if idle. */
    fun nextDueMs(): Long? = if (state == State.AWAITING_ACK) nextEndRetryAtMs else null

    /** Advance virtual clock to [atMs], resending END up to [HistoryScenario.maxEndResends] times then dropping to IDLE. */
    fun onTick(atMs: Long): List<SyntheticStrap.StrapEvent> {
        if (state != State.AWAITING_ACK) return emptyList()
        val due = nextEndRetryAtMs ?: return emptyList()
        if (atMs < due) return emptyList()

        if (endResends >= scenario.maxEndResends) {
            state = State.IDLE
            nextEndRetryAtMs = null
            // Simulate external central advancing trim after this unacked attempt if configured.
            val extJump = scenario.externalTrimJumpAfterAttempt[attemptCount]
            if (extJump != null && extJump > 0L) {
                trimPage = (trimPage + extJump) % scenario.capacityPages
            }
            return emptyList()
        }

        endResends += 1
        nextEndRetryAtMs = atMs + scenario.endRetryIntervalMs
        val token = activeChunkToken ?: return emptyList()
        return listOf(
            metadataEvent(MetadataType.HISTORY_END, activeChunkEndUnix, token, activeChunkExpectedCount, atMs),
        )
    }

    /** Apply an external trim advance directly (for testing external central drain). */
    fun advanceTrimExternally(pages: Long) {
        if (pages <= 0L) return
        trimPage = (trimPage + pages) % scenario.capacityPages
    }

    /** Simulate the strap banking additional pages onto its flash ring between offload attempts. */
    fun advanceWritePages(pages: Long) {
        if (pages <= 0L) return
        val before = writePage
        val next = (before + pages) % scenario.capacityPages
        if (next < before) wrapState += 1L
        writePage = next
    }

    private fun emitCurrentChunk(nowMs: Long): List<SyntheticStrap.StrapEvent> {
        val pages = minOf(scenario.pagesPerChunk, backlogPages)
        val nextTrim = (trimPage + pages) % scenario.capacityPages
        val chunkOffsetFromStart = pagesOffsetFromInitial(trimPage)
        val baseRecordIdx = ((chunkOffsetFromStart / maxOf(1L, scenario.pagesPerChunk)) * scenario.recordsPerChunk).toInt()
        val frames = ArrayList<ByteArray>(scenario.recordsPerChunk)
        var lastUnix = scenario.baseUnix
        for (i in 0 until scenario.recordsPerChunk) {
            val globalIdx = baseRecordIdx + i
            val recUnix = scenario.implausibleRtcAt[globalIdx]
                ?: (scenario.baseUnix + globalIdx.toLong() * scenario.recordIntervalSec)
            if (recUnix > lastUnix && recUnix < 2_000_000_000L) lastUnix = recUnix
            var frame = buildR18HistoricalRecord(
                recordIndex = globalIdx.toLong(),
                unix = recUnix,
                bpm = scenario.restingHr + (globalIdx % 7),
                seed = globalIdx.toLong() + 1L,
            )
            if (globalIdx in scenario.crcBadAt) {
                frame = SyntheticStrap.corruptPayloadCrc(frame)
            }
            frames += frame
        }
        val token = buildNonDerivableToken(nextTrim, wrapState)
        activeChunkToken = token
        activeChunkPages = pages
        activeChunkEndUnix = lastUnix
        activeChunkFrames = frames
        activeChunkExpectedCount = scenario.expectedCountOffset?.let { scenario.expectedCountOverride ?: frames.size }
        endResends = 0
        state = State.AWAITING_ACK
        nextEndRetryAtMs = nowMs + scenario.endRetryIntervalMs
        return replayActiveChunk(nowMs)
    }

    private fun replayActiveChunk(nowMs: Long): List<SyntheticStrap.StrapEvent> {
        val token = activeChunkToken ?: return emptyList()
        val out = ArrayList<SyntheticStrap.StrapEvent>(activeChunkFrames.size + 1)
        for (f in activeChunkFrames) {
            out += SyntheticStrap.StrapEvent.Notification(
                atMs = nowMs,
                charUuid = SyntheticStrap.WHOOP5_DATA_CHAR,
                value = f.copyOf(),
            )
        }
        out += metadataEvent(
            MetadataType.HISTORY_END,
            activeChunkEndUnix,
            token,
            activeChunkExpectedCount,
            nowMs,
        )
        nextEndRetryAtMs = nowMs + scenario.endRetryIntervalMs
        return out
    }

    private fun pagesOffsetFromInitial(currentTrim: Long): Long =
        if (currentTrim >= scenario.initialTrimPage) {
            currentTrim - scenario.initialTrimPage
        } else {
            (scenario.capacityPages - scenario.initialTrimPage) + currentTrim
        }

    private fun metadataEvent(
        type: MetadataType,
        unix: Long,
        token: ByteArray,
        expectedCount: Int?,
        atMs: Long,
    ): SyntheticStrap.StrapEvent.Notification {
        val frame = buildMetadataFrame(
            type = type,
            strapSeq = nextSeq(),
            unix = unix,
            token = token,
            expectedCountOffset = scenario.expectedCountOffset,
            expectedCount = expectedCount,
        )
        return SyntheticStrap.StrapEvent.Notification(atMs, SyntheticStrap.WHOOP5_DATA_CHAR, frame)
    }

    private fun nextSeq(): Int = (strapSeq++ and 0xFF)

    companion object {
        const val CMD_ABORT_HISTORICAL = 20
        const val CMD_HISTORICAL_DATA_RESULT = 23
        const val TYPE_PUFFIN_METADATA = 56
        const val TYPE_HISTORICAL_DATA = 47
        const val R18_LAYOUT = 18

        /**
         * Build an 8-byte END token whose second word is deliberately non-derivable from the first,
         * matching `sim.rs`'s `chunk_token` conformance check.
         */
        fun buildNonDerivableToken(trimWord: Long, wrapWord: Long = 0L): ByteArray {
            val token = ByteArray(8)
            putU32Le(token, 0, trimWord)
            putU32Le(token, 4, (0xA5A5_0000L or ((trimWord xor wrapWord) and 0xFFFFL)))
            return token
        }

        /** Build a valid 40-byte WHOOP 5/MG METADATA frame (START / END / COMPLETE). */
        fun buildMetadataFrame(
            type: MetadataType,
            strapSeq: Int,
            unix: Long,
            token: ByteArray,
            expectedCountOffset: Int? = null,
            expectedCount: Int? = null,
        ): ByteArray {
            val frame = ByteArray(40)
            frame[0] = 0xAA.toByte()
            frame[1] = 0x01
            val declLen = frame.size - 8 // 32 -> payloadLimit = 36, CRC32 at 36..39
            frame[2] = (declLen and 0xFF).toByte()
            frame[3] = ((declLen ushr 8) and 0xFF).toByte()
            frame[4] = 0x01
            frame[5] = 0x00
            val c16 = Crc.crc16Modbus(frame, 0, 6)
            frame[6] = (c16 and 0xFF).toByte()
            frame[7] = ((c16 ushr 8) and 0xFF).toByte()
            frame[8] = TYPE_PUFFIN_METADATA.toByte()
            frame[9] = (strapSeq and 0xFF).toByte()
            frame[10] = type.rawValue.toByte()
            putU32Le(frame, 11, unix)
            token.copyInto(frame, destinationOffset = 21, startIndex = 0, endIndex = minOf(8, token.size))
            if (expectedCountOffset != null && expectedCount != null && expectedCountOffset + 2 <= 36) {
                frame[expectedCountOffset] = (expectedCount and 0xFF).toByte()
                frame[expectedCountOffset + 1] = ((expectedCount ushr 8) and 0xFF).toByte()
            }
            putU32Le(frame, frame.size - 4, Crc.crc32(frame, 8, frame.size - 4))
            return frame
        }

        /**
         * Build a valid 124-byte WHOOP 5/MG type-47 R18 biometric historical record that decodes
         * cleanly through `decodeHistorical` and `extractHistoricalStreams`.
         */
        fun buildR18HistoricalRecord(
            recordIndex: Long,
            unix: Long,
            bpm: Int,
            seed: Long = 1L,
        ): ByteArray {
            val frame = ByteArray(124)
            frame[0] = 0xAA.toByte()
            frame[1] = 0x01
            val declLen = frame.size - 8 // 116 -> payloadLimit = 120, CRC32 at 120..123
            frame[2] = (declLen and 0xFF).toByte()
            frame[3] = ((declLen ushr 8) and 0xFF).toByte()
            frame[4] = 0x01
            frame[5] = 0x00
            val c16 = Crc.crc16Modbus(frame, 0, 6)
            frame[6] = (c16 and 0xFF).toByte()
            frame[7] = ((c16 ushr 8) and 0xFF).toByte()
            frame[8] = TYPE_HISTORICAL_DATA.toByte()
            frame[9] = R18_LAYOUT.toByte()
            frame[10] = 0x80.toByte()
            putU32Le(frame, 11, recordIndex)
            putU32Le(frame, 15, unix)
            val clampedBpm = bpm.coerceIn(35, 200)
            frame[22] = clampedBpm.toByte()
            frame[23] = 2.toByte() // 2 R-R intervals
            val rrMs = (60_000 / clampedBpm).coerceIn(350, 1800)
            putU16Le(frame, 24, rrMs)
            putU16Le(frame, 26, rrMs + ((seed and 7L).toInt() - 3))
            frame[36] = 0x80.toByte() // valid HR quality flag
            putF32Le(frame, 41, 0.02f) // dynamic_acceleration
            putF32Le(frame, 45, 0.05f) // gravity_x
            putF32Le(frame, 49, 0.02f) // gravity_y
            putF32Le(frame, 53, 0.99f) // gravity_z
            putU16Le(frame, 73, 3350) // skin_temp_raw (33.50 C)
            putU32Le(frame, frame.size - 4, Crc.crc32(frame, 8, frame.size - 4))
            return frame
        }

        private fun putU16Le(dst: ByteArray, off: Int, value: Int) {
            dst[off] = (value and 0xFF).toByte()
            dst[off + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        private fun putU32Le(dst: ByteArray, off: Int, value: Long) {
            for (k in 0..3) dst[off + k] = ((value shr (8 * k)) and 0xFFL).toByte()
        }

        private fun putF32Le(dst: ByteArray, off: Int, value: Float) {
            val bits = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array()
            bits.copyInto(dst, off)
        }

        /**
         * Pure-JVM in-memory [com.noop.data.WhoopRepository] backed by a dynamic [com.noop.data.WhoopDao]
         * proxy so Robolectric/JVM history offload tests can persist decoded [com.noop.data.StreamBatch]
         * rows without native `libNoopCore.so` (`CoreShadow`).
         */
        fun inMemoryWhoopRepository(
            hrByTs: MutableMap<Long, Int>? = null,
            shouldFailInsert: () -> Boolean = { false },
        ): com.noop.data.WhoopRepository {
            val dao = java.lang.reflect.Proxy.newProxyInstance(
                com.noop.data.WhoopDao::class.java.classLoader,
                arrayOf(com.noop.data.WhoopDao::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "insertHr" -> {
                        if (shouldFailInsert()) throw java.io.IOException("simulated decoded DB write failure")
                        @Suppress("UNCHECKED_CAST")
                        val rows = args?.get(0) as? List<com.noop.data.HrSample> ?: emptyList()
                        if (hrByTs != null) {
                            for (r in rows) {
                                if (!hrByTs.containsKey(r.ts)) hrByTs[r.ts] = r.bpm
                            }
                        }
                        List(rows.size) { 1L }
                    }
                    "insertRr", "insertSpo2", "insertSkinTemp", "insertResp", "insertGravity",
                    "insertSteps", "insertSleepStates", "insertEvents", "insertBattery",
                    "insertPpgHr", "insertPpgWaveform", "insertEcgWaveform", "insertV18Aux",
                    -> {
                        if (shouldFailInsert()) throw java.io.IOException("simulated decoded DB write failure")
                        val list = args?.get(0) as? List<*> ?: emptyList<Any>()
                        List(list.size) { 1L }
                    }
                    // A suspend DAO method erases to Object; read its declared type off the Continuation so a
                    // List-returning one gets an empty list, as production's non-null signature promises.
                    else -> when (suspendReturnType(method) ?: method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        Double::class.javaPrimitiveType -> 0.0
                        Float::class.javaPrimitiveType -> 0f
                        List::class.java -> emptyList<Any>()
                        else -> null
                    }
                }
            } as com.noop.data.WhoopDao
            return com.noop.data.WhoopRepository(dao)
        }

        private fun suspendReturnType(method: java.lang.reflect.Method): Class<*>? {
            val cont = method.genericParameterTypes.lastOrNull() as? java.lang.reflect.ParameterizedType ?: return null
            if (cont.rawType != kotlin.coroutines.Continuation::class.java) return null
            val arg = cont.actualTypeArguments.single()
            val t = (arg as? java.lang.reflect.WildcardType)?.lowerBounds?.singleOrNull() ?: arg
            return ((t as? java.lang.reflect.ParameterizedType)?.rawType ?: t) as? Class<*>
        }
    }
}
