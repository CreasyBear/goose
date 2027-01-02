package com.noop.ui.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the OFL 1.1 typeface notices of About. */
class R3DeviceSettingsAboutTest {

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
}
