package com.noop.ui

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseSourceKind
import com.noop.core.CoreBackup
import com.noop.core.DoseArchive
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.RestoreQuestion
import com.noop.ui.device.rememberGooseBackupActions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.robolectric.Shadows.shadowOf
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Contract test for P0-11: `.noopbak` overwrite confirmation + synthetic multi-day archive round-trip.
 * Strictly synthetic records only; never reads personal archives or biometric files on disk.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class NoopbakRestoreContractTest {

    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun awaitQuestion(label: String) {
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private class SlowProvider : InputStream() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        @Volatile var bytes = "first".toByteArray()
        private val input by lazy {
            reading.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            bytes.inputStream()
        }
        override fun read() = input.read()
        override fun read(buffer: ByteArray, offset: Int, length: Int) = input.read(buffer, offset, length)
        override fun close() { closed.countDown() }
    }

    @Test fun aSlowChangingProviderCannotReceiveEarlyConsentOrReplaceThePinnedCopy() {
        val ctx = compose.activity
        val uri = Uri.parse("content://fixture/slow.noopbak")
        val provider = SlowProvider()
        shadowOf(ctx.contentResolver).registerInputStream(uri, provider)
        val confirmed = mutableListOf<String>()
        compose.setContent {
            GooseTheme {
                RestoreQuestion(uri, "Replace?", "Check this file.", "Replace", onConfirm = { chosen ->
                    try {
                        confirmed += File(checkNotNull(chosen.uri.path)).readText()
                    } finally { chosen.discard() }
                }, onDismiss = {})
            }
        }
        try {
            assertTrue(provider.reading.await(5, TimeUnit.SECONDS))
            compose.onNodeWithText("Preparing backup").assertIsDisplayed()
            compose.onNodeWithText("Replace").assertDoesNotExist()
            provider.bytes = "second".toByteArray()
        } finally { provider.release.countDown() }
        awaitQuestion("Replace")
        assertTrue(confirmed.isEmpty())
        provider.bytes = "third".toByteArray()
        shadowOf(ctx.contentResolver).registerInputStream(uri, provider.bytes.inputStream())
        compose.onNodeWithText("Replace").performClick()
        compose.waitForIdle()
        assertEquals(listOf("second"), confirmed)
    }

    @Test fun cancellationWhileReadingDiscardsTheLatePrivateCopy() {
        val ctx = compose.activity
        fun copies() = ctx.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("chosen-") }.toSet()
        val before = copies()
        val uri = Uri.parse("content://fixture/cancel.noopbak")
        val provider = SlowProvider()
        shadowOf(ctx.contentResolver).registerInputStream(uri, provider)
        var visible by mutableStateOf(true)
        var confirmed = 0
        compose.setContent {
            GooseTheme {
                if (visible) RestoreQuestion(uri, "Replace?", "Check this file.", "Replace",
                    onConfirm = { confirmed++; it.discard() }, onDismiss = { visible = false })
            }
        }
        try {
            assertTrue(provider.reading.await(5, TimeUnit.SECONDS))
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
        } finally { provider.release.countDown() }
        assertTrue(provider.closed.await(5, TimeUnit.SECONDS))
        compose.waitUntil(timeoutMillis = 5_000L) { copies() == before }
        compose.onNodeWithText("Replace").assertDoesNotExist()
        assertEquals(0, confirmed)
    }

    @Test
    fun confirmRestoreGatesImportAndSyntheticMultiDayArchiveRoundTrips() {
        val ctx = compose.activity
        val coreFile = DoseArchive.coreFile(ctx).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(coreFile, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS syntheticSleepDay(dayIso TEXT PRIMARY KEY, sleepMinutes INTEGER, charge REAL, restingHr REAL, hrv REAL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS foodLogEntry(id TEXT PRIMARY KEY, loggedAt INTEGER, grams REAL)")
            db.execSQL("DELETE FROM syntheticSleepDay")
            db.execSQL("DELETE FROM foodLogEntry")
            db.execSQL("INSERT INTO syntheticSleepDay VALUES ('2026-04-01', 442, 74.0, 54.0, 62.0)")
            db.execSQL("INSERT INTO syntheticSleepDay VALUES ('2026-04-02', 468, 81.0, 52.0, 68.0)")
            db.execSQL("INSERT INTO syntheticSleepDay VALUES ('2026-04-03', 455, 78.0, 53.0, 65.0)")
            db.execSQL("INSERT INTO foodLogEntry VALUES ('syn-meal-1', 1775116800, 240.0)")
        }

        com.noop.biohack.FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(ctx)
        val multiDayDoses = listOf(
            DoseEvent("syn-d1", "caffeine", "Caffeine", 100.0, 1775030400L, 5.0),
            DoseEvent("syn-d2", "l_theanine", "L-Theanine", 200.0, 1775030460L, 3.0),
            DoseEvent("syn-d3", "caffeine", "Caffeine", 96.0, 1775116800L, 5.0)
                .copy(sourceKind = DoseSourceKind.FOOD_LOG_ESTIMATED, externalRefId = "food:syn-meal-1:caffeine"),
            DoseEvent("syn-d4", "creatine", "Creatine", 5000.0, 1775203200L, 24.0),
        )
        multiDayDoses.forEach(store::logDose)

        val archiveFile = tmp.newFile("synthetic-multi-day.noopbak")
        val exportedBytes = ByteArrayOutputStream()
        val exportResult = CoreBackup.exportArchive(ctx, exportedBytes) { paths, settings ->
            ZipOutputStream(archiveFile.outputStream()).use { zip ->
                fun writeEntry(name: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                writeEntry("noop-backup.sqlite", coreFile.readBytes())
                writeEntry("settings.json", settings.toByteArray(Charsets.UTF_8))
                paths.extrasDir.listFiles()?.forEach { file -> writeEntry(file.name, file.readBytes()) }
            }
            archiveFile.copyTo(paths.stagedArchive, overwrite = true)
            CoreBackup.Result.Done
        }
        assertEquals(CoreBackup.Result.Done, exportResult)
        assertTrue(exportedBytes.size() > 0)

        // `GOOSE_SYNTHETIC_ARCHIVE_OUT` (the Swift generator's variable) keeps a copy; a plain test run writes nothing.
        System.getenv("GOOSE_SYNTHETIC_ARCHIVE_OUT")?.takeIf { it.isNotBlank() }?.let { path ->
            File(path).writeBytes(exportedBytes.toByteArray())
        }

        // Mutate live local data so Cancel vs Replace & Restore outcomes are unambiguous.
        store.logDose(DoseEvent("live-only", "caffeine", "Live Only Espresso", 180.0, 1775290000L, 5.0))
        SQLiteDatabase.openDatabase(coreFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("UPDATE syntheticSleepDay SET charge = 12.0 WHERE dayIso = '2026-04-03'")
        }

        var importInvocationCount = 0
        var lastRestoreResult: CoreBackup.Result? = null
        val pendingUri = Uri.fromFile(archiveFile)

        fun performArchiveRestore(): CoreBackup.Result {
            importInvocationCount++
            val result = exportedBytes.toByteArray().inputStream().use { input ->
                CoreBackup.restore(ctx, input, allowOversize = false) { stagedZipPath, _, _ ->
                    var extractedCore = false
                    ZipInputStream(File(stagedZipPath).inputStream()).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            if (entry.name == "noop-backup.sqlite") {
                                coreFile.outputStream().use { out -> zip.copyTo(out) }
                                extractedCore = true
                                break
                            }
                            entry = zip.nextEntry
                        }
                    }
                    if (extractedCore) "imported" else "failed:missingCore"
                }
            }
            lastRestoreResult = result
            return result
        }

        // 1. Cancel must leave importInvocationCount == 0 and keep live-only record untouched.
        // 2. Replace & Restore executes restore & restores exact multi-day synthetic state (single setContent tree).
        var stagedUri by mutableStateOf<Uri?>(pendingUri)
        compose.setContent {
            GooseTheme {
                rememberGooseBackupActions(
                    initialPendingImportUri = stagedUri,
                    runImport = { _, _ -> performArchiveRestore() },
                )
            }
        }
        awaitQuestion("Replace local data?")
        compose.onNodeWithText("Replace local data?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(0, importInvocationCount)
        assertNotNull("Cancelling restore must preserve existing local data", store.getDoseById("live-only"))

        stagedUri = null
        compose.waitForIdle()
        stagedUri = pendingUri
        compose.waitForIdle()
        awaitQuestion("Replace & Restore")
        compose.onNodeWithText("Replace & Restore").assertIsDisplayed().performClick()
        compose.waitUntil(timeoutMillis = 5_000L) { lastRestoreResult != null }
        assertEquals(1, importInvocationCount)
        assertEquals(CoreBackup.Result.Imported, lastRestoreResult)

        // Verify multi-day synthetic rows are restored and subsequent export round-trips cleanly.
        val restoredStore = BiohackStoreProvider.openOrShut(ctx)
        assertEquals(null, restoredStore.getDoseById("live-only"))
        multiDayDoses.forEach { expected ->
            val actual = restoredStore.getDoseById(expected.id)
            assertNotNull("Restored synthetic dose ${expected.id} must exist", actual)
            assertEquals(expected.doseMg, actual!!.doseMg, 0.001)
        }
        SQLiteDatabase.openDatabase(coreFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT charge FROM syntheticSleepDay WHERE dayIso = '2026-04-03'", null).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(78.0, rows.getDouble(0), 0.001)
            }
        }

        val roundTripBytes = ByteArrayOutputStream()
        val secondArchive = tmp.newFile("roundtrip.noopbak")
        val reExport = CoreBackup.exportArchive(ctx, roundTripBytes) { paths, settings ->
            ZipOutputStream(secondArchive.outputStream()).use { zip ->
                fun writeEntry(name: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                writeEntry("noop-backup.sqlite", coreFile.readBytes())
                writeEntry("settings.json", settings.toByteArray(Charsets.UTF_8))
                paths.extrasDir.listFiles()?.forEach { file -> writeEntry(file.name, file.readBytes()) }
            }
            secondArchive.copyTo(paths.stagedArchive, overwrite = true)
            CoreBackup.Result.Done
        }
        assertEquals(CoreBackup.Result.Done, reExport)
        assertTrue(roundTripBytes.size() > 0)
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
