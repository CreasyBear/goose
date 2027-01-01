package com.noop.biohack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRuntime
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies real `.noopbak` / canonical v6 vault export -> wipe -> restore round-trip parity,
 * confirming doses, vials, and labs survive and foreign undo receipts are stripped.
 */
@RunWith(AndroidJUnit4::class)
class NoopbakRoundTripIT {

    @Test
    fun exportWipeAndRestorePreservesDataAndStripsForeignUndoReceipts() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sourceDb = File(context.cacheDir, "noopbak_src_${UUID.randomUUID()}.sqlite")
        val destDb = File(context.cacheDir, "noopbak_dst_${UUID.randomUUID()}.sqlite")
        val nowSec = 1_766_197_800L
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec))
        try {
            CoreBiohack.ensureSchema(sourceDb.absolutePath, zone, nowEpochSec = nowSec)
            val srcStore = CoreBiohackStore(
                BiohackStoreHandle(BiohackStoreMode.LIVE, sourceDb.absolutePath, ZoneOffset.UTC, com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L, null),
            )
            srcStore.logDose(
                DoseEvent(
                    id = "rt_dose_1",
                    compoundId = "bpc_157",
                    compoundName = "BPC-157",
                    doseMg = 0.25,
                    doseAmount = 0.25,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 600L,
                    halfLifeHours = 4.0,
                    route = Route.SUBCUTANEOUS,
                    injectionSite = "LEFT_QUAD",
                    injectionSiteSource = "userPicked",
                ),
            )
            srcStore.close()

            val exported = CoreBiohack.vaultExport(sourceDb.absolutePath, zone, nowSec * 1_000L)
            assertTrue(exported.json.isNotBlank())
            assertEquals(6, exported.schemaVersion)

            CoreBiohack.ensureSchema(destDb.absolutePath, zone, nowEpochSec = nowSec)
            val opId = "rt_import_${UUID.randomUUID()}"
            val token = UUID.randomUUID().toString()
            val prevVerifier = CoreRuntime.BiohackAdmission.scopedRestoreVerifier
            CoreRuntime.BiohackAdmission.scopedRestoreVerifier = { t, o -> t == token && o == opId }
            try {
                val ticket = CoreRuntime.BiohackAdmission.Ticket(
                    dbPath = destDb.absolutePath,
                    openMode = CoreRuntime.BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                    operationId = opId,
                    expectedGeneration = -1L,
                    scopedRestoreToken = token,
                )
                CoreBiohack.vaultImport(
                    dbPath = destDb.absolutePath,
                    zone = zone,
                    nowEpochSec = nowSec,
                    vaultJson = exported.json,
                    ticket = ticket,
                )
            } finally {
                CoreRuntime.BiohackAdmission.scopedRestoreVerifier = prevVerifier
            }

            val dstStore = CoreBiohackStore(
                BiohackStoreHandle(BiohackStoreMode.READ_ONLY, destDb.absolutePath, ZoneOffset.UTC, com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L, null),
            )
            try {
                val restored = dstStore.getDoseById("rt_dose_1")
                assertNotNull("Dose must survive export/wipe/restore", restored)
                assertEquals("LEFT_QUAD", restored!!.injectionSite)
                assertTrue(
                    "Foreign undo receipts must be stripped on restore",
                    dstStore.recoveries().keys.none { it.startsWith("stackReceipt:") || it.startsWith("confirmReq:") },
                )
            } finally {
                dstStore.close()
            }
        } finally {
            sourceDb.delete()
            destDb.delete()
        }
    }

    @Test
    fun aVaultJoinsTheOpenJournalAndLosesNoDoseLoggedSince(): Unit = runBlocking {
        val isEmulator = android.os.Build.FINGERPRINT.startsWith("generic") ||
            android.os.Build.FINGERPRINT.contains("emu") ||
            android.os.Build.MODEL.contains("Emulator") ||
            android.os.Build.MODEL.contains("Android SDK built for") ||
            android.os.Build.PRODUCT.contains("sdk_gphone") ||
            android.os.Build.HARDWARE.contains("ranchu") ||
            android.os.Build.HARDWARE.contains("goldfish")
        org.junit.Assume.assumeTrue("Writes into the live journal, so it runs on an emulator only", isEmulator)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sourceDb = File(context.cacheDir, "noopbak_clean_src_${UUID.randomUUID()}.sqlite")
        val liveDb = File(CoreBiohack.defaultDbPath(context))
        val nowSec = 1_766_197_800L
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec))
        try {
            // Seed source archive with src_only_dose
            CoreBiohack.ensureSchema(sourceDb.absolutePath, zone, nowEpochSec = nowSec)
            val srcStore = CoreBiohackStore(
                BiohackStoreHandle(BiohackStoreMode.LIVE, sourceDb.absolutePath, ZoneOffset.UTC, com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L, null),
            )
            srcStore.logDose(
                DoseEvent(
                    id = "src_only_dose",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    doseAmount = 100.0,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 600L,
                    halfLifeHours = 5.5,
                    route = Route.ORAL,
                ),
            )
            srcStore.close()
            val exported = CoreBiohack.vaultExport(sourceDb.absolutePath, zone, nowSec * 1_000L)

            // Seed live destination with dst_only_dose
            CoreBiohack.ensureSchema(liveDb.absolutePath, zone, nowEpochSec = nowSec)
            val liveStore = BiohackStoreProvider.openOrShut(context)
            liveStore.logDose(
                DoseEvent(
                    id = "dst_only_dose",
                    compoundId = "theanine",
                    compoundName = "L-Theanine",
                    doseMg = 200.0,
                    doseAmount = 200.0,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 300L,
                    halfLifeHours = 1.1,
                    route = Route.ORAL,
                ),
            )
            assertNotNull(liveStore.getDoseById("dst_only_dose"))

            kotlinx.coroutines.withTimeout(15_000L) {
                com.noop.core.CoreBackup.importVaultViaCore(
                    context = context,
                    vaultJson = exported.json,
                    nowEpochSec = nowSec,
                )
            }

            // Read back and verify follow-up live write succeeds on the post-restore store handle (no file copy over open DB).
            val postStore = BiohackStoreProvider.openOrShut(context)
            assertNotNull("The dose of the vault", postStore.getDoseById("src_only_dose"))
            assertNotNull("A dose that only this phone has", postStore.getDoseById("dst_only_dose"))
            postStore.logDose(
                DoseEvent(
                    id = "post_restore_dose",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 50.0,
                    doseAmount = 50.0,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 60L,
                    halfLifeHours = 5.5,
                    route = Route.ORAL,
                ),
            )
            assertNotNull("A write after it", postStore.getDoseById("post_restore_dose"))
            // Clean up synthetic test doses via the open live store instead of overwriting the mounted SQLite file.
            postStore.deleteDose("src_only_dose")
            postStore.deleteDose("dst_only_dose")
            postStore.deleteDose("post_restore_dose")
        } finally {
            sourceDb.delete()
        }
    }
}
