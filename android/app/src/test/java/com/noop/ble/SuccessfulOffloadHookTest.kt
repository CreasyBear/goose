package com.noop.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuccessfulOffloadHookTest {
    @Test fun completeOrProductiveTimeoutNotifiesDownstream() {
        assertTrue(shouldNotifySuccessfulOffload("HISTORY_COMPLETE", bankedRows = true))
        assertTrue(shouldNotifySuccessfulOffload("timeout", bankedRows = true))
        assertFalse(shouldNotifySuccessfulOffload("timeout", bankedRows = false))
        assertFalse(shouldNotifySuccessfulOffload("aborted by user", bankedRows = true))
        assertFalse(shouldNotifySuccessfulOffload("disconnect", bankedRows = true))
    }
}
