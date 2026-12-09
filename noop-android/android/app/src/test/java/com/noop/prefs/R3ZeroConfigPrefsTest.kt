package com.noop.prefs

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pins the R3-02 zero-config shared preference defaults and cross-slice Flow contracts
 * on [NoopPrefs].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class R3ZeroConfigPrefsTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
    }

    @Test
    fun zeroConfigDefaultsMatchR3Contract() = runBlocking {
        assertEquals("goose.pureOled", NoopPrefs.KEY_PURE_OLED)
        assertEquals("goose.highContrast", NoopPrefs.KEY_HIGH_CONTRAST)
        assertEquals("goose.rawDataDonationEnabled", NoopPrefs.KEY_RAW_DATA_DONATION_ENABLED)
        assertEquals("noop.gooseTwinEnabled", NoopPrefs.KEY_GOOSE_TWIN_ENABLED)

        assertFalse(NoopPrefs.pureOled(ctx))
        assertFalse(NoopPrefs.highContrast(ctx))
        assertFalse(NoopPrefs.rawDataDonationEnabled(ctx))
        assertTrue(NoopPrefs.gooseTwinEnabled(ctx))

        assertFalse(NoopPrefs.pureOledFlow(ctx).first())
        assertFalse(NoopPrefs.highContrastFlow(ctx).first())
        assertFalse(NoopPrefs.rawDataDonationEnabledFlow(ctx).first())
        assertTrue(NoopPrefs.gooseTwinEnabledFlow(ctx).first())
    }

    @Test
    fun settersPersistAndUpdateReactiveFlows() = runBlocking {
        NoopPrefs.setPureOled(ctx, true)
        NoopPrefs.setHighContrast(ctx, true)
        NoopPrefs.setRawDataDonationEnabled(ctx, true)
        NoopPrefs.setGooseTwinEnabled(ctx, false)

        assertTrue(NoopPrefs.pureOled(ctx))
        assertTrue(NoopPrefs.highContrast(ctx))
        assertTrue(NoopPrefs.rawDataDonationEnabled(ctx))
        assertFalse(NoopPrefs.gooseTwinEnabled(ctx))

        assertTrue(NoopPrefs.pureOledFlow(ctx).first())
        assertTrue(NoopPrefs.highContrastFlow(ctx).first())
        assertTrue(NoopPrefs.rawDataDonationEnabledFlow(ctx).first())
        assertFalse(NoopPrefs.gooseTwinEnabledFlow(ctx).first())
    }
}
