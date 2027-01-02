package com.noop.ble

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.data.StoreWhoopDao
import com.noop.core.CoreLiveStore
import com.noop.core.CoreShadowHost
import com.noop.core.StrapFrame
import com.noop.core.StrapNativeSession
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.PacketType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The seconds of live beats, asked of the packaged core. A frame can reach the store by two ways: through the session, or
 * by `live.storeFrames` when the session did not take it. Both have to give the same rows: a beat at another second is
 * another row, and then it stands in the store twice. The heart-rate service is in [LiveReadingsReachTheStoreTest].
 */
@RunWith(AndroidJUnit4::class)
class LiveBeatSecondsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun aLiveBeatHasOneSecondWhicheverWayItComes() {
        CoreShadowHost.ensureStarted(context, "live-beats")
        assertTrue("the packaged core must open its store", CoreShadowHost.running)
        var strap: String? = null
        for (attempt in 0 until 100) {
            strap = StrapNativeSession.withFrameWriter { it?.id }
            if (strap != null) break
            Thread.sleep(100)
        }
        assertNotNull("a strap is selected", strap)
        StrapNativeSession.family(whoop5 = false)

        val sec = System.currentTimeMillis() / 1000 - 40_000
        val beats = listOf(740, 745)
        val frame = realtime(sec, bpm = 81, rrMs = beats)
        assertTrue("the core takes the frame", StrapNativeSession.liveFrame(frame, sec))
        assertTrue(CoreShadowHost.flushAndAwaitQueuedEvents())
        val core = runBlocking {
            StoreWhoopDao().rawRrIntervals(checkNotNull(strap), sec - 5, sec + 5, 100)
                .map { it.ts to it.rrMs }
        }
        assertEquals("the core dates only the last beat at the second of the reading", listOf(sec - 1 to 740, sec to 745), core)

        // The same frame by the way of those the session did not take: the core finds both beats and has them already.
        val again = runBlocking {
            CoreLiveStore.storeFrames(checkNotNull(strap), DeviceFamily.WHOOP4,
                listOf(StrapFrame(frame, sec.toInt(), contact = null)), admission = null)
        }
        assertEquals(2, again.read["rr"])
        assertEquals("no beat is stored twice", null, again.new["rr"])
    }

    /** A WHOOP 4.0 live reading. */
    private fun realtime(unix: Long, bpm: Int, rrMs: List<Int>): ByteArray {
        val inner = ByteBuffer.allocate(10 + rrMs.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(PacketType.REALTIME_DATA.rawValue.toByte())
            put(1)
            putInt(unix.toInt())
            putShort(0)
            put(bpm.toByte())
            put(rrMs.size.toByte())
            rrMs.forEach { putShort(it.toShort()) }
        }.array()
        val length = byteArrayOf((inner.size + 4).toByte(), ((inner.size + 4) ushr 8).toByte())
        val check = Crc.crc32(inner)
        return byteArrayOf(0xAA.toByte()) + length + Crc.crc8(length).toByte() + inner +
            ByteArray(4) { (check ushr (8 * it)).toByte() }
    }
}
