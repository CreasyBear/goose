package com.noop.ble.ledger

import com.noop.protocol.CommandNumber
import com.noop.protocol.CommandSendPolicy
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.Reassembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit tests for `#104` selective stream re-arm classification, monotonic post-arm packet rate
 * accounting, ring caps, canonical JSON codec, orphan censoring (`L07`), and pre-arm fragment fencing.
 */
class StreamArmTest {

    @Test
    fun classifyRecognisesOnlyExactRealtimeHrAndImuEdgesAndRejectsEverythingElse() {
        assertEquals(StreamRequest(ArmStream.REALTIME_HR, true), StreamArm.classify(3, byteArrayOf(1)))
        assertEquals(StreamRequest(ArmStream.REALTIME_HR, false), StreamArm.classify(3, byteArrayOf(0)))
        assertEquals(StreamRequest(ArmStream.REALTIME_IMU, true), StreamArm.classify(106, byteArrayOf(1, 1)))
        assertEquals(StreamRequest(ArmStream.REALTIME_IMU, false), StreamArm.classify(106, byteArrayOf(1, 0)))

        // Malformed payloads on 3 / 106 return null.
        assertNull(StreamArm.classify(3, byteArrayOf()))
        assertNull(StreamArm.classify(3, byteArrayOf(2)))
        assertNull(StreamArm.classify(3, byteArrayOf(1, 0)))
        assertNull(StreamArm.classify(106, byteArrayOf(1)))
        assertNull(StreamArm.classify(106, byteArrayOf(0, 1)))
        assertNull(StreamArm.classify(106, byteArrayOf(1, 2)))
        assertNull(StreamArm.classify(106, byteArrayOf(1, 1, 0)))

        // Excluded non-stream, spot-capture, start/stop-raw, ACK 23, optical mode 108, forbidden, and settings opcodes.
        val excluded: List<Int> = listOf(81, 82, 63, 14, 23, 108, 124, 125, 139) +
            CommandSendPolicy.FORBIDDEN.keys.toList() +
            CommandSendPolicy.PERSISTENT_SETTING_WRITES.toList()
        for (op in excluded) {
            assertNull("opcode $op with [1] must classify as null", StreamArm.classify(op, byteArrayOf(1)))
            assertNull("opcode $op with [0] must classify as null", StreamArm.classify(op, byteArrayOf(0)))
            assertNull("opcode $op with [1,1] must classify as null", StreamArm.classify(op, byteArrayOf(1, 1)))
        }
        // Verify TOGGLE_OPTICAL_MODE(108) was NOT added to CommandNumber.
        assertTrue(CommandNumber.entries.none { it.rawValue == 108 })
    }

    @Test
    fun streamForLiveFrameSeparatesHrImuAndExcludesR17EcgAndOtherTypes() {
        assertEquals(ArmStream.REALTIME_HR, StreamArm.streamForLiveFrame(40, null))
        assertEquals(ArmStream.REALTIME_HR, StreamArm.streamForLiveFrame(40, 0))
        assertEquals(ArmStream.REALTIME_IMU, StreamArm.streamForLiveFrame(51, null))
        assertEquals(ArmStream.REALTIME_IMU, StreamArm.streamForLiveFrame(43, null))
        assertEquals(ArmStream.REALTIME_IMU, StreamArm.streamForLiveFrame(43, 16))
        assertNull("R17 ECG (43, 17) must be excluded from IMU", StreamArm.streamForLiveFrame(43, 17))
        for (other in listOf(36, 38, 47, 48, 49, 50, 52, 56, 99)) {
            assertNull("type $other must map to null", StreamArm.streamForLiveFrame(other, null))
        }
    }

    @Test
    fun ratePerSecExactMathZeroWindowInstantCloseAndOpenNull() {
        val open = ArmRequestRecord(1, ArmStream.REALTIME_HR, 1_000L, packets = 5L, durationMs = null, closeReason = null)
        assertNull(open.ratePerSec())

        val exact = ArmRequestRecord(1, ArmStream.REALTIME_HR, 1_000L, packets = 20L, durationMs = 10_000L, closeReason = StreamArm.CLOSE_WINDOW)
        assertEquals(2.0, exact.ratePerSec()!!, 1e-12)

        val silent = ArmRequestRecord(2, ArmStream.REALTIME_HR, 1_000L, packets = 0L, durationMs = 10_000L, closeReason = StreamArm.CLOSE_WINDOW)
        assertEquals(0.0, silent.ratePerSec()!!, 1e-12)

        val instant = ArmRequestRecord(3, ArmStream.REALTIME_HR, 1_000L, packets = 3L, durationMs = 0L, closeReason = StreamArm.CLOSE_DISARM)
        val instantRate = instant.ratePerSec()!!
        assertEquals(0.0, instantRate, 1e-12)
        assertTrue(instantRate.isFinite())
    }

    @Test
    fun trackerEnforcesWindowCapPreArmFenceReplayExclusionAndStreamIsolation() {
        val wall0 = 1_800_000_000_000L
        val tracker = StreamArmTracker(previouslyArmed = setOf(ArmStream.REALTIME_HR, ArmStream.REALTIME_IMU))
        tracker.onAcceptedRequest(StreamRequest(ArmStream.REALTIME_HR, true), wallMs = wall0, elapsedMs = 1_000L)

        // Pre-arm split fragment completed after accept -> excluded from #104 pps.
        assertFalse(
            tracker.onVerifiedLiveFrame(
                outerType = 40,
                innerStream = null,
                rxWallMs = wall0 + 50L,
                rxElapsedMs = 1_050L,
                firstFragmentElapsedMs = 950L,
                replayedOffload = false,
            ),
        )
        assertEquals("pre-arm bytes cannot extend crash censoring", wall0, tracker.snapshot().intervals.single().lastObsMs)
        // Replayed offload type-40 -> excluded from #104 pps and #105 lastObsMs.
        assertFalse(
            tracker.onVerifiedLiveFrame(
                outerType = 40,
                innerStream = null,
                rxWallMs = wall0 + 200L,
                rxElapsedMs = 1_200L,
                firstFragmentElapsedMs = 1_200L,
                replayedOffload = true,
            ),
        )
        // Cross-stream IMU / R17 ECG / EVENT frames must not contaminate HR pps.
        assertFalse(tracker.onVerifiedLiveFrame(51, null, wall0 + 300L, 1_300L, 1_300L, false))
        assertFalse(tracker.onVerifiedLiveFrame(43, 17, wall0 + 350L, 1_350L, 1_350L, false))
        assertFalse(tracker.onVerifiedLiveFrame(48, null, wall0 + 400L, 1_400L, 1_400L, false))

        // 20 valid live type-40 frames inside [1_000, 11_000] inclusive.
        for (i in 0 until 20) {
            val rxEl = 1_500L + i * 500L // 1_500 .. 11_000
            assertFalse(tracker.onVerifiedLiveFrame(40, null, wall0 + (rxEl - 1_000L), rxEl, rxEl, false))
        }
        // Frame at 11_001 ms (> 1_000 + 10_000) closes window at exact 10_000 ms without counting itself.
        assertTrue(tracker.onVerifiedLiveFrame(40, null, wall0 + 10_001L, 11_001L, 11_001L, false))

        val snap = tracker.snapshot()
        val req = snap.requests.single()
        assertEquals(1, req.ordinal)
        assertEquals(20L, req.packets)
        assertEquals(10_000L, req.durationMs)
        assertEquals(StreamArm.CLOSE_WINDOW, req.closeReason)
        assertEquals(2.0, req.ratePerSec()!!, 1e-12)

        // Interval remains open and its lastObsMs advanced to wall0 + 10_001L.
        val iv = snap.intervals.single()
        assertNull(iv.endMs)
        assertEquals(wall0 + 10_001L, iv.lastObsMs)

        // Re-arm diff: HR rearmed, IMU skipped, nothing fresh.
        val diff = snap.reArmDiff()
        assertEquals(setOf(ArmStream.REALTIME_HR), diff.rearmed)
        assertEquals(setOf(ArmStream.REALTIME_IMU), diff.skipped)
        assertTrue(diff.fresh.isEmpty())
    }

    @Test
    fun repeatRefreshClosesPriorRateRecordWithoutSplittingOpenArmedInterval() {
        val wall0 = 1_800_000_000_000L
        val tracker = StreamArmTracker()
        tracker.onAcceptedRequest(StreamRequest(ArmStream.REALTIME_HR, true), wall0, elapsedMs = 1_000L)
        tracker.onVerifiedLiveFrame(40, null, wall0 + 2_000L, 3_000L, 3_000L, false)
        // WHOOP 4.0 keep-alive refresh at +30s while already armed.
        tracker.onAcceptedRequest(StreamRequest(ArmStream.REALTIME_HR, true), wall0 + 30_000L, elapsedMs = 31_000L)
        tracker.onVerifiedLiveFrame(40, null, wall0 + 35_000L, 36_000L, 36_000L, false)
        tracker.onAcceptedRequest(StreamRequest(ArmStream.REALTIME_HR, false), wall0 + 60_000L, elapsedMs = 61_000L)

        val snap = tracker.snapshot()
        assertEquals(2, snap.requests.size)
        assertEquals(StreamArm.CLOSE_REARM, snap.requests[0].closeReason)
        assertEquals(10_000L, snap.requests[0].durationMs)
        assertEquals(1L, snap.requests[0].packets)
        assertEquals(StreamArm.CLOSE_DISARM, snap.requests[1].closeReason)
        assertEquals(10_000L, snap.requests[1].durationMs)
        assertEquals(1L, snap.requests[1].packets)

        // Single unbroken #105 interval [wall0, wall0 + 60_000L).
        val iv = snap.intervals.single()
        assertEquals(wall0, iv.startMs)
        assertEquals(wall0 + 60_000L, iv.endMs)
        assertEquals(StreamArm.CLOSE_DISARM, iv.closeReason)
    }

    @Test
    fun ordinalMonotonicityPast256AndPinnedFirstRingCap32() {
        val wall0 = 1_800_000_000_000L
        val tracker = StreamArmTracker()
        val total = 270
        for (i in 0 until total) {
            val t = i * 1_000L
            tracker.onAcceptedRequest(StreamRequest(ArmStream.REALTIME_HR, true), wall0 + t, elapsedMs = 1_000L + t)
        }
        val snap = tracker.snapshot()
        assertEquals(StreamArm.MAX_REQUEST_RECORDS, snap.requests.size)
        assertEquals(total - StreamArm.MAX_REQUEST_RECORDS, snap.droppedRequests)
        // First record (reconnect re-arm, ordinal 1) is pinned at index 0.
        assertEquals(1, snap.requests.first().ordinal)
        // Remaining 31 are the newest (240..270), strictly increasing past 256.
        assertEquals((total - 30..total).toList(), snap.requests.drop(1).map { it.ordinal })
        // Only one unbroken armed interval since never disarmed.
        assertEquals(1, snap.intervals.size)
        assertEquals(0, snap.droppedIntervals)

        // Now cycle 40 disarm+arm intervals to test interval ring cap (32).
        for (j in 0 until 40) {
            val t = (total + j * 2) * 1_000L
            tracker.onAcceptedRequest(StreamRequest(ArmStream.REALTIME_HR, false), wall0 + t, elapsedMs = 1_000L + t)
            tracker.onAcceptedRequest(StreamRequest(ArmStream.REALTIME_HR, true), wall0 + t + 500L, elapsedMs = 1_500L + t)
        }
        val afterIv = tracker.snapshot()
        assertEquals(StreamArm.MAX_INTERVALS, afterIv.intervals.size)
        assertEquals(41 - StreamArm.MAX_INTERVALS, afterIv.droppedIntervals)
        assertNull("newest open interval is preserved", afterIv.intervals.last().endMs)
    }

    @Test
    fun overflowingBothRingsDoesNotReportAnAcceptedStreamAsSkipped() {
        val hr = ArmStream.REALTIME_HR
        val imu = ArmStream.REALTIME_IMU
        val tracker = StreamArmTracker(previouslyArmed = setOf(hr, imu))
        tracker.onAcceptedRequest(StreamRequest(hr, true), 1_000L, 1_000L)
        tracker.onAcceptedRequest(StreamRequest(hr, false), 1_100L, 1_100L)
        tracker.onAcceptedRequest(StreamRequest(imu, true), 1_200L, 1_200L)
        tracker.onAcceptedRequest(StreamRequest(imu, false), 1_300L, 1_300L)
        repeat(40) {
            val t = 2_000L + it * 200L
            tracker.onAcceptedRequest(StreamRequest(hr, true), t, t)
            tracker.onAcceptedRequest(StreamRequest(hr, false), t + 100L, t + 100L)
        }
        val restored = StreamArmCodec.decode(StreamArmCodec.encode(tracker.snapshot()))
        assertEquals(setOf(hr), restored.requests.map { it.stream }.toSet())
        assertEquals(setOf(hr), restored.intervals.map { it.stream }.toSet())
        assertEquals(ReArmDiff(setOf(hr, imu), emptySet(), emptySet()), restored.reArmDiff())
    }

    @Test
    fun canonicalJsonMatchesSpecFormatByteForByteAndCorruptCellsDegradeSafely() {
        val log = StreamArmLog(
            previouslyArmed = setOf(ArmStream.REALTIME_IMU, ArmStream.REALTIME_HR),
            requests = listOf(
                ArmRequestRecord(
                    ordinal = 1,
                    stream = ArmStream.REALTIME_HR,
                    atMs = 1_800_000_000_000L,
                    packets = 20L,
                    durationMs = 10_000L,
                    closeReason = StreamArm.CLOSE_WINDOW,
                ),
            ),
            intervals = listOf(
                RawArmedInterval(
                    ordinal = 1,
                    stream = ArmStream.REALTIME_HR,
                    startMs = 1_800_000_000_000L,
                    endMs = 1_800_000_060_000L,
                    lastObsMs = 1_800_000_059_000L,
                    closeReason = StreamArm.CLOSE_DISARM,
                ),
            ),
            droppedRequests = 0,
            droppedIntervals = 0,
        )
        val expected =
            "{\"d\":0,\"i\":[{\"c\":\"disarm\",\"e\":1800000060000,\"l\":1800000059000,\"o\":1,\"s\":\"hr\",\"t\":1800000000000}]," +
                "\"p\":[\"hr\",\"imu\"],\"r\":[{\"c\":\"window\",\"d\":10000,\"n\":20,\"o\":1,\"s\":\"hr\",\"t\":1800000000000}],\"x\":0}"
        val encoded = StreamArmCodec.encode(log)
        assertEquals(expected, encoded)
        val decoded = StreamArmCodec.decode(encoded)
        assertEquals(log, decoded)
        assertEquals(encoded, StreamArmCodec.encode(decoded))
        assertEquals("{}", StreamArmCodec.encode(StreamArmLog.EMPTY))
        assertEquals(StreamArmLog.EMPTY, StreamArmCodec.decode("{}"))
        assertEquals(StreamArmLog.EMPTY, StreamArmCodec.decode(null))
        assertEquals(StreamArmLog.EMPTY, StreamArmCodec.decode(""))

        // Corrupt/malformed cells never throw and decode to EMPTY.
        val corruptCells = listOf(
            "not-json",
            "[1,2,3]",
            "{\"d\":-1}",
            "{\"x\":\"0\"}",
            "{\"p\":[\"unknown\"]}",
            "{\"r\":[{\"o\":0,\"s\":\"hr\",\"t\":1,\"n\":0,\"d\":null,\"c\":null}]}",
            "{\"r\":[{\"o\":1,\"s\":\"hr\",\"t\":1,\"n\":-5,\"d\":10,\"c\":\"window\"}]}",
            "{\"r\":[{\"o\":1,\"s\":\"hr\",\"t\":1,\"n\":0,\"d\":10,\"c\":\"bogus\"}]}",
            "{\"i\":[{\"o\":1,\"s\":\"hr\",\"t\":100,\"e\":50,\"l\":100,\"c\":\"disarm\"}]}",
            "{\"i\":[{\"o\":1,\"s\":\"hr\",\"t\":100,\"e\":null,\"l\":50,\"c\":null}]}",
            "{\"i\":[{\"o\":1,\"s\":\"hr\",\"t\":100,\"e\":200,\"l\":200,\"c\":\"window\"}]}",
            """{"r":[{"o":1,"s":"hr","t":1,"n":1,"d":10001,"c":"window"}]}""",
            """{"i":[{"o":1,"s":"hr","t":1,"e":null,"l":1},{"o":2,"s":"hr","t":2,"e":null,"l":2}]}""",
            """{"p":["hr"]} trailing garbage""",
        )
        for (cell in corruptCells) {
            assertEquals("corrupt cell '$cell' must decode to EMPTY", StreamArmLog.EMPTY, StreamArmCodec.decode(cell))
        }
    }

    @Test
    fun censorOrphanUsesLastObsMsNeverRestartTimeOrUnrelatedTrafficAndIsIdempotent() {
        val log = StreamArmLog(
            previouslyArmed = setOf(ArmStream.REALTIME_HR),
            requests = listOf(
                ArmRequestRecord(1, ArmStream.REALTIME_HR, atMs = 10_000L, packets = 10L, durationMs = 10_000L, closeReason = StreamArm.CLOSE_WINDOW),
                ArmRequestRecord(2, ArmStream.REALTIME_IMU, atMs = 25_000L, packets = 3L, durationMs = null, closeReason = null),
            ),
            intervals = listOf(
                RawArmedInterval(1, ArmStream.REALTIME_HR, startMs = 10_000L, endMs = 20_000L, lastObsMs = 20_000L, closeReason = StreamArm.CLOSE_DISARM),
                RawArmedInterval(2, ArmStream.REALTIME_IMU, startMs = 25_000L, endMs = null, lastObsMs = 28_000L, closeReason = null),
            ),
        )
        // Unrelated traffic landed at 120_000L; restart happened hours later; open IMU interval must close at lastObsMs (28_000L).
        val censored = StreamArm.censorOrphan(log, orphanEndedAtMs = 120_000L)
        assertEquals("already closed request untouched", log.requests[0], censored.requests[0])
        assertEquals(10_000L, censored.requests[1].durationMs)
        assertEquals(StreamArm.CLOSE_PROCESS_DEATH, censored.requests[1].closeReason)

        assertEquals("already closed interval untouched", log.intervals[0], censored.intervals[0])
        assertEquals(28_000L, censored.intervals[1].endMs)
        assertEquals(StreamArm.CLOSE_PROCESS_DEATH, censored.intervals[1].closeReason)

        // Idempotent second call.
        assertEquals(censored, StreamArm.censorOrphan(censored, orphanEndedAtMs = 999_999L))

        // Defensive case: orphanEndedAtMs < interval.startMs still never yields inverted interval.
        val early = StreamArm.censorOrphan(log, orphanEndedAtMs = 5_000L)
        assertEquals(28_000L, early.intervals[1].endMs)
        assertEquals(0L, early.requests[1].durationMs)
    }

    @Test
    fun reassemblerFeedTimedPreservesFirstFragmentTimestampAcrossSplitAndCoalescedFrames() {
        val reassembler = Reassembler(DeviceFamily.WHOOP5)
        val frameA = Framing.puffinCommandFrame(3, seq = 1, payload = byteArrayOf(1))
        val frameB = Framing.puffinCommandFrame(3, seq = 2, payload = byteArrayOf(0))

        // Split frameA across t=100 and t=250, with frameB coalesced into the t=250 chunk.
        val splitAt = 6
        assertTrue(reassembler.feedTimed(frameA.copyOfRange(0, splitAt), elapsedMs = 100L, acceptanceEpoch = 4).isEmpty())
        val emitted = reassembler.feedTimed(frameA.copyOfRange(splitAt, frameA.size) + frameB, elapsedMs = 250L, acceptanceEpoch = 5)
        assertEquals(2, emitted.size)
        assertTrue(frameA.contentEquals(emitted[0].bytes))
        assertEquals("split frame inherits first fragment elapsedMs", 100L, emitted[0].firstFragmentElapsedMs)
        assertTrue(frameB.contentEquals(emitted[1].bytes))
        assertEquals("coalesced frame starting in second chunk gets second chunk elapsedMs", 250L, emitted[1].firstFragmentElapsedMs)
        assertEquals(listOf(4L, 5L), emitted.map { it.firstFragmentAcceptanceEpoch })

        // Partial frame abandoned by reset() does not leak its timestamp into the next frame.
        assertTrue(reassembler.feedTimed(frameA.copyOfRange(0, splitAt), elapsedMs = 300L).isEmpty())
        reassembler.reset()
        val afterReset = reassembler.feedTimed(frameB, elapsedMs = 500L)
        assertEquals(1, afterReset.size)
        assertEquals(500L, afterReset[0].firstFragmentElapsedMs)
        assertTrue(frameB.contentEquals(afterReset.single().bytes))
    }
}
