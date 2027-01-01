package com.noop.data

import com.noop.core.StorageTable
import org.junit.Assert.assertEquals
import org.junit.Test

/** Byte estimates and partial-schema reads use the packaged Swift store in CoreDaoBridgeTest. */
class StorageFootprintTermTest {
    @Test fun tableNamesMatchTheAppleKeySet() {
        val expected = listOf(
            "hr", "rr", "events", "battery", "spo2", "skinTemp", "resp", "gravity",
            "steps", "ppgHr", "sleepState", "ppgWaveform", "ecgWaveform", "v18Aux",
            "coldHourBlock",
        )
        assertEquals(expected.sorted(), StorageTable.entries.map { it.name }.sorted())
    }
}
