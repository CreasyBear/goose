package com.noop.core

import android.app.Application
import com.noop.data.StoreWhoopDao
import com.noop.data.GravitySample
import com.noop.data.GravityWitness
import com.noop.data.HrBucket
import com.noop.data.HrSample
import com.noop.data.HrTimedRow
import com.noop.data.HrWindowStats
import com.noop.data.RrInterval
import com.noop.data.RrTimedRow
import com.noop.data.SkinTempSample
import com.noop.data.SleepStateSampleEntity
import com.noop.data.StepSample
import com.noop.data.WhoopDao
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CoreHydratedStoreTest {

    @After
    fun tearDown() {
        CoreHydratedStore.rpcOverride = null
    }

    @Test
    fun `fail-closed returns null when SwiftCore is unavailable or returns error`() = runBlocking {
        // Without native libNoopCore.so, CoreRuntime.available == false -> returns null cleanly.
        assertFalse(CoreRuntime.available)
        assertNull(CoreHydratedStore.hrSamples("whoop-1", 0, 100, 10, includePpg = true))
        assertNull(CoreHydratedStore.hrBuckets("whoop-1", 0, 100, 60))
        assertNull(CoreHydratedStore.analysisFingerprint())
        assertEquals(false to null, CoreHydratedStore.latestHr("whoop-1"))
        assertEquals(false to null, CoreHydratedStore.stepSampleBefore("whoop-1", 100))

        // Error JSON fails closed to null.
        CoreHydratedStore.rpcOverride = { _, _ -> """{"error":"noStore"}""" }
        assertNull(CoreHydratedStore.hrSamples("whoop-1", 0, 100, 10, includePpg = true))
        assertNull(CoreHydratedStore.storageCounts())
        assertEquals(false to null, CoreHydratedStore.latestHrSampleTs("whoop-1"))
    }

    @Test
    fun `all 42 StoreWhoopDao compacted-table reads route through the 8 hydrated SwiftCore RPCs`() = runBlocking {
        val seenOps = LinkedHashSet<String>()
        val dev = "whoop-a3"
        val tOld = 1_740_000_000L

        CoreHydratedStore.rpcOverride = { op, argsJson ->
            seenOps.add(op)
            val a = JSONObject(argsJson)
            when (op) {
                "store.hrSamples" -> {
                    val includePpg = a.getBoolean("includePpg")
                    if (includePpg) """{"rows":[[$tOld,62,1],[${tOld + 1},65,0]]}"""
                    else """{"rows":[[$tOld,62,1]]}"""
                }
                "store.hrBuckets" -> """{"rows":[[$tOld,63.5,62.0,65.0]]}"""
                "store.hrWindowStats" -> """{"n":2,"avg":63.5,"max":65}"""
                "store.timedSamples" -> when (a.getString("stream")) {
                    "hr" -> """{"rows":[[$tOld,62,"strap-clock-raw",null,0],[${tOld + 1},99,"phone-receipt",${(tOld + 1) * 1000},1]]}"""
                    "rr" -> """{"rows":[[$tOld,850,"strap-clock-raw",null]]}"""
                    "claspRr" -> """{"rows":[[$tOld,850,5,"strap-clock-raw"]]}"""
                    else -> """{"error":"badStream"}"""
                }
                "store.rrIntervals" -> when (a.getString("mode")) {
                    "scored" -> """{"rows":[[$tOld,850,0,1,0,1,null]]}"""
                    "raw" -> """{"rows":[[$tOld,850,0,1,0,5,null],[${tOld + 1},860,0,1,1,7,null]]}"""
                    "whoop5" -> """{"rows":[[$tOld,850,0,1,0,5,null]]}"""
                    "whoop4" -> """{"rows":[[$tOld,790,0,0,0,8,null]]}"""
                    else -> """{"error":"badMode"}"""
                }
                "store.sensorSamples" -> when (a.getString("stream")) {
                    "gravity" -> """{"rows":[[$tOld,0.1,-0.2,0.97,1,0.03]]}"""
                    "skinTemp" -> """{"rows":[[$tOld,3340,1,334,333]]}"""
                    "sleepState" -> """{"rows":[[$tOld,2,34]]}"""
                    "steps" -> """{"rows":[[$tOld,512,1]]}"""
                    else -> """{"error":"badStream"}"""
                }
                "store.stepQuery" -> when (a.getString("kind")) {
                    "page" -> """{"rows":[[${tOld + 60},520,2]]}"""
                    "before" -> """{"row":[${tOld - 60},500,0]}"""
                    "hasActivityClasses" -> """{"value":true}"""
                    "coverage" -> """{"first":$tOld,"last":${tOld + 1800}}"""
                    else -> """{"error":"badKind"}"""
                }
                "store.meta" -> when (a.getString("kind")) {
                    "analysisFingerprint" -> """{"value":"v6|h10:1740000060|p0|r4|x0|g2|s1|e0|o0|t1|z3|w51|w71|tagged2|w4history1|registry"}"""
                    "dayStreamFingerprint" -> """{"value":"s5|p0:0|r4:1740000000|x0:0|o0:0|g2:1740000000|z3:1740000000|t1:1740000000|b1:1740000000|e0:0|w51|w71|w4h0|ownerTagged1|registryabsent|rr5=true"}"""
                    "hrFingerprint" -> """{"count":10,"maxTs":${tOld + 60}}"""
                    "hrFingerprintWindow" -> """{"count":2,"maxTs":${tOld + 1}}"""
                    "gravityFingerprintWindow" -> """{"count":4,"maxTs":${tOld + 120}}"""
                    "hasHrInWindow" -> """{"value":true}"""
                    "streamPresence" -> """{"hr":true,"rr":true,"gravity":true,"steps":false}"""
                    "rawCountsByDevice" -> """{"rows":[["$dev",15],["whoop-2",3]]}"""
                    "latestHrTs" -> """{"value":${tOld + 60}}"""
                    "latestHr" -> """{"row":[${tOld + 60},71,1]}"""
                    "hrDifferingSeconds" -> """{"value":1}"""
                    "rrPolicyMeta" -> when (a.getString("query")) {
                        "hasWhoop5" -> """{"value":true}"""
                        "hasWhoop4Historical" -> """{"value":true}"""
                        "legacyWithheld" -> """{"value":false}"""
                        "firstScorableWhoop5" -> """{"value":$tOld}"""
                        "firstRecorded" -> """{"value":${tOld - 100}}"""
                        else -> """{"error":"badQuery"}"""
                    }
                    "storageCounts" -> """{"hr":10,"rr":20,"skinTemp":30,"steps":40,"sleepState":50,"gravity":60,"coldHourBlock":7}"""
                    else -> """{"error":"badMeta"}"""
                }
                else -> """{"error":"unknownOp"}"""
            }
        }

        val dao = StoreWhoopDao()
        // 1-6: HR & differing seconds
        assertEquals(
            listOf(HrSample(dev, tOld, 62, 1), HrSample(dev, tOld + 1, 65, 0)),
            dao.hrSamples(dev, tOld, tOld + 3600, 100),
        )
        assertEquals(
            listOf(HrSample(dev, tOld, 62, 1)),
            dao.rawHrSamples(dev, tOld, tOld + 3600, 100),
        )
        assertEquals(
            listOf(
                HrTimedRow(tOld, 62, "strap-clock-raw", null, false),
                HrTimedRow(tOld + 1, 99, "phone-receipt", (tOld + 1) * 1000, true),
            ),
            dao.hrTimed(dev, tOld, tOld + 3600, 100),
        )
        assertEquals(
            listOf(HrBucket(tOld, 63.5, 62.0, 65.0)),
            dao.hrBuckets(dev, tOld, tOld + 3600, 60),
        )
        assertEquals(HrWindowStats(2L, 63.5, 65), dao.hrWindowStats(dev, dev, tOld, tOld + 3600))
        assertEquals(1, dao.hrDifferingSeconds(dev, tOld, tOld + 3600))

        // 7-16: RR intervals & policy meta
        assertEquals(listOf(RrInterval(dev, tOld, 850, 0, 1, 0, 1, null)), dao.rrIntervals(dev, tOld, tOld + 3600, 100))
        assertEquals(2, dao.rawRrIntervals(dev, tOld, tOld + 3600, 100).size)
        assertEquals(listOf(RrTimedRow(tOld, 850, "strap-clock-raw", null)), dao.rrTimed(dev, tOld, tOld + 3600, 100))
        assertEquals(listOf(RrInterval(dev, tOld, 850, 0, 1, 0, 5, null)), dao.whoop5RrIntervals(dev, tOld, tOld + 3600, 100))
        assertEquals(listOf(RrInterval(dev, tOld, 790, 0, 0, 0, 8, null)), dao.whoop4RrIntervals(dev, tOld, tOld + 3600, 100))
        assertTrue(dao.hasWhoop5RrSource(dev))
        assertTrue(dao.hasWhoop4HistoricalRrSource(dev))
        assertFalse(dao.legacyWhoop5RrWithheld(dev, tOld, tOld + 3600))
        assertEquals(tOld, dao.firstScorableWhoop5RrTs(dev))
        assertEquals(tOld - 100, dao.firstRecordedRrTs(dev))

        // 17-25: skinTemp, steps, sleepState, gravity
        assertEquals(listOf(SkinTempSample(dev, tOld, 3340, 1, 334, 333)), dao.skinTempSamples(dev, tOld, tOld + 3600, 100))
        assertEquals(listOf(StepSample(dev, tOld, 512, 1, 0)), dao.stepSamples(dev, tOld, tOld + 3600, 100))
        assertEquals(StepSample(dev, tOld - 60, 500, 0, 0), dao.stepSampleBefore(dev, tOld))
        assertTrue(dao.hasStepActivityClasses(dev, tOld, tOld + 3600))
        assertEquals(tOld, dao.firstStepTimestamp(dev, tOld, tOld + 3600))
        assertEquals(tOld + 1800, dao.lastStepTimestamp(dev, tOld, tOld + 3600))
        assertEquals(listOf(StepSample(dev, tOld + 60, 520, 2, 0)), dao.stepSamplesPage(dev, tOld, tOld + 3600, 100))
        assertEquals(listOf(SleepStateSampleEntity(dev, tOld, 2, 34)), dao.sleepStateSamples(dev, tOld, tOld + 3600, 100))
        assertEquals(listOf(GravitySample(dev, tOld, 0.1, -0.2, 0.97, 1, 0.03)), dao.gravitySamples(dev, tOld, tOld + 3600, 100))

        // 26-42: presence, counts, fingerprints, latestHr
        assertEquals(WhoopDao.StreamPresence(hr = true, rr = true, gravity = true, steps = false), dao.streamPresence(dev, tOld, tOld + 3600))
        assertEquals(
            listOf(WhoopDao.DeviceSampleCount(dev, 15), WhoopDao.DeviceSampleCount("whoop-2", 3)),
            dao.rawSampleCountsByDevice(tOld, tOld + 3600),
        )
        assertEquals(tOld + 60, dao.latestHrSampleTs(dev))
        assertEquals(10, dao.countHr())
        assertEquals(tOld + 60, dao.maxHrTs())
        assertTrue(dao.analysisFingerprint().startsWith("v6|"))
        assertEquals(2, dao.countHrInWindow(dev, tOld, tOld + 3600))
        assertEquals(tOld + 1, dao.maxHrTsInWindow(dev, tOld, tOld + 3600))
        assertTrue(dao.hasHrInWindow(dev, tOld, tOld + 3600))
        assertEquals(GravityWitness(4, tOld + 120), dao.gravityWitnessInWindow(dev, tOld, tOld + 3600))
        assertTrue(dao.dayStreamFingerprint(dev, tOld, tOld + 3600).startsWith("s5|"))
        assertEquals(20, dao.countRr())
        assertEquals(30, dao.countSkinTemp())
        assertEquals(40, dao.countSteps())
        assertEquals(50, dao.countSleepState())
        assertEquals(60, dao.countGravity())
        assertEquals(HrSample(dev, tOld + 60, 71, 1), dao.latestHr(dev))

        // Verify all 8 SwiftCore RPCs were exercised.
        assertEquals(
            setOf(
                "store.hrSamples",
                "store.hrBuckets",
                "store.hrWindowStats",
                "store.timedSamples",
                "store.rrIntervals",
                "store.sensorSamples",
                "store.stepQuery",
                "store.meta",
            ),
            seenOps,
        )
    }
}
