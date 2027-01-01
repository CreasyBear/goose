package com.noop.ble

import com.noop.analytics.SedentaryConfig
import com.noop.analytics.SedentaryDetector
import com.noop.analytics.SedentaryState
import com.noop.data.GravitySample
import com.noop.core.StorePort
import com.noop.core.CommittedChange
import com.noop.core.CoreReadCache
import com.noop.core.CoreRuntime
import com.noop.ui.StrapStatusChrome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhoopLivePersistenceContactTest {
    @Test fun missingGravityCannotEarnAnInactivityReminder() {
        fun point(second: Int) = GravitySample("strap", 43200L + second, 0.0, 0.0, 1.0)
        val window = (0..3000 step 60).filterNot { it in 901 until 2040 }.map(::point)
        val config = SedentaryConfig(enabled = true, notificationsMasterOn = true, thresholdMinutes = 45)
        fun buzz(rows: List<GravitySample>) = SedentaryDetector.evaluate(
            rows, SedentaryState.INITIAL, config, true, rows.last().ts, 0L,
        ).shouldBuzz
        assertTrue(buzz((0..3000 step 60).map(::point)))
        assertFalse(buzz(window))
        assertEquals(1860.0, SedentaryDetector.detectSedentaryBouts(window, minMinutes = 30).single().durationS, 0.0)
        val edges = listOf(0, 59, 119, 180, 240).map(::point)
        assertEquals(179.0, SedentaryDetector.detectSedentaryBouts(edges, minMinutes = 2).single().durationS, 0.0)
    }


    @Test
    fun `StorePort withoutUiNotification suppresses UI revision bump while leaving normal writes notifying`() = runBlocking {
        assertTrue(StorePort.shouldNotifyUiForCurrentContext(true))
        assertFalse(StorePort.shouldNotifyUiForCurrentContext(false))
        val revisionBefore = CoreRuntime.dataRevision.value
        val keyBefore = CoreReadCache.key("read.day", "2026-11-30")
        StorePort.publish(CommittedChange(changed = false))
        assertEquals(revisionBefore, CoreRuntime.dataRevision.value)
        StorePort.withoutUiNotification {
            assertFalse(StorePort.shouldNotifyUiForCurrentContext(true))
            assertFalse(StorePort.shouldNotifyUiForCurrentContext(false))
            StorePort.publish(CommittedChange(changed = true))
            StorePort.publish(CommittedChange(changed = false))
        }
        assertEquals(revisionBefore, CoreRuntime.dataRevision.value)
        assertEquals(keyBefore, CoreReadCache.key("read.day", "2026-11-30"))
        StorePort.publish(CommittedChange(changed = true))
        assertNotEquals(revisionBefore, CoreRuntime.dataRevision.value)
    }

    @Test
    fun `StrapStatusChrome ignores the beats while reacting to chrome changes`() {
        val base = LiveState(
            connected = true,
            scanning = false,
            backfilling = false,
            analyzingHistory = false,
            batteryPct = 82.0,
            rr = listOf(960),
            rrSeq = 1L,
        )
        val nextBeat = base.copy(rr = listOf(920), rrSeq = 2L)
        assertEquals(StrapStatusChrome.from(base), StrapStatusChrome.from(nextBeat))

        val batteryTick = nextBeat.copy(batteryPct = 81.0)
        assertNotEquals(StrapStatusChrome.from(base), StrapStatusChrome.from(batteryTick))

        val backfillStarted = nextBeat.copy(backfilling = true)
        assertNotEquals(StrapStatusChrome.from(base), StrapStatusChrome.from(backfillStarted))
    }
}
