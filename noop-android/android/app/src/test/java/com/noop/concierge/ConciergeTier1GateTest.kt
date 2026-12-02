package com.noop.concierge

import android.app.Application
import android.content.Context
import com.noop.ai.AiKeyStore
import com.noop.ai.AiProvider
import com.noop.data.BackupSettingsCodec
import com.noop.data.GooseBackupPrefsCodec
import com.noop.data.SecurePrefs
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ConciergeTier1GateTest {

    @Before
    fun setUp() {
        val c = ctx()
        NoopPrefs.of(c).edit().clear().commit()
        @Suppress("UNCHECKED_CAST")
        val cache = SecurePrefs::class.java.getDeclaredField("cache").apply { isAccessible = true }
            .get(SecurePrefs) as ConcurrentHashMap<String, android.content.SharedPreferences>
        val prefs = c.getSharedPreferences("test_noop_ai_tier1_gate", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        cache["noop_ai_secure_prefs"] = prefs
    }

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun pureGateMatrixEnforcesAllFourFailClosedGates() {
        // Gate 1: coachEnabled = false blocks both text and vision even when everything else is ON
        for (vision in listOf(false, true)) {
            val d = ConciergeTier1Gate.evaluate(
                coachEnabled = false,
                provider = AiProvider.OPENAI,
                hasProviderKey = true,
                customConnected = true,
                customBaseUrl = "http://192.168.1.42:11434/v1",
                customModel = "qwen2.5vl",
                consentGranted = true,
                coachMultimodal = true,
                requiresVision = vision,
            )
            assertFalse(d.allowed)
            assertEquals(GateDenialReason.COACH_DISABLED, d.reason)
        }

        // Gate 2 (Cloud): missing key blocks OPENAI, ANTHROPIC, GEMINI
        for (cloud in listOf(AiProvider.OPENAI, AiProvider.ANTHROPIC, AiProvider.GEMINI)) {
            val d = ConciergeTier1Gate.evaluate(
                coachEnabled = true,
                provider = cloud,
                hasProviderKey = false,
                customConnected = false,
                customBaseUrl = "",
                customModel = "",
                consentGranted = true,
                coachMultimodal = true,
                requiresVision = true,
            )
            assertFalse("Expected $cloud without key to be denied", d.allowed)
            assertEquals(GateDenialReason.MISSING_PROVIDER_KEY, d.reason)
        }

        // Gate 2 (Custom): disconnected, public plain-HTTP URL, and missing model each fail closed
        val disconnected = ConciergeTier1Gate.evaluate(
            coachEnabled = true,
            provider = AiProvider.CUSTOM,
            hasProviderKey = false,
            customConnected = false,
            customBaseUrl = "http://192.168.1.42:11434/v1",
            customModel = "qwen2.5vl",
            consentGranted = true,
            coachMultimodal = true,
            requiresVision = true,
        )
        assertFalse(disconnected.allowed)
        assertEquals(GateDenialReason.CUSTOM_NOT_CONNECTED, disconnected.reason)

        val publicHttp = ConciergeTier1Gate.evaluate(
            coachEnabled = true,
            provider = AiProvider.CUSTOM,
            hasProviderKey = false,
            customConnected = true,
            customBaseUrl = "http://public.example.com/v1",
            customModel = "qwen2.5vl",
            consentGranted = true,
            coachMultimodal = true,
            requiresVision = true,
        )
        assertFalse(publicHttp.allowed)
        assertEquals(GateDenialReason.CUSTOM_URL_DISALLOWED, publicHttp.reason)

        val missingModel = ConciergeTier1Gate.evaluate(
            coachEnabled = true,
            provider = AiProvider.CUSTOM,
            hasProviderKey = false,
            customConnected = true,
            customBaseUrl = "http://192.168.1.42:11434/v1",
            customModel = "   ",
            consentGranted = true,
            coachMultimodal = true,
            requiresVision = true,
        )
        assertFalse(missingModel.allowed)
        assertEquals(GateDenialReason.CUSTOM_MODEL_MISSING, missingModel.reason)

        // Gate 3: consentGranted = false blocks both text and vision
        for (vision in listOf(false, true)) {
            val d = ConciergeTier1Gate.evaluate(
                coachEnabled = true,
                provider = AiProvider.ANTHROPIC,
                hasProviderKey = true,
                customConnected = false,
                customBaseUrl = "",
                customModel = "",
                consentGranted = false,
                coachMultimodal = true,
                requiresVision = vision,
            )
            assertFalse(d.allowed)
            assertEquals(GateDenialReason.NO_CONSENT, d.reason)
        }

        // Gate 4: KEY_COACH_MULTIMODAL = false blocks vision EVEN WHEN coachEnabled=true, key=present, consent=true
        val textWhenMultimodalOff = ConciergeTier1Gate.evaluate(
            coachEnabled = true,
            provider = AiProvider.OPENAI,
            hasProviderKey = true,
            customConnected = false,
            customBaseUrl = "",
            customModel = "",
            consentGranted = true,
            coachMultimodal = false,
            requiresVision = false,
        )
        assertTrue("Text-only Tier 1 should still be allowed when multimodal is false", textWhenMultimodalOff.allowed)

        val visionWhenMultimodalOff = ConciergeTier1Gate.evaluate(
            coachEnabled = true,
            provider = AiProvider.OPENAI,
            hasProviderKey = true,
            customConnected = false,
            customBaseUrl = "",
            customModel = "",
            consentGranted = true,
            coachMultimodal = false,
            requiresVision = true,
        )
        assertFalse("Vision must fail closed when coachMultimodal is false", visionWhenMultimodalOff.allowed)
        assertEquals(GateDenialReason.MULTIMODAL_DISABLED, visionWhenMultimodalOff.reason)

        // All 4 gates ON -> allowed across cloud and private LAN Custom
        for (provider in AiProvider.entries) {
            val d = ConciergeTier1Gate.evaluate(
                coachEnabled = true,
                provider = provider,
                hasProviderKey = provider != AiProvider.CUSTOM,
                customConnected = provider == AiProvider.CUSTOM,
                customBaseUrl = if (provider == AiProvider.CUSTOM) "http://192.168.1.42:11434/v1" else "",
                customModel = if (provider == AiProvider.CUSTOM) "qwen2.5vl" else "",
                consentGranted = true,
                coachMultimodal = true,
                requiresVision = true,
            )
            assertTrue("Expected $provider to pass when all 4 gates are ON, got $d", d.allowed)
        }
    }

    @Test
    fun contextGateFailsClosedOnFreshInstallAndEnforcesKeyPinningAndLanBoundary() {
        val c = ctx()

        // Fresh install: strictly OFF for text and vision
        assertFalse(ConciergeTier1Gate.canCall(c, requiresVision = false))
        assertFalse(ConciergeTier1Gate.canCall(c, requiresVision = true))
        assertEquals(GateDenialReason.COACH_DISABLED, ConciergeTier1Gate.evaluate(c, requiresVision = true).reason)

        // Enable coach + save OpenAI key, consent still OFF -> blocked
        NoopPrefs.setCoachEnabled(c, true)
        AiKeyStore.saveProvider(c, AiProvider.OPENAI)
        AiKeyStore.save(c, "sk-openai-only", AiProvider.OPENAI)
        assertFalse(ConciergeTier1Gate.canCall(c, requiresVision = false))
        assertFalse(ConciergeTier1Gate.canCall(c, requiresVision = true))
        assertEquals(GateDenialReason.NO_CONSENT, ConciergeTier1Gate.evaluate(c, requiresVision = true).reason)

        // Grant consent -> OpenAI passes both text and vision
        AiKeyStore.saveConsent(c, true)
        assertTrue(ConciergeTier1Gate.canCall(c, requiresVision = false))
        assertTrue(ConciergeTier1Gate.canCall(c, requiresVision = true))

        // Provider-owner key pinning: switching to GEMINI or ANTHROPIC fails closed with OpenAI's key
        AiKeyStore.saveProvider(c, AiProvider.GEMINI)
        assertFalse(ConciergeTier1Gate.canCall(c, requiresVision = true))
        assertEquals(GateDenialReason.MISSING_PROVIDER_KEY, ConciergeTier1Gate.evaluate(c, requiresVision = true).reason)

        // Local LAN Custom server with private IP + model + connected passes without API key
        AiKeyStore.saveProvider(c, AiProvider.CUSTOM)
        AiKeyStore.saveCustomBaseUrl(c, "http://192.168.1.42:11434/v1")
        AiKeyStore.saveModel(c, AiProvider.CUSTOM, "qwen2.5vl")
        AiKeyStore.saveCustomConnected(c, true)
        assertTrue(ConciergeTier1Gate.canCall(c, requiresVision = false))
        assertTrue(ConciergeTier1Gate.canCall(c, requiresVision = true))

        // Public plain-HTTP Custom URL fails closed
        AiKeyStore.saveCustomBaseUrl(c, "http://public.example.com/v1")
        assertFalse(ConciergeTier1Gate.canCall(c, requiresVision = true))
        assertEquals(GateDenialReason.CUSTOM_URL_DISALLOWED, ConciergeTier1Gate.evaluate(c, requiresVision = true).reason)
    }

    @Test
    fun travelModePrefDefaultsOffRoundTripsHandlesExpiryAndStaysOutOfBackups() {
        val c = ctx()

        // Default OFF
        assertEquals("goose.travelMode.v1", NoopPrefs.KEY_TRAVEL_MODE)
        assertNull(NoopPrefs.travelMode(c))
        assertFalse(NoopPrefs.isTravelModeActive(c, nowEpochMs = 1_700_000_000_000L))

        // Persist finite-duration travel mode
        val state = NoopPrefs.TravelModeState(
            activatedAtEpochMs = 1_700_000_000_000L,
            expiresAtEpochMs = 1_700_259_200_000L,
            originZoneId = "Australia/Sydney",
        )
        NoopPrefs.setTravelMode(c, state)
        val restored = NoopPrefs.travelMode(c)
        assertNotNull(restored)
        assertEquals(state, restored)
        assertTrue(NoopPrefs.isTravelModeActive(c, nowEpochMs = 1_700_100_000_000L))
        assertFalse(NoopPrefs.isTravelModeActive(c, nowEpochMs = 1_700_259_200_000L))

        // Open-ended travel mode (null expiry) remains active
        val openEnded = NoopPrefs.TravelModeState(
            activatedAtEpochMs = 1_700_000_000_000L,
            expiresAtEpochMs = null,
            originZoneId = "UTC",
        )
        NoopPrefs.setTravelMode(c, openEnded)
        assertEquals(openEnded, NoopPrefs.travelMode(c))
        assertTrue(NoopPrefs.isTravelModeActive(c, nowEpochMs = 1_900_000_000_000L))

        // Clearing restores default OFF
        NoopPrefs.setTravelMode(c, null)
        assertNull(NoopPrefs.travelMode(c))
        assertFalse(NoopPrefs.isTravelModeActive(c))

        // Corrupted JSON degrades safely to null
        NoopPrefs.of(c).edit().putString(NoopPrefs.KEY_TRAVEL_MODE, "{corrupt").commit()
        assertNull(NoopPrefs.travelMode(c))

        // Excluded from .noopbak settings whitelists
        assertFalse(BackupSettingsCodec.WHITELIST.containsKey(NoopPrefs.KEY_TRAVEL_MODE))
        assertFalse(GooseBackupPrefsCodec.WHITELIST.containsKey(NoopPrefs.KEY_TRAVEL_MODE))
    }
}
