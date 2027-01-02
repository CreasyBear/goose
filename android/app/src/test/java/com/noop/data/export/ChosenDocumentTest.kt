package com.noop.data.export

import com.noop.data.ExportPublicationDestination
import com.noop.data.ExportPublicationResult
import com.noop.data.ExportPublicationSeam
import com.noop.data.ExportReceipt
import com.noop.data.ExportReceiptSink
import com.noop.data.ExportSnapshotDescriptor
import com.noop.data.PruningStore
import com.noop.export.EarlierDocument
import com.noop.export.EarlierDocumentLost
import com.noop.ui.device.SafExportPublicationDestination
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** On real files: an export never deletes the chosen document, and never shortens what stood in it unless the new file is there whole. */
class ChosenDocumentTest {
    @get:Rule val temp = TemporaryFolder()

    private val earlier = ByteArray(200_000) { it.toByte() }
    private val export = ByteArray(100_000) { (it * 7).toByte() }

    private fun on(file: File, open: () -> OutputStream? = { file.outputStream() }) =
        ChosenDocument(temp.root, read = { file.inputStream() }, open = open)

    /** Takes every byte, and the phone cannot write them to its disk. What is read back comes from memory, so it looks whole. */
    private fun neverOnTheDisk(file: File): OutputStream = object : FileOutputStream(file) {
        override fun flush() = super.close()
    }

    /** As an app without a disk: it takes every byte, and there is nobody to ask. */
    private fun noDiskToAsk(file: File): OutputStream = FilterOutputStream(file.outputStream())

    /** The first time it opens, [write] stands between the export and the file. After that it is an ordinary file. */
    private fun faultyOnce(file: File, write: (OutputStream, ByteArray, Int, Int) -> Unit): () -> OutputStream? {
        var isFirst = true
        return {
            val real = file.outputStream()
            if (!isFirst) real else {
                isFirst = false
                object : FilterOutputStream(real) {
                    override fun write(bytes: ByteArray, offset: Int, count: Int) = write(real, bytes, offset, count)
                }
            }
        }
    }

    @Test fun aWholeExportTakesThePlaceOfTheEarlierFile() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        assertEquals("done", on(file).write { it.write(export); "done" })
        assertArrayEquals(export, file.readBytes())
        assertEquals("the copy of the earlier file is gone", listOf(file.name), temp.root.list()!!.toList())
    }

    @Test fun nothingIsOpenedBeforeThereIsContent() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        val document = on(file, open = { error("the document was opened") })
        assertThrows(IOException::class.java) { document.write<Unit> { throw IOException("no archive") } }
        assertEquals("failed", document.write({ it == "done" }) { "failed" })
        assertThrows(IOException::class.java) { runBlocking { document.make<Unit> { throw IOException("no nights") } } }
        assertArrayEquals(earlier, file.readBytes())
    }

    @Test fun anExportThatStopsHalfWayPutsTheEarlierFileBack() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        val stops = faultyOnce(file) { real, bytes, offset, count ->
            real.write(bytes, offset, count / 2)
            throw IOException("no space")
        }
        val failure = assertThrows(IOException::class.java) { on(file, stops).write { it.write(export) } }
        assertArrayEquals(earlier, file.readBytes())
        assertEquals("CSV export failed: no space. The file you chose was not changed.", exportFailed("CSV export failed: ${failure.message}", failure))
    }

    @Test fun aPartThatWasTakenWithoutAnErrorIsFoundWhenItIsReadBack() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        val drops = faultyOnce(file) { real, bytes, offset, count -> real.write(bytes, offset, count / 2) }
        assertThrows(IOException::class.java) { on(file, drops).write { it.write(export) } }
        assertArrayEquals(earlier, file.readBytes())
    }

    @Test fun anAnswerThatSaysItFailedAfterAPartWasWrittenPutsTheEarlierFileBack() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        assertEquals("failed", on(file).write({ it == "done" }) { it.write(export); "failed" })
        assertArrayEquals(earlier, file.readBytes())
    }

    /** The picker makes an empty one for a new name, and nobody can tell it from an empty file of the user's. */
    @Test fun anEmptyDocumentStaysAndIsEmptyAgain() {
        val made = temp.newFile()
        assertThrows(IOException::class.java) { on(made).write<Unit> { throw IOException("no archive") } }
        assertThrows(IOException::class.java) { runBlocking { on(made).make<Unit> { throw IOException("no nights") } } }
        assertThrows(IOException::class.java) { on(made).write<Unit> { it.write(export); throw IOException("no space") } }
        assertEquals(listOf(true, 0L), listOf(made.exists(), made.length()))
    }

    /** data-44. The earlier file is on the disk, and the only copy of it would go for a new one that is gone after a restart. */
    @Test fun aFileThatDoesNotReachTheDiskIsAFailedExport() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        var isFirst = true
        val open = { if (isFirst) neverOnTheDisk(file).also { isFirst = false } else file.outputStream() }
        val failure = assertThrows(IOException::class.java) { on(file, open).write { it.write(export) } }
        assertEquals("The phone could not write the file to its disk", failure.message)
        assertArrayEquals(earlier, file.readBytes())
    }

    /** It reads as if it were back. The copy stays until a start has written it to the disk. */
    @Test fun anEarlierFileThatIsBackOnlyInMemoryIsWrittenOnceMoreByTheNextStart() {
        val file = temp.newFile("card.zip").apply { writeBytes(earlier) }
        assertThrows(EarlierDocumentLost::class.java) {
            ChosenDocument(root, file.path, reach(file) { neverOnTheDisk(file) }).write { it.write(export) }
        }
        assertArrayEquals(earlier, file.readBytes())
        var opened = 0
        theNextStart { reach(file) { opened++; file.outputStream() } }
        assertEquals(1, opened)
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    @Test fun aDocumentOfAnAppWithoutADiskIsWrittenAndPutBackByWhatIsReadBack() {
        val file = temp.newFile("card.zip").apply { writeBytes(earlier) }
        fun document() = ChosenDocument(root, file.path, reach(file) { noDiskToAsk(file) })
        assertThrows(IOException::class.java) { document().write<Unit> { it.write(export); throw IOException("no space") } }
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
        document().write { it.write(export) }
        assertArrayEquals(export, file.readBytes())
        nothingIsLeft()
    }

    /** Its app says "end" at once, and that there is something in it. */
    @Test fun aDocumentThatSeemsEmptyAndIsNotIsNeverOpened() {
        val file = temp.newFile("card.zip").apply { writeBytes(earlier) }
        val silent = ExportTarget(read = { ByteArray(0).inputStream() }, open = { error("the document was opened") }, size = { file.length() })
        assertThrows(IOException::class.java) { ChosenDocument(root, file.path, silent).write { it.write(export) } }
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    /** The first time it is read it ends early. Opened, it would lose what was not copied. */
    @Test fun aDocumentThatIsNotReadToItsEndIsNeverOpened() {
        val file = temp.newFile("card.zip").apply { writeBytes(earlier) }
        var isFirst = true
        val read = { if (isFirst) earlier.copyOf(10).inputStream().also { isFirst = false } else file.inputStream() }
        val target = ExportTarget(read = read, open = { error("the document was opened") })
        assertThrows(IOException::class.java) { ChosenDocument(root, file.path, target).write { it.write(export) } }
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    @Test fun anEarlierFileThatCannotBePutBackIsSaid() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        var opened = 0
        val lost = assertThrows(EarlierDocumentLost::class.java) {
            on(file, open = { if (opened++ == 0) file.outputStream() else null }).write<Unit> { it.write(export); throw IOException("no space") }
        }
        assertEquals("Export failed, and the earlier file could not be put back. Goose tries again each time it starts.", exportFailed("CSV export failed", lost))
        assertTrue(lost.suppressed.any { it.message == "no space" })
    }

    /** The undo is written over the same faulty way as the export was. */
    @Test
    fun `an earlier file that came back in part is said to be lost, and the next start brings it back`() {
        val file = temp.newFile("card.zip").apply { writeBytes(earlier) }
        val dropsHalf = {
            object : FilterOutputStream(file.outputStream()) {
                override fun write(bytes: ByteArray, offset: Int, count: Int) = out.write(bytes, offset, count / 2)
            }
        }
        assertThrows(EarlierDocumentLost::class.java) { ChosenDocument(root, file.path, reach(file, dropsHalf)).write<Unit> { it.write(export) } }
        assertFalse(file.readBytes().contentEquals(earlier))
        theNextStart()
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    @Test
    fun `a document that a failed try to open has emptied gets its content back`() {
        val file = temp.newFile("card.zip").apply { writeBytes(earlier) }
        var isFirst = true
        val emptiesAndFails = {
            val real = file.outputStream()
            if (isFirst) { isFirst = false; real.close(); throw IOException("no space") }
            real
        }
        assertThrows(IOException::class.java) { ChosenDocument(root, file.path, reach(file, emptiesAndFails)).write<Unit> { it.write(export) } }
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    @Test
    fun `a document that does not open is not taken for a new one`() {
        val file = temp.newFile("card.zip").apply { writeBytes(earlier) }
        val dead = ChosenDocument(temp.root, read = { null }, open = { error("the document was opened") })
        assertThrows(IOException::class.java) { dead.write<Unit> { it.write(export) } }
        assertArrayEquals(earlier, file.readBytes())
    }

    @Test
    fun `a file that could not be put back after a restart of the phone is not written over`() {
        fun into(file: File) = ChosenDocument(root, file.path,
            ExportTarget({ file.inputStream() }, { file.outputStream() }, keepReach = { false }))
        val there = temp.newFile("there.zip").apply { writeText("an earlier backup") }
        val refused = assertThrows(NoLastingReach::class.java) { into(there).write<Unit> { it.write(export) } }
        assertEquals("an earlier backup", there.readText())
        assertEquals("CSV export failed. The file you chose was not changed. Goose cannot write over a file there, so choose a new name.",
            exportFailed("CSV export failed", refused))
        // There is nothing to lose in a new one.
        val fresh = temp.newFile("fresh.zip")
        into(fresh).write<Unit> { it.write(export) }
        assertTrue(fresh.readBytes().contentEquals(export))
    }

    @Test
    fun `the only whole copy of a file is kept until it is back, however long that takes`() {
        val file = temp.newFile("card.zip").apply { writeText("an earlier backup") }
        aDeathAfter(file, "a part".toByteArray(), all = "a part of a backup".toByteArray())
        repeat(30) { theNextStart { throw IOException("the card is not in the phone") } }
        theNextStart()
        assertEquals("an earlier backup", file.readText())
    }

    // What the next start does with an export that the phone cut short. A death is made by not going on: the note is on the disk,
    // the document holds what was written so far, and [settle] runs as another process would.

    private val root by lazy { File(temp.root, "export-undo") }

    private fun reach(file: File, open: () -> OutputStream? = { file.outputStream() }) =
        ExportTarget(read = { file.inputStream() }, open = open)

    /** [written] is what the document got of [all] of the new file. */
    private fun aDeathAfter(file: File, written: ByteArray, isAll: Boolean = false, all: ByteArray = export) {
        val log = ExportUndoLog(root, file.path, reach(file))
        log.keep(all.copyOf(minOf(all.size, ExportUndoLog.BEGIN))) { EarlierDocument.of(log.folder) { file.inputStream() } }
        file.writeBytes(written)
        if (isAll) log.written(written.size.toLong(), CRC32().apply { update(written) }.value)
        log.over()
    }

    private fun theNextStart(target: (String) -> ExportTarget = { reach(File(it)) }) = ExportUndoLog.settle(root, ownRun = "the next one", target = target)

    private fun nothingIsLeft() = assertEquals(emptyList<String>(), root.walk().filter { it.isFile }.map { it.name }.toList())

    @Test fun theNextStartPutsTheEarlierFileBack() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        aDeathAfter(file, export.copyOf(10))
        theNextStart()
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    @Test fun theNextStartTakesThePartOutOfADocumentThatWasEmptyAndLeavesTheDocument() {
        val file = temp.newFile()
        aDeathAfter(file, export.copyOf(10))
        theNextStart()
        assertEquals(listOf(true, 0L), listOf(file.exists(), file.length()))
        nothingIsLeft()
    }

    /** As the version before this one wrote it: without how the new file begins, and without a size for an empty document. */
    @Test fun aNoteOfAnEarlierVersionIsStillUndone() {
        for (before in listOf(earlier, ByteArray(0))) {
            val file = temp.newFile().apply { writeBytes(export.copyOf(10)) }
            val folder = File(root, "a run/an export").apply { mkdirs() }
            File(folder, "earlier-1.tmp").writeBytes(before)
            val note = org.json.JSONObject().put("document", file.path).put("madeAtMs", 1L)
            if (before.isNotEmpty()) note.put("beforeSize", before.size.toLong()).put("beforeCrc", CRC32().apply { update(before) }.value)
            File(folder, "note.json").writeText(note.toString())
            theNextStart()
            assertTrue(file.exists())
            assertArrayEquals(before, file.readBytes())
            nothingIsLeft()
        }
    }

    /** The phone lost its power: what had not reached the disk reads as zeros, in the new file or in the one that was being put back. */
    @Test fun aPartWithAStretchThatNeverReachedTheDiskIsStillGoosesOwn() {
        for (part in listOf(export.copyOf(6_000).apply { fill(0, 1_000, 5_000) }, earlier.copyOf(9_000).apply { fill(0, 3_000, 8_192) }, ByteArray(5_000))) {
            val file = temp.newFile().apply { writeBytes(earlier) }
            aDeathAfter(file, part)
            theNextStart()
            assertArrayEquals(earlier, file.readBytes())
            nothingIsLeft()
        }
    }

    /** The user saved something there with another app before Goose started again. An old file never goes over a newer one. */
    @Test fun aNewerFileOfAnotherAppIsLeftAlone() {
        for (newer in listOf("a newer file".toByteArray(), earlier + export, earlier.copyOf().apply { fill(1, 500, 600) })) for (deaths in 1..2) {
            val file = temp.newFile().apply { writeBytes(earlier) }
            repeat(deaths) { aDeathAfter(file, export.copyOf(5_000)) }
            file.writeBytes(newer)
            repeat(2) { theNextStart { reach(File(it), open = { error("the document was opened") }) } }
            assertArrayEquals(newer, file.readBytes())
            nothingIsLeft()
        }
    }

    /** The phone died after the note and before the document was opened. */
    @Test fun aDocumentThatWasNotOpenedYetIsNotOpenedByTheNextStart() {
        for (before in listOf(earlier, ByteArray(0))) {
            val file = temp.newFile().apply { writeBytes(before) }
            aDeathAfter(file, before)
            theNextStart { reach(File(it), open = { error("the document was opened") }) }
            assertArrayEquals(before, file.readBytes())
            nothingIsLeft()
        }
    }

    @Test fun theNextStartLeavesAFileThatIsThereWhole() {
        for (before in listOf(earlier, ByteArray(0))) {
            val file = temp.newFile().apply { writeBytes(before) }
            aDeathAfter(file, export, isAll = true)
            theNextStart()
            assertArrayEquals(export, file.readBytes())
            nothingIsLeft()
        }
    }

    @Test fun theCopyIsKeptUntilItIsBack() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        aDeathAfter(file, export.copyOf(10))
        theNextStart { reach(file, open = { throw IOException("no space") }) }
        theNextStart { throw SecurityException("no permission") }
        assertArrayEquals(export.copyOf(10), file.readBytes())
        theNextStart()
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    @Test fun twoDeathsOnOneDocumentStillBringTheUsersFileBack() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        aDeathAfter(file, export.copyOf(10))
        aDeathAfter(file, export.copyOf(20))
        theNextStart()
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    /** The first export cannot put the earlier file back, and the second one is whole. The first has nothing to put back then. */
    @Test fun aLaterWholeExportEndsWhatAnEarlierOneStillHadToPutBack() {
        for (diesBeforeItIsSettled in listOf(false, true)) {
            val file = temp.newFile().apply { writeBytes(earlier) }
            aDeathAfter(file, export.copyOf(10))
            if (diesBeforeItIsSettled) aDeathAfter(file, export, isAll = true)
            else ChosenDocument(root, file.path, reach(file)).write { it.write(export) }
            theNextStart()
            assertArrayEquals(export, file.readBytes())
            nothingIsLeft()
        }
    }

    @Test fun anExportOfThisRunIsNotTouched() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        aDeathAfter(file, export.copyOf(10))
        ExportUndoLog.settle(root) { reach(File(it)) }
        assertArrayEquals(export.copyOf(10), file.readBytes())
    }

    // An export with a receipt: the raw record by its seam, the motion session in `ImuSidecarTest`. Goose may free what has one.

    private val receipt = ExportReceipt(PruningStore.LINK_LEDGER, "link", "a".repeat(64), 1L, 1L, "export")

    /** Publishes [export] as the app does. [received] gets the receipts. */
    private fun publish(destination: ExportPublicationDestination, received: MutableList<ExportReceipt>) = runBlocking {
        ExportPublicationSeam.publish(
            tempFile = temp.newFile(),
            stageArchive = {
                it.write(export)
                "made" to ExportSnapshotDescriptor("export", 1L, "format", false, mapOf(PruningStore.LINK_LEDGER to listOf(receipt)))
            },
            destination = destination,
            receiptSinks = listOf(object : ExportReceiptSink {
                override val supportedStores = setOf(PruningStore.LINK_LEDGER)
                override fun recordExportReceipts(receipts: List<ExportReceipt>) = receipts.size.also { received += receipts }
            }),
        )
    }

    @Test fun theRawRecordTakesThePlaceOfTheEarlierFileAndLeavesNothingBehind() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        val received = mutableListOf<ExportReceipt>()
        SafExportPublicationDestination(ChosenDocument(root, file.path, reach(file))).use {
            assertTrue(publish(it, received) is ExportPublicationResult.Published)
        }
        assertArrayEquals(export, file.readBytes())
        assertEquals(listOf(receipt), received)
        nothingIsLeft()
    }

    /** The receipt is written and the phone dies before the export is closed. The data can be gone from Goose by the next start. */
    @Test fun aRawRecordWithItsReceiptIsNotUndoneByTheNextStart() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        val received = mutableListOf<ExportReceipt>()
        val target = reach(file)
        val log = ExportUndoLog(root, file.path, target)
        publish(SafExportPublicationDestination(ChosenDocument(log.folder, target.read, target.open, log)), received)
        assertEquals(1, received.size)
        log.over()
        theNextStart()
        assertArrayEquals(export, file.readBytes())
        nothingIsLeft()
    }

    @Test fun aRawRecordThatIsNotWholeOrNotOnTheDiskGetsNoReceipt() {
        // The second takes everything, and cannot be asked to write it to the disk.
        val faults = listOf<(OutputStream, ByteArray, Int, Int) -> Unit>(
            { real, bytes, offset, count -> real.write(bytes, offset, count / 2); throw IOException("no space") },
            { real, bytes, offset, count -> real.write(bytes, offset, count) },
        )
        for (fault in faults) for (before in listOf(earlier, ByteArray(0))) {
            val file = temp.newFile().apply { writeBytes(before) }
            val received = mutableListOf<ExportReceipt>()
            SafExportPublicationDestination(ChosenDocument(root, file.path, reach(file, faultyOnce(file, fault)))).use {
                assertTrue(publish(it, received) is ExportPublicationResult.Failed)
                it.undo() // Asked again, as the page does. It throws when the document is not as it was.
            }
            assertTrue(received.isEmpty())
            assertTrue(file.exists())
            assertArrayEquals(before, file.readBytes())
            nothingIsLeft()
        }
    }

    @Test fun aRawRecordThatTookTheEarlierFileWithItSaysSoAndTheNextStartBringsItBack() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        val first = faultyOnce(file) { _, _, _, _ -> throw IOException("no space") }
        var opened = 0
        val target = reach(file, open = { if (opened++ == 0) first() else null })
        val destination = SafExportPublicationDestination(ChosenDocument(root, file.path, target))
        destination.use { publish(it, mutableListOf()) }
        assertEquals("Export failed, and the earlier file could not be put back. Goose tries again each time it starts.", exportFailed("Export failed", destination.lost))
        theNextStart()
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    /** Nobody asked for the undo, and the export was never finished. */
    @Test fun anExportThatIsClosedInTheMiddleIsUndone() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        SafExportPublicationDestination(ChosenDocument(root, file.path, reach(file))).use { it.openTarget().outputStream.write(export) }
        assertArrayEquals(earlier, file.readBytes())
        nothingIsLeft()
    }

    @Test fun aWholeExportLeavesNothingBehind() {
        val file = temp.newFile().apply { writeBytes(earlier) }
        ChosenDocument(root, file.path, reach(file)).write { it.write(export) }
        assertArrayEquals(export, file.readBytes())
        nothingIsLeft()
    }
}
