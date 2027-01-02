package com.noop.biohack

import android.app.Application
import android.net.Uri
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.data.export.ChosenDocument
import com.noop.data.export.ExportTarget
import com.noop.export.EarlierDocumentLost
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** DATA-042: a journal that the Backup page lists can be saved, whole, and is still on the phone after it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SaveKeptJournalTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun files(paths: List<String>, message: String = "m") = JSONObject().put("paths", JSONArray(paths))
        .put("archiveName", "a.zip").put("message", message).put("saved", "Saved.").put("notSaved", "Not saved.").toString()

    /** What `JournalFile.toSave` answers for any journal: the file, and what SQLite kept beside it, as far as there is something in them. */
    @Before
    fun words() {
        CoreBiohack.callSeam = { op, args ->
            check(op == "biohack.journalFile") { "$op was asked for" }
            val journal = JSONObject(args).getString("dbPath")
            files(listOf("", "-wal", "-journal").map { journal + it }.filter { File(it).length() > 0L })
        }
    }

    @After
    fun forget() {
        CoreBiohack.callSeam = null
    }

    /** The words for a save come with the list, so they are there also when the journal in use is gone. The one in use has no way back. */
    @Test
    fun `the page has the core's words for a save before there is one`() = runBlocking {
        CoreBiohack.callSeam = { op, _ ->
            check(op == "biohack.journalCopies") { "$op was asked for" }
            """{"title":"Kept dose journals","save":"Save a copy","whoCanRead":"Anyone who has the file can read it.","rows":[
                {"title":"t","message":"m","copy":{"path":"/gone.sqlite","kind":"now","version":7,"madeAtMs":1,"endsAtMs":1}},
                {"title":"t","message":"m","goBack":"Go back","copy":{"path":"/shut.sqlite","kind":"shut","version":7,"madeAtMs":1,"endsAtMs":2}}]}"""
        }
        val kept = CoreBiohack.keptJournals("/gone.sqlite", CoreGooseWire.ZoneRecord.of(ZoneId.of("UTC"), Instant.EPOCH), nowMs = 0L)
        assertEquals("Save a copy" to "Anyone who has the file can read it.", kept.save to kept.whoCanRead)
        assertEquals(listOf(null, "Go back"), kept.rows.map { it.goBack })
    }

    /** What the page of a shut journal saves. The core adds the copy from before an update, and that one is another journal. */
    @Test
    fun `an older copy does not stand in for the journal in use`() {
        val inUse = File(CoreBiohack.defaultDbPath(app)).apply { parentFile!!.mkdirs(); delete() }
        val left = File(inUse.path + "-wal").apply { writeText("records") }
        val older = tmp.newFile("goose_biohack.sqlite-pre-v6-1700000000000.sqlite").apply { writeText("an older journal") }
        CoreBiohack.callSeam = { _, _ -> files(listOf(left.path, older.path)) }
        val chosen = tmp.newFile("chosen.zip").apply { writeText("mine") }

        val said = runBlocking { BiohackStoreProvider.wayOut(app, JournalStep.Save(Uri.fromFile(chosen))) } as JournalOutcome.Said
        assertEquals(true, said.isProblem)
        assertEquals("nothing says that it is still on the phone", false, said.text.contains("Not saved."))
        assertEquals("mine", chosen.readText())

        inUse.writeText("the journal")
        CoreBiohack.callSeam = { _, _ -> files(listOf(inUse.path, left.path, older.path)) }
        assertEquals(JournalOutcome.Said("Saved.", isProblem = false), runBlocking { BiohackStoreProvider.wayOut(app, JournalStep.Save(document(chosen))) })
        ZipFile(chosen).use { zip -> assertEquals(listOf(inUse.name, left.name, older.name), zip.entries().asSequence().map { it.name }.toList()) }
    }

    /**
     * The document as a stream over the file. Without this Robolectric opens a real `ParcelFileDescriptor`, and closing one throws on
     * Java 17 and later (`FileDescriptorInterceptor.release` sets private fields of `java.io.FileDescriptor`). A phone has none of that.
     */
    private fun document(file: File, opened: () -> Unit = {}): Uri = Uri.fromFile(file).also { uri ->
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { file.inputStream() }
        shadowOf(app.contentResolver).registerOutputStreamSupplier(uri) { opened(); file.outputStream() }
    }

    private fun save(kept: File, to: File) =
        runBlocking { BiohackStoreProvider.wayOut(app, JournalStep.Save(Uri.fromFile(to), kept = kept.path)) }

    @Test
    fun `one that did not open goes out with what belongs to it, and no other file does`() {
        val folder = tmp.newFolder("kept")
        fun file(name: String) = File(folder, name).apply { writeBytes(name.toByteArray()) }
        val shut = file("goose_biohack.sqlite-shut-v7-1800000000000.sqlite")
        val its = file("${shut.name}-wal")
        file("goose_biohack.sqlite-pre-v6-1700000000000.sqlite")
        val chosen = tmp.newFile("chosen.zip")
        document(chosen)

        assertEquals(JournalOutcome.Said("Saved.", isProblem = false), save(shut, chosen))

        ZipFile(chosen).use { zip ->
            assertEquals(listOf(shut.name, its.name), zip.entries().asSequence().map { it.name }.toList())
            for (file in listOf(shut, its)) assertArrayEquals(file.readBytes(), zip.getInputStream(zip.getEntry(file.name)).use { it.readBytes() })
        }
        assertEquals("nothing left the phone", 3, folder.list()!!.size)
    }

    @Test
    fun `one that cannot be read leaves the chosen file as it was`() {
        val chosen = tmp.newFile("chosen.zip").apply { writeText("mine") }
        val empty = tmp.newFile("goose_biohack.sqlite-pre-v6-1700000000000.sqlite")
        val said = save(empty, chosen) as JournalOutcome.Said
        assertEquals("Not saved. The file you chose was not changed.", said.text)
        assertEquals(true, said.isProblem)
        assertEquals("mine", chosen.readText())
    }

    /** The core deletes a journal first and what SQLite kept beside it after that, and a stop in between leaves the second alone. */
    @Test
    fun `what is left beside a deleted journal is never saved for one`() {
        val chosen = tmp.newFile("chosen.zip").apply { writeText("mine") }
        val folder = tmp.newFolder("kept")
        File(folder, "goose_biohack.sqlite-shut-v7-1800000000000.sqlite-wal").writeText("records")
        val said = save(File(folder, "goose_biohack.sqlite-shut-v7-1800000000000.sqlite"), chosen) as JournalOutcome.Said
        assertEquals(true, said.isProblem)
        assertEquals("nothing says that it is still on the phone", false, said.text.contains("Not saved."))
        assertEquals("mine", chosen.readText())
    }

    /** A restore that ends after the core was asked and before the file is read. */
    @Test
    fun `a journal that took the place of the one that was asked for is not saved`() {
        val inUse = File(CoreBiohack.defaultDbPath(app)).apply { parentFile!!.mkdirs(); writeText("the journal") }
        val restored = File(inUse.path + ".restored").apply { writeText("from a backup") }
        val chosen = tmp.newFile("chosen.zip").apply { writeText("mine") }
        CoreBiohack.callSeam = { _, _ ->
            files(listOf(inUse.path)).also { Files.move(restored.toPath(), inUse.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        }
        val said = runBlocking { BiohackStoreProvider.wayOut(app, JournalStep.Save(Uri.fromFile(chosen))) } as JournalOutcome.Said
        assertEquals("from a backup", inUse.readText())
        assertEquals(true, said.isProblem)
        assertEquals("nothing says that it is still on the phone", false, said.text.contains("Not saved."))
        assertEquals("mine", chosen.readText())
    }

    /** Its 30 days end between the first reading and the second, when the document is open already. */
    @Test
    fun `one that is deleted while it goes out is there whole`() {
        // So large, and of such bytes, that the document is opened while the first of the two is read.
        val journal = kotlin.random.Random(1).nextBytes(100_000)
        val shut = File(tmp.newFolder("kept"), "goose_biohack.sqlite-shut-v7-1800000000000.sqlite").apply { writeBytes(journal) }
        val its = File(shut.path + "-wal").apply { writeText("records") }
        val chosen = tmp.newFile("chosen.zip").apply { writeText("mine") }
        document(chosen) { check(shut.delete() && its.delete()) }
        assertEquals(JournalOutcome.Said("Saved.", isProblem = false), save(shut, chosen))
        ZipFile(chosen).use { zip ->
            fun bytesOf(file: File) = zip.getInputStream(zip.getEntry(file.name)).use { it.readBytes() }
            assertArrayEquals(journal, bytesOf(shut))
            assertArrayEquals("records".toByteArray(), bytesOf(its))
        }
    }

    /** The core gives no list when a file of the journal is there and cannot be looked at (`JournalFile.toSave`): it may hold records. */
    @Test
    fun `without the core's list nothing is saved, and the page says so of the chosen file too`() {
        val shut = tmp.newFile("goose_biohack.sqlite-shut-v7-1800000000000.sqlite").apply { writeText("the journal") }
        val chosen = tmp.newFile("chosen.zip").apply { writeText("mine") }
        CoreBiohack.callSeam = { _, _ -> """{"error":"it could not look"}""" }
        val said = save(shut, chosen) as JournalOutcome.Said
        assertEquals(true, said.isProblem)
        assertEquals(true, said.text.endsWith("The file you chose was not changed."))
        assertEquals("mine", chosen.readText())
    }

    /** On real files, by the writer of all exports. */
    @Test
    fun `a save that fails takes no file away`() {
        fun on(file: File, read: () -> InputStream?, open: () -> java.io.OutputStream? = { file.outputStream() }) = ChosenDocument(
            File(tmp.root, "export-undo"), file.path, ExportTarget(read = read, open = open),
        )
        fun ChosenDocument.failsAfter(count: Int) = write<Unit> { out ->
            out.write(ByteArray(count))
            throw IOException("it failed")
        }

        val silent = tmp.newFile("silent.zip").apply { writeText("mine") } // its app says "end" at once
        assertThrows(IOException::class.java) { on(silent, read = { ByteArrayInputStream(ByteArray(0)) }).failsAfter(0) }
        assertEquals("mine", silent.readText())

        val empty = tmp.newFile("empty.zip")
        for (count in listOf(0, 10, 10_000)) {
            assertThrows(IOException::class.java) { on(empty, read = { empty.inputStream() }).failsAfter(count) }
            assertEquals("after $count bytes", listOf(true, 0L), listOf(empty.exists(), empty.length()))
        }

        var opened = 0
        val stuck = on(empty, read = { empty.inputStream() }, open = { if (opened++ == 0) empty.outputStream() else null })
        assertThrows("a part of the new file is still in it", EarlierDocumentLost::class.java) { stuck.failsAfter(10_000) }
    }
}
