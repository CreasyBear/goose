package com.noop.notif

import android.util.AtomicFile
import com.noop.corebridge.WidgetsAdapter
import java.io.File
import java.io.FileNotFoundException

/**
 * One outstanding notification per install. Only a digest of its identity and delivery stage
 * leaves the live store. Each caller reopens the file, including a cold delete receiver.
 */
internal class UndoNoticeDelivery(noBackupFilesDir: File) {
    private val file = AtomicFile(File(noBackupFilesDir, "goose.notice-delivery"))

    internal class Identity(generation: Long, fingerprint: String) {
        val attempted = WidgetsAdapter.digest("attempt|$generation|$fingerprint")
        val dismissed = WidgetsAdapter.digest("dismiss|$generation|$fingerprint")
    }

    /** An attempt alone is never proof of display. Retry it unless its own delete arrived. */
    fun prepare(id: Identity): Boolean = synchronized(lock) {
        when (read()) {
            id.dismissed -> false
            id.attempted -> true
            else -> {
                write(id.attempted)
                true
            }
        }
    }

    fun dismiss(id: Identity, legacy: Boolean): Boolean = synchronized(lock) {
        val current = read()
        if (current == id.dismissed) return@synchronized true
        // A notice issued before this file existed can still be in the shade after an update.
        if (current != id.attempted && !(legacy && current == null)) return@synchronized false
        write(id.dismissed)
        true
    }

    /** Called only after the live owner has durably retired the corresponding delivery. */
    fun retire() = synchronized(lock) { file.delete() }

    private fun read(): String? = try {
        file.readFully().decodeToString()
    } catch (missing: FileNotFoundException) {
        if (file.baseFile.exists()) throw missing
        null
    }

    private fun write(digest: String) {
        val stream = file.startWrite()
        try {
            stream.write(digest.encodeToByteArray())
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Throwable) {
            file.failWrite(stream)
            throw failure
        }
        check(read() == digest)
    }

    private companion object {
        // AtomicFile requires callers to serialize accesses. Never call into live storage under this lock.
        val lock = Any()
    }
}
