package com.noop.core

import com.noop.data.BatterySample
import com.noop.data.StoreWhoopDao
import com.noop.data.DailyMetric
import com.noop.data.EventEntry
import com.noop.data.HrSample
import com.noop.data.MetricSeriesRow
import com.noop.data.RrInterval
import com.noop.data.SleepSession
import com.noop.data.WorkoutRow
import com.noop.data.WriteClock
import com.noop.protocol.RrSourceChannel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreWriteTest {
    @Test fun workoutDeletePreservesTheActionAcrossALostResponse() = runBlocking {
        val previous = CoreRecord.callSeam
        val ids = mutableListOf<String>()
        val row = WorkoutRow("watch", 100, 400, "Cycling", "manual")
        try {
            CoreRecord.callSeam = { op, wire ->
                assertEquals("workout.delete", op)
                ids += JSONObject(wire).getString("actionId")
                null
            }
            repeat(2) {
                val lost = runCatching { CoreUndo.deleteWorkout(row, "retry") }.exceptionOrNull()
                assertEquals("noAnswer", (lost as? CoreRecord.Refused)?.reason)
            }
            repeat(2) { runCatching { CoreUndo.deleteWorkout(row) } }
            assertEquals(listOf("retry", "retry"), ids.take(2))
            assertEquals(4, ids.size)
            assertTrue(ids[2].isNotBlank() && ids[3].isNotBlank() && ids[2] != ids[3])
        } finally {
            CoreRecord.callSeam = previous
        }
    }

    @Test fun undoHistoryRequiresACompleteReply() {
        val previous = CoreRecord.callSeam
        try {
            for (payload in listOf(null, "null", "{}", """{"operations":null}""", """{"operations":[{}]}""")) {
                CoreRecord.callSeam = { op, _ -> assertEquals("undo.list", op); payload }
                val failure = assertThrows(CoreRecord.Refused::class.java) { runBlocking { CoreUndo.all() } }
                assertEquals("noAnswer", failure.reason)
            }
            CoreRecord.callSeam = { _, _ -> """{"operations":[]}""" }
            assertTrue(runBlocking { CoreUndo.all() }.isEmpty())
            CoreRecord.callSeam = { _, _ -> throw kotlinx.coroutines.CancellationException() }
            assertThrows(kotlinx.coroutines.CancellationException::class.java) { runBlocking { CoreUndo.all() } }
        } finally {
            CoreRecord.callSeam = previous
        }
    }

    @Test fun phoneAndStrapReplayMatchesSwiftColdBoundaryFixture() = runBlocking {
        val requests = mutableListOf<String>()
        val client = CoreWrite { op, json ->
            assertEquals("write.ingestBatch", op)
            requests += json
            """{"ok":true,"changed":${requests.size == 1}}"""
        }
        val coldPhone = CoreWrite.Rr(1735775999, 800, WriteClock.PHONE_RECEIPT, 1735776000123,
            RrSourceChannel.WHOOP5_STANDARD, CoreWrite.RrTransport.STANDARD_HEART_RATE)
        val coldStrap = CoreWrite.Rr(1735775999, 800, WriteClock.STRAP_CLOCK_CORRECTED,
            srcChannel = RrSourceChannel.WHOOP5_HISTORICAL, transport = CoreWrite.RrTransport.WHOOP_HISTORICAL)
        val hotPhone = coldPhone.copy(ts = 1735776000, recvMs = 1735776000456)
        val hotStrap = coldStrap.copy(ts = 1735776000)
        val batch = CoreWrite.IngestBatch("fixture", rrIntervals = listOf(
            coldPhone, coldPhone, coldStrap, coldStrap, hotPhone, hotPhone, hotStrap, hotStrap,
        ))
        assertTrue(client.ingestBatch(batch))
        assertFalse(client.ingestBatch(batch))
        assertEquals(requests[0], requests[1])
        val expected = JSONObject("""
            {"deviceId":"fixture","rrIntervals":[
             {"ts":1735775999,"rrMs":800,"tsSource":"phone-receipt","srcChannel":7,"transport":3,"recvMs":1735776000123},
             {"ts":1735775999,"rrMs":800,"tsSource":"phone-receipt","srcChannel":7,"transport":3,"recvMs":1735776000123},
             {"ts":1735775999,"rrMs":800,"tsSource":"strap-clock-corrected","srcChannel":5,"transport":2},
             {"ts":1735775999,"rrMs":800,"tsSource":"strap-clock-corrected","srcChannel":5,"transport":2},
             {"ts":1735776000,"rrMs":800,"tsSource":"phone-receipt","srcChannel":7,"transport":3,"recvMs":1735776000456},
             {"ts":1735776000,"rrMs":800,"tsSource":"phone-receipt","srcChannel":7,"transport":3,"recvMs":1735776000456},
             {"ts":1735776000,"rrMs":800,"tsSource":"strap-clock-corrected","srcChannel":5,"transport":2},
             {"ts":1735776000,"rrMs":800,"tsSource":"strap-clock-corrected","srcChannel":5,"transport":2}]}
        """.trimIndent())
        assertTrue(expected.similar(JSONObject(requests[0])))
    }

    @Test fun typedStreamRequestsRefuseBadClocksAndAnUnopenedStore() = runBlocking {
        val id = DeviceId("a")
        val ts = 1735776000L
        val hr = com.noop.core.HrSample(id, ts, 65, 0, null)
        val raw = com.noop.core.WriteClock.STRAP_CLOCK_RAW
        val phone = com.noop.core.WriteClock.PHONE_RECEIPT
        assertEquals(Result.Err(CoreStoreError.Invalid),
            StorePort.insertHr(InsertHrRequest(listOf(hr), raw, null, booleanArrayOf())))
        val rr = com.noop.core.RrInterval(id, ts, 500, 2, 0, 8, 7, 1)
        assertEquals(Result.Err(CoreStoreError.Invalid),
            StorePort.insertRr(InsertRrRequest(listOf(rr), phone, null, null)))
        assertEquals(Result.Err(CoreStoreError.Unavailable),
            StorePort.insertHr(InsertHrRequest(emptyList(), raw, null, null)))
        val battery = com.noop.core.BatterySample(id, ts, 82.0, null, 0, null, "std_2a19", null)
        assertEquals(Result.Err(CoreStoreError.Unavailable),
            StorePort.insertBattery(InsertBatteryRequest(listOf(battery, battery))))
    }

    @Test fun daoReturnsRowidsInRequestOrderAcrossDevicesAndPreservesRrKeys() = runBlocking {
        var next = 0
        val dao = StoreWhoopDao(CoreWrite { op, wire ->
            assertEquals("write.ingestBatch", op)
            val request = JSONObject(wire)
            assertTrue(request.getBoolean("returnRowids"))
            val device = request.getString("deviceId")
            when (next++) {
                0 -> {
                    assertEquals("a", device)
                    val rows = request.getJSONArray("hrSamples")
                    assertEquals(2, rows.length())
                    assertEquals("strap-clock-corrected", rows.getJSONObject(1).getString("tsSource"))
                    """{"ok":true,"changed":true,"rowids":{"hrSamples":[7,-1]}}"""
                }
                1 -> {
                    assertEquals("b", device)
                    """{"ok":true,"changed":true,"rowids":{"hrSamples":[4000000000]}}"""
                }
                2 -> {
                    assertEquals("a", device)
                    """{"ok":true,"changed":false,"rowids":{"hrSamples":[-1]}}"""
                }
                3 -> {
                    val rr = request.getJSONArray("rrIntervals").getJSONObject(0)
                    assertEquals(2, rr.getInt("seq"))
                    assertEquals(8, rr.getInt("ord"))
                    assertEquals(1, rr.getInt("tsSuspect"))
                    assertEquals(7, rr.getInt("srcChannel"))
                    assertEquals(1735776000997L, rr.getLong("recvMs"))
                    """{"ok":true,"changed":true,"rowids":{"rrIntervals":[13]}}"""
                }
                else -> error("unexpected write")
            }
        })
        val ts = 1735776000L
        val hr = HrSample("a", ts, 65)
        assertEquals(listOf(7L, -1L, 4000000000L, -1L),
            dao.mutations.insertHr(listOf(hr, hr, hr.copy(deviceId = "b"), hr), WriteClock.STRAP_CLOCK_RAW, recvMs = null,
                clockAdjusted = booleanArrayOf(false, true, false, false)))
        assertEquals(listOf(13L), dao.mutations.insertRr(listOf(RrInterval("a", ts, 500, seq = 2, ord = 8, srcChannel = 7, tsSuspect = 1)),
            WriteClock.PHONE_RECEIPT, listOf(ts * 1000 + 997)))
        assertEquals(emptyList<Long>(), dao.mutations.insertHr(emptyList(), WriteClock.STRAP_CLOCK_RAW, recvMs = null))
    }

    /** strap-97: the core puts a level under the id its strap has now. It is asked for that only by its own write. */
    @Test fun aBatteryLevelGoesByTheCoresOwnWrite() = runBlocking {
        val asked = ArrayList<JSONObject>()
        val dao = StoreWhoopDao(CoreWrite { op, wire ->
            assertEquals("write.ingestBatch", op)
            asked += JSONObject(wire)
            if (asked.size == 1) """{"ok":true,"changed":true}""" else """{"ok":true,"changed":false}"""
        })
        val level = BatterySample("whoop-old", 1_760_000_000L, soc = 82.0, source = "std_2a19")
        assertEquals("the second one was there", listOf(1L, -1L), dao.mutations.insertBattery(listOf(level, level)))
        assertEquals("whoop-old", asked.first().getString("deviceId"))
        val row = asked.first().getJSONArray("batterySamples").getJSONObject(0)
        assertEquals(82.0, row.getDouble("soc"), 0.0)
        assertEquals("std_2a19", row.getString("source"))
    }

    @Test fun daoReportsHealthConnectCollisionWithoutClaimingTheDay() = runBlocking {
        val start = 1735776000L
        val dao = StoreWhoopDao(CoreWrite { op, wire ->
            assertEquals("write.importHealthDay", op)
            val request = JSONObject(wire)
            assertEquals("health-connect", request.getString("calibratedSpo2SourceId"))
            val sleep = request.getJSONArray("sleepSessions").getJSONObject(0)
            assertFalse(sleep.has("stages"))
            assertEquals(42.5, sleep.getJSONArray("stageMinutes").getJSONObject(0).getDouble("min"), 0.0)
            """{"ok":true,"changed":false,"dailyInserted":false}"""
        })
        assertFalse(dao.commitHealthConnectWakeDay(DailyMetric("my-whoop", "2025-01-02", spo2Pct = 98.0),
            listOf(SleepSession("my-whoop", start, start + 3600, stagesJSON = """[{"stage":"deep","min":42.5}]"""))))
    }

    @Test fun preservesEventNumbersAndNonBmpTextOverJni() = runBlocking {
        val client = CoreWrite { _, wire ->
            assertTrue(wire.all { it.code < 128 })
            val payload = JSONObject(wire).getJSONArray("events").getJSONObject(0).getJSONObject("payload")
            assertEquals(0.125, payload.getDouble("ratio"), 0.0)
            assertTrue(payload.get("ratio") is Number)
            assertEquals("🧪", payload.getString("label"))
            """{"ok":true,"changed":true}"""
        }
        assertTrue(client.ingestBatch(CoreWrite.IngestBatch("fixture", events = listOf(
            EventEntry(1735776000, "marker", """{"ratio":0.125,"label":"🧪"}"""),
        ))))
    }

    @Test fun healthWakeDayKeepsNamespacesProvenanceAndStageMinutes() = runBlocking {
        val day = "2025-01-02"
        val client = CoreWrite { op, wire ->
            assertEquals("write.importHealthDay", op)
            val request = JSONObject(wire)
            assertEquals("fixture", request.getString("deviceId"))
            assertEquals("health-connect", request.getString("externalDeviceId"))
            assertEquals("external-watch", request.getString("calibratedSpo2SourceId"))
            assertEquals(98.0, request.getJSONObject("dailyMetric").getDouble("spo2Pct"), 0.0)
            val sleep = request.getJSONArray("sleepSessions").getJSONObject(0)
            assertFalse(sleep.has("stages"))
            assertEquals(55.5, sleep.getJSONArray("stageMinutes").getJSONObject(0).getDouble("min"), 0.0)
            assertEquals("spo2", request.getJSONArray("metricSeries").getJSONObject(0).getString("key"))
            assertEquals("route", request.getJSONArray("workouts").getJSONObject(0).getString("routePolyline"))
            """{"ok":true,"changed":true,"dailyInserted":false}"""
        }
        val start = 1735776000L
        val reply = client.importHealthDay(CoreWrite.HealthDay(
            "fixture", day, "health-connect", "external-watch", DailyMetric("fixture", day, spo2Pct = 98.0),
            listOf(CoreWrite.HealthSleep(start, start + 3600, stageMinutes = listOf(CoreWrite.StageMinutes("light", 55.5)))),
            listOf(MetricSeriesRow("health-connect", day, "spo2", 98.0)),
            listOf(WorkoutRow("health-connect", start, start + 60, "Walk", "health-connect", routePolyline = "route")),
        ))
        assertEquals(CoreWrite.HealthDayResult(changed = true, dailyInserted = false), reply)
    }

    @Test fun sleepNullIsExplicitAndCustodyErrorsAreNotNoOps() {
        val client = CoreWrite { op, wire ->
            val args = JSONObject(wire)
            when (args.getString("action")) {
                "motion" -> {
                    assertEquals("write.sleepMutation", op)
                    assertEquals(JSONObject.NULL, args.get("motion"))
                    """{"ok":true,"changed":true,"count":1}"""
                }
                "adoptSerial" -> {
                    assertEquals("write.custody", op)
                    assertEquals("serial", args.getString("serialId"))
                    assertEquals("fixture-peripheral", args.getString("peripheralId"))
                    """{"error":"conflictingTarget","field":"serialId"}"""
                }
                else -> error("unexpected command")
            }
        }
        runBlocking {
            assertEquals(1, client.sleepMutation("fixture", 1, CoreWrite.SleepMutation.Motion(null)))
        }
        val error = assertThrows(CoreWrite.WriteException::class.java) {
            runBlocking { client.custody("fixture", CoreWrite.Custody.AdoptSerial("serial", "fixture-peripheral")) }
        }
        assertEquals("conflictingTarget", error.code)
        assertEquals("serialId", error.field)
    }

    @Test fun sleepMutationRejectsNonIntegerAndOutOfRangeCounts() {
        for (count in listOf("\"1\"", "1.5", "2147483648", "-1")) {
            val client = CoreWrite { _, _ -> """{"ok":true,"changed":true,"count":$count}""" }
            val error = assertThrows(CoreWrite.WriteException::class.java) {
                runBlocking { client.sleepMutation("fixture", 1, CoreWrite.SleepMutation.Motion(null)) }
            }
            assertEquals("invalidResponse", error.code)
            assertEquals("count", error.field)
        }
    }

    @Test fun failsClosedOnMissingOrMalformedAcknowledgement() {
        for (answer in listOf(null, "{", """{"ok":true,"changed":"true"}""", """{"ok":true,"changed":true}garbage""")) {
            val client = CoreWrite { _, _ -> answer }
            val error = assertThrows(CoreWrite.WriteException::class.java) {
                runBlocking { client.custody("fixture", CoreWrite.Custody.Unpair) }
            }
            assertEquals("invalidResponse", error.code)
        }
    }
}
