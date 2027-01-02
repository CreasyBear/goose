package com.noop.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.protocol.StandardHrContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** How old a live heart rate may be, asked of the packaged core. Android has no limit of its own to compare it with. */
@RunWith(AndroidJUnit4::class)
class LiveHeartAgeTest {
    @Before fun openTheCore() {
        CoreShadowHost.ensureStarted(InstrumentationRegistry.getInstrumentation().targetContext, "live-heart")
        assertTrue("the packaged core must open its store", CoreShadowHost.running)
    }

    /** Readings that came so many milliseconds ago, each with one beat. */
    private fun came(vararg agoMs: Pair<Long, Int>, worn: Boolean = true, contact: StandardHrContact? = null) = LiveHeartReadings().apply {
        val now = System.currentTimeMillis()
        for ((ago, rrMs) in agoMs) add(HeartArrival(60, listOf(rrMs), now - ago, worn, contact), 60)
    }

    @Test fun aHeartRateThatNothingFollowsIsNoLongerLive() {
        assertEquals(60, CoreLive.bpm(came(1_000L to 990).last()))
        assertNull(CoreLive.bpm(came(6_000L to 990).last()))
        assertNull("off the wrist it is gone at once", CoreLive.bpm(came(1_000L to 990, worn = false).last()))
    }

    /** A strap on a table sends a number each second. It is the light of the table (strap-70, strap-71). */
    @Test fun withoutSkinThereIsNoNumberNoBeatAndNoHrv() {
        val seconds = (0L until 60L).map { (60L - it) * 1_000L to 990 + (it % 3).toInt() * 10 }.toTypedArray()
        val table = came(*seconds, contact = StandardHrContact.SUPPORTED_NOT_DETECTED)
        assertNull(CoreLive.bpm(table.last()))
        assertEquals(LiveHeart(), table.read().copy(stretches = emptyList()))
        assertFalse("and none for a workout", CoreLive.wasLive(checkNotNull(table.last())))

        val wrist = came(*seconds, contact = StandardHrContact.SUPPORTED_DETECTED)
        assertEquals(60, wrist.read().bpm)
        assertEquals(60, wrist.read().beats.size)
        assertNotNull("sixty beats are enough", wrist.read().hrvMs)
        assertTrue(CoreLive.wasLive(checkNotNull(wrist.last())))
        assertEquals("a strap that cannot tell is believed", 60, came(*seconds, contact = StandardHrContact.UNSUPPORTED).read().bpm)

        table.add(HeartArrival(61, listOf(980), System.currentTimeMillis(), worn = true, contact = StandardHrContact.SUPPORTED_DETECTED), 61)
        assertEquals(61, table.read().bpm)
        assertEquals("back on the wrist, only the beats since", listOf(980), table.read().beats)
        assertNull("one beat is no HRV, and those of the table do not help", table.read().hrvMs)
    }

    @Test fun afterASilenceOnlyTheNewBeatsAreLive() {
        assertEquals(listOf(910, 920), came(40_000L to 1_000, 39_000L to 1_010, 2_000L to 910, 1_000L to 920).read().beats)
        assertEquals(emptyList<Int>(), came(7_000L to 1_000, 6_000L to 1_010).read().beats)
    }
}
