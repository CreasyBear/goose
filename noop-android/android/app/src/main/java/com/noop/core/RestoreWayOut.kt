package com.noop.core

import android.content.Context
import android.net.Uri
import android.util.Log
import com.noop.data.export.ChosenDocument
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * The ways out of a restore that stopped half way, when the start of the app could not put it right (`data-17`). The start keeps
 * both stores closed then ([DoseArchive.resumeOrSetAside]), so none of these opens one: each leaves what the next start needs to
 * do it, and the page restarts the app. The words are the core's (Swift `RestoreHold`).
 */
internal object RestoreWayOut {
    private val _hold = MutableStateFlow<CoreBiohack.RestoreHoldWire?>(null)

    /** What the card was made from. */
    @Volatile
    private var found: DoseArchive.StoppedRestore? = null

    /** The card that stands in place of the app, or null: no restore keeps the stores closed, or the core has no words for it. */
    val hold: StateFlow<CoreBiohack.RestoreHoldWire?> = _hold

    /** Finds out what is on the phone. Without the core's words the page of the strap's store stands there instead. */
    suspend fun look(context: Context) = withContext(Dispatchers.IO) {
        _hold.value = runCatchingCancellable { DoseArchive.stoppedRestore(context).also { found = it }?.let { CoreBiohack.restoreHold(it) } }
            .onFailure { Log.w(TAG, "there is no card for the restore that stopped", it) }
            .getOrNull()
    }

    /** The next start puts both old stores back in place of the backup's. */
    suspend fun goBack(context: Context) = withContext(Dispatchers.IO) { DoseArchive.goBackAtNextStart(context) }

    /** The next start opens what is there, and can. Nothing is deleted ([DoseArchive.setAside]). When it throws, the card says what is there now. */
    suspend fun openAsItIs(context: Context) = withContext(Dispatchers.IO) {
        try {
            DoseArchive.setAside(context, System.currentTimeMillis(), isAskedWithoutNights = found?.opensWithoutNights == true)
        } catch (failure: Exception) {
            look(context)
            throw failure
        }
    }

    /** Every file of the restore and both live stores, byte for byte, in the one that the user chose. Null when all of it is there. */
    suspend fun saveFiles(context: Context, to: Uri): Exception? = withContext(Dispatchers.IO) {
        try {
            val files = DoseArchive.filesOfStoppedRestore(context)
            fun writeTo(out: OutputStream) = ZipOutputStream(out).use { zip ->
                for ((name, file) in files) {
                    zip.putNextEntry(ZipEntry(name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            ChosenDocument(context, to).write { document ->
                check(files.isNotEmpty()) { "there are no files" }
                // Read to the end once before the user's document is opened: a file that cannot be read must not empty it.
                writeTo(object : OutputStream() {
                    override fun write(byte: Int) = Unit
                    override fun write(bytes: ByteArray, offset: Int, count: Int) = Unit
                })
                writeTo(document)
            }
            null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "the files of the restore were not saved", failure)
            failure
        }
    }

    private const val TAG = "RestoreWayOut"
}
