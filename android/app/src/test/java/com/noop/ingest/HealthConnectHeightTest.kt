package com.noop.ingest

import android.app.Application
import com.noop.prefs.ProfileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** R5-05: the newest Health Connect height fills the profile, within plausible bounds, never over a typed height. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HealthConnectHeightTest {

    @Test
    fun `a plausible reading in metres becomes centimetres and anything else is skipped, not clamped`() {
        assertEquals(176.4, HealthConnectImporter.heightToApply(1.764, profileCm = null, lastAppliedCm = null)!!, 1e-9)
        assertNull(HealthConnectImporter.heightToApply(0.5, null, null))
        assertNull(HealthConnectImporter.heightToApply(2.8, null, null))
        assertNull(HealthConnectImporter.heightToApply(Double.NaN, null, null))
    }

    @Test
    fun `a height the wearer typed is never overwritten, one this sync wrote may be refreshed`() {
        assertNull(HealthConnectImporter.heightToApply(1.80, profileCm = 172.0, lastAppliedCm = null))
        assertNull(HealthConnectImporter.heightToApply(1.80, profileCm = 172.0, lastAppliedCm = 176.0))
        assertEquals(180.0, HealthConnectImporter.heightToApply(1.80, profileCm = 176.0, lastAppliedCm = 176.0)!!, 1e-9)
        // Same reading again: nothing to store.
        assertNull(HealthConnectImporter.heightToApply(1.76, profileCm = 176.0, lastAppliedCm = 176.0))
    }

    @Test
    fun `applying a reading stores it in the profile and follows later readings`() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(181.2, HealthConnectImporter.applyHeight(context, 1.812)!!, 1e-9)
        assertEquals(181.2, ProfileStore.from(context).heightCm!!, 0.01)

        assertEquals(182.0, HealthConnectImporter.applyHeight(context, 1.82)!!, 1e-9)
        assertEquals(182.0, ProfileStore.from(context).heightCm!!, 0.01)

        // The wearer edits it: Health Connect no longer moves it.
        ProfileStore.from(context).heightCm = 170.0
        assertNull(HealthConnectImporter.applyHeight(context, 1.85))
        assertEquals(170.0, ProfileStore.from(context).heightCm!!, 0.01)
    }

    /** An undeclared permission is never asked for: active energy stays unwritten (DESIGN-SPEC-R5 §6.1). */
    @Test
    fun `an undeclared permission is never asked for`() {
        val context = RuntimeEnvironment.getApplication()
        // WRITE_STEPS is declared by the debug-only seeding manifest, so the release-forbidden one checked here is active energy.
        val undeclared = setOf("android.permission.health.WRITE_ACTIVE_CALORIES_BURNED")
        assertEquals(emptySet<String>(), HealthConnectImporter.declaredPermissions(context, undeclared))
    }

    /** R5-07 declares READ_HEIGHT, so it joins a body-data import once, and never once held or already asked. */
    @Test
    fun `the declared height read is asked for once with body data`() {
        val context = RuntimeEnvironment.getApplication()
        val height = setOf(HealthConnectImporter.HEIGHT_PERMISSION)
        assertEquals(height, HealthConnectImporter.declaredPermissions(context, height))
        assertEquals(height, HealthConnectImporter.heightPermissionToRequest(context, setOf(HealthConnectImporter.ImportType.WEIGHT), emptySet()))
        assertEquals(emptySet<String>(), HealthConnectImporter.heightPermissionToRequest(context, emptySet(), emptySet()))
        assertEquals(emptySet<String>(), HealthConnectImporter.heightPermissionToRequest(context, setOf(HealthConnectImporter.ImportType.WEIGHT), height))
        HealthConnectImporter.markHeightAsked(context)
        assertEquals(emptySet<String>(), HealthConnectImporter.heightPermissionToRequest(context, setOf(HealthConnectImporter.ImportType.WEIGHT), emptySet()))
    }
}
