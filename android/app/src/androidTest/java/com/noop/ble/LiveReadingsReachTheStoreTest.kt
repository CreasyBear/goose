package com.noop.ble

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.data.StoreWhoopDao
import com.noop.core.CoreLiveStore
import com.noop.core.CoreShadowHost
import com.noop.core.StrapReading
import com.noop.core.StrapReadings
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact
import com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED
import com.noop.protocol.StandardHrContact.SUPPORTED_NOT_DETECTED
import com.noop.protocol.StandardHrContact.UNSUPPORTED
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** What the packaged core stores of the readings Android hands it: an hour on a table between two on a wrist. */
@RunWith(AndroidJUnit4::class)
class LiveReadingsReachTheStoreTest {
    /** Two hours ago, on a whole second. */
    private val from = System.currentTimeMillis() / 1000 - 7_200

    @Before fun openTheCore() {
        CoreShadowHost.ensureStarted(InstrumentationRegistry.getInstrumentation().targetContext, "live-readings")
        assertTrue("the packaged core must open its store", CoreShadowHost.running)
    }

    private fun readings(strap: String, family: DeviceFamily?, minutes: IntRange, contact: StandardHrContact, connected: Boolean) =
        StrapReadings(strap, family, connected, (minutes.first * 60..minutes.last * 60 + 59).map { second ->
            StrapReading((from + second) * 1000 + 123, bpm = 55 + second % 16, rr = listOf(900), contact)
        })

    private fun rows(table: String, strap: String, minutes: IntRange): Int = runBlocking {
        val start = from + minutes.first * 60
        val end = from + minutes.last * 60 + 59
        val dao = StoreWhoopDao()
        when (table) {
            "hrSample" -> dao.rawHrSamples(strap, start, end, 10000).size
            "rrInterval" -> dao.rawRrIntervals(strap, start, end, 10000).size
            "event" -> dao.events(strap, start, end, 10000).size
            else -> error(table)
        }
    }

    @Test fun aTableHasNoHeartRateAndNoBeat() = runBlocking {
        for (family in listOf(DeviceFamily.WHOOP5, DeviceFamily.WHOOP4, null)) {
            val strap = "table-$family-$from"
            val asked = listOf(
                readings(strap, family, 0..9, SUPPORTED_DETECTED, connected = true),
                readings(strap, family, 10..69, SUPPORTED_NOT_DETECTED, connected = false),
                readings(strap, family, 70..79, SUPPORTED_DETECTED, connected = false),
            )
            repeat(2) { again ->
                for (batch in asked) CoreLiveStore.store(batch, admission = null)
                assertEquals("$strap worn before, time $again", 600, rows("hrSample", strap, 0..9))
                assertEquals("$strap on the table, time $again", 0, rows("hrSample", strap, 10..69))
                assertEquals("$strap beats on the table, time $again", 0, rows("rrInterval", strap, 10..69))
                assertEquals("$strap worn after, time $again", 600, rows("hrSample", strap, 70..79))
                assertEquals("$strap: on, off and on, time $again", 3, rows("event", strap, 0..79))
            }
        }
    }

    @Test fun aStrapThatCannotTellIsBelieved() = runBlocking {
        val strap = "cannot-tell-$from"
        CoreLiveStore.store(readings(strap, null, 0..4, UNSUPPORTED, connected = true), admission = null)
        assertEquals(300, rows("hrSample", strap, 0..4))
    }

    /** `RrBatchTimestampsTests` has the same two beats: they end in the second of the reading and in the one before. */
    @Test fun aBeatEndsInItsOwnSecond() = runBlocking {
        val strap = "beats-$from"
        CoreLiveStore.store(StrapReadings(strap, DeviceFamily.WHOOP5, connected = true, listOf(
            StrapReading(from * 1000 + 250, bpm = 81, rr = listOf(740, 745), contact = SUPPORTED_DETECTED))), admission = null)
        val stored = StoreWhoopDao().rawRrIntervals(strap, 0, 253402300799L, 10000)
        assertEquals(listOf(from - 1 to 740, from to 745), stored.map { it.ts to it.rrMs })
    }
}
