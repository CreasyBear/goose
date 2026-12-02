package com.noop.ble

import com.noop.protocol.CommandNumber
import com.noop.protocol.DataRangeReply
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HistoricalMeta
import com.noop.protocol.classifyHistoricalMeta
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntheticStrapHistoryTest {

    private fun cmdFrame(opcode: Int, seq: Int, payload: ByteArray): ByteArray =
        Framing.puffinCommandFrame(cmd = opcode, seq = seq, payload = payload)

    @Test
    fun peekResendsEndFourTimesThenDropsAndNextSendReplaysByteIdenticalChunk() {
        val strap = SyntheticStrap(
            history = HistoryScenario(
                initialTrimPage = 1_000L,
                initialWritePage = 1_030L,
                pagesPerChunk = 10L,
                recordsPerChunk = 4,
            ),
        )
        val firstAttempt = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.SEND_HISTORICAL_DATA.rawValue, 1, byteArrayOf(0x00)),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
            .map { it.value }

        // START + 4 R18 records + 1 END = 6 data-char frames
        assertEquals(6, firstAttempt.size)
        assertTrue(classifyHistoricalMeta(Framing.parseFrame(firstAttempt.first(), DeviceFamily.WHOOP5)) is HistoricalMeta.Start)
        assertTrue(classifyHistoricalMeta(Framing.parseFrame(firstAttempt.last(), DeviceFamily.WHOOP5)) is HistoricalMeta.End)

        // Advance virtual clock across 4 END resends (2 s each) + 5th drop -> strap transitions to IDLE with 0 COMPLETE.
        val resends = strap.advance(12_000L)
            .filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
        assertEquals(4, resends.size)
        resends.forEach { ev ->
            assertTrue(classifyHistoricalMeta(Framing.parseFrame(ev.value, DeviceFamily.WHOOP5)) is HistoricalMeta.End)
        }
        assertEquals(SyntheticStrapHistory.State.IDLE, strap.historyModel!!.currentState)
        assertEquals(1_000L, strap.historyModel!!.trimPage)

        // Next SEND_HISTORICAL_DATA replays unacked chunk with byte-identical type-47 records.
        val secondAttempt = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.SEND_HISTORICAL_DATA.rawValue, 2, byteArrayOf(0x00)),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
            .map { it.value }

        assertEquals(6, secondAttempt.size)
        for (i in 1..4) {
            assertArrayEquals("replayed record $i must be byte-identical", firstAttempt[i], secondAttempt[i])
        }
    }

    @Test
    fun exactPositiveAckAdvancesTrimUntilCompleteWhileFailureAckReplaysAndAbortStops() {
        val strap = SyntheticStrap(
            history = HistoryScenario(
                initialTrimPage = 1_000L,
                initialWritePage = 1_020L,
                pagesPerChunk = 10L,
                recordsPerChunk = 3,
                completeFloorPages = 6L,
            ),
        )
        // Dynamic GET_DATA_RANGE before drain shows backlog = 20 pages.
        val beforeRangeEv = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.GET_DATA_RANGE.rawValue, 1, ByteArray(0)),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>().last()
        val parsedBefore = Framing.parseFrame(beforeRangeEv.value, DeviceFamily.WHOOP5)
        val rangeBefore = DataRangeReply.parse(beforeRangeEv.value, DeviceFamily.WHOOP5, parsedBefore.ok, 1_760_005_000L)
            as DataRangeReply.Result.Structured
        assertEquals(20L, rangeBefore.backlogPages)

        // Start offload -> chunk 1 (trim advances 1000 -> 1010 once exact token echoed).
        val chunk1 = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.SEND_HISTORICAL_DATA.rawValue, 2, byteArrayOf(0x00)),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
            .map { it.value }
        val tok1 = com.noop.ble.offload.EndToken.parse(chunk1.last(), DeviceFamily.WHOOP5)!!

        // Failure ACK [0x00, 0x00] replays chunk 1 without advancing trim.
        val replay = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.HISTORICAL_DATA_RESULT.rawValue, 3, byteArrayOf(0x00, 0x00)),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
            .map { it.value }
        assertEquals(4, replay.size) // 3 records + END
        assertEquals(1_000L, strap.historyModel!!.trimPage)

        // Mismatched secondWord does NOT advance trim.
        val badToken = tok1.rawBytes.also { it[7] = (it[7].toInt() xor 0xFF).toByte() }
        strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.HISTORICAL_DATA_RESULT.rawValue, 4, byteArrayOf(0x01) + badToken),
        )
        assertEquals(1_000L, strap.historyModel!!.trimPage)

        // Exact token 1 advances trim 1000 -> 1010 and emits chunk 2.
        val chunk2 = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.HISTORICAL_DATA_RESULT.rawValue, 5, byteArrayOf(0x01) + tok1.rawBytes),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
            .map { it.value }
        assertEquals(1_010L, strap.historyModel!!.trimPage)
        val tok2 = com.noop.ble.offload.EndToken.parse(chunk2.last(), DeviceFamily.WHOOP5)!!

        // Exact token 2 advances trim 1010 -> 1020 (backlog 0 <= 6) and emits HISTORY_COMPLETE!
        val complete = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.HISTORICAL_DATA_RESULT.rawValue, 6, byteArrayOf(0x01) + tok2.rawBytes),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
            .map { it.value }
        assertEquals(1_020L, strap.historyModel!!.trimPage)
        assertTrue(classifyHistoricalMeta(Framing.parseFrame(complete.single(), DeviceFamily.WHOOP5)) is HistoricalMeta.Complete)

        // Dynamic GET_DATA_RANGE after drain shows backlog = 0 pages.
        val afterRangeEv = strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.GET_DATA_RANGE.rawValue, 7, ByteArray(0)),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>().last()
        val parsedAfter = Framing.parseFrame(afterRangeEv.value, DeviceFamily.WHOOP5)
        val rangeAfter = DataRangeReply.parse(afterRangeEv.value, DeviceFamily.WHOOP5, parsedAfter.ok, 1_760_005_000L)
            as DataRangeReply.Result.Structured
        assertEquals(0L, rangeAfter.backlogPages)
    }

    @Test
    fun abortTransitionsImmediatelyToIdleWithoutAdvancingTrimAndEmptyBacklogCompletesImmediately() {
        val strap = SyntheticStrap(
            history = HistoryScenario(initialTrimPage = 500L, initialWritePage = 520L),
        )
        strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.SEND_HISTORICAL_DATA.rawValue, 1, byteArrayOf(0x00)),
        )
        assertEquals(SyntheticStrapHistory.State.AWAITING_ACK, strap.historyModel!!.currentState)

        strap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.ABORT_HISTORICAL_TRANSMITS.rawValue, 2, byteArrayOf(0x00)),
        )
        assertEquals(SyntheticStrapHistory.State.IDLE, strap.historyModel.currentState)
        assertEquals(500L, strap.historyModel.trimPage)

        // Empty history (backlog <= 6) emits COMPLETE immediately while live HR still works.
        val emptyStrap = SyntheticStrap(
            history = HistoryScenario(initialTrimPage = 500L, initialWritePage = 504L, completeFloorPages = 6L),
        )
        val emptyEvs = emptyStrap.onWrite(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            cmdFrame(CommandNumber.SEND_HISTORICAL_DATA.rawValue, 1, byteArrayOf(0x00)),
        ).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .filter { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR }
        assertEquals(1, emptyEvs.size)
        assertTrue(classifyHistoricalMeta(Framing.parseFrame(emptyEvs.single().value, DeviceFamily.WHOOP5)) is HistoricalMeta.Complete)
    }
}
