package com.noop.ble

import com.noop.ble.StrapResume.RadioRestore
import org.junit.Assert.assertEquals
import org.junit.Test

class RadioRestoreDecisionTest {
    @Test
    fun `decision table`() {
        // eligible, appVisible, batteryExempt -> decision
        val table = listOf(
            Triple(false, false, false) to RadioRestore.NONE,
            Triple(false, true, true) to RadioRestore.NONE,
            Triple(true, true, false) to RadioRestore.START,
            Triple(true, true, true) to RadioRestore.START,
            Triple(true, false, true) to RadioRestore.START,
            Triple(true, false, false) to RadioRestore.DEFER,
        )
        for ((input, expected) in table) {
            assertEquals(input.toString(), expected, StrapResume.radioRestore(input.first, input.second, input.third))
        }
    }
}
