package com.noop.ble

import android.content.Context
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EcgPrefsMigrationTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(LEGACY_STORE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun ecgPrefs_readsAndWritesCanonicalPuffinExperimentStore() {
        val dev = "mg-canonical-01"
        val client = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        client.assembly.deviceId = dev

        assertTrue(client.assembly.probes.ecgCaptureStopLatch.onStartRequested(dev))

        val canonicalPrefs = ctx.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
        val legacyPrefs = ctx.getSharedPreferences(LEGACY_STORE, Context.MODE_PRIVATE)

        val runningKey = EcgCaptureStopLatch.SharedPrefsBacking.legacyRunningKey(dev)
        val lifecycleKey = EcgCaptureStopLatch.SharedPrefsBacking.lifecycleKey(dev)

        assertTrue("Canonical store must hold noopEcgMayBeRunning.<deviceId>", canonicalPrefs.getBoolean(runningKey, false))
        assertEquals(EcgCaptureLifecycleState.RUNNING.wireName, canonicalPrefs.getString(lifecycleKey, null))
        assertFalse("Legacy store must NOT be written for new ECG latches", legacyPrefs.contains(runningKey))
        assertFalse("Legacy store must NOT be written for new ECG lifecycle", legacyPrefs.contains(lifecycleKey))

        val freshClient = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        freshClient.assembly.deviceId = dev
        assertTrue(freshClient.ecgMayBeRunning)
        assertTrue(freshClient.assembly.readEcgMayBeRunningFlag(dev))
    }

    @Test
    fun migrateLegacyEcgRunningFlag_copiesOnceFromLegacyStoreAndRemovesLegacyKey() {
        val dev = "mg-legacy-crash-02"
        val runningKey = EcgCaptureStopLatch.SharedPrefsBacking.legacyRunningKey(dev)
        val lifecycleKey = EcgCaptureStopLatch.SharedPrefsBacking.lifecycleKey(dev)

        val canonicalPrefs = ctx.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
        val legacyPrefs = ctx.getSharedPreferences(LEGACY_STORE, Context.MODE_PRIVATE)

        // Simulate pre-Round-6 build persisting a live ECG latch into "noopPuffinExperiments".
        legacyPrefs.edit()
            .putBoolean(runningKey, true)
            .putString(lifecycleKey, EcgCaptureLifecycleState.STOP_PENDING.wireName)
            .commit()

        assertFalse(canonicalPrefs.contains(runningKey))

        // Fresh client reads through EcgCaptureStopLatch.SharedPrefsBacking -> triggers one-time migration.
        val client = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        client.assembly.deviceId = dev

        assertTrue("Migrated latch must keep ecgMayBeRunning=true", client.ecgMayBeRunning)
        assertEquals(
            "Migrated lifecycle must preserve STOP_PENDING",
            EcgCaptureLifecycleState.STOP_PENDING,
            client.assembly.probes.ecgCaptureStopLatch.stateFor(dev),
        )
        assertTrue("Canonical store must now hold migrated boolean", canonicalPrefs.getBoolean(runningKey, false))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING.wireName, canonicalPrefs.getString(lifecycleKey, null))
        assertFalse("Legacy running key must be removed after migration", legacyPrefs.contains(runningKey))
        assertFalse("Legacy lifecycle key must be removed after migration", legacyPrefs.contains(lifecycleKey))

        // Subsequent clear to IDLE in canonical store must stay cleared (no stale legacy re-import).
        canonicalPrefs.edit()
            .putBoolean(runningKey, false)
            .putString(lifecycleKey, EcgCaptureLifecycleState.IDLE.wireName)
            .commit()
        assertFalse(client.assembly.readEcgMayBeRunningFlag(dev))
        assertEquals(EcgCaptureLifecycleState.IDLE, client.assembly.probes.ecgCaptureStopLatch.stateFor(dev))
    }

    @Test
    fun migrateLegacyEcgRunningFlag_doesNotOverwriteExistingCanonicalEntry() {
        val dev = "mg-existing-03"
        val runningKey = EcgCaptureStopLatch.SharedPrefsBacking.legacyRunningKey(dev)

        val canonicalPrefs = ctx.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
        val legacyPrefs = ctx.getSharedPreferences(LEGACY_STORE, Context.MODE_PRIVATE)

        canonicalPrefs.edit().putBoolean(runningKey, false).commit()
        legacyPrefs.edit().putBoolean(runningKey, true).commit()

        val result = migrateLegacyEcgRunningFlag(ctx, dev, canonicalPrefs)
        assertEquals(false, result)
        assertFalse("Existing canonical false must not be clobbered by stale legacy true", canonicalPrefs.getBoolean(runningKey, true))
    }

    @Test
    fun migrateLegacyEcgRunningFlag_returnsNullWhenAbsentInBothStores() {
        assertNull(migrateLegacyEcgRunningFlag(ctx, "mg-absent-04"))
    }

    companion object {
        private const val LEGACY_STORE = "noopPuffinExperiments"
    }
}
