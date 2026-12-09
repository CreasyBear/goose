package com.noop.ui.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins R3-02 device settings distillation, About OFL 1.1 typeface notices, and Strap Hub
 * Bluetooth-off deduplication.
 */
class R3DeviceSettingsAboutTest {

    @Test
    fun everydaySettingsDistilledToFiveFocusedChoices() {
        // R5-07: the profile is More › Profile now, no longer a Settings choice.
        assertEquals(
            listOf(
                GoosePrimarySettingId.SILLY_GOOSE,
                GoosePrimarySettingId.DISPLAY_APPEARANCE,
                GoosePrimarySettingId.REST_MODE,
                GoosePrimarySettingId.SMART_ALARM,
                GoosePrimarySettingId.BACKGROUND_AND_ALERTS,
            ),
            GoosePrimarySettingId.entries,
        )
    }

    @Test
    fun aboutCatalogListsBundledOflTypefacesAndRemovesNunito() {
        val typefaceSection = GooseLegalNoticesCatalog.sections.first {
            it.category == "Open Datasets & Typefaces"
        }
        assertTrue(typefaceSection.body.contains("Space Grotesk"))
        assertTrue(typefaceSection.body.contains("Plus Jakarta Sans"))
        assertTrue(typefaceSection.body.contains("Inter"))
        assertTrue(typefaceSection.body.contains("Roboto Mono"))
        assertTrue(typefaceSection.body.contains("SIL Open Font License 1.1"))
        assertFalse(typefaceSection.body.contains("Nunito"))
        assertEquals(2, GooseLegalNoticesCatalog.requiredPolyFormNotices.size)
    }

    @Test
    fun strapHubDeduplicatesBluetoothOffAndFallsBackCleanly() {
        val btOffRight = strapHubStatusRight(truthBadge = "BLUETOOTH OFF", linkLabel = "Bluetooth off")
        assertEquals("WHOOP strap", strapHubSubtitle(null))
        assertEquals("BLUETOOTH OFF", btOffRight)
        assertEquals(
            "Turn on Bluetooth",
            strapHubPrimaryCtaLabel(
                truthActionLabel = "Open Bluetooth",
                connected = false,
                ackEnabled = false,
                btExplicitlyOff = true,
            ),
        )
        assertFalse(strapHubShowsLinkRow(statusRight = btOffRight, linkLabel = "Bluetooth off"))

        val btOffFallbackRight = strapHubStatusRight(truthBadge = "", linkLabel = "Bluetooth off")
        assertEquals("WHOOP 4.0", strapHubSubtitle("WHOOP 4.0"))
        assertEquals("Bluetooth off", btOffFallbackRight)
        assertEquals(
            "Turn on Bluetooth",
            strapHubPrimaryCtaLabel(
                truthActionLabel = null,
                connected = false,
                ackEnabled = false,
                btExplicitlyOff = true,
            ),
        )
        assertFalse(strapHubShowsLinkRow(statusRight = btOffFallbackRight, linkLabel = "Bluetooth off"))

        val connectedRight = strapHubStatusRight(truthBadge = "BONDED · READY", linkLabel = "Bonded")
        assertEquals("WHOOP MG", strapHubSubtitle("WHOOP MG"))
        assertEquals("BONDED · READY", connectedRight)
        assertEquals(
            "Sync now",
            strapHubPrimaryCtaLabel(
                truthActionLabel = null,
                connected = true,
                ackEnabled = true,
                btExplicitlyOff = false,
            ),
        )
        assertTrue(strapHubShowsLinkRow(statusRight = connectedRight, linkLabel = "Bonded"))
    }
}
