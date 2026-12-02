package com.noop.ui.goose

import com.noop.ble.companion.CompanionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for Strap Hub Companion Presence readout formatting (wo-cdm, #106). */
class GooseStrapCompanionReadoutTest {

    @Test
    fun allSixStatusesAcrossHasStrapFlagMatchFrozenSpecTable() {
        val expected = listOf(
            Triple(CompanionStatus.OFF, true, StrapCompanionReadout("OFF", CompanionTone.QUIET, false, true)),
            Triple(CompanionStatus.OFF, false, StrapCompanionReadout("OFF", CompanionTone.QUIET, false, false)),
            Triple(CompanionStatus.UNSUPPORTED, true, StrapCompanionReadout("UNSUPPORTED", CompanionTone.DIM, false, false)),
            Triple(CompanionStatus.UNSUPPORTED, false, StrapCompanionReadout("UNSUPPORTED", CompanionTone.DIM, false, false)),
            Triple(CompanionStatus.PENDING, true, StrapCompanionReadout("PENDING", CompanionTone.PENDING, false, false)),
            Triple(CompanionStatus.PENDING, false, StrapCompanionReadout("PENDING", CompanionTone.PENDING, false, false)),
            Triple(CompanionStatus.ASSOCIATED, true, StrapCompanionReadout("ASSOCIATED", CompanionTone.HELD, true, true)),
            Triple(CompanionStatus.ASSOCIATED, false, StrapCompanionReadout("ASSOCIATED", CompanionTone.HELD, true, true)),
            Triple(CompanionStatus.OBSERVING, true, StrapCompanionReadout("OBSERVING", CompanionTone.LIVE, true, true)),
            Triple(CompanionStatus.OBSERVING, false, StrapCompanionReadout("OBSERVING", CompanionTone.LIVE, true, true)),
            Triple(CompanionStatus.REFUSED, true, StrapCompanionReadout("REFUSED", CompanionTone.WARN, false, true)),
            Triple(CompanionStatus.REFUSED, false, StrapCompanionReadout("REFUSED", CompanionTone.WARN, false, false)),
        )

        val macRegex = Regex("""[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}""")
        for ((status, hasStrap, want) in expected) {
            val got = GooseLogic.strapCompanionReadout(status, hasStrap)
            assertEquals("status=$status hasStrap=$hasStrap", want, got)
            assertTrue("label must be non-empty uppercase token", got.label.isNotEmpty())
            assertFalse("no lowercase prose in '${got.label}'", got.label.any { it.isLowerCase() })
            assertFalse("no spaces/sentences in '${got.label}'", got.label.contains(' '))
            assertFalse("no Tap-to crutch in '${got.label}'", got.label.contains("Tap", ignoreCase = true))
            assertFalse("no MAC in '${got.label}'", macRegex.containsMatchIn(got.label))
        }
    }
}
