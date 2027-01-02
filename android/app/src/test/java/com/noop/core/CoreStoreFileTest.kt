package com.noop.core

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `noop-core.sqlite` is never open in Android's SQLite while the core's library is in the process: every read of the live
 * store goes through [CoreStoreFile], and with the core loaded (here its test seam) that is a core call, never an Android
 * open. A restore the core refused before its swap rolls nothing back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CoreStoreFileTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val calls = Collections.synchronizedList(mutableListOf<Pair<String, JSONObject>>())

    @Before
    fun clean() {
        DoseArchive.clearRecoveryQuarantineForTest()
        CoreStoreFile.file(context).parentFile?.mkdirs()
    }

    @After
    fun clearSeam() {
        CoreStoreFile.callSeam = null
    }

    /** A live store Android's SQLite cannot read: a valid header, then garbage. Any Android open of it fails. */
    private fun unreadableByAndroid(): File = CoreStoreFile.file(context).apply {
        writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(4096) { 0x5A })
    }

    private fun realDatabase(file: File, body: (SQLiteDatabase) -> Unit = {}) {
        file.parentFile?.mkdirs()
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS probe (id INTEGER PRIMARY KEY)")
            body(db)
        }
    }

    /** The core stand-in: records every call, answers from [answer]. */
    private fun core(answer: (op: String, args: JSONObject) -> String) {
        CoreStoreFile.callSeam = { op, args ->
            val parsed = JSONObject(args)
            calls += op to parsed
            answer(op, parsed)
        }
    }

    @Test
    fun withTheCoreLoadedTheLiveStoreIsVerifiedByTheCoreNotOpenedByAndroid() {
        val live = unreadableByAndroid()
        core { _, _ -> """{"ok":true,"integrity":"ok"}""" }
        CoreStoreFile.verify(context)
        assertEquals(listOf("storeFile.verify" to live.path), calls.map { it.first to it.second.getString("path") })

        core { _, _ -> """{"ok":false,"integrity":"*** in database main ***"}""" }
        val refused = assertThrows(IOException::class.java) { CoreStoreFile.verify(context) }
        assertTrue(refused.message.orEmpty().contains("in database main"))
        // Kotlin reads none of the file (a plain read would drop the session's locks when it closes): the core decides,
        // and only a missing file is refused before asking it.
        calls.clear()
        core { _, _ -> """{"ok":true,"integrity":"ok"}""" }
        live.writeBytes(ByteArray(64))
        CoreStoreFile.verify(context)
        assertEquals(1, calls.size)
        live.delete()
        assertThrows(IOException::class.java) { CoreStoreFile.verify(context) }
        assertEquals(1, calls.size)
    }

    @Test
    fun withoutTheCoreAndroidStillReadsTheStoreAsBefore() {
        unreadableByAndroid()
        // No core library in a JVM test and no seam: nothing else can have the file open, so Android's SQLite checks it.
        assertThrows(Exception::class.java) { CoreStoreFile.verify(context) }
        realDatabase(CoreStoreFile.file(context))
        CoreStoreFile.verify(context)
    }

    @Test
    fun theRollbackImageIsTheCoresCopyVerifiedAndMovedIntoPlace() {
        val live = unreadableByAndroid()
        val dest = File(context.filesDir, "dose-archive-rollback/old-core.sqlite").apply { parentFile!!.mkdirs(); writeText("stale") }
        File(dest.path + "-wal").writeText("stale wal")
        core { op, args ->
            assertEquals("storeFile.snapshot", op)
            // The core writes its consistent copy at the temporary path it was given, next to the image.
            realDatabase(File(args.getString("dest"))) { it.execSQL("INSERT INTO probe (id) VALUES (7)") }
            """{"ok":true}"""
        }
        CoreStoreFile.snapshotTo(context, dest)
        val (op, args) = calls.single()
        assertEquals("storeFile.snapshot", op)
        assertEquals(live.path, args.getString("path"))
        assertEquals(dest.parentFile, File(args.getString("dest")).parentFile)
        assertFalse("the temporary copy was moved, not left", File(args.getString("dest")).exists())
        assertFalse("the old image's sidecar went with it", File(dest.path + "-wal").exists())
        SQLiteDatabase.openDatabase(dest.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT id FROM probe", null).use { assertTrue(it.moveToFirst()); assertEquals(7, it.getInt(0)) }
        }

        // A copy the core could not take leaves the old image as it was.
        dest.writeText("previous image")
        core { _, _ -> """{"error":"snapshot","detail":"disk full"}""" }
        assertThrows(IOException::class.java) { CoreStoreFile.snapshotTo(context, dest) }
        assertEquals("previous image", dest.readText())
    }

    /**
     * One fixture of SQL value -> text, shared with the Swift test of `storeFile.foodRows`
     * (CoreDataIntegrityTests.testStoreFileFoodRowsMatchTheSharedCursorTextFixture): Android's cursor gives each value the
     * text the core gives it, so a food cut hashes the same bytes from either side.
     */
    @Test
    @org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
    fun androidsCursorGivesTheSharedFixturesText() {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val path = "Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/cursor-text.json"
        while (dir.parentFile != null && !File(dir, path).isFile) dir = dir.parentFile
        val cases = JSONArray(File(dir, path).readText())
        assertTrue(cases.length() > 0)
        val image = File(context.filesDir, "cursor-text.sqlite")
        realDatabase(image) { db ->
            // No declared type: every value keeps the storage class its literal gives it.
            db.execSQL("CREATE TABLE foodLogEntry (id TEXT PRIMARY KEY, v)")
            for (i in 0 until cases.length()) {
                db.execSQL("INSERT INTO foodLogEntry (id, v) VALUES ('c$i', ${cases.getJSONObject(i).getString("sql")})")
            }
        }
        val ids = List(cases.length()) { "c$it" }
        val rows = CoreBackup.imageFoodRows(image, ids)
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val expected = if (case.isNull("text")) null else case.getString("text")
            val actual = rows.getValue("c$i").single { it.first == "v" }.second
            assertEquals(case.getString("sql"), expected, actual)
        }
    }

    @Test
    fun theLiveFoodCutHashesTheCoresRowsExactlyAsACopyIsHashed() {
        unreadableByAndroid()
        val image = File(context.filesDir, "food-image.sqlite")
        realDatabase(image) { db ->
            db.execSQL("CREATE TABLE foodLogEntry (id TEXT PRIMARY KEY, label TEXT, kcal REAL, grams INTEGER, note TEXT)")
            db.insert("foodLogEntry", null, ContentValues().apply { put("id", "m2"); put("label", "Dinner"); put("kcal", 640.0); put("grams", 100); putNull("note") })
            db.insert("foodLogEntry", null, ContentValues().apply { put("id", "m1"); put("label", "Lunch \"x\" / y"); put("kcal", 512.25); put("grams", 80); put("note", "n") })
        }
        val journal = File(context.filesDir, "food-journal.sqlite")
        realDatabase(journal) { db ->
            db.execSQL("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            for ((dose, food) in listOf("d1" to "m2", "d2" to "m1", "d3" to "gone")) {
                val payload = JSONObject().put("sourceKind", "FOOD_LOG_MEAL").put("externalRefId", "food:$food:caffeine")
                db.insert("dose_logs", null, ContentValues().apply { put("id", dose); put("payload", payload.toString()) })
            }
        }
        // The stand-in core answers with what Android's cursor gives for the same rows (`storeFile.foodRows`'s contract).
        core { _, args ->
            val ids = List(args.getJSONArray("ids").length()) { args.getJSONArray("ids").getString(it) }
            val rows = CoreBackup.imageFoodRows(image, ids)
            JSONObject().put("rows", JSONArray(ids.map { id ->
                val row = JSONObject().put("id", id)
                rows[id]?.let { columns ->
                    row.put("columns", JSONArray(columns.map { (name, text) -> JSONArray().put(name).put(text ?: JSONObject.NULL) }))
                }
                row
            })).toString()
        }
        val live = CoreBackup.liveFoodCut(context, journal)
        assertNotNull(live)
        assertEquals(CoreBackup.journalFoodCut(image, journal), live)
        assertEquals("one call, ids in order", listOf(listOf("gone", "m1", "m2")),
            calls.map { (_, a) -> List(a.getJSONArray("ids").length()) { a.getJSONArray("ids").getString(it) } })

        // No food dose: no call and no cut, as before.
        calls.clear()
        val empty = File(context.filesDir, "empty-journal.sqlite")
        realDatabase(empty) { it.execSQL("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)") }
        assertEquals(null, CoreBackup.liveFoodCut(context, empty))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aRestoreTheCoreRefusedBeforeItsSwapRollsNothingBack() {
        val live = CoreStoreFile.file(context)
        realDatabase(live) { it.execSQL("INSERT INTO probe (id) VALUES (1)") }
        val before = live.readBytes()
        val archive = ByteArrayOutputStream().use { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("noop.sqlite"))
                zip.write("not a database".toByteArray())
                zip.closeEntry()
            }
            bytes.toByteArray()
        }
        for (refusal in listOf("damaged", "importFailed:boom", "foreignBackup")) {
            var rolledBack = false
            val result = CoreBackup.restore(
                context = context,
                input = ByteArrayInputStream(archive),
                allowOversize = true,
                replaceCore = { _, _, _ -> "failed:$refusal" },
                rollback = { rolledBack = true; true },
            )
            val why = (result as CoreBackup.Result.Failed).why
            assertFalse("$refusal: nothing to roll back", rolledBack)
            assertTrue(why, why.contains(refusal.substringBefore(':')) && why.contains("Your current data is untouched"))
            assertFalse("$refusal: the armed record was retired", DoseArchive.hasArmedRollback(context))
            assertArrayEquals("$refusal: the live store was not touched", before, live.readBytes())
        }

        // A failure after a swap still rolls back.
        var rolledBack = false
        CoreBackup.restore(
            context = context,
            input = ByteArrayInputStream(archive),
            allowOversize = true,
            replaceCore = { _, _, _ -> "failed:copyFailedKept" },
            rollback = { rolledBack = true; DoseArchive.rollbackToAllOld(it) },
        )
        assertTrue(rolledBack)
    }
}
