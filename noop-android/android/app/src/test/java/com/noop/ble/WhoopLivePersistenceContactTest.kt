package com.noop.ble

import com.noop.core.CoreDb
import com.noop.core.CoreReadCache
import com.noop.core.CoreRuntime
import com.noop.data.EventEntry
import com.noop.protocol.StandardHrContact
import com.noop.ui.StrapStatusChrome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhoopLivePersistenceContactTest {

    @Test
    fun `standard HR contact events are emitted only on state transitions per owner`() {
        val lastByOwner = mutableMapOf<String, StandardHrContact>()
        val events = mutableListOf<EventEntry>()

        // 1 Hz stream steady on-wrist for 60 seconds: only the initial reading emits an event.
        for (s in 1L..60L) {
            appendStandardHrContactIfChanged(
                lastContactByOwner = lastByOwner,
                ownerId = "whoop-1",
                ts = 1_700_000_000L + s,
                contact = StandardHrContact.SUPPORTED_DETECTED,
                out = events,
            )
        }
        assertEquals("steady contact must emit exactly 1 opening event", 1, events.size)

        // Transition off-wrist, repeated 10 times -> 1 new transition event.
        for (s in 61L..70L) {
            appendStandardHrContactIfChanged(
                lastContactByOwner = lastByOwner,
                ownerId = "whoop-1",
                ts = 1_700_000_000L + s,
                contact = StandardHrContact.SUPPORTED_NOT_DETECTED,
                out = events,
            )
        }
        assertEquals("off-wrist transition must emit 1 additional event", 2, events.size)

        // Back on-wrist -> 1 new transition event.
        assertTrue(
            appendStandardHrContactIfChanged(
                lastContactByOwner = lastByOwner,
                ownerId = "whoop-1",
                ts = 1_700_000_071L,
                contact = StandardHrContact.SUPPORTED_DETECTED,
                out = events,
            ),
        )
        assertEquals(3, events.size)

        // Separate owner tracks its own independent initial state.
        assertTrue(
            appendStandardHrContactIfChanged(
                lastContactByOwner = lastByOwner,
                ownerId = "whoop-2",
                ts = 1_700_000_072L,
                contact = StandardHrContact.SUPPORTED_DETECTED,
                out = events,
            ),
        )
        assertFalse(
            appendStandardHrContactIfChanged(
                lastContactByOwner = lastByOwner,
                ownerId = "whoop-2",
                ts = 1_700_000_073L,
                contact = StandardHrContact.SUPPORTED_DETECTED,
                out = events,
            ),
        )
        assertEquals(4, events.size)

        // Clearing cache on disconnect (Phase 1C L3 follow-up) lets the next session record its opening contact state.
        lastByOwner.clear()
        assertTrue(
            appendStandardHrContactIfChanged(
                lastContactByOwner = lastByOwner,
                ownerId = "whoop-1",
                ts = 1_700_000_100L,
                contact = StandardHrContact.SUPPORTED_DETECTED,
                out = events,
            ),
        )
        assertEquals(5, events.size)
    }

    @Test
    fun `CoreDb withoutUiNotification suppresses UI revision bump while leaving normal writes notifying`() = runBlocking {
        assertTrue(CoreDb.shouldNotifyUiForCurrentContext(notifyUi = true))
        assertFalse(CoreDb.shouldNotifyUiForCurrentContext(notifyUi = false))

        val revisionBefore = CoreRuntime.dataRevision.value
        val keyBefore = CoreReadCache.key("read.day", "2026-11-30")
        CoreDb.withoutUiNotification {
            assertFalse(CoreDb.shouldNotifyUiForCurrentContext(notifyUi = true))
            assertFalse(CoreDb.shouldNotifyUiForCurrentContext(notifyUi = false))
            // Empty batch verifies execPositional path respects context without bumping dataRevision.
            CoreDb.execPositional(emptyList())
        }
        assertEquals(revisionBefore, CoreRuntime.dataRevision.value)
        assertEquals(keyBefore, CoreReadCache.key("read.day", "2026-11-30"))
    }

    @Test
    fun `StrapStatusChrome ignores 1 Hz heartRate and rr updates while reacting to chrome changes`() {
        val base = LiveState(
            connected = true,
            scanning = false,
            backfilling = false,
            analyzingHistory = false,
            batteryPct = 82.0,
            heartRate = 62,
            rr = listOf(960),
            rrSeq = 1L,
            rrRecent = listOf(960),
        )
        val nextBeat = base.copy(heartRate = 65, rr = listOf(920), rrSeq = 2L, rrRecent = listOf(960, 920))
        assertEquals(StrapStatusChrome.from(base), StrapStatusChrome.from(nextBeat))

        val batteryTick = nextBeat.copy(batteryPct = 81.0)
        assertNotEquals(StrapStatusChrome.from(base), StrapStatusChrome.from(batteryTick))

        val backfillStarted = nextBeat.copy(backfilling = true)
        assertNotEquals(StrapStatusChrome.from(base), StrapStatusChrome.from(backfillStarted))
    }
}
