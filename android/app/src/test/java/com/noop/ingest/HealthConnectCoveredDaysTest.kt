package com.noop.ingest

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectCoveredDaysTest {
    @Test
    fun strapNativeSourceIdsAreRecognised() {
        // Canonical pair.
        assertTrue(HealthConnectImporter.isStrapNativeSourceId("my-whoop"))
        assertTrue(HealthConnectImporter.isStrapNativeSourceId("my-whoop-noop"))
        // Actively paired strap: raw BLE id + its computed twin.
        assertTrue(HealthConnectImporter.isStrapNativeSourceId("whoop-aa:bb:cc:dd:ee:ff"))
        assertTrue(HealthConnectImporter.isStrapNativeSourceId("whoop-aa:bb:cc:dd:ee:ff-noop"))
        // Any other on-device computed source counts as strap coverage.
        assertTrue(HealthConnectImporter.isStrapNativeSourceId("xiaomi-band-noop"))
        // Case-insensitive (ids are stored lowercase, but never rely on it).
        assertTrue(HealthConnectImporter.isStrapNativeSourceId("WHOOP-AA:BB-NOOP"))
    }

    @Test
    fun importerOwnedSourcesAreNotStrapCoverage() {
        assertFalse(HealthConnectImporter.isStrapNativeSourceId("health-connect"))
        assertFalse(HealthConnectImporter.isStrapNativeSourceId("apple-health"))
        assertFalse(HealthConnectImporter.isStrapNativeSourceId("xiaomi-band"))
        assertFalse(HealthConnectImporter.isStrapNativeSourceId("manual"))
        assertFalse(HealthConnectImporter.isStrapNativeSourceId(""))
    }
}
