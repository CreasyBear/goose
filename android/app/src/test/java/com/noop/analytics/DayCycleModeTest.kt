package com.noop.analytics

import org.junit.Assert.assertEquals
import org.junit.Test

class DayCycleModeTest {
    @Test fun sleepOnsetIsTheDefaultPersistedMode() {
        assertEquals(DayCycleMode.SLEEP_ONSET, DayCycleMode.fromPersisted(null))
        assertEquals(DayCycleMode.SLEEP_ONSET, DayCycleMode.fromPersisted("unknown"))
    }
}
