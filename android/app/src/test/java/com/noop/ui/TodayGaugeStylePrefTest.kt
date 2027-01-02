package com.noop.ui

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import com.noop.prefs.NoopPrefs

/**
 * Bucket 2 canonical Today gauge style: Goose uses a single canonical metric hero (ring gauges ON),
 * removing the legacy gauge-style preference toggle.
 */
@RunWith(RobolectricTestRunner::class)
class TodayGaugeStylePrefTest {

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun `today gauge style is canonically locked to rings`() {
        val c = ctx()
        NoopPrefs.of(c).edit().remove(NoopPrefs.KEY_TODAY_RING_GAUGES).apply()
        assertTrue(NoopPrefs.todayRingGauges(c))
        NoopPrefs.setTodayRingGauges(c, false)
        assertTrue("Canonical Bucket 2 lock keeps todayRingGauges true", NoopPrefs.todayRingGauges(c))
    }

    @Test
    fun `the key is its own, not Apple's whole-screen toggle`() {
        assertTrue(NoopPrefs.KEY_TODAY_RING_GAUGES == "noop.todayRingGauges")
        assertFalse(NoopPrefs.KEY_TODAY_RING_GAUGES == "noop.liquidTodayEnabled")
    }
}
