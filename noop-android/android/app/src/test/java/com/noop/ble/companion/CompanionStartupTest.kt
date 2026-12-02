package com.noop.ble.companion

import org.junit.Assert.assertEquals
import org.junit.Test

class CompanionStartupTest {
    @Test fun consentAndPlatformFenceTheLookupAndReconciliation() {
        for (sdk in listOf(30, 31, 34, 35, 36, 37)) {
            for (enabled in listOf(false, true)) {
                var reads = 0
                val reconciled = mutableListOf<Boolean>()
                CompanionStartup.reconcile(enabled, sdk, { reads++; true }) { reconciled += it }
                assertEquals(if (enabled && sdk >= 35) 1 else 0, reads)
                assertEquals(if (enabled) listOf(sdk >= 35) else emptyList(), reconciled)
            }
        }
    }

    @Test fun unavailableHistoryStillReconcilesOnce() {
        val reconciled = mutableListOf<Boolean>()
        CompanionStartup.reconcile(true, 35, { error("unavailable") }) { reconciled += it }
        assertEquals(listOf(false), reconciled)
    }
}
