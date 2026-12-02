package com.noop.ble.ledger

import com.noop.ble.SyntheticStrap
import com.noop.protocol.CommandNumber
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.PacketType
import com.noop.protocol.PuffinPacketType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Deterministic unit tests for monotonic RTT-midpoint clock offset calculation, sentinel rejection,
 * half-up subsecond conversion, WHOOP 4/5 frame extraction (including type 38 & result codes), and
 * `resp_seq`-correlated post-`SET_CLOCK` exchange tracking (#95, T01-T04).
 */
class ClockOffsetCalculatorTest {

    private fun whoop5ClockReply(
        type: Int = PacketType.COMMAND_RESPONSE.rawValue,
        strapSeq: Int = 1,
        hostSeq: Int = 7,
        result: Int = 1,
        body: ByteArray,
    ): ByteArray {
        val inner = byteArrayOf(
            type.toByte(),
            (strapSeq and 0xFF).toByte(),
            CommandNumber.GET_CLOCK.rawValue.toByte(),
            (hostSeq and 0xFF).toByte(),
            (result and 0xFF).toByte(),
        ) + body
        return SyntheticStrap.sealInner(inner)
    }

    private fun whoop4ClockReply(
        strapSeq: Int = 1,
        hostSeq: Int = 7,
        result: Int = 1,
        body: ByteArray,
    ): ByteArray {
        val inner = byteArrayOf(
            PacketType.COMMAND_RESPONSE.rawValue.toByte(),
            (strapSeq and 0xFF).toByte(),
            CommandNumber.GET_CLOCK.rawValue.toByte(),
            (hostSeq and 0xFF).toByte(),
            (result and 0xFF).toByte(),
        ) + body
        val len = inner.size + 4
        val lenBytes = byteArrayOf((len and 0xFF).toByte(), ((len shr 8) and 0xFF).toByte())
        val crc8 = Crc.crc8(lenBytes).toByte()
        val crc32 = Crc.crc32(inner)
        val trailer = ByteArray(4) { ((crc32 shr (8 * it)) and 0xFF).toByte() }
        return byteArrayOf(0xAA.toByte()) + lenBytes + byteArrayOf(crc8) + inner + trailer
    }

    private fun u32(v: Long) = ByteArray(4) { ((v shr (8 * it)) and 0xFF).toByte() }

    @Test
    fun rttMidpointFormulaComputesPositiveNegativeZeroAndOddRttOffsets() {
        val pos = ClockOffsetCalculator.compute(
            sendAtMs = 1_800_000_001_000L,
            recvAtMs = 1_800_000_001_240L,
            strapClockMs = 1_800_000_001_000L,
            postSetClock = true,
        )
        assertTrue(pos.valid)
        assertEquals(ClockOffsetReason.VALID, pos.reason)
        assertEquals(120L, pos.offsetMs)
        assertEquals(240L, pos.rttMs)
        assertEquals(1_800_000_001_120L, pos.midpointMs)
        assertTrue(pos.postSetClock)

        val neg = ClockOffsetCalculator.compute(
            sendAtMs = 1_800_000_311_000L,
            recvAtMs = 1_800_000_311_100L,
            strapClockMs = 1_800_000_311_200L,
        )
        assertTrue(neg.valid)
        assertEquals(-150L, neg.offsetMs)
        assertEquals(100L, neg.rttMs)

        val zero = ClockOffsetCalculator.compute(
            sendAtMs = 1_800_000_000_000L,
            recvAtMs = 1_800_000_000_000L,
            strapClockMs = 1_800_000_000_000L,
        )
        assertTrue(zero.valid)
        assertEquals(0L, zero.offsetMs)
        assertEquals(0L, zero.rttMs)

        // Odd RTT (101 ms): single receive-anchored midpoint wallRecvMs - (rttMs / 2L).
        val odd = ClockOffsetCalculator.compute(
            sendAtMs = 1_800_000_001_000L,
            recvAtMs = 1_800_000_001_101L,
            strapClockMs = 1_800_000_001_000L,
        )
        assertTrue(odd.valid)
        assertEquals(101L, odd.rttMs)
        assertEquals(1_800_000_001_051L, odd.midpointMs)
        assertEquals(51L, odd.offsetMs)
    }

    @Test
    fun rejectsSentinelsNegativeRttAndExcessiveRttWithExplicitReasonCodes() {
        val zeroSentinel = ClockOffsetCalculator.computeFromStrapSeconds(
            sendAtMs = 1_800_000_000_000L,
            recvAtMs = 1_800_000_000_080L,
            strapClockSec = 0L,
            subsecTicks32768 = 16_384, // nonzero subsec with zero sec is still sentinel 0 (T02)
        )
        assertFalse(zeroSentinel.valid)
        assertEquals(ClockOffsetReason.SENTINEL_ZERO_CLOCK, zeroSentinel.reason)
        assertNull(zeroSentinel.offsetMs)
        assertEquals(80L, zeroSentinel.rttMs)

        val maxSentinel = ClockOffsetCalculator.computeFromStrapSeconds(
            sendAtMs = 1_800_000_000_000L,
            recvAtMs = 1_800_000_000_080L,
            strapClockSec = 0xFFFF_FFFFL,
        )
        assertFalse(maxSentinel.valid)
        assertEquals(ClockOffsetReason.SENTINEL_MAX_CLOCK, maxSentinel.reason)
        assertNull(maxSentinel.offsetMs)
        assertEquals(80L, maxSentinel.rttMs)

        val negativeRtt = ClockOffsetCalculator.compute(
            sendAtMs = 1_800_000_000_500L,
            recvAtMs = 1_800_000_000_400L,
            strapClockMs = 1_800_000_000_000L,
        )
        assertFalse(negativeRtt.valid)
        assertEquals(ClockOffsetReason.NEGATIVE_RTT, negativeRtt.reason)
        assertNull(negativeRtt.offsetMs)

        val excessiveRtt = ClockOffsetCalculator.compute(
            sendAtMs = 1_800_000_000_000L,
            recvAtMs = 1_800_000_015_000L,
            strapClockMs = 1_800_000_000_000L,
            maxRttMs = 10_000L,
        )
        assertFalse(excessiveRtt.valid)
        assertEquals(ClockOffsetReason.EXCESSIVE_RTT, excessiveRtt.reason)
        assertNull(excessiveRtt.offsetMs)
        assertEquals(15_000L, excessiveRtt.rttMs)
    }

    @Test
    fun extractsGetClockFromWhoop5SyntheticStrapAndTracksPostSetClockReadback() {
        val strap = SyntheticStrap(clockLagSeconds = 3L, wallStartUnix = 1_800_000_000L)
        val cmd = Framing.puffinCommandFrame(CommandNumber.GET_CLOCK.rawValue, seq = 7, payload = byteArrayOf())
        val replyFrame = strap.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
            .filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .single()
            .value
        val parsed = Framing.parseFrame(replyFrame, DeviceFamily.WHOOP5)
        assertTrue(parsed.ok)

        val reply = ClockOffsetCalculator.extractGetClockReply(replyFrame, parsed, DeviceFamily.WHOOP5)
        assertNotNull(reply)
        assertEquals(1_799_999_997L, reply!!.strapClockSec)
        assertEquals(7, reply.respSeq)
        assertEquals(7, ClockOffsetCalculator.extractCommandHostSeq(cmd, DeviceFamily.WHOOP5))
        assertEquals(42, ClockOffsetCalculator.extractCommandHostSeq(Framing.buildCommand(CommandNumber.GET_CLOCK, byteArrayOf(), seq = 42), DeviceFamily.WHOOP4))
        assertEquals(1_799_999_997L, ClockOffsetCalculator.extractGetClockSeconds(replyFrame, parsed, DeviceFamily.WHOOP5))

        val tracker = ClockSyncExchangeTracker()
        tracker.onSetClockSent(monoMs = 1_000L)
        tracker.onGetClockSent(monoMs = 1_020L, hostSeq = 7)
        val m = tracker.onGetClockReply(
            strapClockSec = reply.strapClockSec,
            wallRecvMs = 1_800_000_000_180L,
            monoRecvMs = 1_180L,
            subsecTicks32768 = reply.subsecTicks32768,
            respSeq = reply.respSeq,
        )
        assertTrue(m.valid)
        assertTrue(m.postSetClock)
        assertEquals(160L, m.rttMs)
        // midpoint = 1_800_000_000_100, strap = 1_799_999_997_000 => offset = +3100ms
        assertEquals(3_100L, m.offsetMs)
    }

    @Test
    fun measures1700msLagWithin1msAcrossFractionalPhasesAndWholeSecondBoundary() {
        val baseWallMs = 1_800_000_000_000L
        // Multi-phase fractional control (T01): E+1700, E+2000, E+2200, E+2699 with symmetric 100 ms RTT.
        for (phaseMs in listOf(1_700L, 2_000L, 2_200L, 2_699L)) {
            val strap = SyntheticStrap(
                clockLagMs = 1_700L,
                clockSubseconds = true,
                wallStartUnix = baseWallMs / 1_000L,
            )
            strap.advance(phaseMs)
            val cmd = Framing.puffinCommandFrame(CommandNumber.GET_CLOCK.rawValue, seq = 12, payload = byteArrayOf())
            val frame = strap.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
                .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single().value
            val parsed = Framing.parseFrame(frame, DeviceFamily.WHOOP5)
            assertTrue(parsed.ok)
            val reply = ClockOffsetCalculator.extractGetClockReply(frame, parsed, DeviceFamily.WHOOP5)!!

            val tracker = ClockSyncExchangeTracker()
            tracker.onSetClockSent(monoMs = 5_000L)
            tracker.onGetClockSent(monoMs = 5_600L, hostSeq = 12)
            val m = tracker.onGetClockReply(
                strapClockSec = reply.strapClockSec,
                wallRecvMs = baseWallMs + phaseMs + 50L,
                monoRecvMs = 5_700L,
                subsecTicks32768 = reply.subsecTicks32768,
                respSeq = reply.respSeq,
            )
            assertTrue("phase=$phaseMs should be valid", m.valid)
            assertEquals(100L, m.rttMs)
            assertTrue("phase=$phaseMs offset=${m.offsetMs}", abs(m.offsetMs!! - 1_700L) <= 1L)
        }

        // Whole-second control on a strap second boundary (E+1700 => strap clock = E exactly).
        val wholeStrap = SyntheticStrap(clockLagMs = 1_700L, wallStartUnix = baseWallMs / 1_000L)
        wholeStrap.advance(1_700L)
        val cmd = Framing.puffinCommandFrame(CommandNumber.GET_CLOCK.rawValue, seq = 3, payload = byteArrayOf())
        val frame = wholeStrap.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
            .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single().value
        val reply = ClockOffsetCalculator.extractGetClockReply(frame, Framing.parseFrame(frame, DeviceFamily.WHOOP5), DeviceFamily.WHOOP5)!!
        val tracker = ClockSyncExchangeTracker()
        tracker.onSetClockSent(monoMs = 1_000L)
        tracker.onGetClockSent(monoMs = 1_000L, hostSeq = 3)
        val m = tracker.onGetClockReply(
            strapClockSec = reply.strapClockSec,
            wallRecvMs = baseWallMs + 1_721L,
            monoRecvMs = 1_042L,
            respSeq = reply.respSeq,
        )
        assertTrue(m.valid)
        assertEquals(42L, m.rttMs)
        assertEquals(1_700L, m.offsetMs)
    }

    @Test
    fun monotonicRttIsImmuneToNtpWallStepsInEitherDirection() {
        for (wallStepMs in listOf(0L, 5_000L, -5_000L)) {
            val tracker = ClockSyncExchangeTracker()
            tracker.onSetClockSent(monoMs = 1_000L)
            tracker.onGetClockSent(monoMs = 1_000L, hostSeq = 4)
            // Wall clock stepped by +/-5000 ms between send and reply; mono advanced by 42 ms.
            val m = tracker.onGetClockReply(
                strapClockSec = 1_800_000_009L,
                wallRecvMs = 1_800_000_010_721L + wallStepMs,
                monoRecvMs = 1_042L,
                respSeq = 4,
            )
            assertTrue(m.valid)
            assertEquals("step=$wallStepMs must not affect monotonic RTT", 42L, m.rttMs)
            assertEquals(1_700L + wallStepMs, m.offsetMs)
        }
    }

    @Test
    fun respSeqCorrelationHandlesSilenceReorderReplayWrongEchoWrapAndReset() {
        // 41.17.x two GET_CLOCK sends: A (seq=1) is silent, B (seq=2) answers -> uses B's monoSendMs.
        val tracker = ClockSyncExchangeTracker()
        tracker.onSetClockSent(monoMs = 1_000L)
        tracker.onGetClockSent(monoMs = 1_100L, hostSeq = 1)
        tracker.onGetClockSent(monoMs = 1_500L, hostSeq = 2)
        val b = tracker.onGetClockReply(
            strapClockSec = 1_800_000_000L,
            wallRecvMs = 1_800_000_000_550L,
            monoRecvMs = 1_580L,
            respSeq = 2,
        )
        assertTrue(b.valid)
        assertEquals("must pair with B (1500), not A (1100)", 80L, b.rttMs)

        // Wrong echo (seq=99) does NOT consume remaining pending A (seq=1).
        val wrong = tracker.onGetClockReply(1_800_000_000L, wallRecvMs = 1_800_000_001_000L, monoRecvMs = 1_600L, respSeq = 99)
        assertFalse(wrong.valid)
        assertEquals(ClockOffsetReason.MISSING_SEND_TIMESTAMP, wrong.reason)

        // Duplicate replay of already-consumed B (seq=2) does NOT consume A (seq=1).
        val replay = tracker.onGetClockReply(1_800_000_000L, wallRecvMs = 1_800_000_001_000L, monoRecvMs = 1_610L, respSeq = 2)
        assertFalse(replay.valid)
        assertEquals(ClockOffsetReason.MISSING_SEND_TIMESTAMP, replay.reason)

        // Now late A (seq=1) arrives out-of-order and still matches A's exact send timestamp!
        val a = tracker.onGetClockReply(1_800_000_000L, wallRecvMs = 1_800_000_001_000L, monoRecvMs = 1_620L, respSeq = 1)
        assertTrue(a.valid)
        assertEquals(520L, a.rttMs)

        // Wrap 255 -> 0 is safe for distinct echoes; a fresh link starts with no pending sends.
        tracker.onGetClockSent(monoMs = 2_000L, hostSeq = 255)
        tracker.onGetClockSent(monoMs = 2_050L, hostSeq = 0)
        assertEquals(40L, tracker.onGetClockReply(1_800_000_000L, 1_800_000_002_000L, monoRecvMs = 2_090L, respSeq = 0).rttMs)
        val fresh = ClockSyncExchangeTracker()
        val afterReset = fresh.onGetClockReply(1_800_000_000L, 1_800_000_002_100L, monoRecvMs = 2_100L, respSeq = 255)
        assertEquals(ClockOffsetReason.MISSING_SEND_TIMESTAMP, afterReset.reason)
    }

    @Test
    fun aNewSetRetiresTheOldReadAndANewReadCannotReuseItsEchoOnTheSameLink() {
        val tracker = ClockSyncExchangeTracker()
        tracker.onSetClockSent(1_000L)
        tracker.onGetClockSent(1_100L, hostSeq = 7)
        tracker.onSetClockSent(1_200L)
        fun reply(seq: Int, monoMs: Long) =
            tracker.onGetClockReply(1_800_000_000L, 1_800_000_000_500L, monoMs, respSeq = seq)
        assertFalse(reply(7, 1_250L).postSetClock)
        tracker.onGetClockSent(1_300L, hostSeq = 7)
        assertEquals(ClockOffsetReason.MISSING_SEND_TIMESTAMP, reply(7, 1_350L).reason)
        tracker.onGetClockSent(1_400L, hostSeq = 8)
        val fresh = reply(8, 1_450L)
        assertTrue(fresh.postSetClock)
        assertEquals(50L, fresh.rttMs)
        assertEquals(475L, fresh.offsetMs)
    }

    @Test
    fun clockDecodesUnsignedSecondsAndOnlyUnambiguousFractionalReplies() {
        val seconds = 0xF000_0000L
        val whole = u32(seconds)
        val fractional = whole + byteArrayOf(0, 0x40)
        val ambiguous = fractional + byteArrayOf(0)
        for (family in DeviceFamily.entries) {
            fun read(body: ByteArray): ParsedGetClockReply {
                val frame = when (family) {
                    DeviceFamily.WHOOP4 -> whoop4ClockReply(body = body)
                    DeviceFamily.WHOOP5 -> whoop5ClockReply(body = body)
                }
                return ClockOffsetCalculator.extractGetClockReply(frame, Framing.parseFrame(frame, family), family)!!
            }
            val four = read(whole)
            assertEquals(seconds, four.strapClockSec)
            assertFalse(four.hasSubseconds)
            assertEquals(16_384, read(fractional).subsecTicks32768)
            assertFalse(read(ambiguous).hasSubseconds)
        }
    }

    @Test
    fun acceptsType38IgnoresPendingRejectsErrorsAndPreservesWhoop4Tolerance() {
        val sec = 1_800_000_123L
        // WHOOP 5/MG PUFFIN_COMMAND_RESPONSE(38) accepted with Framing parity.
        val type38 = whoop5ClockReply(type = PuffinPacketType.PUFFIN_COMMAND_RESPONSE, hostSeq = 9, result = 1, body = u32(sec))
        val parsed38 = Framing.parseFrame(type38, DeviceFamily.WHOOP5)
        assertTrue(parsed38.ok)
        val reply38 = ClockOffsetCalculator.extractGetClockReply(type38, parsed38, DeviceFamily.WHOOP5)
        assertNotNull(reply38)
        assertEquals(sec, reply38!!.strapClockSec)
        assertEquals(9, reply38.respSeq)

        // WHOOP 5/MG PENDING(2), FAILURE(0), UNSUPPORTED(3) rejected cleanly (never SENTINEL_ZERO_CLOCK).
        for (badResult in listOf(0, 2, 3)) {
            val frame = whoop5ClockReply(hostSeq = 9, result = badResult, body = u32(0L))
            assertNull("result=$badResult must return null", ClockOffsetCalculator.extractGetClockReply(frame, Framing.parseFrame(frame, DeviceFamily.WHOOP5), DeviceFamily.WHOOP5))
            val withNonZero = whoop5ClockReply(hostSeq = 9, result = badResult, body = u32(sec))
            assertNull("body-bearing result=$badResult must return null", ClockOffsetCalculator.extractGetClockReply(withNonZero, Framing.parseFrame(withNonZero, DeviceFamily.WHOOP5), DeviceFamily.WHOOP5))
        }

        // Corrupt CRC rejected even if bytes look right.
        val badCrc = SyntheticStrap.corruptPayloadCrc(type38)
        assertNull(ClockOffsetCalculator.extractGetClockReply(badCrc, Framing.parseFrame(badCrc, DeviceFamily.WHOOP5), DeviceFamily.WHOOP5))

        // WHOOP 4.0: SUCCESS(1) and zeroed-prefix FAILURE(0) with >=4 body bytes accepted; PENDING(2)/UNSUPPORTED(3)/short rejected.
        for (okRes in listOf(0, 1)) {
            val f4 = whoop4ClockReply(hostSeq = 5, result = okRes, body = u32(sec))
            val p4 = Framing.parseFrame(f4, DeviceFamily.WHOOP4)
            assertTrue(p4.ok)
            val r4 = ClockOffsetCalculator.extractGetClockReply(f4, p4, DeviceFamily.WHOOP4)
            assertNotNull("4.0 result=$okRes with body should parse", r4)
            assertEquals(sec, r4!!.strapClockSec)
            assertEquals(5, r4.respSeq)
        }
        for (badRes in listOf(2, 3, 0xFF)) {
            val f4 = whoop4ClockReply(hostSeq = 5, result = badRes, body = u32(sec))
            assertNull("4.0 result=$badRes must be rejected", ClockOffsetCalculator.extractGetClockReply(f4, Framing.parseFrame(f4, DeviceFamily.WHOOP4), DeviceFamily.WHOOP4))
        }
        val short4 = whoop4ClockReply(hostSeq = 5, result = 1, body = byteArrayOf(1, 2))
        assertNull(ClockOffsetCalculator.extractGetClockReply(short4, Framing.parseFrame(short4, DeviceFamily.WHOOP4), DeviceFamily.WHOOP4))
    }

    @Test
    fun getClockWithoutPriorSetClockFlagsPostSetClockFalse() {
        val tracker = ClockSyncExchangeTracker()
        tracker.onGetClockSent(monoMs = 1_000L, hostSeq = 1)
        // Even if SET_CLOCK arrives later before reply 1 lands, reply 1 was sent pre-SET!
        tracker.onSetClockSent(monoMs = 1_020L)
        val m = tracker.onGetClockReply(
            strapClockSec = 1_800_000_000L,
            wallRecvMs = 1_800_000_000_100L,
            monoRecvMs = 1_050L,
            respSeq = 1,
        )
        assertTrue(m.valid)
        assertFalse(m.postSetClock)
    }

    @Test
    fun unsolicitedGetClockReplyFailsWithMissingSendTimestamp() {
        val tracker = ClockSyncExchangeTracker()
        val m = tracker.onGetClockReply(1_800_000_000L, wallRecvMs = 1_800_000_000_100L, monoRecvMs = 1_100L, respSeq = 7)
        assertFalse(m.valid)
        assertEquals(ClockOffsetReason.MISSING_SEND_TIMESTAMP, m.reason)
        assertNull(m.offsetMs)
    }

    @Test
    fun subsecondConversionUsesHalfUpRoundingWithoutTruncationBias() {
        assertEquals(1_800_000_000_500L, ClockOffsetCalculator.strapSecondsToMs(1_800_000_000L, subsecTicks32768 = 16_384))
        // 700 ms => floor(700 * 32768 / 1000) = 22937 ticks => half-up rounds to 700, not 699!
        assertEquals(1_800_000_000_700L, ClockOffsetCalculator.strapSecondsToMs(1_800_000_000L, subsecTicks32768 = 22_937))
        // 300 ms => floor(300 * 32768 / 1000) = 9830 ticks => half-up rounds to 300, not 299!
        assertEquals(1_800_000_000_300L, ClockOffsetCalculator.strapSecondsToMs(1_800_000_000L, subsecTicks32768 = 9_830))
        assertEquals(1_800_000_000_000L, ClockOffsetCalculator.strapSecondsToMs(1_800_000_000L, subsecTicks32768 = 0))
    }

    @Test
    fun clockOffsetReasonFromCodeRoundTripsEveryValue() {
        for (reason in ClockOffsetReason.entries) {
            assertEquals(reason, ClockOffsetReason.fromCode(reason.code))
            assertEquals(reason, ClockOffsetReason.fromCode(reason.name))
        }
        assertNull(ClockOffsetReason.fromCode(null))
        assertNull(ClockOffsetReason.fromCode(""))
        assertNull(ClockOffsetReason.fromCode("unknown_reason"))
    }
}
