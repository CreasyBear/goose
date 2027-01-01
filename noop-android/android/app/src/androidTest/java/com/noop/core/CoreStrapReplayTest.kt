package com.noop.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.ble.ClockRef
import com.noop.ble.offload.RawCopyReadBack
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.SqliteRawOutbox
import com.noop.protocol.Crc
import com.noop.protocol.PacketType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Replays strap notifications through the JNI path in an installed APK, with no Bluetooth hardware. */
@RunWith(AndroidJUnit4::class)
class CoreStrapReplayTest {
    @Test
    fun bondedEventAndHistoryReachThePackagedCore() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("the test APK must include the shared core", CoreRuntime.available)
        // The app's own store and folder: its start has opened the core with them already, or this does.
        CoreShadowHost.ensureStarted(context, "protocol-replay")
        assertTrue("the packaged core must open its store", CoreShadowHost.running)
        StrapNativeSession.family(whoop5 = false)
        // The first notification after a confirmed bond exercises the schema loader that crashed on Pixel.
        val liveTime = System.currentTimeMillis() / 1000 - 120
        // Every run has seconds of its own. An earlier run in this installation has left its rows, and its broken frame.
        val records = captured.mapIndexed { place, record -> saying(liveTime - 3_600 + place, hex(record)) }
        StrapNativeSession.liveFrame(frame(type = PacketType.EVENT.rawValue, cmd = 23, data = byteArrayOf()), liveTime - 1)
        StrapNativeSession.liveFrame(realtime(liveTime, 72), liveTime)
        val rejected = realtime(liveTime + 60, 198).apply {
            this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte()
        }
        StrapNativeSession.liveFrame(rejected, liveTime + 60)
        StrapNativeSession.flush()
        StrapNativeSession.offloadBegin(continuedAfterRows = false)
        records.forEach { StrapNativeSession.offloadFrame(it) }
        val payload = le32(1_700_000_000) + byteArrayOf(0, 0) + le32(0) + le32(70_476) + byteArrayOf(1, 2, 3, 4)
        val end = frame(type = PacketType.METADATA.rawValue, cmd = 2, data = payload)
        StrapNativeSession.offloadFrame(end)
        // Match Backfiller.endData: the exact eight bytes the Kotlin ack gate receives, not all metadata.
        val endData = end.copyOfRange(17, 25)
        assertTrue("the replayed history must be persisted before it can be acknowledged",
            CoreRuntime.awaitBanked(endData, 5_000))
        // `onBankedOffload` increments `tally` right after `ackTrim` releases `awaitBanked` in `ShadowSession.run`.
        var tally = CoreRuntime.tally().orEmpty()
        var tries = 0
        while (!Regex("gravity=[1-9][0-9]*").containsMatchIn(tally) && tries < 50) {
            Thread.sleep(20L)
            tally = CoreRuntime.tally().orEmpty()
            tries++
        }
        assertTrue("the real records must leave motion in the core store (got tally='$tally')",
            Regex("gravity=[1-9][0-9]*").containsMatchIn(tally))
        val trace = CoreRead.heartRate(liveTime - 300, liveTime + 300)
        assertTrue("the live notification must be decoded and persisted", trace.isNotEmpty())
        assertTrue("the corrupt notification must not enter the live trace", trace.all { it.bpm == 72.0 })

        // The calls that a sync uses, across JNI: a whole record, a broken one, and the END that closes their block.
        val basis = StrapHistoryBasis(null, null, null, null, System.currentTimeMillis() / 1000)
        val broken = records[1].copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        // A sync of another test in this process keeps it back for 30 seconds more.
        var waited = 0
        while (CoreRuntime.scoringWaits() && waited++ < 400) Thread.sleep(100L)
        assertFalse("no sync, so nothing keeps scoring back", CoreRuntime.scoringWaits())
        fun answerOf(sync: Long, secondFrame: ByteArray): com.noop.core.StrapBlockAnswer {
            assertTrue(StrapNativeSession.syncBegin(sync, whoop5 = false, continued = false, offWrist = false))
            assertTrue("scoring waits for the strap", CoreRuntime.scoringWaits())
            val expectedSecond = if (secondFrame.contentEquals(broken)) StrapFrameKind.BROKEN else StrapFrameKind.RECORD
            assertEquals(
                listOf(StrapFrameKind.RECORD, expectedSecond, StrapFrameKind.END),
                listOf(records[0], secondFrame, end).map { StrapNativeSession.syncFrame(sync, 1L, it, basis) },
            )
            return StrapNativeSession.syncAnswer(sync, 1L, 10_000)
        }
        assertEquals("a damaged frame is held", "frameBroken", answerOf(1L, broken).heldBecause)
        assertEquals("a repeated damaged frame stays held with no ACK", "frameBroken", answerOf(2L, broken).heldBecause)
        val answer = answerOf(3L, records[1])
        assertEquals("the strap is told with the bytes of its own END after intact replay", endData.joinToString("") { "%02x".format(it) }, answer.endData)
        assertEquals(2, answer.frames)
        assertEquals(2, answer.readRows["gravity"])
        assertEquals(emptyMap<String, Int>(), answer.leftOut)
        val brokenHex = broken.joinToString("") { "%02x".format(it) }
        val archives = File(context.filesDir, "rejected-history").walk().filter { it.extension == "jsonl" }.toList()
        assertEquals("the broken frame stands as it came in the archive of one strap", 1,
            archives.count { it.readText().contains(brokenHex) })
        StrapNativeSession.syncEnd(3L)
        assertTrue("the next sync of a chain may still begin", CoreRuntime.scoringWaits())
        assertEquals(StrapFrameKind.REFUSED, StrapNativeSession.syncFrame(3L, 2L, records[2], basis))

        // The raw copy of a block, in a real file, read back twice. Another strap sent it, so the store has none of it.
        val name = "read-back-${UUID.randomUUID()}.db"
        try {
            SqliteRawOutbox(context, name).use { copy ->
                val now = System.currentTimeMillis() / 1000
                val meta = RawBatchMeta(
                    batchId = "block", deviceId = "read-back", clockRef = ClockRef(0, 0), capturedAt = now, startTs = now,
                    endTs = now, frameCount = 0, byteSize = 0, family = "whoop4",
                )
                val (first, second) = runBlocking {
                    copy.enqueueRawBatch(meta, listOf(records[0], broken))
                    List(2) { RawCopyReadBack(copy).readBack() }
                }
                assertEquals(1, first.newRows["gravity"])
                assertEquals(mapOf("failedCheck" to 1), first.leftOut)
                assertEquals("a second run stores nothing twice", RawCopyReadBack.Result(blocks = 1, frames = 2), second)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun frame(type: Int, cmd: Int, data: ByteArray): ByteArray {
        val inner = byteArrayOf(type.toByte(), 0, cmd.toByte()) + data
        val length = inner.size + 4
        val lengthBytes = byteArrayOf(length.toByte(), (length ushr 8).toByte())
        return byteArrayOf(0xAA.toByte()) + lengthBytes + byteArrayOf(Crc.crc8(lengthBytes).toByte()) +
            inner + le32(Crc.crc32(inner))
    }

    private fun le32(value: Long): ByteArray = ByteArray(4) { (value ushr (it * 8)).toByte() }
    private fun realtime(ts: Long, bpm: Int): ByteArray = frame(PacketType.REALTIME_DATA.rawValue,
        (ts and 0xFF).toInt(), le32(ts).copyOfRange(1, 4) + byteArrayOf(0, 0, bpm.toByte(), 0))
    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** A WHOOP 4.0 record with another time: the four bytes at 11, and a checksum that fits them. */
    private fun saying(unix: Long, record: ByteArray): ByteArray = record.copyOf().also {
        le32(unix).copyInto(it, 11)
        le32(Crc.crc32(it, 4, it.size - 4)).copyInto(it, it.size - 4)
    }

    // Captured WHOOP 4.0 history, also replayed by NoopCoreJNI's ShadowSessionTests. `saying` gives it another time.
    private val captured = listOf(
        "aa50000c2f190013390000140d2b6a4075010068a2010032fdbcfd98fdd3fdccfd47ffb00366064f073e06c103d3016cffa2fc87fa2ffae5fdbe03140675060c0510012dff1bfec0018f3c500500010068dc8f44",
        "aa50000c2f190014390000150d2b6a487001003ab301008dfd6afdaffda9fdaffd68fddbfb0dfc09fd77fe89fe62febffec9fe91ff0bff81ff5fff3e00d600790078ff3dff4bff801d553c5005010000d7c016b3",
        "aa50000c2f190015390000160d2b6a586b01006d8f0100a3ff94ffc4ffbcffbeff22004a009400cb0048005d006b004400d700130115013301f20088001d0031ffd9fe5eff75ff0048933c50050001008bdf2c2c",
    )
}
