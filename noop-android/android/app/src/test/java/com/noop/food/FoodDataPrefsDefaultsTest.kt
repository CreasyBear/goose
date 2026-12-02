package com.noop.food

import android.app.Application
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class FoodDataPrefsDefaultsTest {

    @Test
    fun freshInstallDefaultsAreStrictlyOffline() {
        val context = RuntimeEnvironment.getApplication()
        NoopPrefs.of(context).edit().clear().commit()

        val prefs = FoodDataPrefs(context)
        assertEquals(FoodDataPrefs.NONE, prefs.mode)
        assertFalse(prefs.unknownBarcodesOnline)
        assertFalse(prefs.estimateMissing)
        assertFalse(prefs.scoreEnabled)
        assertTrue(prefs.writeHealth)
        assertEquals(FoodDataPrefs.DEFAULT_PINNED_NUTRIENTS, prefs.pinnedNutrients)
        assertFalse(prefs.isHabitDismissed("2026-11-28"))
    }

    @Test
    fun writesExactSharedNoopPrefsKeys() {
        val context = RuntimeEnvironment.getApplication()
        val raw = NoopPrefs.of(context)
        raw.edit().clear().commit()

        val prefs = FoodDataPrefs(context)
        prefs.mode = FoodDataPrefs.PACKS
        prefs.unknownBarcodesOnline = true
        prefs.scoreEnabled = true
        prefs.dismissHabit("2026-11-28")
        val updatedPins = prefs.togglePinnedNutrient("iron_mg")

        assertEquals(FoodDataPrefs.PACKS, raw.getString(FoodDataPrefs.KEY_MODE, null))
        assertTrue(raw.getBoolean(FoodDataPrefs.KEY_UNKNOWN_BARCODES_ONLINE, false))
        assertTrue(raw.getBoolean(FoodDataPrefs.KEY_SCORE_ENABLED, false))
        assertTrue(prefs.isHabitDismissed("2026-11-28"))
        assertEquals(listOf("epa_g", "sat_fat_g", "salt_g", "iron_mg"), updatedPins)
        assertEquals("epa_g,sat_fat_g,salt_g,iron_mg", raw.getString(FoodDataPrefs.KEY_PINNED_NUTRIENTS, null))
    }
}
