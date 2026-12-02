package com.noop.data.mg

import com.noop.core.CoreHydratedStore
import com.noop.data.TsStorageSource
import com.noop.mgcore.BeatInterval
import com.noop.mgcore.EcgAgreement
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaspAgreementReaderTest {

    @After
    fun tearDown() {
        CoreHydratedStore.rpcOverride = null
    }

    @Test
    fun `loadClaspBeats routes older than 14d ECG strip optical RR lookup through hydrated SwiftCore RPC`() =
        runBlocking {
            val startTs = 1_735_000_000L
            var seenOp: String? = null
            var seenStream: String? = null
            var seenFrom: Long? = null
            var seenTo: Long? = null

            CoreHydratedStore.rpcOverride = { op, argsJson ->
                seenOp = op
                val a = JSONObject(argsJson)
                seenStream = a.getString("stream")
                seenFrom = a.getLong("from")
                seenTo = a.getLong("to")
                """{"rows":[
                    [${startTs + 1},820,5,"${TsStorageSource.STRAP_CLOCK_RAW.wireTag}"],
                    [${startTs + 2},830,5,"${TsStorageSource.STRAP_CLOCK_RAW.wireTag}"],
                    [${startTs + 3},825,7,"${TsStorageSource.STRAP_CLOCK_RAW.wireTag}"]
                ]}"""
            }

            val beats = loadClaspBeats("whoop-mg", startTs, startTs + 30)
            assertEquals("store.timedSamples", seenOp)
            assertEquals("claspRr", seenStream)
            assertEquals(startTs, seenFrom)
            assertEquals(startTs + 30, seenTo)
            assertEquals(3, beats.size)

            // Only channel 5 + strap-clock-raw survive rawStrapInterval (channel 7 filtered identically).
            val optical = beats.mapNotNull {
                rawStrapInterval(it.srcChannel, it.tsSource, it.ts, startTs, 250.0, it.rrMs.toDouble())
            }
            assertEquals(2, optical.size)
            assertEquals(1250.0, optical[0].endMs, 0.0)
            assertEquals(820.0, optical[0].ms, 0.0)
            assertEquals(2250.0, optical[1].endMs, 0.0)
            assertEquals(830.0, optical[1].ms, 0.0)

            val ecg = listOf(BeatInterval(1260.0, 822.0), BeatInterval(2255.0, 829.0))
            val agreement = EcgAgreement.compare("ecg-old-1", ecg, optical, 500.0, wholeSecondBins = true)
            assertTrue(agreement.matched > 0)
        }
}
