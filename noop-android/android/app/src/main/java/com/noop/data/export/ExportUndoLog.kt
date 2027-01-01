package com.noop.data.export

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.noop.core.CoreBackup
import com.noop.sample.inSample
import com.noop.export.ContentSum
import com.noop.export.EarlierDocument
import com.noop.export.putBack
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

/**
 * The user's document of an export, as it can be reached now or at a later start.
 *
 * There is none in the sample: no file of the user is read or written for it ([of] throws). There is no way to delete one here.
 */
internal class ExportTarget(
    val read: () -> InputStream?,
    val open: () -> OutputStream?,
    /** Asks to reach it after a restart of the phone as well, which ends every other permission. False when that is refused. */
    val keepReach: () -> Boolean = { true },
    val letGo: () -> Unit = {},
    /** What the app that has it says of its size, without opening it. Null when it does not say. */
    val size: () -> Long? = { null },
) {
    companion object {
        fun of(context: Context, uri: Uri): ExportTarget {
            if (inSample()) throw IOException(CoreBackup.EXPORT_IN_SAMPLE)
            val resolver = context.contentResolver
            val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            return ExportTarget(
                read = { resolver.openInputStream(uri) },
                open = { resolver.openOutputStream(uri, "wt") },
                keepReach = {
                    runCatching { resolver.takePersistableUriPermission(uri, both) }.isSuccess ||
                        resolver.persistedUriPermissions.any { it.isReadPermission && it.isWritePermission && holds(it.uri, uri) }
                },
                letGo = { resolver.releasePersistableUriPermission(uri, both) },
                size = {
                    runCatching {
                        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                            ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
                    }.getOrNull()
                },
            )
        }

        /** Whether [kept] is this document, or the folder that the user chose for the daily backup, with the document in it. */
        private fun holds(kept: Uri, uri: Uri): Boolean = kept == uri ||
            (DocumentsContract.isTreeUri(kept) && DocumentsContract.isTreeUri(uri) && kept.authority == uri.authority &&
                DocumentsContract.getTreeDocumentId(kept) == DocumentsContract.getTreeDocumentId(uri))
    }
}

/** There is a file in the chosen document, and after a restart of the phone Goose could not put it back there. */
internal class NoLastingReach : IOException("The document cannot be reached after a restart of the phone")

/**
 * What the next start needs to finish or undo an export that the phone cut short (`data-09`).
 *
 * [ChosenDocument] puts the earlier content back when an export fails. A phone that dies while the content is copied leaves a
 * part of it in the user's document and nobody to put anything back. So each export has a folder of its own under [root], with
 * the copy of what stood in the document and a note beside it: which document, how large the earlier content is and its sum, and how
 * the new file begins. Both are on the disk before the document is opened, because opening it empties it.
 *
 * [settle] reads them at the next start. A document that holds all of the new content is left alone. One that holds a part of it gets
 * the earlier content back, which is read again. If it was empty, it is empty again. One that holds anything else got a newer file from
 * another app in the meantime, and an old file never goes over a newer one, so that is left alone as well. The folder goes once that is
 * done, so a start that dies in the middle does it again. An export whose folder is still there has never been called done to the user.
 *
 * It is the only whole copy of a file of the user's then, so no number of tries and no time ends it.
 *
 * [root] is not in the cache: the system clears that when the phone is full, which is when an export is cut short.
 */
internal class ExportUndoLog(private val root: File, private val document: String, private val target: ExportTarget) {
    val folder = File(File(root, THIS_RUN), UUID.randomUUID().toString())
    private var note: Note? = null

    /**
     * Keeps what stands in the document ([copy] puts it in [folder]) and writes the note. [begins] is the first [BEGIN] bytes of the new
     * file, or all of a shorter one. Until it returns the document may not be opened for writing. When the copy or the note cannot be
     * written it throws, and the export fails with the document whole.
     */
    fun keep(begins: ByteArray, copy: () -> EarlierDocument): EarlierDocument = synchronized(ONE_AT_A_TIME) {
        if (!folder.mkdirs()) throw IOException("There is no place to keep the earlier file")
        RUNNING += document
        try {
            val earlier = copy()
            val kept = checkNotNull(copyIn(folder))
            toDisk(kept)
            // Then the copy is not what the user has there, and opening it would take that away.
            if (earlier.isEmpty && (target.size() ?: 0L) > 0L) throw IOException("There is something in the document, and it could not be read")
            if (!target.keepReach() && !earlier.isEmpty) throw NoLastingReach()
            // The next start takes the latest one first, so this one is later than the others, also when the clock was put back since.
            val madeAtMs = maxOf(System.currentTimeMillis(), 1L + (leftBefore().maxOfOrNull { (_, its) -> its.madeAtMs } ?: 0L))
            note = Note(document, ContentSum.of(kept.inputStream()), begins, madeAtMs = madeAtMs).also { it.write(folder) }
            earlier
        } catch (failure: Throwable) {
            over()
            forget(folder)
            if (leftBefore().isEmpty()) runCatching(target.letGo)
            throw failure
        }
    }

    /**
     * All of the new content was given to the document. A start that finds it whole leaves it there. False when that could not be
     * noted: the next start would then undo the export, which is no loss as long as nobody has called it done.
     */
    fun written(size: Long, sum: Long): Boolean = runCatching { checkNotNull(note).whole(ContentSum(size, sum)).write(folder) }.isSuccess

    /**
     * The earlier content is written into the document from now on. A start that finds it there does not know that it is on the disk, so it
     * writes it once more. On a full phone this cannot be noted, and the undo goes on all the same.
     */
    fun goesBack() {
        note?.let { runCatching { it.goingBack().write(folder) } }
    }

    /** The new content is in the document and was read back ([isNew]), or what stood there is in it again. */
    fun settled(isNew: Boolean) {
        synchronized(ONE_AT_A_TIME) {
            if (note == null) return
            // What an earlier export could not put back into this document must not come over the new file at the next start, so its folders go
            // first: while this one is there, that start knows of the new file. After an export that failed they still have to be put back, and
            // need the reach.
            if (isNew) leftBefore().forEach { (left, _) -> forget(left) }
            forget(folder)
            if (leftBefore().isEmpty()) runCatching(target.letGo)
            note = null
        }
    }

    /** The folders of earlier exports to this same document, of this run as well. */
    private fun leftBefore(): List<Pair<File, Note>> = exportsIn(root).filter { it.name != folder.name }.mapNotNull { left ->
        runCatching { Note.read(left) }.getOrNull()?.takeIf { it.document == document }?.let { left to it }
    }

    /** The export has ended, whatever came of it. A folder that is still there is for the next start. */
    fun over() {
        synchronized(ONE_AT_A_TIME) { RUNNING -= document }
    }

    /**
     * [begins] is null in a note of an earlier version, and [after] until all of the new content was written. [goesBack] once the earlier
     * content was being written into the document again.
     */
    private class Note(
        val document: String, val before: ContentSum, val begins: ByteArray?, val after: ContentSum? = null, val goesBack: Boolean = false,
        val madeAtMs: Long,
    ) {
        fun whole(sum: ContentSum) = Note(document, before, begins, sum, goesBack, madeAtMs)

        fun goingBack() = Note(document, before, begins, after = null, goesBack = true, madeAtMs)

        /** In one step: a phone that dies here has the note from before, or this one. */
        fun write(folder: File) {
            val json = JSONObject().put("document", document).put("madeAtMs", madeAtMs)
                .put("beforeSize", before.size).put("beforeCrc", before.crc).put("goesBack", goesBack)
            begins?.let { json.put("begins", Base64.getEncoder().encodeToString(it)) }
            after?.let { json.put("afterSize", it.size).put("afterCrc", it.crc) }
            val next = File(folder, "$NOTE.next")
            next.writeText(json.toString())
            toDisk(next)
            if (!next.renameTo(File(folder, NOTE))) throw IOException("The note of the export was not written")
            // The folder, the run, the root and the place it is in: on a first export all of them are new.
            generateSequence(folder) { it.parentFile }.take(4).forEach { toDisk(it) }
        }

        companion object {
            /** Null when there is none: the document was never opened, or all was done but to delete the folder. */
            fun read(folder: File): Note? {
                val json = JSONObject(File(folder, NOTE).takeIf { it.isFile }?.readText() ?: return null)
                fun sum(name: String) = if (json.has("${name}Size")) ContentSum(json.getLong("${name}Size"), json.getLong("${name}Crc")) else null
                return Note(
                    json.getString("document"),
                    // An earlier version left it out of the note of an empty document.
                    before = sum("before") ?: ContentSum(0, 0),
                    begins = if (json.has("begins")) Base64.getDecoder().decode(json.getString("begins")) else null,
                    after = sum("after"),
                    goesBack = json.optBoolean("goesBack"),
                    madeAtMs = json.getLong("madeAtMs"),
                )
            }
        }
    }

    companion object {
        private const val NOTE = "note.json"

        /** So many of the first bytes of a new file are in its note. */
        const val BEGIN = 4096

        /** The folders of this process are its own: what runs now is not what an earlier run left. */
        private val THIS_RUN = UUID.randomUUID().toString()
        private val ONE_AT_A_TIME = Any()
        private val RUNNING = mutableSetOf<String>()

        fun root(context: Context): File = File(context.noBackupFilesDir, "export-undo")

        fun settle(context: Context) {
            settle(root(context)) { ExportTarget.of(context, Uri.parse(it)) }
        }

        /**
         * Finishes or undoes every export that an earlier run left. One that fails is tried again at the next start.
         *
         * The newest first: where two runs were cut short on one document, the later one kept the part that the first had left,
         * and only the first kept the user's file. If the later one cannot be undone now, the first waits for it. If the document has a
         * file that is newer than what the later one kept, the first has nothing left to put back either.
         */
        fun settle(root: File, ownRun: String = THIS_RUN, target: (String) -> ExportTarget) {
            synchronized(ONE_AT_A_TIME) {
                val waits = RUNNING.toMutableSet()
                val newer = mutableSetOf<String>()
                val left = exportsIn(root).filter { it.parentFile?.name != ownRun }
                    .mapNotNull { folder ->
                        // A note that is there and cannot be read says nothing of the copy beside it, so both stay.
                        runCatching { folder to Note.read(folder) }
                            .onFailure { runCatching { android.util.Log.w("ExportUndoLog", "a note of an export cannot be read", it) } }.getOrNull()
                    }
                    .sortedByDescending { (_, note) -> note?.madeAtMs ?: 0L }
                for ((folder, note) in left) {
                    if (note == null || note.document in newer) {
                        forget(folder)
                        continue
                    }
                    if (note.document in waits) continue
                    try {
                        val document = target(note.document)
                        if (hasNewer(note, folder, document)) {
                            // The older folders first, as in [settled].
                            newer += note.document
                            left.filter { (other, its) -> other != folder && its?.document == note.document }.forEach { (other, _) -> forget(other) }
                        }
                        forget(folder)
                        if (left.none { (other, its) -> other.isDirectory && its?.document == note.document }) runCatching(document.letGo)
                    } catch (failure: Exception) {
                        runCatching { android.util.Log.w("ExportUndoLog", "an export that was cut short is not put right yet", failure) }
                        waits += note.document
                    }
                }
            }
        }

        /**
         * Whether the document has a file that is newer than the kept one: the whole new file, or one that another app put there since. If
         * not, it is as it was before that export, or this throws.
         */
        private fun hasNewer(note: Note, folder: File, document: ExportTarget): Boolean {
            fun content() = document.read() ?: throw IOException("The document did not open")
            val now = ContentSum.of(content())
            if (now == note.after) return true
            if (now == note.before && !note.goesBack) return false
            val kept = copyIn(folder)
            if (kept == null || ContentSum.of(kept.inputStream()) != note.before) throw IOException("The kept copy is not whole")
            // The document has what Goose left there: a part of the new file, or of the earlier one if an undo was cut short too.
            val isOurs = note.begins == null || isPartOf(note.begins.inputStream(), content(), upTo = BEGIN.toLong()) ||
                isPartOf(kept.inputStream(), content())
            if (!isOurs) return true
            runCatching { note.goingBack().write(folder) }
            putBack(kept, document.read, document.open)
            return false
        }

        /**
         * Whether [now] is as much of [given] as the phone got to its disk: a beginning of it. A stretch that did not get there before the
         * phone lost its power reads as zeros. Nothing after the first [upTo] bytes is looked at.
         */
        private fun isPartOf(given: InputStream, now: InputStream, upTo: Long = Long.MAX_VALUE): Boolean =
            given.buffered().use { all ->
                now.buffered().use { part ->
                    var at = 0L
                    while (at < upTo) {
                        val byte = part.read()
                        if (byte < 0) return true
                        val its = all.read()
                        if (its < 0 || (byte != its && byte != 0)) return false
                        at++
                    }
                    true
                }
            }

        private fun exportsIn(root: File): List<File> =
            root.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }.filter { it.isDirectory }

        /** The one file beside the note. */
        private fun copyIn(folder: File): File? = folder.listFiles().orEmpty().firstOrNull { !it.name.startsWith(NOTE) }

        /** The note first: a copy without one is nobody's, a note without its copy would be a promise that cannot be kept. */
        private fun forget(folder: File) {
            File(folder, NOTE).delete()
            folder.deleteRecursively()
            folder.parentFile?.delete()
        }

        private fun toDisk(file: File) {
            java.nio.channels.FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        }
    }
}
