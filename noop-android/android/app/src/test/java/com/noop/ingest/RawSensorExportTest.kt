package com.noop.ingest

import com.noop.core.CoreHydratedStore
import com.noop.data.StoreWhoopDao
import com.noop.data.EventRow
import com.noop.data.PpgHrSample
import com.noop.data.RespSample
import com.noop.data.Spo2Sample
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter

class RawSensorExportTest {

    @After
    fun tearDown() {
        CoreHydratedStore.rpcOverride = null
    }

    @Test
    fun `raw sensor CSV export over older than 14d window routes all 6 compacted streams through CoreHydratedStore`() =
        runBlocking {
            val dev = "whoop-export"
            val oldTs = 1_735_000_000L // >14d compacted window
            val calledOps = ArrayList<Pair<String, String>>()

            CoreHydratedStore.rpcOverride = { op, argsJson ->
                val args = JSONObject(argsJson)
                val tag = when (op) {
                    "store.hrSamples" -> "hrSamples:includePpg=${args.getBoolean("includePpg")}"
                    "store.rrIntervals" -> "rrIntervals:mode=${args.getString("mode")}"
                    "store.sensorSamples" -> "sensorSamples:${args.getString("stream")}"
                    else -> op
                }
                calledOps.add(op to tag)
                when (tag) {
                    "hrSamples:includePpg=false" -> """{"rows":[[$oldTs,64,1]]}"""
                    "rrIntervals:mode=raw" -> """{"rows":[[$oldTs,890,0,1,0,5,null]]}"""
                    "sensorSamples:gravity" -> """{"rows":[[$oldTs,0.12,-0.34,0.93,1,0.02]]}"""
                    "sensorSamples:steps" -> """{"rows":[[$oldTs,1024,1]]}"""
                    "sensorSamples:skinTemp" -> """{"rows":[[$oldTs,3345,1,334,333]]}"""
                    "sensorSamples:sleepState" -> """{"rows":[[$oldTs,2,34]]}"""
                    else -> """{"error":"unexpected:$tag"}"""
                }
            }

            val realCoreDao = StoreWhoopDao()
            // Delegate the 6 compacted stream reads to real StoreWhoopDao; stub the 4 uncompacted hot-only tables.
            val dao: WhoopDao = object : WhoopDao by realCoreDao {
                override suspend fun ppgHrSamples(deviceId: String, from: Long, to: Long, limit: Int): List<PpgHrSample> = emptyList()
                override suspend fun spo2Samples(deviceId: String, from: Long, to: Long, limit: Int): List<Spo2Sample> = emptyList()
                override suspend fun respSamples(deviceId: String, from: Long, to: Long, limit: Int): List<RespSample> = emptyList()
                override suspend fun events(deviceId: String, from: Long, to: Long, limit: Int): List<EventRow> = emptyList()
            }

            val repo = WhoopRepository(dao = dao)
            val writer = StringWriter()
            val counts = RawSensorExport.writeCsv(writer, repo, dev, oldTs - 60, oldTs + 60)

            assertEquals(1, counts["hr"])
            assertEquals(1, counts["rr"])
            assertEquals(1, counts["gravity"])
            assertEquals(1, counts["steps"])
            assertEquals(1, counts["skintemp"])
            assertEquals(1, counts["band_sleep_state"])

            val csv = writer.toString()
            assertTrue(csv.contains(",hr,64,"))
            assertTrue(csv.contains(",rr,,890,"))
            assertTrue(csv.contains(",gravity,,,0.12,-0.34,0.93,"))
            assertTrue(csv.contains(",steps,,,,,,1024,"))
            assertTrue(csv.contains(",skintemp,,,,,,,,,,,3345,"))
            assertTrue(csv.contains(",band_sleep_state,,,,,,,,,,,,,2,"))

            assertEquals(
                listOf(
                    "store.hrSamples" to "hrSamples:includePpg=false",
                    "store.rrIntervals" to "rrIntervals:mode=raw",
                    "store.sensorSamples" to "sensorSamples:gravity",
                    "store.sensorSamples" to "sensorSamples:steps",
                    "store.sensorSamples" to "sensorSamples:skinTemp",
                    "store.sensorSamples" to "sensorSamples:sleepState",
                ),
                calledOps,
            )
        }
}
