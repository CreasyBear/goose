package com.noop.biohack

import android.net.Uri
import com.noop.ProcessWriterAdmission
import com.noop.core.CoreBiohack
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Thrown by every use of the dose journal while it does not open. The message is the core's, for the wearer. */
class JournalShutException(val hold: CoreBiohack.JournalHoldWire, cause: Throwable? = null) : IllegalStateException(hold.message, cause)

/** The store was let go of while somebody still held it: the file was replaced, or the zone changed. The door has another one. */
internal class JournalLetGoException(message: String) : IllegalStateException(message)

/**
 * What came of one read or one write of the journal. Only the door says which ([BiohackStoreProvider.afterError]): it has asked the
 * file again after an error, and no caller takes one for a journal that does not open.
 */
sealed interface JournalResult<out T> {
    data class Done<out T>(val value: T) : JournalResult<T>

    /** The journal does not open, or a restore has it. Its card takes the app's place, so a page has nothing to say. */
    data object Shut : JournalResult<Nothing>

    /** The journal is open, and this one read or write failed. The page says so where it stands, and the rest goes on. */
    data object Failed : JournalResult<Nothing>

    /** For a reader that draws the same without it, whichever of the two it was. */
    fun orNull(): T? = when (this) {
        is Done -> value
        Shut, Failed -> null
    }
}

/**
 * What a start of the app knows about the dose journal ([BiohackStoreProvider.journalStart]). The app is drawn on [Known] and
 * on nothing else, so waiting too long, or giving up, can never pass for an answer.
 */
enum class JournalStart {
    /** Nobody has asked yet, or the start-up barrier is still closed. The canvas holds, and says that it opens the data. */
    Asking,

    /** It opens, or [BiohackStoreProvider.journalHold] says why it does not. */
    Known,

    /**
     * Nobody can find out until the next start: a restore failed and left both stores closed, or the core gives no answer. The
     * page of the strap's store stands in place of the app.
     */
    NoAnswer,
}

/**
 * The one door to the dose journal ([BiohackStoreProvider.door]): the store, or why there is none.
 *
 * Nobody reaches the store without meeting [Shut] and [Held] first, so no reader can forget them, and neither is thrown. The card
 * ([com.noop.ui.device.JournalHoldPage]) and the widget print the hold; everything else stops and says so in the log once
 * ([BiohackStoreProvider.openOrNull]).
 */
sealed interface JournalDoor {
    data class Open(val store: BiohackStore) : JournalDoor

    /** The words are the core's. While this stands, no read and no write of the journal happens at all. */
    data class Shut(val hold: CoreBiohack.JournalHoldWire) : JournalDoor

    /**
     * Nobody can look at the journal, so there are no words about it, and every read of it is refused. The start-up barrier is
     * closed (a restore has both stores, or one failed and they stay closed until the next start), or the core gives no answer.
     */
    data object Held : JournalDoor
}

/**
 * One step on a way out of a shut journal or on the Backup page. Both use the same native checked file.
 */
internal sealed interface JournalStep {
    /** Try again, and go on once a backup is restored. */
    data object Open : JournalStep
    data object AskWhatToSave : JournalStep

    /** The same about a kept journal, by its file. */
    data class AskAboutKept(val kept: String) : JournalStep

    /** [to] is the document that the system's save sheet made. [kept] is the file of a kept journal, and null is the one in use. */
    data class Save(val to: Uri, val kept: String? = null) : JournalStep

    /** Operations on the single staged candidate. Saving or reopening never needs that slot. */
    sealed interface Candidate : JournalStep

    /** [backup] is what the wearer picked. Nothing is replaced by it. */
    data class Check(val backup: Uri) : Candidate

    /** The same for a journal that Goose kept, by its file. The Backup page asks it, while the journal is open. */
    data class CheckKept(val kept: String) : Candidate

    /** A reply belongs to the exact question that was shown, even if a later check has identical wording. */
    data class Restore(val checked: JournalOutcome.Offer) : Candidate
    data class Cancel(val checked: JournalOutcome.Offer) : Candidate
}

/** What came of a [JournalStep]. Every word in it is the core's. */
internal sealed interface JournalOutcome {
    data object Opened : JournalOutcome

    /** [BiohackStoreProvider.journalHold] says why. */
    data object StillShut : JournalOutcome
    data class ToSave(val files: CoreBiohack.JournalFilesToSave) : JournalOutcome
    class Offer(
        val offer: CoreBiohack.JournalRestoreOffer,
        val generation: Long,
        val hold: CoreBiohack.JournalHoldWire?,
    ) : JournalOutcome
    data class Restored(val done: CoreBiohack.JournalRestoreDone) : JournalOutcome

    /** One line under the choices. */
    data class Said(val text: String, val isProblem: Boolean) : JournalOutcome
}

/**
 * Swift has one checked candidate beside the journal. A check discards its predecessor even when
 * the new check fails. Serialize access to that slot and never restore from a reconstructed dialog.
 * This lock is outside writer admission. A writer must never wait for a dialog operation.
 */
internal class JournalRestoreSession(private val hold: () -> CoreBiohack.JournalHoldWire?) {
    private val slot = Mutex()
    private var current: JournalOutcome.Offer? = null

    private suspend fun <T> exclusive(owner: ProcessWriterAdmission, block: suspend () -> T): T {
        check(!owner.hasActiveAdmissionLease(coroutineContext))
        return slot.withLock {
            coroutineContext.ensureActive()
            check(owner.isStartupBarrierOpen && !owner.isQuarantined && !owner.isSampleMode)
            block()
        }
    }

    suspend fun prepare(
        owner: ProcessWriterAdmission, fromHold: Boolean, checkFile: suspend () -> CoreBiohack.JournalRestoreOffer,
    ): JournalOutcome.Offer = exclusive(owner) {
        val generation = owner.currentGeneration()
        val before = hold()
        check(fromHold == (before != null))
        current = null
        val question = checkFile()
        check(owner.isGenerationCurrent(generation) && hold() === before)
        JournalOutcome.Offer(question, generation, before).also { current = it }
    }

    private fun claim(owner: ProcessWriterAdmission, checked: JournalOutcome.Offer) {
        check(current === checked && owner.isGenerationCurrent(checked.generation) && hold() === checked.hold)
        current = null
    }

    suspend fun cancel(owner: ProcessWriterAdmission, checked: JournalOutcome.Offer, discard: suspend () -> Unit) =
        exclusive(owner) {
            claim(owner, checked)
            discard()
            if (hold() != null) JournalOutcome.StillShut else JournalOutcome.Opened
        }

    suspend fun restore(
        owner: ProcessWriterAdmission, checked: JournalOutcome.Offer,
        afterReplacement: () -> Unit = {},
        replace: suspend () -> CoreBiohack.JournalRestoreDone,
    ): JournalOutcome.Restored = exclusive(owner) {
        check(owner.currentScopedRestoreToken() == null)
        claim(owner, checked)
        // Waiting is cancellable. Once admitted, finish the native decision and invalidate old handles
        // even if the page goes away. RESTORE itself persists the new generation before this body.
        val result = owner.admit(ProcessWriterAdmission.Kind.RESTORE, checked.generation) {
            withContext(NonCancellable) {
                check(owner.isStartupBarrierOpen && hold() === checked.hold)
                // Widget and reminder readers refuse to publish while this scope is active.
                // Its nextGeneration is the one RESTORE already reserved. There is no second bump.
                val scope = owner.beginScopedRestore("journal-restore:${java.util.UUID.randomUUID()}", checked.generation)
                val done = try {
                    check(owner.isGenerationCurrent(scope.nextGeneration))
                    replace()
                } finally {
                    owner.endScopedRestore(scope)
                }
                afterReplacement()
                JournalOutcome.Restored(done)
            }
        }
        check(result is ProcessWriterAdmission.AdmissionResult.Executed)
        result.value
    }
}
