package com.noop.export

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SyncFailedException
import java.util.zip.CRC32

internal const val EARLIER_EXPORT_LOST = "Export failed, and the earlier file could not be put back"

/** A failed export wrote over a file of the user's, and that could not be put back. */
internal class EarlierDocumentLost(cause: Throwable) : IOException(EARLIER_EXPORT_LOST, cause)

/** UI-facing projection of an export transaction outcome without exposing stream sync or undo storage details. */
internal sealed interface ExportState {
    data object Idle : ExportState
    data object Writing : ExportState
    data class Succeeded(val message: String) : ExportState
    data class RestoredPrevious(val message: String) : ExportState
    data class EarlierLost(val message: String = EARLIER_EXPORT_LOST) : ExportState
}

/**
 * Has the phone write what this document got to its disk, before the only other copy of it goes. False where there is no disk to ask,
 * as of a document in the app of a cloud service. It throws when the phone could not write it: what is read back then comes from memory,
 * and can be gone after a restart.
 */
internal fun OutputStream.syncToDisk(): Boolean {
    flush()
    val file = (this as? FileOutputStream)?.fd ?: return false
    try {
        file.sync()
        return true
    } catch (failure: SyncFailedException) {
        // It does not say why, so the phone is asked for the reason. This one is the answer of a pipe, and of a file that an app makes up.
        val why = runCatching { Os.fsync(file) }.exceptionOrNull() as? ErrnoException
        if (why != null && why.errno == OsConstants.EINVAL) return false
        throw IOException("The phone could not write the file to its disk", failure)
    }
}

/** How large a file is, and its sum: two with the same are taken for the same content. */
internal data class ContentSum(val size: Long, val crc: Long) {
    companion object {
        fun of(content: InputStream): ContentSum = content.use {
            val crc = CRC32()
            val buffer = ByteArray(1 shl 16)
            var size = 0L
            while (true) {
                val more = it.read(buffer)
                if (more < 0) break
                crc.update(buffer, 0, more)
                size += more
            }
            ContentSum(size, crc.value)
        }
    }
}

/**
 * Puts [copy] back into the user's document, now or at the next start. It is back only when the phone has written it to its disk, if it
 * can be asked, and the document was read again and is the same. Until then this throws, and the copy has to stay.
 */
internal fun putBack(copy: File, read: () -> InputStream?, open: () -> OutputStream?) {
    (open() ?: throw IOException("The document did not open")).use { out ->
        copy.inputStream().use { it.copyTo(out) }
        out.syncToDisk()
    }
    if (read()?.let { ContentSum.of(it) } != ContentSum.of(copy.inputStream())) throw IOException("The earlier file is not back whole")
}

/**
 * What stood in the document that the user chose for an export. A failed export puts it back as it was. One that was empty is empty
 * again, and stays: the picker makes an empty one for a new name, and nobody can tell that one from an empty file of the user's.
 */
internal class EarlierDocument private constructor(private val copy: File, private val read: () -> InputStream?) : Closeable {
    val isEmpty: Boolean get() = copy.length() == 0L

    /**
     * The document is looked at first, and one that is still the same is left alone. [goesBack] is told before any other is opened.
     * Throws [EarlierDocumentLost] while nobody has seen the earlier content back whole.
     */
    fun undo(open: () -> OutputStream?, goesBack: () -> Unit = {}) {
        val isStillThere = runCatching { read()?.let { ContentSum.of(it) } == ContentSum.of(copy.inputStream()) }.getOrDefault(false)
        if (isStillThere) return
        try {
            goesBack()
            putBack(copy, read, open)
        } catch (e: Exception) {
            throw EarlierDocumentLost(e)
        }
    }

    override fun close() {
        copy.delete()
    }

    companion object {
        /**
         * To be called before the document is opened for writing, because that empties it. One that does not open is not a new one: the
         * app that has it may have just died, and there can be a file in it.
         */
        fun of(directory: File, read: () -> InputStream?): EarlierDocument {
            val input = read() ?: throw IOException("The document did not open")
            val copy = File.createTempFile("earlier-", ".tmp", directory)
            try {
                input.use { from -> copy.outputStream().use { from.copyTo(it) } }
                // An app can end too early without an error, and what it left out would be gone once the document is opened.
                if (read()?.let { ContentSum.of(it) } != ContentSum.of(copy.inputStream())) throw IOException("The earlier file could not be copied")
            } catch (e: Throwable) {
                copy.delete()
                throw e
            }
            return EarlierDocument(copy, read)
        }
    }
}
