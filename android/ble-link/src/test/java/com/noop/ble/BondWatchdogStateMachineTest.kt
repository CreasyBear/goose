package com.noop.ble

import com.noop.ble.clock.LinkClock
import com.noop.ble.link.LinkController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BondWatchdogStateMachineTest {

    @Test
    fun `unattributable bounces escalate total without tripping bond give-up`() {
        var state = BondWatchdogState()
        repeat(4) {
            val res = BondWatchdogStateMachine.step(
                state,
                BondWatchdogEvent.RecordBounce(attributable = false),
            )
            state = res.state
            assertFalse(res.newlyGaveUp)
            assertFalse(state.gaveUp)
        }
        assertEquals(4, state.consecutiveBounces)
        assertEquals(0, state.attributableBounces)
        assertEquals(4, state.unattributableBounces)
        assertTrue(state.shouldStopBouncingWithoutCommandChannel())
    }

    @Test
    fun `four attributable bounces trip give-up exactly once`() {
        var state = BondWatchdogState()
        repeat(3) {
            val res = BondWatchdogStateMachine.step(
                state,
                BondWatchdogEvent.RecordBounce(attributable = true),
            )
            state = res.state
            assertFalse(res.newlyGaveUp)
            assertFalse(state.gaveUp)
        }
        val fourth = BondWatchdogStateMachine.step(
            state,
            BondWatchdogEvent.RecordBounce(attributable = true),
        )
        assertTrue(fourth.newlyGaveUp)
        assertTrue(fourth.state.gaveUp)

        val fifth = BondWatchdogStateMachine.step(
            fourth.state,
            BondWatchdogEvent.RecordBounce(attributable = true),
        )
        assertFalse(fifth.newlyGaveUp)
        assertTrue(fifth.state.gaveUp)
        assertEquals(5, fifth.state.attributableBounces)
    }

    @Test
    fun `ResetForLink clears per-link bond and capture priority while keeping user preference`() {
        val active = listOf(
            BondWatchdogEvent.SetConnectionPriorityEnabled(true),
            BondWatchdogEvent.SetRawCapturePriorityApplied(true),
            BondWatchdogEvent.LinkSettled(didBond = true, connectHandshakeDone = true),
            BondWatchdogEvent.RecordBounce(attributable = true),
        ).fold(BondWatchdogState()) { s, ev -> BondWatchdogStateMachine.step(s, ev).state }

        val afterLinkReset = BondWatchdogStateMachine.step(active, BondWatchdogEvent.ResetForLink).state
        assertFalse(afterLinkReset.didBond)
        assertFalse(afterLinkReset.connectHandshakeDone)
        assertFalse(afterLinkReset.rawCapturePriorityApplied)
        assertTrue(
            "User connectionPriorityEnabled preference must survive per-link reset",
            afterLinkReset.connectionPriorityEnabled,
        )
        assertEquals(
            "Watchdog bounce streak is only cleared on ResetWatchdog, not ResetForLink",
            1,
            afterLinkReset.attributableBounces,
        )

        val afterWatchdogReset = BondWatchdogStateMachine.step(
            afterLinkReset,
            BondWatchdogEvent.ResetWatchdog,
        ).state
        assertEquals(0, afterWatchdogReset.consecutiveBounces)
        assertEquals(0, afterWatchdogReset.attributableBounces)
        assertFalse(afterWatchdogReset.gaveUp)
        assertTrue(afterWatchdogReset.connectionPriorityEnabled)
    }

    @Test
    fun `controller exposes bond watchdog and priority state transitions atomically`() {
        val controller = LinkController.create(LinkClock { 1_000L })
        controller.dispatchBondWatchdog(LinkController.BondWatchdogInput.SetConnectionPriorityEnabled(true))
        controller.dispatchBondWatchdog(LinkController.BondWatchdogInput.SetRawCapturePriorityApplied(true))
        val settled = controller.dispatchBondWatchdog(
            LinkController.BondWatchdogInput.LinkSettled(didBond = true, connectHandshakeDone = true),
        )
        assertTrue(settled.didBond)
        assertTrue(settled.connectHandshakeDone)
        assertTrue(settled.connectionPriorityEnabled)
        assertTrue(settled.rawCapturePriorityApplied)

        val reset = controller.dispatchBondWatchdog(LinkController.BondWatchdogInput.ResetForLink)
        assertFalse(reset.didBond)
        assertFalse(reset.connectHandshakeDone)
        assertFalse(reset.rawCapturePriorityApplied)
        assertTrue(reset.connectionPriorityEnabled)
    }
}
