package com.noop.data

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Test double: a real file-backed [ExportPublicationDestination] performing `flush()` + `FileDescriptor.sync()`
 * in [ExportPublicationTarget.commitDurable] before closing. The app publishes through the document picker; no
 * production code wrote to a plain file, so this destination lives with the tests that drive
 * [ExportPublicationSeam] and [com.noop.data.mg] exports against a real file.
 */
class FileExportPublicationDestination(
    private val file: File,
    private val onBeforeCommitDurable: (() -> Unit)? = null,
    private val onAfterCommitDurable: (() -> Unit)? = null,
    private val onBeforeClose: (() -> Unit)? = null,
) : ExportPublicationDestination {
    override fun openTarget(): ExportPublicationTarget {
        file.parentFile?.mkdirs()
        val fos = FileOutputStream(file)
        return object : ExportPublicationTarget {
            override val outputStream: OutputStream = fos

            override fun commitDurable() {
                onBeforeCommitDurable?.invoke()
                fos.flush()
                fos.fd.sync()
                onAfterCommitDurable?.invoke()
            }

            override fun close() {
                onBeforeClose?.invoke()
                fos.close()
            }
        }
    }

    override fun deletePartialOnFailure() {
        runCatching { file.delete() }
    }
}
