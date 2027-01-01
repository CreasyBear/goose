package com.noop.data.export

import android.content.Context
import android.net.Uri
import com.noop.export.ContentSum
import com.noop.export.EARLIER_EXPORT_LOST
import com.noop.export.EarlierDocument
import com.noop.export.EarlierDocumentLost
import com.noop.export.syncToDisk
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32

/** What a page says of a failed export: [why], and that the user's file is as it was, or is not. */
internal fun exportFailed(why: String, failure: Throwable? = null): String = when (failure) {
    is EarlierDocumentLost -> "$EARLIER_EXPORT_LOST. Goose tries again each time it starts."
    is NoLastingReach -> "${why.trimEnd('.')}. The file you chose was not changed. Goose cannot write over a file there, so choose a new name."
    else -> "${why.trimEnd('.')}. The file you chose was not changed."
}

/**
 * The document that the user chose for an export. Every export is written through it, and nothing else writes to one: the backups, the
 * CSV files, the raw record, the motion sessions, the ECG strips and the files of a journal or a restore.
 *
 * Goose never deletes or empties a document that the user picked. Opening one for writing empties it, so it is opened when the first
 * [ExportUndoLog.BEGIN] bytes are there, or all of a shorter file. The content must be whole and checked before that, and an export that
 * fails earlier never touches the document. What stood in it is kept ([EarlierDocument]) until the new content is on the disk of the phone,
 * was read back and is the same. After any failure the document is as it was, also when it was empty. What was put back has to be on the
 * disk and is read again too. When it is not the same, the page says so, and the copy stays for the next start.
 *
 * A document in the app of a cloud service has no disk to ask. There, reading it back is all that can be done.
 *
 * A phone that dies while the content is copied leaves a part of it there. The next start puts that right ([ExportUndoLog]).
 */
internal class ChosenDocument(
    private val directory: File,
    private val read: () -> InputStream?,
    private val open: () -> OutputStream?,
    /** Null in a test that does not ask what the next start does. */
    private val undoLog: ExportUndoLog? = null,
) {
    constructor(context: Context, uri: Uri) : this(ExportUndoLog.root(context), uri.toString(), ExportTarget.of(context, uri))

    constructor(root: File, document: String, target: ExportTarget) : this(target, ExportUndoLog(root, document, target))

    private constructor(target: ExportTarget, log: ExportUndoLog) : this(log.folder, target.read, target.open, log)

    /** For content that is made here first: [content] gives all of it, and what to say once it is in the document. */
    suspend fun <T> make(content: suspend () -> Pair<ByteArray, T>): T {
        val (bytes, said) = content()
        write { it.write(bytes) }
        return said
    }

    /** The answer of [content]. One that is not [isWhole] says that the export failed, as an error does. */
    fun <T> write(isWhole: (T) -> Boolean = { true }, content: (OutputStream) -> T): T {
        val document = Writing()
        try {
            val answer = content(document)
            val isNew = isWhole(answer)
            if (isNew) {
                document.close()
                document.readBack()
            } else {
                document.undo()
            }
            undoLog?.settled(isNew)
            return answer
        } catch (lost: EarlierDocumentLost) {
            // What stood there is not back. The copy and its note stay, and the next start tries again.
            throw lost
        } catch (failure: Throwable) {
            try {
                document.undo()
            } catch (lost: EarlierDocumentLost) {
                lost.addSuppressed(failure)
                throw lost
            }
            undoLog?.settled(isNew = false)
            throw failure
        } finally {
            over(document)
        }
    }

    /**
     * The same, step by step, for an export that gets a receipt. By its receipt Goose may free what was exported, so [finish] is
     * stricter than [write], and the earlier file is kept until [close], when the receipt is written. Whoever takes the steps
     * ends with [close]. It undoes what was not finished.
     */
    inner class Steps : Closeable {
        private val document = Writing()
        private var isWhole = false
        private var isUndone = false

        /** Set when the earlier file could not be put back. The next start tries again. */
        var lost: EarlierDocumentLost? = null
            private set

        val content: OutputStream get() = document

        /** Throws unless the document is on the disk of the phone, holds all of [content], and the next start would leave it there. */
        fun finish() {
            if (!document.toDisk()) throw IOException("The phone could not write the file to its disk")
            document.close()
            document.readBack(mustBeNoted = true)
            isWhole = true
        }

        /** Puts the document back as it was, or throws [EarlierDocumentLost]. Asked again it says the same. */
        fun undo() {
            lost?.let { throw it }
            if (isUndone) return
            isWhole = false
            try {
                document.undo()
                isUndone = true
            } catch (failure: EarlierDocumentLost) {
                lost = failure
                throw failure
            }
        }

        override fun close() {
            try {
                if (!isWhole) runCatching { undo() }
                // The copy and the note of a file that is not back stay for the next start.
                if (isWhole || isUndone) undoLog?.settled(isWhole)
            } finally {
                over(document)
            }
        }
    }

    private fun over(document: Writing) {
        if (undoLog == null) document.earlier?.close() else undoLog.over()
    }

    private inner class Writing : OutputStream() {
        var earlier: EarlierDocument? = null
            private set
        private var target: OutputStream? = null
        private var isAskedFor = false

        /** How the new file begins. It is held back, so that the note has it before the document is opened. */
        private val begin = ByteArrayOutputStream()
        private val sum = CRC32()
        private var size = 0L

        /** Null until it was asked after the last byte. */
        private var isOnDisk: Boolean? = null

        /** Opens the document, once: after a try that failed, what stands in it is no longer what stood there. */
        private fun target(): OutputStream {
            target?.let { return it }
            if (isAskedFor) throw IOException("The document did not open")
            isAskedFor = true
            // With its note, while the document is still whole: from the next line on it is empty.
            val copy = { EarlierDocument.of(directory, read) }
            earlier = if (undoLog == null) copy() else undoLog.keep(begin.toByteArray(), copy)
            val opened = open() ?: throw IOException("The document did not open")
            target = opened
            begin.writeTo(opened)
            return opened
        }

        override fun write(byte: Int) {
            write(byteArrayOf(byte.toByte()), 0, 1)
        }

        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            if (count == 0) return
            sum.update(bytes, offset, count)
            size += count
            isOnDisk = null
            val held = if (target == null) minOf(count, ExportUndoLog.BEGIN - begin.size()) else 0
            begin.write(bytes, offset, held)
            if (count > held) target().write(bytes, offset + held, count - held)
        }

        override fun flush() {
            target?.flush()
        }

        /** All of the content was given. False where there is no disk to ask. Throws when the phone could not write it to its disk. */
        fun toDisk(): Boolean = isOnDisk ?: (size > 0L && target().syncToDisk()).also { isOnDisk = it }

        override fun close() {
            try {
                toDisk()
            } finally {
                target?.close()
            }
        }

        fun readBack(mustBeNoted: Boolean = false) {
            if (target == null) throw IOException("There was nothing to write")
            val isNoted = undoLog?.written(size, sum.value) ?: true
            if (mustBeNoted && !isNoted) throw IOException("The note of the export was not written")
            val back = ContentSum.of(read() ?: throw IOException("The document did not open"))
            if (back != ContentSum(size, sum.value)) throw IOException("The written file is not whole")
        }

        /** One that did not open for writing can have been emptied by the try, so it is looked at as well. Any other was never touched. */
        fun undo() {
            runCatching { target?.close() }
            earlier?.undo(open) { undoLog?.goesBack() }
        }
    }
}
