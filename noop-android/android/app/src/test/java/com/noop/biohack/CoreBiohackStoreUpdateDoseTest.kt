package com.noop.biohack

import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import java.io.File
import java.time.ZoneId
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P1-4: Proves the real `CoreBiohackStore.updateDose` payload path ALWAYS emits `"note"` (even when empty)
 * and `"overrideHalfLifeHours"` (explicit JSON `null` when cleared) so Swift Core clears those fields
 * instead of preserving stale values.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class CoreBiohackStoreUpdateDoseTest {

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
    }

    @Test
    fun updateDoseAlwaysEmitsClearedNoteAndNullOverrideHalfLifeHours() {
        var capturedPayload: String? = null
        CoreBiohack.callSeam = { op, argsJson ->
            if (op == "biohack.doseWrite") {
                val outer = JSONObject(argsJson)
                assertEquals("updateDose", outer.getString("op"))
                capturedPayload = outer.getString("payloadJson")
                """{"ok":true,"changed":true,"journalRevision":2}"""
            } else {
                """{"ok":true}"""
            }
        }

        val tempDb = File.createTempFile("core_biohack_store_update", ".sqlite")
        try {
            val handle = BiohackStoreHandle(
                mode = BiohackStoreMode.LIVE,
                dbPath = tempDb.absolutePath,
                zoneId = ZoneId.of("UTC"),
                generation = 1L,
                ownerContext = null,
            )
            val store = CoreBiohackStore(handle)
            val clearedEvent = DoseEvent(
                id = "dose_clear_1",
                compoundId = "caffeine",
                compoundName = "Caffeine",
                doseMg = 100.0,
                takenAtEpochSec = 1_797_755_400L,
                halfLifeHours = 5.5,
                doseAmount = 100.0,
                doseUnit = DoseUnit.MG,
                route = Route.ORAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                note = "",
                overrideHalfLifeHours = null,
            )
            // Verify both the extracted encoder helper AND the real `updateDose` call path!
            val direct = JSONObject(store.encodeUpdateDosePayload(clearedEvent))
            assertTrue("encoder must emit note", direct.has("note"))
            assertEquals("", direct.getString("note"))
            assertTrue("encoder must emit overrideHalfLifeHours", direct.has("overrideHalfLifeHours"))
            assertTrue("encoder must emit JSON null overrideHalfLifeHours", direct.isNull("overrideHalfLifeHours"))

            store.updateDose(clearedEvent)
        } finally {
            tempDb.delete()
        }

        val payload = requireNotNull(capturedPayload) { "updateDose must invoke biohack.doseWrite" }
        val json = JSONObject(payload)
        assertTrue("note key must be present when cleared", json.has("note"))
        assertEquals("", json.getString("note"))
        assertTrue("overrideHalfLifeHours key must be present when null", json.has("overrideHalfLifeHours"))
        assertTrue("overrideHalfLifeHours must be JSON null", json.isNull("overrideHalfLifeHours"))
    }
}
