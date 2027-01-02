package com.noop.core

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.net.Uri
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.JournalStart
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.fullerBackupStays
import com.noop.biohack.format.journalNotReadable
import com.noop.biohack.format.journalNotUpdatedYet
import com.noop.biohack.format.noJournalInIt
import com.noop.data.BackupSync
import com.noop.data.BackupSyncPrefs
import com.noop.data.StoreFile
import com.noop.data.StoreOpenHelper
import com.noop.prefs.NoopPrefs
import com.noop.stability.GooseMaintenanceWorker
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** No store is deleted by Android's SQLite, and a backup that cannot have the doses is made without them and says so (`data-28`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupWithoutDosesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val damaged = ByteArray(8_192) { 0x41 }

    @After
    fun forgetTheStore() = BiohackStoreProvider.startOver()

    @Test
    fun omittedJournalSettingsUsePreferencesWithoutOpeningTheJournal() {
        val prefs = NoopPrefs.of(app)
        check(prefs.edit().putString("noop.journalCustomQuestions", "Fixture walk").commit())
        val seam = CoreBiohack.callSeam
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        CoreBiohack.callSeam = { op, _ ->
            calls.add(op)
            """{"isOlder":true,"inspected":true}""".takeIf { op == "biohack.journalIsOlder" }
        }
        try {
            val omission = BiohackStoreProvider.leftOutOfBackup(app)
            assertEquals(GooseFormatter.journalNotUpdatedYet, omission)
            val out = java.io.ByteArrayOutputStream()
            val result = CoreBackup.exportArchive(app, out, omission) { paths, settings ->
                assertEquals("Fixture walk", JSONObject(settings).getString("journal.customBehaviors"))
                pack(paths)
                CoreBackup.Result.Done
            }
            assertEquals(CoreBackup.Result.DoneWithoutDoses(GooseFormatter.journalNotUpdatedYet), result)
            assertEquals(listOf("biohack.journalIsOlder"), calls.toList())
            assertEquals(JournalStart.Asking, BiohackStoreProvider.journalStart.value)
        } finally {
            CoreBiohack.callSeam = seam
            prefs.edit().remove("noop.journalCustomQuestions").commit()
        }
    }

    @Test
    fun anInconclusiveAgeNeverAuthorizesTheFirstOpen() {
        val seam = CoreBiohack.callSeam
        try {
            for (answer in listOf(null, """{"isOlder":false}""", """{"isOlder":false,"inspected":false}""")) {
                val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
                CoreBiohack.callSeam = { op, _ -> calls.add(op); answer }
                assertEquals(GooseFormatter.journalNotReadable, BiohackStoreProvider.leftOutOfBackup(app))
                assertEquals(listOf("biohack.journalIsOlder"), calls.toList())
                assertEquals(JournalStart.Asking, BiohackStoreProvider.journalStart.value)
                assertNull(BiohackStoreProvider.journalHold.value)
            }
        } finally {
            CoreBiohack.callSeam = seam
        }
    }

    @Test
    fun maintenanceRunsWithoutUpgradingAnOlderJournal() = runBlocking {
        val seam = CoreBiohack.callSeam
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        CoreBiohack.callSeam = { op, _ ->
            calls.add(op)
            """{"isOlder":true,"inspected":true}""".takeIf { op == "biohack.journalIsOlder" }
        }
        try {
            val results = GooseMaintenanceWorker.runNow(app).dbResults
            val journal = results.single { it.dbName == BiohackStoreProvider.DEFAULT_DB_NAME }
            assertFalse(journal.walCheckpointed)
            assertFalse(journal.optimized)
            assertTrue(results.any { it.dbName != journal.dbName && it.quickCheckOk })
            assertEquals(listOf("biohack.journalIsOlder"), calls.toList())
            assertEquals(JournalStart.Asking, BiohackStoreProvider.journalStart.value)
        } finally {
            CoreBiohack.callSeam = seam
        }
    }

    @Test
    fun aDamagedStoreIsThrownAndStays() {
        val store = app.getDatabasePath("made-up.db").apply { parentFile!!.mkdirs(); writeBytes(damaged) }
        for (flags in listOf(SQLiteDatabase.OPEN_READONLY, SQLiteDatabase.OPEN_READWRITE, SQLiteDatabase.CREATE_IF_NECESSARY)) {
            assertThrows(SQLiteDatabaseCorruptException::class.java) { StoreFile.open(store.path, flags).use { it.version } }
            assertArrayEquals(damaged, store.readBytes())
        }
        val helper = object : StoreOpenHelper(app, store.name, 1) {
            override fun onCreate(db: SQLiteDatabase) = Unit
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        assertEquals(1, helper.writableDatabase.version)
        val aside = checkNotNull(StoreFile.putAsideAtMs(app, store.name))
        assertArrayEquals("put aside whole", damaged, app.getDatabasePath("${store.name}.damaged-$aside").readBytes())
    }

    /** The first is told by the door that the journal is older. The second finds the damage while it copies. */
    @Test
    fun aBackupWithoutTheDosesSavesTheRestAndSaysWhy() {
        val journal = app.getDatabasePath(BiohackStoreProvider.DEFAULT_DB_NAME).apply { parentFile!!.mkdirs(); writeBytes(damaged) }
        val cases = mapOf(GooseFormatter.journalNotUpdatedYet to GooseFormatter.journalNotUpdatedYet, null to GooseFormatter.journalNotReadable)
        for ((leftOut, why) in cases) {
            val backup = tmp.newFile()
            val result = backup.outputStream().use { out ->
                CoreBackup.exportArchive(app, out, leftOut) { paths, _ -> pack(paths); CoreBackup.Result.Done }
            }
            assertEquals(CoreBackup.Result.DoneWithoutDoses(why), result)
            assertArrayEquals(damaged, journal.readBytes())
            assertEquals(why, CoreBackup.dosesLeftOutOf(app, Uri.fromFile(backup)))
            ZipFile(backup).use { assertNull(it.getEntry(journal.name)) }
        }
    }

    /** The file that the user chose can be the only backup that has them. */
    @Test
    fun aBackupWithoutTheDosesDoesNotTakeThePlaceOfOneThatHasThem() {
        for (hasDosesThere in listOf(true, false)) {
            val out = java.io.ByteArrayOutputStream()
            val result = CoreBackup.exportArchive(app, out, GooseFormatter.journalNotUpdatedYet, { hasDosesThere }) { paths, _ ->
                pack(paths)
                CoreBackup.Result.Done
            }
            assertEquals(hasDosesThere, result == CoreBackup.Result.Failed(GooseFormatter.fullerBackupStays(GooseFormatter.journalNotUpdatedYet)))
            assertEquals(hasDosesThere, out.size() == 0)
        }
    }

    /** One from an older build, or from another app, says nothing of it. */
    @Test
    fun aBackupThatHasNoJournalAndNoWordOfItIsWithoutTheDoses() {
        fun backup(vararg names: String) = tmp.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use { zip -> names.forEach { zip.putNextEntry(ZipEntry(it)); zip.write(damaged) } }
        }
        assertEquals(GooseFormatter.noJournalInIt, CoreBackup.dosesLeftOutOf(app, Uri.fromFile(backup(DoseArchive.CORE))))
        assertNull(CoreBackup.dosesLeftOutOf(app, Uri.fromFile(backup(DoseArchive.CORE, BiohackStoreProvider.DEFAULT_DB_NAME))))
    }

    /** A phone that is used with a strap alone has a journal that nobody wrote in. The doses of the phone that gets its backup stay. */
    @Test
    fun aBackupWhoseJournalHasNoEntryIsWithoutTheDoses() {
        fun journal(file: File, rows: Int) = file.apply {
            parentFile!!.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(this, null).use { db ->
                db.execSQL("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
                repeat(rows) { db.execSQL("INSERT INTO dose_logs VALUES ('$it', $it, '{}')") }
                db.version = BiohackStoreProvider.DB_VERSION
            }
        }
        val name = BiohackStoreProvider.DEFAULT_DB_NAME
        val here = journal(app.getDatabasePath(name), rows = 3).readBytes()
        val extras = tmp.newFolder()
        val its = journal(File(extras, name), rows = 0)
        val backup = tmp.newFile()
        ZipOutputStream(backup.outputStream()).use { zip -> zip.putNextEntry(ZipEntry(name)); zip.write(its.readBytes()) }
        val seam = CoreBiohack.callSeam
        CoreBiohack.callSeam = { op, _ -> """{"hasEntries":false}""".takeIf { op == "biohack.journalHasEntries" } }
        try {
            assertEquals(GooseFormatter.noJournalInIt, CoreBackup.dosesLeftOutOf(app, Uri.fromFile(backup)))
            assertNull(CoreBackup.applyRestoredSidecars(app, extras).journalFailure)
            assertArrayEquals(here, app.getDatabasePath(name).readBytes())
        } finally {
            CoreBiohack.callSeam = seam
        }
    }

    private fun pack(paths: CoreBackup.ExportPaths) = ZipOutputStream(paths.stagedArchive.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry(DoseArchive.CORE))
        zip.write(damaged)
        for (file in paths.extrasDir.listFiles().orEmpty()) {
            zip.putNextEntry(ZipEntry(file.name))
            zip.write(file.readBytes())
        }
    }

    /** One a night without the doses would else take away the last backup that has them. */
    @Test
    fun aBackupWithoutTheDosesTakesNoOtherAway() {
        BackupSyncPrefs.setTreeUri(app, Uri.parse("content://com.example/tree/backups"))
        var pruned = 0
        fun backUp(withoutDoses: String?) = runBlocking {
            BackupSync.backupNowSuspending(
                app, writerAdmission = null,
                snapshotWriter = { context, tree -> BackupSyncPrefs.setLastWithoutDoses(context, withoutDoses); tree },
                pruner = { _, _ -> pruned++ },
            )
        }
        assertEquals(true, backUp(GooseFormatter.journalNotReadable))
        assertEquals(0, pruned)
        assertEquals(GooseFormatter.journalNotReadable, BackupSyncPrefs.lastWithoutDoses(app))
        assertEquals(true, backUp(null))
        assertEquals(1, pruned)
        assertNull(BackupSyncPrefs.lastWithoutDoses(app))
    }
}
