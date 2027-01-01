package com.noop.biohack

import android.app.Application
import com.noop.biohack.twin.CritterSpeciesId
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.SpeciationLineage
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinVoiceRegister
import com.noop.core.CoreBackup
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * RC-H12 Lane 1B `.noopbak` portability verification:
 * - Fail-closed parsing on corrupted `payload_json` (never crashes)
 * - `.noopbak` sidecar `VACUUM INTO` + API 26-29 WAL-checkpoint snapshot & `CoreBackup.restoreSqliteSidecar` round-trip
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseTwinStorePersistenceTest {

    private fun sampleVeteranState(): GooseTwinPersistedState = GooseTwinPersistedState(
        schemaVersion = 1,
        vaultSeedHex = "9e3779b97f4a7c15",
        genesisReplayedAtEpochSec = 1_796_134_020L,
        lastEvaluatedDayIso = "2026-12-01",
        lifetimeXp = 11_420L,
        level = 45,
        activeLineage = SpeciationLineage.ADMIRAL_PETREL,
        activeStage = 4,
        chimeraSecondary = SpeciationLineage.MAD_LAB,
        unlockedGearMask = TwinPropId.entries.fold(0L) { acc, prop -> acc or prop.bitMask },
        unlockedSpecimensMask = 904_812,
        species = CritterSpeciesId.STARTER_GOOSE,
        pinnedHeadOverride = TwinPropId.CAPTAINS_HAT,
        pinnedMountOverride = TwinPropId.TACKING_DINGHY_MOUNT,
        voiceRegister = TwinVoiceRegister.TARS_70_DEFAULT,
        updatedEpochSec = 1_796_134_500L,
    )

    @Test
    fun corruptedTwinJsonFailsClosedWithoutThrowing() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "goose_twin_corrupt_${UUID.randomUUID()}.sqlite"
        val store = FakeCoreBiohackSeam.openStore(ctx, dbName)
        try {
            store.writeTwinStateJson("{not valid json!!", updatedEpochSec = 100L)
            assertNull(store.readTwinState())
            val fallback = GooseTwinStateJsonCodec.decodeOrDefault(store.readTwinStateJson())
            assertEquals(GooseTwinPersistedState(), fallback)

            // Unknown schema version < 1 also fails closed
            store.writeTwinStateJson("""{"v":0,"xp":100}""", updatedEpochSec = 101L)
            assertNull(store.readTwinState())

            // Cross-socket or eye-bridge tampered pins are stripped cleanly on decode
            store.writeTwinStateJson(
                """{"v":1,"xp":100,"lv":5,"headPin":"TACKING_DINGHY_MOUNT","mountPin":"CAPTAINS_HAT"}""",
                updatedEpochSec = 102L,
            )
            val decodedBadPins = store.readTwinState()
            assertNotNull(decodedBadPins)
            assertNull(decodedBadPins!!.pinnedHeadOverride)
            assertNull(decodedBadPins.pinnedMountOverride)

            store.writeTwinStateJson(
                """{"v":1,"xp":100,"lv":5,"headPin":"LAB_GOGGLES"}""",
                updatedEpochSec = 103L,
            )
            val decodedEyePin = store.readTwinState()
            assertNotNull(decodedEyePin)
            assertNull(decodedEyePin!!.pinnedHeadOverride)
        } finally {
            store.close()
        }
    }

    @Test
    fun noopbakSnapshotAndRestoreRoundTripPreservesTwinStateAcrossVacuumAndLegacyFallback() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val srcName = "goose_twin_bak_src_${UUID.randomUUID()}.sqlite"
        val dstVacuumName = "goose_twin_bak_dst_vac_${UUID.randomUUID()}.sqlite"
        val dstLegacyName = "goose_twin_bak_dst_leg_${UUID.randomUUID()}.sqlite"

        val expected = sampleVeteranState()
        val stagedVacuum = File(ctx.cacheDir, "staged_vac_${UUID.randomUUID()}.sqlite")
        val stagedLegacy = File(ctx.cacheDir, "staged_leg_${UUID.randomUUID()}.sqlite")

        val src = FakeCoreBiohackSeam.openStore(ctx, srcName)
        try {
            src.saveTwinState(expected)
            assertTrue(src.snapshotTo(stagedVacuum))
            assertTrue(src.snapshotTo(stagedLegacy))
        } finally {
            src.close()
        }

        // Restore both snapshots through CoreBackup.restoreSqliteSidecar
        val dstVacFile = ctx.getDatabasePath(dstVacuumName)
        val dstLegFile = ctx.getDatabasePath(dstLegacyName)
        assertTrue(CoreBackup.restoreSqliteSidecar(stagedVacuum, dstVacFile))
        assertTrue(CoreBackup.restoreSqliteSidecar(stagedLegacy, dstLegFile))

        val restoredVac = FakeCoreBiohackSeam.openStore(ctx, dstVacuumName)
        val restoredLeg = FakeCoreBiohackSeam.openStore(ctx, dstLegacyName)
        try {
            assertEquals(expected, restoredVac.loadTwinState())
            assertEquals(expected, restoredLeg.loadTwinState())
            assertNotNull(restoredVac.readTwinStateJson())
            assertEquals(restoredVac.readTwinStateJson(), restoredLeg.readTwinStateJson())
        } finally {
            restoredVac.close()
            restoredLeg.close()
            stagedVacuum.delete()
            stagedLegacy.delete()
        }
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
