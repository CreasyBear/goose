package com.noop.core

import com.noop.data.SiteRotationRingDto
import com.noop.data.SiteRotationStatusDto
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P1-1: Proves strict Kotlin decoding of real Swift `biohack.siteRotation` JSON output
 * (including `historyState` and nullable `isCooldownSatisfied: null` for unsited/empty history)
 * succeeds without `ignoreUnknownKeys`.
 */
class SiteRotationContractDecodeTest {
    private val strictJson = Json { ignoreUnknownKeys = false }

    @Test
    fun decodesSwiftSiteRotationWithUnsitedRecentHistoryStateAndNullCooldown() {
        val swiftPayload = """
            {
              "recommendedSite": "ABDOMEN_UL",
              "lastUsedSite": null,
              "daysSinceBySite": {},
              "cooldownDays": 7,
              "isCooldownSatisfied": null,
              "historyState": {
                "unsitedRecent": {
                  "count": 2
                }
              },
              "candidateOrder": ["ABDOMEN_UL", "ABDOMEN_UR", "LEFT_QUAD"],
              "reason": "2 recent doses have no recorded site"
            }
        """.trimIndent()

        val decoded = strictJson.decodeFromString(SiteRotationStatusDto.serializer(), swiftPayload)
        assertNull(decoded.lastUsedSite)
        assertNull(decoded.isCooldownSatisfied)
        assertNotNull(decoded.historyState)
        assertEquals(7, decoded.cooldownDays)
    }

    @Test
    fun decodesSwiftSiteRotationRingWithNullCooldown() {
        val ringPayload = """
            {
              "compoundId": "bpc_157",
              "route": "SUBCUTANEOUS",
              "recommendedSite": "LEFT_QUAD",
              "lastUsedSite": null,
              "daysSinceBySite": {},
              "cooldownDays": 7,
              "isCooldownSatisfied": null,
              "candidateOrder": ["LEFT_QUAD", "RIGHT_QUAD"],
              "reason": "No recorded site history"
            }
        """.trimIndent()

        val decoded = strictJson.decodeFromString(SiteRotationRingDto.serializer(), ringPayload)
        assertEquals("bpc_157", decoded.compoundId)
        assertNull(decoded.isCooldownSatisfied)
    }
}
