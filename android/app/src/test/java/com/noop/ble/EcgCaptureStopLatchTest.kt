package com.noop.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EcgCaptureStopLatchTest {
    @Test fun wrappedAndRetiredLinkEchoesCannotVerifyStop() {
        val latch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking(), quietWindowMs = 10)
        val device = "synthetic"
        val opcodes = EcgCaptureStopLatch.REQUIRED_OFF_OPCODES
        val old = latch.onStopRequested(device, 1)
        for (opcode in opcodes) {
            val seq = checkNotNull(latch.allocateCommandSeq(1, opcode, true, old) { 10 })
            assertTrue(latch.onOffCommandDispatched(device, 1, old, opcode, seq))
        }
        val wrapped = latch.onStopRequested(device, 1)
        for (opcode in opcodes) {
            assertFalse(latch.onOffCommandDispatched(device, 1, wrapped, opcode, 10))
            val seq = checkNotNull(latch.allocateCommandSeq(1, opcode, true, wrapped) { 266 })
            assertEquals(11, seq)
            assertTrue(latch.onOffCommandDispatched(device, 1, wrapped, opcode, seq))
            assertFalse(latch.onOffCommandResponse(device, 1, opcode, 10, true, 20))
        }
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.evaluateQuietWindow(device, 30))
        latch.onDisconnected(device)

        val active = latch.onStopRequested(device, 2)
        for (opcode in opcodes) {
            val seq = checkNotNull(latch.allocateCommandSeq(2, opcode, true, active) { 10 })
            assertEquals(10, seq)
            assertTrue(latch.onOffCommandDispatched(device, 2, active, opcode, seq))
            assertFalse(latch.onOffCommandResponse(device, 1, opcode, seq, true, 40))
        }
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.evaluateQuietWindow(device, 50))
        for (opcode in opcodes) latch.onOffCommandResponse(device, 2, opcode, 10, true, 60)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.evaluateQuietWindow(device, 69))
        assertEquals(EcgCaptureLifecycleState.IDLE, latch.evaluateQuietWindow(device, 70))
    }
}
