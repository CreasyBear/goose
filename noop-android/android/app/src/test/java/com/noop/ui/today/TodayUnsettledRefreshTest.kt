package com.noop.ui.today

import com.noop.core.CoreRead
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayUnsettledRefreshTest {
    private val spacing = TODAY_UNSETTLED_POLL_INTERVAL_MS

    @Test
    fun thePagesFirstStartOwesNoReread() {
        assertNull(TodayUnsettledRefresh.rereadDelayMs(firstStart = true, lastHeroReadAtMs = 1_000L, nowMs = 500_000L))
        assertNull(TodayUnsettledRefresh.rereadDelayMs(firstStart = true, lastHeroReadAtMs = null, nowMs = 0L))
    }

    @Test
    fun eachReturnToTheForegroundRereadsOnceAfterTheReadCacheExpires() {
        assertEquals(0L, TodayUnsettledRefresh.rereadDelayMs(firstStart = false, lastHeroReadAtMs = null, nowMs = 10_000L))
        assertEquals(0L, TodayUnsettledRefresh.rereadDelayMs(firstStart = false, lastHeroReadAtMs = 0L, nowMs = 10 * 60_000L))
        assertEquals(spacing - 10_000L, TodayUnsettledRefresh.rereadDelayMs(firstStart = false, lastHeroReadAtMs = 0L, nowMs = 10_000L))
        assertEquals(spacing, TodayUnsettledRefresh.rereadDelayMs(firstStart = false, lastHeroReadAtMs = 5_000L, nowMs = 0L))
    }

    @Test
    fun theSpacingOutlastsTheCoreReadCache() {
        assertTrue(spacing > CoreRead.TIME_SENSITIVE_DAY_TTL_MS)
    }

    @Test
    fun whileStartedAndUnsettledTheFallbackRereadsTenMinutesAfterTheLastRead() {
        val interval = TodayUnsettledRefresh.FALLBACK_INTERVAL_MS
        assertEquals(10 * 60_000L, interval)
        assertEquals("no read known: due now", 0L, TodayUnsettledRefresh.fallbackDelayMs(null, nowMs = 5_000L))
        assertEquals(interval, TodayUnsettledRefresh.fallbackDelayMs(lastHeroReadAtMs = 1_000L, nowMs = 1_000L))
        assertEquals(interval - 61_000L, TodayUnsettledRefresh.fallbackDelayMs(lastHeroReadAtMs = 0L, nowMs = 61_000L))
        assertEquals(0L, TodayUnsettledRefresh.fallbackDelayMs(lastHeroReadAtMs = 0L, nowMs = interval))
        assertEquals(0L, TodayUnsettledRefresh.fallbackDelayMs(lastHeroReadAtMs = 0L, nowMs = 3 * interval))
    }

    @Test
    fun aDataDrivenReadRestartsTheFallbackWait() {
        val interval = TodayUnsettledRefresh.FALLBACK_INTERVAL_MS
        // A revision-driven read at 9 min moves the mark; the fallback then waits a full interval from it.
        assertEquals(interval, TodayUnsettledRefresh.fallbackDelayMs(lastHeroReadAtMs = 9 * 60_000L, nowMs = 9 * 60_000L))
        assertTrue(TodayUnsettledRefresh.fallbackDelayMs(lastHeroReadAtMs = 9 * 60_000L, nowMs = interval) > 0L)
    }

    @Test
    fun theFallbackNeverRereadsWithinTheReadCache() {
        assertTrue(TodayUnsettledRefresh.FALLBACK_INTERVAL_MS > TODAY_UNSETTLED_POLL_INTERVAL_MS)
    }
}
