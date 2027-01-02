package com.noop.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit contracts for Build 9 JNI origin wire codes, wire timestamp/declaration extraction, and
 * [HistoryAdmission.classifyBlockCounts] shared by both `HistoryAdmission` and `HistorySync`.
 */
class HistoryAdmissionOriginTest {

    @Test
    fun originWireCodesMatchCrossLaneContract() {
        assertEquals(0, StrapFrameOrigin.UNKNOWN)
        assertEquals(1, StrapFrameOrigin.DATA_CHANNEL)
        assertEquals(2, StrapFrameOrigin.EVENT_CHANNEL)
        assertEquals(3, StrapFrameOrigin.COMMAND_CHANNEL)
        assertEquals(4, StrapFrameOrigin.AUX_CHANNEL)
    }

    @Test
    fun classifiesHistoricalLiveTrailingDuplicateAndUnverifiedEvents() {
        val newestRecord = 1_760_000_030L
        val endUnix = 1_760_000_200L

        // 30 records + 55 companions = 85 non-event; 3 verified DATA_CHANNEL events <= newestRecord + 1 live EVENT_CHANNEL double-tap.
        val mgBlock = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 85L,
            eventOrigins = mapOf(
                "e1" to setOf(StrapFrameOrigin.DATA_CHANNEL),
                "e2" to setOf(StrapFrameOrigin.DATA_CHANNEL),
                "e3" to setOf(StrapFrameOrigin.DATA_CHANNEL),
                "live04" to setOf(StrapFrameOrigin.EVENT_CHANNEL),
            ),
            eventTimestamps = mapOf(
                "e1" to newestRecord - 20L,
                "e2" to newestRecord - 10L,
                "e3" to newestRecord,
                "live04" to newestRecord - 5L, // Even with historical timestamp, EVENT_CHANNEL is excluded.
            ),
            newestRecordUnix = newestRecord,
            endUnix = endUnix,
        )
        assertEquals(88L, mgBlock.verifiedIntact)
        assertEquals(88L, mgBlock.actualAll)
        assertEquals(3, mgBlock.verifiedEvents)
        assertTrue(mgBlock.hasNonLiveEvents)

        // Pure EVENT_CHANNEL event alone marks hasNonLiveEvents = false (never blocks repeat END waiver).
        val pureLive = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 0L,
            eventOrigins = mapOf("live04" to setOf(StrapFrameOrigin.EVENT_CHANNEL)),
            eventTimestamps = mapOf("live04" to newestRecord + 5_000L),
            newestRecordUnix = newestRecord,
            endUnix = endUnix,
        )
        assertEquals(0L, pureLive.verifiedIntact)
        assertEquals(0L, pureLive.actualAll)
        assertFalse(pureLive.hasNonLiveEvents)

        // Trailing historical DATA_CHANNEL event (eventTime <= newest + 60s AND endUnix >= eventTime + 60s) passes.
        val trailingOk = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("trail" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("trail" to newestRecord + 10L),
            newestRecordUnix = newestRecord,
            endUnix = newestRecord + 130L,
        )
        assertEquals(5L, trailingOk.verifiedIntact)
        assertEquals(5L, trailingOk.actualAll)

        // Build 10 V2 Fix 2: intact DATA_CHANNEL events receive 1:1 credit regardless of record clock,
        // +60s/+3600s deltas, or live EVENT_CHANNEL mirroring (recordless/off-wrist/caught-up blocks).
        val freshData = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("fresh" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("fresh" to newestRecord + 1L),
            newestRecordUnix = newestRecord,
            endUnix = newestRecord + 2L,
        )
        assertEquals(5L, freshData.verifiedIntact)
        assertEquals(5L, freshData.actualAll)

        // Off-wrist charging DATA_CHANNEL events (+120s and +5000s after newest record) receive 1:1 credit.
        val offWristCharging = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf(
                "charge120" to setOf(StrapFrameOrigin.DATA_CHANNEL),
                "charge5000" to setOf(StrapFrameOrigin.DATA_CHANNEL),
            ),
            eventTimestamps = mapOf(
                "charge120" to newestRecord + 120L,
                "charge5000" to newestRecord + 5_000L,
            ),
            newestRecordUnix = newestRecord,
            endUnix = newestRecord + 5_010L,
        )
        assertEquals(6L, offWristCharging.verifiedIntact)
        assertEquals(6L, offWristCharging.actualAll)

        // Caught-up live-mirrored DATA_CHANNEL event (same payload seen on EVENT_CHANNEL and DATA_CHANNEL) receives 1:1 credit.
        val mirrored = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("dup" to setOf(StrapFrameOrigin.EVENT_CHANNEL, StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("dup" to newestRecord - 5L),
            newestRecordUnix = newestRecord,
            endUnix = endUnix,
        )
        assertEquals(5L, mirrored.verifiedIntact)
        assertEquals(5L, mirrored.actualAll)

        val normalizedMirrored = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("rawData05Seq2" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("rawData05Seq2" to newestRecord - 5L),
            newestRecordUnix = newestRecord,
            endUnix = endUnix,
            liveChannelEventKeys = setOf("normEventPayload"),
            eventNormalizedKeys = mapOf("rawData05Seq2" to "normEventPayload"),
        )
        assertEquals(5L, normalizedMirrored.verifiedIntact)
        assertEquals(5L, normalizedMirrored.actualAll)

        // UNKNOWN, COMMAND_CHANNEL, AUX_CHANNEL all STILL fail closed (0 credit, +1 actualAll) even when <= newestRecord.
        for (origin in listOf(StrapFrameOrigin.UNKNOWN, StrapFrameOrigin.COMMAND_CHANNEL, StrapFrameOrigin.AUX_CHANNEL)) {
            val unverified = HistoryAdmission.classifyBlockCounts(
                nonEventIntact = 4L,
                eventOrigins = mapOf("ev" to setOf(origin)),
                eventTimestamps = mapOf("ev" to newestRecord - 1L),
                newestRecordUnix = newestRecord,
                endUnix = endUnix,
            )
            assertEquals("origin=$origin verifiedIntact", 4L, unverified.verifiedIntact)
            assertEquals("origin=$origin actualAll", 5L, unverified.actualAll)
        }

        // Recordless block (newestRecordUnix == null) with DATA_CHANNEL event + console companions receives 1:1 credit.
        val recordlessData = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 3L,
            eventOrigins = mapOf("ev" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("ev" to newestRecord),
            newestRecordUnix = null,
            endUnix = endUnix,
        )
        assertEquals(4L, recordlessData.verifiedIntact)
        assertEquals(4L, recordlessData.actualAll)

        // Missing event timestamp on DATA_CHANNEL still credits 1:1 (channel provenance is authoritative).
        val noEventClockData = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("ev" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("ev" to null),
            newestRecordUnix = newestRecord,
            endUnix = endUnix,
        )
        assertEquals(5L, noEventClockData.verifiedIntact)
        assertEquals(5L, noEventClockData.actualAll)
    }

    @Test
    fun parsesWhoop4AndWhoop5WireTimestampsAndEndFields() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun wrapWhoop4(inner: ByteArray): ByteArray {
            val len = inner.size + 4
            val out = ByteArray(inner.size + 8)
            out[0] = 0xAA.toByte()
            out[1] = (len and 0xFF).toByte()
            out[2] = ((len ushr 8) and 0xFF).toByte()
            inner.copyInto(out, 4)
            return out
        }
        fun wrapWhoop5(inner: ByteArray): ByteArray {
            val len = inner.size + 4
            val out = ByteArray(inner.size + 12)
            out[0] = 0xAA.toByte()
            out[1] = 1
            out[2] = (len and 0xFF).toByte()
            out[3] = ((len ushr 8) and 0xFF).toByte()
            inner.copyInto(out, 8)
            return out
        }

        val w4End = wrapWhoop4(ByteArray(21).apply {
            this[0] = 49; this[2] = 2
            putU32Le(this, 3, 1_760_000_111L)
            putU32Le(this, 9, 5L)
        })
        assertEquals(1_760_000_111L, HistoryAdmission.endUnix(w4End, whoop5 = false))
        assertEquals(5L, HistoryAdmission.declaredWireFrameCount(w4End, whoop5 = false))
        assertNotNull(HistoryAdmission.endIdentityBytes(w4End, whoop5 = false))

        val w5End = wrapWhoop5(ByteArray(24).apply {
            this[0] = 49; this[2] = 2
            putU32Le(this, 3, 1_760_000_222L)
            putU32Le(this, 9, 88L)
        })
        assertEquals(36, w5End.size)
        assertEquals(1_760_000_222L, HistoryAdmission.endUnix(w5End, whoop5 = true))
        assertEquals(88L, HistoryAdmission.declaredWireFrameCount(w5End, whoop5 = true))
        assertNotNull(HistoryAdmission.endIdentityBytes(w5End, whoop5 = true))

        val w4Event = wrapWhoop4(ByteArray(12).apply { this[0] = 48; putU32Le(this, 4, 1_760_000_050L) })
        val w5Event = wrapWhoop5(ByteArray(14).apply { this[0] = 48; putU32Le(this, 4, 1_760_000_060L) })
        assertEquals(1_760_000_050L, HistoryAdmission.eventUnix(w4Event, whoop5 = false))
        assertEquals(1_760_000_060L, HistoryAdmission.eventUnix(w5Event, whoop5 = true))

        val w4Record = wrapWhoop4(ByteArray(20).apply { this[0] = 47; putU32Le(this, 7, 1_760_000_070L) })
        val w5Record = wrapWhoop5(ByteArray(20).apply { this[0] = 47; putU32Le(this, 7, 1_760_000_080L) })
        assertEquals(1_760_000_070L, HistoryAdmission.recordUnix(w4Record, whoop5 = false))
        assertEquals(1_760_000_080L, HistoryAdmission.recordUnix(w5Record, whoop5 = true))

        // Zero timestamp fails closed to null.
        val zeroEvent = wrapWhoop5(ByteArray(14).apply { this[0] = 48 })
        assertNull(HistoryAdmission.eventUnix(zeroEvent, whoop5 = true))

        // Normalized eventKey ignores outer seq byte and CRC32 trailer on both WHOOP 4 and WHOOP 5/MG.
        val w4EvSeq1 = wrapWhoop4(ByteArray(12).apply { this[0] = 48; this[1] = 1; this[2] = 14; putU32Le(this, 4, 1_760_000_050L) })
        val w4EvSeq9 = wrapWhoop4(ByteArray(12).apply { this[0] = 48; this[1] = 9; this[2] = 14; putU32Le(this, 4, 1_760_000_050L) })
        assertEquals(HistoryAdmission.eventKey(w4EvSeq1, whoop5 = false), HistoryAdmission.eventKey(w4EvSeq9, whoop5 = false))

        val w5EvSeq1 = wrapWhoop5(ByteArray(14).apply { this[0] = 48; this[1] = 1; this[2] = 14; putU32Le(this, 4, 1_760_000_060L) })
        val w5EvSeq9 = wrapWhoop5(ByteArray(14).apply { this[0] = 48; this[1] = 9; this[2] = 14; putU32Le(this, 4, 1_760_000_060L) })
        assertEquals(HistoryAdmission.eventKey(w5EvSeq1, whoop5 = true), HistoryAdmission.eventKey(w5EvSeq9, whoop5 = true))

        // Blocker 4: valid 1,244-byte WHOOP 5/MG type-52 IMU frame supplies baseTs and verifies an older DATA_CHANNEL event.
        fun makeImu52(ts: Long, countA: Int = 100, countB: Int = 100, innerLen: Int = 1232): ByteArray =
            wrapWhoop5(ByteArray(innerLen).apply {
                this[0] = 52
                putU32Le(this, 7, ts)
                this[16] = (countA and 0xFF).toByte()
                this[17] = ((countA ushr 8) and 0xFF).toByte()
                if (innerLen > 623) {
                    this[622] = (countB and 0xFF).toByte()
                    this[623] = ((countB ushr 8) and 0xFF).toByte()
                }
            })

        val validImu52 = makeImu52(1_760_000_500L)
        assertEquals(1244, validImu52.size)
        assertEquals(1_760_000_500L, HistoryAdmission.recordUnix(validImu52, whoop5 = true))
        assertNull("WHOOP 4 must reject type-52 IMU", HistoryAdmission.recordUnix(validImu52, whoop5 = false))
        assertNull("zero baseTs fails closed", HistoryAdmission.recordUnix(makeImu52(0L), whoop5 = true))
        assertNull("UInt32.max baseTs fails closed", HistoryAdmission.recordUnix(makeImu52(0xFFFF_FFFFL), whoop5 = true))
        assertNull("wrong countA fails closed", HistoryAdmission.recordUnix(makeImu52(1_760_000_500L, countA = 99), whoop5 = true))
        assertNull("wrong countB fails closed", HistoryAdmission.recordUnix(makeImu52(1_760_000_500L, countB = 99), whoop5 = true))
        assertNull("wrong length fails closed", HistoryAdmission.recordUnix(makeImu52(1_760_000_500L, innerLen = 1228), whoop5 = true))

        val mixedImuBlock = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 1L,
            eventOrigins = mapOf("olderEv" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("olderEv" to 1_760_000_470L),
            newestRecordUnix = HistoryAdmission.recordUnix(validImu52, whoop5 = true),
            endUnix = 1_760_000_600L,
        )
        assertEquals(2L, mixedImuBlock.verifiedIntact)
        assertEquals(2L, mixedImuBlock.actualAll)
        assertEquals(1, mixedImuBlock.verifiedEvents)

        // Blocker 2: UInt32.max END/record/event unix sentinels still fail closed to null.
        val maxEndW5 = wrapWhoop5(ByteArray(24).apply {
            this[0] = 49; this[2] = 2
            putU32Le(this, 3, 0xFFFF_FFFFL)
            putU32Le(this, 9, 5L)
        })
        assertNull(HistoryAdmission.endUnix(maxEndW5, whoop5 = true))
        val maxEvW5 = wrapWhoop5(ByteArray(14).apply {
            this[0] = 48
            putU32Le(this, 4, 0xFFFF_FFFFL)
        })
        assertNull(HistoryAdmission.eventUnix(maxEvW5, whoop5 = true))
        val unknownMaxEndCounts = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("unk" to setOf(StrapFrameOrigin.UNKNOWN)),
            eventTimestamps = mapOf("unk" to 1_760_000_005L),
            newestRecordUnix = 1_760_000_004L,
            endUnix = HistoryAdmission.endUnix(maxEndW5, whoop5 = true),
        )
        assertEquals(4L, unknownMaxEndCounts.verifiedIntact)
        assertEquals(5L, unknownMaxEndCounts.actualAll)
    }

    @Test
    fun admitsWireValidWhoop5PuffinWrappersOnlyOnDataChannel() {
        fun crc16Modbus(data: ByteArray, from: Int, to: Int): Int {
            var crc = 0xFFFF
            for (i in from until to) {
                crc = crc xor (data[i].toInt() and 0xFF)
                repeat(8) {
                    crc = if ((crc and 1) == 1) (crc ushr 1) xor 0xA001 else (crc ushr 1)
                }
            }
            return crc and 0xFFFF
        }
        fun crc32(data: ByteArray, from: Int, to: Int): Long {
            val c = java.util.zip.CRC32()
            c.update(data, from, to - from)
            return c.value
        }
        fun sealWhoop5(
            inner: ByteArray,
            routing: Int,
            format: Byte = 0x01,
        ): ByteArray {
            val declLen = inner.size + 4
            val out = ByteArray(inner.size + 12)
            out[0] = 0xAA.toByte()
            out[1] = format
            out[2] = (declLen and 0xFF).toByte()
            out[3] = ((declLen ushr 8) and 0xFF).toByte()
            out[4] = (routing and 0xFF).toByte()
            out[5] = ((routing ushr 8) and 0xFF).toByte()
            val c16 = crc16Modbus(out, 0, 6)
            out[6] = (c16 and 0xFF).toByte()
            out[7] = ((c16 ushr 8) and 0xFF).toByte()
            inner.copyInto(out, 8)
            val c32 = crc32(out, 8, 8 + inner.size)
            for (i in 0..3) out[8 + inner.size + i] = ((c32 ushr (8 * i)) and 0xFFL).toByte()
            return out
        }

        // Positive: types 53, 54, 55 with unfamiliar routing (0x0102, 0x0405) and familiar routing (0x0001) on WHOOP 5 DATA_CHANNEL.
        for (wrapperType in listOf(53, 54, 55)) {
            for (routing in listOf(0x0102, 0x0405, 0x0001)) {
                val frame = sealWhoop5(
                    inner = ByteArray(16).apply {
                        this[0] = wrapperType.toByte()
                        this[1] = 7
                        this[2] = 0x2A
                    },
                    routing = routing,
                )
                assertTrue(
                    "type=$wrapperType routing=0x%04X on WHOOP 5 DATA_CHANNEL must be admitted".format(routing),
                    HistoryAdmission.isWireValidPuffinHistoryWrapper(
                        frame = frame,
                        whoop5 = true,
                        originCode = StrapFrameOrigin.DATA_CHANNEL,
                    ),
                )
                // WHOOP 4 must reject.
                assertFalse(
                    "type=$wrapperType routing=0x%04X on WHOOP 4 must be rejected".format(routing),
                    HistoryAdmission.isWireValidPuffinHistoryWrapper(
                        frame = frame,
                        whoop5 = false,
                        originCode = StrapFrameOrigin.DATA_CHANNEL,
                    ),
                )
                // Non-DATA_CHANNEL origins must reject.
                for (badOrigin in listOf(
                    StrapFrameOrigin.UNKNOWN,
                    StrapFrameOrigin.EVENT_CHANNEL,
                    StrapFrameOrigin.COMMAND_CHANNEL,
                    StrapFrameOrigin.AUX_CHANNEL,
                )) {
                    assertFalse(
                        "type=$wrapperType origin=$badOrigin must be rejected",
                        HistoryAdmission.isWireValidPuffinHistoryWrapper(
                            frame = frame,
                            whoop5 = true,
                            originCode = badOrigin,
                        ),
                    )
                }
            }
        }

        val valid54 = sealWhoop5(
            inner = ByteArray(16).apply { this[0] = 54; this[1] = 3 },
            routing = 0x0102,
        )
        // Bad CRC-16 -> rejected.
        val badCrc16 = valid54.copyOf().also { it[6] = (it[6].toInt() xor 0x01).toByte() }
        assertFalse(HistoryAdmission.isWireValidPuffinHistoryWrapper(badCrc16, whoop5 = true, originCode = StrapFrameOrigin.DATA_CHANNEL))
        // Bad CRC-32 -> rejected.
        val badCrc32 = valid54.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        assertFalse(HistoryAdmission.isWireValidPuffinHistoryWrapper(badCrc32, whoop5 = true, originCode = StrapFrameOrigin.DATA_CHANNEL))
        // Wrong length (truncated & surplus trailing byte) -> rejected.
        assertFalse(HistoryAdmission.isWireValidPuffinHistoryWrapper(valid54.copyOf(valid54.size - 1), whoop5 = true, originCode = StrapFrameOrigin.DATA_CHANNEL))
        assertFalse(HistoryAdmission.isWireValidPuffinHistoryWrapper(valid54 + byteArrayOf(0), whoop5 = true, originCode = StrapFrameOrigin.DATA_CHANNEL))
        // Non-Format-1 -> rejected.
        val badFormat = sealWhoop5(inner = ByteArray(16).apply { this[0] = 54 }, routing = 0x0102, format = 0x02)
        assertFalse(HistoryAdmission.isWireValidPuffinHistoryWrapper(badFormat, whoop5 = true, originCode = StrapFrameOrigin.DATA_CHANNEL))
        // Generalized V2 Fix 1: ANY non-control, non-metadata Format 1 WHOOP 5 history body frame
        // (53, 54, 55, 60, 47, 48, 50, 52) on DATA_CHANNEL passes isWireValidWhoop5HistoryBodyFrame,
        // while commands (35..38), live streams (40, 41, 43, 51), and metadata (49, 56) ALWAYS reject!
        for (bodyType in listOf(47, 48, 50, 52, 53, 54, 55, 60)) {
            val bodyFrame = sealWhoop5(
                inner = ByteArray(16).apply { this[0] = bodyType.toByte() },
                routing = 0x0102,
            )
            assertTrue(
                "history body type=$bodyType on WHOOP 5 DATA_CHANNEL must pass generalized check",
                HistoryAdmission.isWireValidWhoop5HistoryBodyFrame(
                    frame = bodyFrame,
                    whoop5 = true,
                    originCode = StrapFrameOrigin.DATA_CHANNEL,
                ),
            )
            assertFalse(
                "history body type=$bodyType on EVENT_CHANNEL must reject",
                HistoryAdmission.isWireValidWhoop5HistoryBodyFrame(
                    frame = bodyFrame,
                    whoop5 = true,
                    originCode = StrapFrameOrigin.EVENT_CHANNEL,
                ),
            )
        }
        // Strict routing types (commands 35..38, live 40/41/43/51, metadata 49/56) with unfamiliar routing -> rejected.
        for (strictType in listOf(35, 36, 37, 38, 40, 41, 43, 49, 51, 56)) {
            val strictFrame = sealWhoop5(
                inner = ByteArray(16).apply { this[0] = strictType.toByte() },
                routing = 0x0102,
            )
            assertFalse(
                "strict-routing type=$strictType must be rejected by generalized history body check",
                HistoryAdmission.isWireValidWhoop5HistoryBodyFrame(
                    frame = strictFrame,
                    whoop5 = true,
                    originCode = StrapFrameOrigin.DATA_CHANNEL,
                ),
            )
        }
        // Non-wrapper types (47, 48, 49, 50, 52, 56, 36, 38) -> still rejected by Puffin-specific subset check.
        for (otherType in listOf(36, 38, 47, 48, 49, 50, 52, 56)) {
            val otherFrame = sealWhoop5(
                inner = ByteArray(16).apply { this[0] = otherType.toByte() },
                routing = 0x0102,
            )
            assertFalse(
                "non-wrapper type=$otherType must be rejected",
                HistoryAdmission.isWireValidPuffinHistoryWrapper(
                    frame = otherFrame,
                    whoop5 = true,
                    originCode = StrapFrameOrigin.DATA_CHANNEL,
                ),
            )
        }
    }

    /**
     * Build 10 V3 Blocker 3 & Blocker 9 contracts:
     * - Sentinel `endUnix` (`0` or `0xFFFF_FFFF` / `UInt32.max`) rejects `DATA_CHANNEL` event credit
     *   (`0` verified, `+1` actualAll) while valid `endUnix` keeps `1:1` credit intact.
     * - `StrapBlockAnswer.parse` consumes explicit `"stopSync": true` independently of `"log"` text.
     */
    @Test
    fun sentinelEndUnixRejectsDataChannelEventCreditAndStopSyncParsesExplicitly() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun wrapWhoop5(inner: ByteArray): ByteArray {
            val len = inner.size + 4
            val out = ByteArray(inner.size + 12)
            out[0] = 0xAA.toByte()
            out[1] = 1
            out[2] = (len and 0xFF).toByte()
            out[3] = ((len ushr 8) and 0xFF).toByte()
            inner.copyInto(out, 8)
            return out
        }

        val maxEnd = wrapWhoop5(ByteArray(24).apply {
            this[0] = 49; this[2] = 2
            putU32Le(this, 3, 0xFFFF_FFFFL)
            putU32Le(this, 9, 5L)
        })
        val zeroEnd = wrapWhoop5(ByteArray(24).apply {
            this[0] = 49; this[2] = 2
            putU32Le(this, 3, 0L)
            putU32Le(this, 9, 5L)
        })
        val validEnd = wrapWhoop5(ByteArray(24).apply {
            this[0] = 49; this[2] = 2
            putU32Le(this, 3, 1_760_000_200L)
            putU32Le(this, 9, 5L)
        })
        assertTrue(HistoryAdmission.hasInvalidSentinelEndUnix(maxEnd, whoop5 = true))
        assertTrue(HistoryAdmission.hasInvalidSentinelEndUnix(zeroEnd, whoop5 = true))
        assertFalse(HistoryAdmission.hasInvalidSentinelEndUnix(validEnd, whoop5 = true))

        val sentinelCounts = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("ev" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("ev" to 1_760_000_031L),
            newestRecordUnix = 1_760_000_030L,
            endUnix = null,
            endUnixIsSentinel = true,
        )
        assertEquals("sentinel endUnix must give 0 event credit", 4L, sentinelCounts.verifiedIntact)
        assertEquals("sentinel endUnix still counts event in actualAll", 5L, sentinelCounts.actualAll)
        assertEquals(0, sentinelCounts.verifiedEvents)

        val validCounts = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = 4L,
            eventOrigins = mapOf("ev" to setOf(StrapFrameOrigin.DATA_CHANNEL)),
            eventTimestamps = mapOf("ev" to 1_760_000_031L),
            newestRecordUnix = 1_760_000_030L,
            endUnix = 1_760_000_200L,
            endUnixIsSentinel = false,
        )
        assertEquals(5L, validCounts.verifiedIntact)
        assertEquals(5L, validCounts.actualAll)

        // Blocker 9: explicit JSON "stopSync": true parses cleanly even with empty log.
        val stopJson = """
            {"verdict":{"held":{"because":"frameMissed"}},"found":{"frames":1,"records":1,"readRows":{},"leftOut":{"counts":{}},"newRows":{}},"stalled":false,"stopSync":true,"log":[]}
        """.trimIndent()
        val parsedStop = StrapBlockAnswer.parse(stopJson)
        assertEquals("frameMissed", parsedStop.heldBecause)
        assertTrue("explicit stopSync=true must parse", parsedStop.stopSync)

        val noStopJson = """
            {"verdict":{"held":{"because":"frameMissed"}},"found":{"frames":1,"records":1,"readRows":{},"leftOut":{"counts":{}},"newRows":{}},"stalled":false,"log":["Stopping sync retries"]}
        """.trimIndent()
        val parsedNoStop = StrapBlockAnswer.parse(noStopJson)
        assertFalse("omitted stopSync defaults to false", parsedNoStop.stopSync)
    }

    /**
     * Build 12 red-before-green contract:
     * - Outer transport `seq`-only change preserves identical `endIdentityBytes` (exact-repeat path intact).
     * - Seconds-only change OR subsecond-only change produces distinct `endIdentityBytes` so neither can waive
     *   the declared frame count or mint a grant on an empty END.
     * - Phase 1 `StrapBlockAnswer.parse` decodes `pendingHostRawConfirm`, `pendingEndData`,
     *   `pendingReceiptDigest`, and redacted `adjacentEndDiag`, and fails closed if `pendingHostRawConfirm=true`
     *   is paired with a `tell` verdict.
     */
    @Test
    fun clockChangedEmptyEndNeverMintsGrant() {
        fun putU16Le(dst: ByteArray, off: Int, v: Int) {
            dst[off] = (v and 0xFF).toByte()
            dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun wrapWhoop5End(
            seq: Int,
            unix: Long,
            subsec: Int,
            declared: Long,
            trim: Long,
            secondWord: ByteArray = byteArrayOf(0x11, 0x22, 0x33, 0x44),
        ): ByteArray {
            val inner = ByteArray(24).apply {
                this[0] = 49
                this[1] = (seq and 0xFF).toByte()
                this[2] = 2
                putU32Le(this, 3, unix)
                putU16Le(this, 7, subsec)
                putU32Le(this, 9, declared)
                putU32Le(this, 13, trim)
                secondWord.copyInto(this, 17)
            }
            val len = inner.size + 4
            val out = ByteArray(inner.size + 12)
            out[0] = 0xAA.toByte()
            out[1] = 1
            out[2] = (len and 0xFF).toByte()
            out[3] = ((len ushr 8) and 0xFF).toByte()
            inner.copyInto(out, 8)
            return out
        }

        val base = wrapWhoop5End(seq = 1, unix = 1_760_000_200L, subsec = 0x0123, declared = 60L, trim = 14L)
        val seqOnly = wrapWhoop5End(seq = 9, unix = 1_760_000_200L, subsec = 0x0123, declared = 60L, trim = 14L)
        val secChanged = wrapWhoop5End(seq = 2, unix = 1_760_000_202L, subsec = 0x0123, declared = 60L, trim = 14L)
        val subsecChanged = wrapWhoop5End(seq = 3, unix = 1_760_000_200L, subsec = 0x0124, declared = 60L, trim = 14L)
        val declChanged = wrapWhoop5End(seq = 4, unix = 1_760_000_200L, subsec = 0x0123, declared = 62L, trim = 14L)
        val secondWordChanged = wrapWhoop5End(
            seq = 5, unix = 1_760_000_200L, subsec = 0x0123, declared = 60L, trim = 14L,
            secondWord = byteArrayOf(0x55, 0x66, 0x77, 0x78),
        )

        val baseId = HistoryAdmission.endIdentityBytes(base, whoop5 = true)!!
        val seqOnlyId = HistoryAdmission.endIdentityBytes(seqOnly, whoop5 = true)!!
        val secChangedId = HistoryAdmission.endIdentityBytes(secChanged, whoop5 = true)!!
        val subsecChangedId = HistoryAdmission.endIdentityBytes(subsecChanged, whoop5 = true)!!
        val declChangedId = HistoryAdmission.endIdentityBytes(declChanged, whoop5 = true)!!
        val wordChangedId = HistoryAdmission.endIdentityBytes(secondWordChanged, whoop5 = true)!!

        assertEquals(18, baseId.size)
        assertEquals(0x0123, HistoryAdmission.endSubsec(base, whoop5 = true))
        assertEquals(0x0124, HistoryAdmission.endSubsec(subsecChanged, whoop5 = true))
        assertArrayEquals("outer seq-only change preserves exact-repeat identity", baseId, seqOnlyId)
        assertFalse("seconds-only change must NOT match exact-repeat identity", baseId.contentEquals(secChangedId))
        assertFalse("subsecond-only change must NOT match exact-repeat identity", baseId.contentEquals(subsecChangedId))
        assertFalse("declared count change must NOT match exact-repeat identity", baseId.contentEquals(declChangedId))
        assertFalse("second token word change must NOT match exact-repeat identity", baseId.contentEquals(wordChangedId))

        // Phase 1 JSON parsing: pendingHostRawConfirm=true keeps verdict held (endData=null) and decodes metadata.
        val digest64 = "a".repeat(64)
        val phase1Json = """
            {
              "verdict": {"held": {"because": "rawNotStored"}},
              "found": {"frames": 62, "records": 60, "readRows": {}, "leftOut": {"counts": {}}, "newRows": {}},
              "stalled": false,
              "stopSync": false,
              "pendingHostRawConfirm": true,
              "pendingEndData": "0e00000011223344",
              "pendingReceiptDigest": "$digest64",
              "adjacentEndDiag": {
                "fullTokenEqual": false,
                "secondsEqual": false,
                "subsecondEqual": false,
                "declarationEqual": false,
                "startSinceAccepted": true,
                "bodySinceAccepted": true,
                "lossSinceAccepted": false,
                "receiptMatched": true,
                "hostSubmitted": true,
                "rangeEligible": true
              },
              "log": []
            }
        """.trimIndent()
        val parsedPhase1 = StrapBlockAnswer.parse(phase1Json)
        assertNull("Phase 1 must never emit endData grant", parsedPhase1.endData)
        assertEquals("rawNotStored", parsedPhase1.heldBecause)
        assertTrue(parsedPhase1.pendingHostRawConfirm)
        assertEquals("0e00000011223344", parsedPhase1.pendingEndData)
        assertEquals(digest64, parsedPhase1.pendingReceiptDigest)
        assertTrue("Phase 1 still marks rowsAreStored=true (rows banked in SQLite)", parsedPhase1.rowsAreStored)
        val diag = parsedPhase1.adjacentEndDiag
        assertNotNull(diag)
        assertFalse(diag!!.fullTokenEqual)
        assertTrue(diag.startSinceAccepted)
        assertTrue(diag.bodySinceAccepted)
        assertFalse(diag.lossSinceAccepted)
        assertTrue(diag.receiptMatched)
        assertTrue(diag.hostSubmitted)
        assertTrue(diag.rangeEligible)

        // Explicit JSON null values must parse as Kotlin null (never literal "null").
        val nullFieldsJson = """
            {
              "verdict": {"held": {"because": "frameMissed"}},
              "found": {"frames": 0, "records": 0, "readRows": {}, "leftOut": {"counts": {}}, "newRows": {}},
              "stalled": false,
              "pendingHostRawConfirm": false,
              "pendingEndData": null,
              "pendingReceiptDigest": null,
              "adjacentEndDiag": null,
              "log": []
            }
        """.trimIndent()
        val parsedNulls = StrapBlockAnswer.parse(nullFieldsJson)
        assertFalse(parsedNulls.pendingHostRawConfirm)
        assertNull(parsedNulls.pendingEndData)
        assertNull(parsedNulls.pendingReceiptDigest)
        assertNull(parsedNulls.adjacentEndDiag)

        // Contradictory JSON (pendingHostRawConfirm=true combined with verdict.tell) MUST fail closed to NO_ANSWER.
        val illegalPendingWithTell = """
            {
              "verdict": {"tell": {"endData": "0e00000011223344"}},
              "found": {"frames": 62, "records": 60, "readRows": {}, "leftOut": {"counts": {}}, "newRows": {}},
              "stalled": false,
              "pendingHostRawConfirm": true,
              "pendingEndData": "0e00000011223344",
              "pendingReceiptDigest": "$digest64"
            }
        """.trimIndent()
        val parsedIllegal = StrapBlockAnswer.parse(illegalPendingWithTell)
        assertNull(parsedIllegal.endData)
        assertEquals(StrapBlockAnswer.NO_ANSWER, parsedIllegal.heldBecause)
        assertFalse(parsedIllegal.pendingHostRawConfirm)
    }

    /**
     * Build 12 red-before-green contract:
     * - `CoreShadow.recordHostAckSubmitted` fails closed (`false`) for any invalid handle, block,
     *   token length, digest length, `rawDurable=false`, or latched store.
     * - `AdjacentEndDiagnostics.redactedLogLine` emits strictly redacted booleans (zero raw clocks/PII).
     * - Truncated or zero-declared ENDs fail closed in wire parsing.
     */
    @Test
    fun onlySubmittedDurablePredecessorCanQualify() {
        val token8 = byteArrayOf(14, 0, 0, 0, 1, 2, 3, 4)
        val digest64 = "b".repeat(64)
        var invokerCalls = 0
        val recordingInvoker: (Long, Long, ByteArray, String, Boolean, Long) -> Boolean = { _, _, _, _, _, _ ->
            invokerCalls++
            true
        }

        assertFalse("rawDurable=false must fail closed", CoreShadow.recordHostAckSubmitted(1L, 1L, token8, digest64, rawDurable = false, invoker = recordingInvoker))
        assertFalse("sync <= 0 must fail closed", CoreShadow.recordHostAckSubmitted(0L, 1L, token8, digest64, rawDurable = true, invoker = recordingInvoker))
        assertFalse("block <= 0 must fail closed", CoreShadow.recordHostAckSubmitted(1L, 0L, token8, digest64, rawDurable = true, invoker = recordingInvoker))
        assertFalse("short token (!= 8B) must fail closed", CoreShadow.recordHostAckSubmitted(1L, 1L, byteArrayOf(1, 2, 3, 4), digest64, rawDurable = true, invoker = recordingInvoker))
        assertFalse("short digest (!= 64 hex) must fail closed", CoreShadow.recordHostAckSubmitted(1L, 1L, token8, "abcd", rawDurable = true, invoker = recordingInvoker))
        assertFalse("uppercase digest must fail closed", CoreShadow.recordHostAckSubmitted(1L, 1L, token8, "B".repeat(64), rawDurable = true, invoker = recordingInvoker))
        assertEquals("rejected calls must never invoke JNI", 0, invokerCalls)

        assertTrue("valid durable submitted proof forwards cleanly", CoreShadow.recordHostAckSubmitted(7L, 2L, token8, digest64, rawDurable = true, invoker = recordingInvoker))
        assertEquals(1, invokerCalls)

        // UnsatisfiedLinkError fails closed for both new JNI methods (stale .so safety).
        assertFalse(
            "UnsatisfiedLinkError on strapRecordHostAckSubmitted fails closed to false",
            CoreShadow.recordHostAckSubmitted(7L, 2L, token8, digest64, rawDurable = true) { _, _, _, _, _, _ ->
                throw UnsatisfiedLinkError("stale libgoose_core.so")
            },
        )
        val stalePhase2 = CoreShadow.confirmCandidateRawDurable(7L, 2L, token8, digest64, 62, 4096L, "c".repeat(64)) { _, _, _, _, _, _, _, _ ->
            throw UnsatisfiedLinkError("stale libgoose_core.so")
        }
        assertNull("UnsatisfiedLinkError on Phase 2 must emit no endData", stalePhase2.endData)
        assertEquals("rawNotStored", stalePhase2.heldBecause)
        assertFalse(stalePhase2.pendingHostRawConfirm)

        // Blocker 4: CoreShadow.syncNoteLoss validates inputs and fails closed on UnsatisfiedLinkError.
        var noteLossCalls = 0
        val noteLossInvoker: (Long, Long, Long) -> Boolean = { _, _, _ ->
            noteLossCalls++
            true
        }
        assertFalse("sync <= 0 must fail closed", CoreShadow.syncNoteLoss(0L, 1L, invoker = noteLossInvoker))
        assertFalse("block < 0 must fail closed", CoreShadow.syncNoteLoss(7L, -1L, invoker = noteLossInvoker))
        assertEquals("invalid noteLoss args must never invoke JNI", 0, noteLossCalls)
        assertTrue("valid noteLoss forwards cleanly", CoreShadow.syncNoteLoss(7L, 2L, 5_000L, invoker = noteLossInvoker))
        assertEquals(1, noteLossCalls)
        assertFalse(
            "UnsatisfiedLinkError on strapSyncNoteLoss fails closed to false",
            CoreShadow.syncNoteLoss(7L, 2L, 5_000L) { _, _, _ ->
                throw UnsatisfiedLinkError("stale libgoose_core.so")
            },
        )

        val diag = AdjacentEndDiagnostics(
            fullTokenEqual = true,
            secondsEqual = false,
            subsecondEqual = true,
            declarationEqual = true,
            startSinceAccepted = false,
            bodySinceAccepted = false,
            lossSinceAccepted = false,
            receiptMatched = true,
            hostSubmitted = true,
            rangeEligible = false,
        )
        val line = diag.redactedLogLine
        assertEquals(
            "Frames: adjacentEnd fullTokenEq=true secEq=false subsecEq=true declEq=true " +
                "startSince=false bodySince=false lossSince=false receiptMatch=true hostSubmitted=true rangeEligible=false",
            line,
        )
        assertFalse("redacted log line must contain no raw Unix digits", Regex("\\d{8,}").containsMatchIn(line))

        // WHOOP 4 subsecond extraction and truncated frame fail-closed checks.
        val w4End = ByteArray(29).apply {
            this[0] = 0xAA.toByte()
            this[1] = 25
            this[2] = 0
            this[4] = 49
            this[6] = 2
            this[11] = 0x34
            this[12] = 0x12
        }
        assertEquals(0x1234, HistoryAdmission.endSubsec(w4End, whoop5 = false))
        assertNull("truncated END must fail closed for subsec", HistoryAdmission.endSubsec(ByteArray(12), whoop5 = true))
        assertNull("truncated END must fail closed for identity", HistoryAdmission.endIdentityBytes(ByteArray(20), whoop5 = true))
    }

    /**
     * Build 12 V4 opt-in manual hold-clear JNI bridge contract:
     * - `CoreShadow.hasPersistedHold` and `CoreShadow.clearPersistedHold` fail closed (`false`) on
     *   blank `deviceId`, `UnsatisfiedLinkError`, and closed `CoreStoreLatch` (`refusesWrites`).
     * - Non-blank `deviceId` forwards the exact canonical strap ID string unchanged.
     */
    @Test
    fun persistedHoldCheckAndClearFailClosed() {
        val seenHas = mutableListOf<String>()
        val seenClear = mutableListOf<String>()
        val hasInvoker: (String) -> Boolean = { id -> seenHas += id; true }
        val clearInvoker: (String) -> Boolean = { id -> seenClear += id; true }

        // Blank / whitespace deviceId fails closed without calling JNI.
        assertFalse(CoreShadow.hasPersistedHold("", invoker = hasInvoker))
        assertFalse(CoreShadow.hasPersistedHold("   ", invoker = hasInvoker))
        assertFalse(CoreShadow.clearPersistedHold("", invoker = clearInvoker))
        assertFalse(CoreShadow.clearPersistedHold("  ", invoker = clearInvoker))
        assertEquals(emptyList<String>(), seenHas)
        assertEquals(emptyList<String>(), seenClear)

        // Exact canonical deviceId forwards unchanged.
        assertTrue(CoreShadow.hasPersistedHold("my-whoop", invoker = hasInvoker))
        assertTrue(CoreShadow.clearPersistedHold("my-whoop", invoker = clearInvoker))
        assertEquals(listOf("my-whoop"), seenHas)
        assertEquals(listOf("my-whoop"), seenClear)

        // UnsatisfiedLinkError fails closed to false (stale libgoose_core.so safety).
        assertFalse(
            CoreShadow.hasPersistedHold("my-whoop") { throw UnsatisfiedLinkError("stale libgoose_core.so") },
        )
        assertFalse(
            CoreShadow.clearPersistedHold("my-whoop") { throw UnsatisfiedLinkError("stale libgoose_core.so") },
        )

        // Latched store (refusesWrites == true) fails closed without calling JNI.
        val begin = CoreStoreLatch.process.beginRestore()
        assertEquals(CoreStoreLatch.Begin.CLOSED, begin)
        try {
            assertFalse(CoreShadow.hasPersistedHold("my-whoop", invoker = hasInvoker))
            assertFalse(CoreShadow.clearPersistedHold("my-whoop", invoker = clearInvoker))
            assertEquals("latched store must never invoke hasPersistedHold", 1, seenHas.size)
            assertEquals("latched store must never invoke clearPersistedHold", 1, seenClear.size)
        } finally {
            CoreStoreLatch.process.endRestore()
        }
    }
}
