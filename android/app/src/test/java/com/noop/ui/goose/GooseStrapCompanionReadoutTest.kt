package com.noop.ui.goose

import com.noop.domain.CompanionTone
import com.noop.domain.GooseLogic
import com.noop.domain.StrapCompanionReadout


import com.noop.ble.companion.CompanionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for Strap Hub Companion Presence readout formatting (wo-cdm, #106). */
class GooseStrapCompanionReadoutTest {

    @Test
    fun allSixStatusesAcrossHasStrapFlagMatchHumanSentenceSpecTable() {
        val expected = listOf(
            Triple(CompanionStatus.OFF, true, StrapCompanionReadout("Wakes app when your strap comes in range", CompanionTone.QUIET, false, true)),
            Triple(CompanionStatus.OFF, false, StrapCompanionReadout("Wakes app when your strap comes in range", CompanionTone.QUIET, false, false)),
            Triple(CompanionStatus.UNSUPPORTED, true, StrapCompanionReadout("Not supported on this phone", CompanionTone.DIM, false, false)),
            Triple(CompanionStatus.UNSUPPORTED, false, StrapCompanionReadout("Not supported on this phone", CompanionTone.DIM, false, false)),
            Triple(CompanionStatus.PENDING, true, StrapCompanionReadout("Waiting for system confirmation", CompanionTone.PENDING, false, false)),
            Triple(CompanionStatus.PENDING, false, StrapCompanionReadout("Waiting for system confirmation", CompanionTone.PENDING, false, false)),
            Triple(CompanionStatus.ASSOCIATED, true, StrapCompanionReadout("On, but the phone does not watch for this strap. Tap to try again.", CompanionTone.WARN, false, true)),
            Triple(CompanionStatus.ASSOCIATED, false, StrapCompanionReadout("On, but the phone does not watch for this strap. Tap to try again.", CompanionTone.WARN, false, true)),
            Triple(CompanionStatus.OBSERVING, true, StrapCompanionReadout("Active · watching for strap in range", CompanionTone.LIVE, true, true)),
            Triple(CompanionStatus.OBSERVING, false, StrapCompanionReadout("Active · watching for strap in range", CompanionTone.LIVE, true, true)),
            Triple(CompanionStatus.REFUSED, true, StrapCompanionReadout("Permission declined", CompanionTone.WARN, false, true)),
            Triple(CompanionStatus.REFUSED, false, StrapCompanionReadout("Permission declined", CompanionTone.WARN, false, false)),
        )

        val macRegex = Regex("""[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}""")
        for ((status, hasStrap, want) in expected) {
            val got = GooseLogic.strapCompanionReadout(status, hasStrap)
            assertEquals("status=$status hasStrap=$hasStrap", want, got)
            assertTrue("label must be non-empty", got.label.isNotEmpty())
            assertTrue("label must use sentence case, not raw uppercase enum: '${got.label}'", got.label.any { it.isLowerCase() })
            assertFalse("no Tap-to crutch in '${got.label}'", got.label.contains("Tap", ignoreCase = true))
            assertFalse("no MAC in '${got.label}'", macRegex.containsMatchIn(got.label))
        }
    }
}
