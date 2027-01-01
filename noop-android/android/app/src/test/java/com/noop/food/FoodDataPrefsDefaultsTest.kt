package com.noop.food

import android.app.Application
import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.prefs.NoopPrefs
import com.noop.readmodel.FoodCaptureRequest
import com.noop.readmodel.FoodSettingChange
import kotlinx.coroutines.runBlocking
import org.junit.After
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

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }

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

    @Test
    fun settingsProjectionPreservesCountryOrderAndRevokedConsentBlocksProviderRequestsAfterRelaunch() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        NoopPrefs.of(context).edit().clear().commit()

        val prefs = FoodDataPrefs(context)
        prefs.countries = listOf("switzerland", "germany", "austria")
        val initialSettings = prefs.toFoodSettingsProjection(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = "2026-11-28",
            zoneID = "UTC",
        )
        assertFalse(initialSettings.consent)
        assertFalse(initialSettings.online)
        assertEquals(listOf("switzerland", "germany", "austria"), initialSettings.countries)

        // User briefly enables online lookups, then revokes consent before relaunch.
        prefs.consent = true
        prefs.mode = FoodDataPrefs.ONLINE
        prefs.unknownBarcodesOnline = true
        prefs.estimateMissing = true
        assertTrue(prefs.toFoodSettingsProjection(1L, 2L, "2026-11-28", "UTC").online)

        prefs.revokeOnlineConsent()

        // Fresh FoodDataPrefs instance simulates process relaunch reading persisted SharedPreferences.
        val relaunched = FoodDataPrefs(context)
        assertFalse(relaunched.consent)
        assertEquals(FoodDataPrefs.NONE, relaunched.mode)
        assertFalse(relaunched.unknownBarcodesOnline)
        assertFalse(relaunched.estimateMissing)
        assertEquals(listOf("switzerland", "germany", "austria"), relaunched.countries)

        val relaunchedProjection = relaunched.toFoodSettingsProjection(2L, 3L, "2026-11-28", "UTC")
        assertFalse(relaunchedProjection.consent)
        assertFalse(relaunchedProjection.online)

        // Verify FoodAdapter.foodCapture makes strictly zero online provider calls after consent revocation.
        val calledOps = mutableListOf<String>()
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            calledOps += op
            when (op) {
                "food.prepare" -> """{"ready":true}"""
                "food.recents", "food.favourites", "food.ownAll", "food.search", "food.habits" -> """{"items":[]}"""
                "food.barcode" -> """{}"""
                else -> """{}"""
            }
        }
        FoodAdapter.hostSettingsReader = {
            FoodAdapter.HostSettingsSnapshot(
                consent = relaunchedProjection.consent,
                countries = relaunchedProjection.countries,
                online = relaunchedProjection.online,
                estimates = relaunchedProjection.estimates,
            )
        }

        val capture = FoodAdapter.foodCapture(
            FoodCaptureRequest(
                generation = 2L,
                sessionId = "live:1",
                sourceRevision = 3L,
                nowSec = 1_764_331_200L,
                dayISO = "2026-11-28",
                zoneID = "UTC",
                entryId = null,
                consent = relaunchedProjection.consent,
                selectedEpochSec = 1_764_331_200L,
                query = "barcode:4008400404127",
                stagedLineIds = emptyList(),
            ),
        )
        assertTrue(capture is Result.Ok)
        val projected = (capture as Result.Ok).value
        assertTrue(projected.requiresConsent)
        assertTrue(
            "Revoked consent must issue zero online provider requests, saw $calledOps",
            calledOps.none { it.contains("Online", ignoreCase = true) || it.contains("coach", ignoreCase = true) },
        )
    }

    @Test
    fun applyFoodSettingFailsClosedWithoutHostWriterAndAcceptsEqualsAndColonWriteBackTokens() = runBlocking {
        var persisted = FoodAdapter.HostSettingsSnapshot(writeBack = false)
        FoodAdapter.hostSettingsReader = { persisted }

        // Unbound hostSettingsWriter fails closed instead of reporting volatile memory-only success
        val unboundRes = FoodAdapter.applyFoodSetting(
            FoodSettingChange("live", 1L, "2026-11-28", "UTC", "op_set_unbound", FoodAdapter.currentRevision(), "writeBack=true"),
        )
        assertEquals(Result.Err(CoreStoreError.Unavailable), unboundRes)

        FoodAdapter.hostSettingsWriter = { _, next ->
            persisted = next
            true
        }

        // Both `writeBack=true` (FoodSettingsPage) and `writeBack:false` (host colon convention) normalize cleanly
        val eqRes = FoodAdapter.applyFoodSetting(
            FoodSettingChange("live", 1L, "2026-11-28", "UTC", "op_set_eq", FoodAdapter.currentRevision(), "writeBack=true"),
        )
        assertTrue(eqRes is Result.Ok)
        assertTrue(persisted.writeBack)

        val colonRes = FoodAdapter.applyFoodSetting(
            FoodSettingChange(
                "live",
                1L,
                "2026-11-28",
                "UTC",
                "op_set_colon",
                (eqRes as Result.Ok).value.revision,
                "writeBack:false",
            ),
        )
        assertTrue(colonRes is Result.Ok)
        assertFalse(persisted.writeBack)
    }
}
