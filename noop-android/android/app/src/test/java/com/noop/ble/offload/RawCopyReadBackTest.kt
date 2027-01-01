package com.noop.ble.offload

import com.noop.ble.ClockRef
import com.noop.data.raw.InMemoryRawOutbox
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.RawOutboxStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.IOException

/** What the core is asked when the raw copy is read back, and what is made of its answers. */
class RawCopyReadBackTest {
    private val copy = InMemoryRawOutbox()
    private val asked = mutableListOf<JSONObject>()

    private fun keep(id: String, strap: String, at: Long, vararg frames: Int) = runBlocking {
        // A pair that would move the record by a day, as an older build wrote it down for a WHOOP 4.0.
        val meta = RawBatchMeta(
            batchId = id, deviceId = strap, clockRef = ClockRef(device = 1_000, wall = 90_000), capturedAt = at,
            startTs = at, endTs = at, frameCount = frames.size, byteSize = frames.size,
            family = if (strap == "mg") "whoop5" else "whoop4",
        )
        copy.enqueueRawBatch(meta, frames.map { byteArrayOf(it.toByte()) })
    }

    private fun readBack(store: RawOutboxStore = copy, answer: (JSONObject) -> String?) = runBlocking {
        RawCopyReadBack(store, core = { op, args ->
            assertEquals("history.importFrames", op)
            asked += JSONObject(args)
            answer(asked.last())
        }).readBack()
    }

    private fun done(blocks: Int, hr: Int) =
        """{"blocks":$blocks,"frames":$blocks,"readRows":{"hr":$blocks},"newRows":{"hr":$hr},""" +
            """"leftOut":{"counts":{"failedCheck":1}},"inArchive":0,"highRate":0}"""

    @Test
    fun eachBlockGoesToTheStrapThatSentItWithTheTimeItCameAndWithoutAGuessedClock() {
        keep("a", "mg", 100, 1, 2)
        keep("b", "mg", 200, 3)
        keep("c", "old", 300, 255)
        val result = readBack { done(it.getJSONArray("blocks").length(), hr = 2) }
        assertEquals(listOf("mg" to "whoop5", "old" to "whoop4"), asked.map { it.getString("deviceId") to it.getString("family") })
        val blocks = asked.first().getJSONArray("blocks")
        assertEquals(listOf(100L, 200L), (0 until blocks.length()).map { blocks.getJSONObject(it).getLong("readAtSec") })
        assertEquals(JSONArray(listOf("01", "02")).toString(), blocks.getJSONObject(0).getJSONArray("frames").toString())
        assertFalse(blocks.getJSONObject(0).has("clockDevice"))
        assertEquals("Raw copy: 3 blocks read back, 3 frames, 4 new hr, left out failedCheck 2", result.line())
    }

    @Test
    fun itStopsWhenThePhoneIsFullAndADamagedBlockDoesNotStopIt() {
        keep("a", "mg", 100, 1)
        keep("b", "mg", 200, 2)
        keep("c", "old", 300, 3)
        val damaged = object : RawOutboxStore by copy {
            override suspend fun rawFrames(batchId: String): List<ByteArray> =
                if (batchId == "a") throw IOException("integrity") else copy.rawFrames(batchId)
        }
        val result = readBack(damaged) { """{"blocks":0,"frames":0,"newRows":{},"stopped":"archiveFull"}""" }
        assertEquals("the other strap is not asked about any more", 1, asked.size)
        assertEquals("Raw copy: 0 blocks read back, 0 frames, nothing new, 1 damaged, stopped: archiveFull", result.line())
        assertEquals("noAnswer", readBack { null }.stopped)
        assertEquals("noArchive", readBack { """{"error":"noArchive"}""" }.stopped)
    }
}
