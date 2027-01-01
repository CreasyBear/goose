package com.noop.biohack

import com.noop.domain.GooseSessionClocks
import android.content.Context
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.journalDidNotOpen
import com.noop.biohack.format.journalNotReadable
import com.noop.biohack.format.journalNotUpdatedYet
import com.noop.biohack.format.stepDidNotWork
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohackException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.sin

/**
 * The hand-over of `goose_biohack.sqlite` between Android's backup SQLite connections and the copy the Swift core
 * bundles (GRDB, every `biohack.*` op through `CoreBiohack`). File locks are per process, so neither library sees the
 * other's. With both open, the Swift connection's close deletes the `-wal` and `-shm` the Android connection still writes
 * to, and every later dose is lost when the process dies (sqlite.org, "How To Corrupt An SQLite Database File", 2.2).
 * So the two never have it open at once.
 *
 * Two sides. [kotlinSide]: any number of Kotlin uses together, each held for its whole duration. [swiftSide]: one Swift op
 * alone. It waits for every Kotlin use to end, closes every connection given to [register] (Android's SQLite checkpoints
 * and lets go of the file), runs the op, and lets go; a closed connection reopens on its next use. The lock is fair: a
 * waiting op holds back new Kotlin uses, and the Kotlin uses that waited behind an op go before the next op.
 *
 * Nesting. A Kotlin use inside a Kotlin use is allowed (the store calls itself). A Swift op inside a Kotlin use would wait
 * for itself, and a Kotlin use inside a Swift op would reopen the file under the op: both are refused at once, never
 * waited for, with [Misuse] when [strict] (debug builds) and [IllegalStateException] otherwise (every op's caller falls back).
 *
 * Both sides take a plain block, which cannot suspend, so the thread that takes a side is the one that lets it go.
 */
class BiohackFileGate(private val strict: Boolean = false) {
    /** A refused nesting, or a database access outside [kotlinSide], in a [strict] gate. */
    class Misuse(message: String) : AssertionError(message)

    private val lock = ReentrantReadWriteLock(true)
    /**
     * Tracks whether a Swift `SqliteBiohackStore` may currently be open in this process (`P1-2`).
     * Set inside [swiftSide]; cleared only after [com.noop.core.CoreRuntime.releaseBiohackStoreIfLoaded] returns.
     * Allows concurrent Kotlin readers to share the read lock when no Swift store is open!
     */
    @Volatile
    private var swiftStorePossiblyOpen: Boolean = false
    /**
     * The Kotlin connections open now, held strongly: one left open and then dropped by its owner stays here until it is
     * closed, so it can never slip out before the garbage collector has closed its file.
     */
    private val connections: MutableSet<AutoCloseable> = Collections.newSetFromMap(IdentityHashMap())

    /** How often another file was put in the journal's place ([anotherFile]). */
    @Volatile
    private var filesBefore: Int = 0

    /** Another file stands where the journal was, or may. Called on either side, by whoever put it there, so no other op runs meanwhile. */
    internal fun anotherFile() {
        if (!swiftSideHeldByCurrentThread) checkKotlinSideHeld()
        filesBefore += 1
    }

    /**
     * [connection] has just opened the file; it is closed before every Swift op until it [unregister]s. It must reopen by
     * itself on its next use, and closing it must not take this gate.
     */
    fun register(connection: AutoCloseable) {
        synchronized(connections) { connections.add(connection) }
    }

    /** [connection] has closed the file. */
    fun unregister(connection: AutoCloseable) {
        synchronized(connections) { connections.remove(connection) }
    }

    /** How many connections are registered now, for tests. */
    internal val registeredCount: Int get() = synchronized(connections) { connections.size }

    val kotlinSideHeldByCurrentThread: Boolean get() = lock.readHoldCount > 0
    val swiftSideHeldByCurrentThread: Boolean get() = lock.isWriteLockedByCurrentThread

    /** Whether any thread is waiting for either side now, for tests that must see a caller reach the gate. */
    internal val hasQueuedThreads: Boolean get() = lock.hasQueuedThreads()

    fun <T> kotlinSide(block: () -> T): T {
        enterKotlinSide()
        try {
            return block()
        } finally {
            exitKotlinSide()
        }
    }

    fun <T> swiftSide(block: () -> T): T {
        if (lock.readHoldCount > 0) refuse("A Swift op on the dose journal inside a Kotlin use of it would wait for itself.")
        if (lock.isWriteLockedByCurrentThread) refuse("A Swift op on the dose journal inside another Swift op.")
        val file = filesBefore
        lock.writeLock().lock()
        try {
            // It was meant for the file before, and waited here while a restore put another in its place. The door has not opened that
            // one yet. Not a [Misuse]: whoever sent it asks the door again.
            check(file == filesBefore) { "Another dose journal stands there now." }
            closeKotlinConnections()
            swiftStorePossiblyOpen = true
            return block()
        } finally {
            lock.writeLock().unlock()
        }
    }

    /** Enters the gate's Kotlin side for backup/read-only inspection; everyone else uses [kotlinSide]. */
    internal fun enterKotlinSide() {
        if (lock.isWriteLockedByCurrentThread) refuse("A Kotlin use of the dose journal inside a Swift op would reopen it under the op.")
        // P1-2: Take readLock FIRST so multiple Kotlin users always share the gate together!
        // Only if a Swift store may be open AND this is the outermost Kotlin entry, release readLock,
        // acquire writeLock, re-check the flag, release the Swift store (fail-closed), and downgrade to readLock.
        lock.readLock().lock()
        if (lock.readHoldCount == 1 && swiftStorePossiblyOpen) {
            lock.readLock().unlock()
            lock.writeLock().lock()
            try {
                if (swiftStorePossiblyOpen) {
                    com.noop.core.CoreRuntime.releaseBiohackStoreIfLoaded()
                    swiftStorePossiblyOpen = false
                }
                lock.readLock().lock()
            } finally {
                lock.writeLock().unlock()
            }
        }
    }

    internal fun exitKotlinSide() {
        lock.readLock().unlock()
    }

    /** Called where a Kotlin connection touches the file: in a [strict] gate, outside [kotlinSide] is a [Misuse]. */
    internal fun checkKotlinSideHeld() {
        if (strict && lock.readHoldCount == 0) throw Misuse("The dose journal was opened outside the gate's Kotlin side.")
    }

    private fun closeKotlinConnections() {
        val open = synchronized(connections) { connections.toList() }
        open.forEach { it.close() }
    }

    private fun refuse(why: String): Nothing = if (strict) throw Misuse(why) else throw IllegalStateException(why)

    companion object {
        /** The process's gate for `goose_biohack.sqlite`. */
        val journal = BiohackFileGate(strict = com.noop.BuildConfig.DEBUG)
    }
}

/**
 * Process-wide offline holder for the Swift-backed [CoreBiohackStore] (`CoreBiohack v6`) plus strictly
 * synthetic demo seeding (active ONLY in the `demo` build flavor when empty; zero personal data).
 *
 * Enforces explicit [BiohackStoreHandle] identity (`LIVE | SAMPLE | READ_ONLY`), closed-barrier
 * pre-recovery gating (never runs migrations before the startup barrier opens),
 * and fails closed whenever the native core is unavailable.
 */
object BiohackStoreProvider {
    /** Canonical SQLite database filename shared with Swift `CoreBiohack` (`goose_biohack.sqlite`). */
    const val DEFAULT_DB_NAME: String = "goose_biohack.sqlite"

    /** Shared SQLite `PRAGMA user_version` schema version, the same number as Swift `BiohackSchema.version`. */
    const val DB_VERSION: Int = 7

    private val _journalHold = kotlinx.coroutines.flow.MutableStateFlow<CoreBiohack.JournalHoldWire?>(null)
    private val _journalStart = kotlinx.coroutines.flow.MutableStateFlow(JournalStart.Asking)
    private val journalRestores = JournalRestoreSession { _journalHold.value }
    // Rotation can cancel delivery to the old page after the native decision. Keep its Open
    // button with the hold, including for a newer-schema hold that had no Try Again action.
    private val _restoredWhileShut = kotlinx.coroutines.flow.MutableStateFlow<CoreBiohack.JournalRestoreDone?>(null)
    internal val restoredWhileShut: kotlinx.coroutines.flow.StateFlow<CoreBiohack.JournalRestoreDone?> = _restoredWhileShut

    @Volatile private var replacingJournal = false

    /** What this start has found out about the dose journal. The app's gate reads it ([com.noop.ui.device.GooseArrivalGate]). */
    val journalStart: kotlinx.coroutines.flow.StateFlow<JournalStart> = _journalStart

    /** Why the dose journal does not open, in the core's words. Null while it is open, or nothing has asked for it yet. */
    val journalHold: kotlinx.coroutines.flow.StateFlow<CoreBiohack.JournalHoldWire?> = _journalHold

    @Volatile
    private var schemaEnsuredKey: String? = null

    @Volatile
    private var instance: CoreBiohackStore? = null

    /** Returns the explicit [BiohackStoreHandle] attached to [store], if handle-aware. */
    fun handleOf(store: BiohackStore): BiohackStoreHandle? =
        (store as? BiohackHandleAware)?.storeHandle

    /** True iff [store] carries an explicit `LIVE` [BiohackStoreHandle]. */
    fun isLiveStore(store: BiohackStore): Boolean =
        handleOf(store)?.isLive == true

    /** Owner [Context] for a `LIVE` [BiohackStoreHandle], or null for sample/in-memory stores. */
    fun liveOwnerContext(store: BiohackStore): Context? =
        handleOf(store)?.takeIf { it.isLive }?.ownerContext

    /** Returns a strictly read-only [CoreBiohackStore] handle (fails closed on any write attempt). */
    fun readOnly(
        context: Context,
        dbPath: String = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
        zoneId: ZoneId = GooseSessionClocks.current().zone,
    ): BiohackStore {
        val owner = context.applicationContext
        val admission = com.noop.NoopApplication.writerAdmissionOrNull(owner)
        if (admission != null) com.noop.core.CoreBiohack.wireAdmission(admission)
        check(com.noop.core.CoreBiohack.available) {
            "CoreBiohackStore unavailable: native core not loaded."
        }
        return CoreBiohackStore(
            BiohackStoreHandle(
                mode = BiohackStoreMode.READ_ONLY,
                dbPath = dbPath,
                zoneId = zoneId,
                generation = admission?.currentGeneration() ?: 1L,
                ownerContext = owner,
            ),
        )
    }

    /** Which readers have already said in the log that they met this hold, so each says it once. */
    private val toldAboutHold = Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /**
     * The one door to the journal: the store, or why it does not open. It never throws for a shut journal, on any thread.
     *
     * It is also what decides: the first call opens the journal, and what stopped that is kept in [journalHold], so the
     * app's own gate ([com.noop.ui.device.GooseArrivalGate]) shows the card instead of the app. A caller that comes while
     * the journal opens waits for that answer, and a later one hears the same without opening anything again.
     */
    fun door(context: Context): JournalDoor =
        if (isHeld(context)) JournalDoor.Held
        else try {
            JournalDoor.Open(get(context))
        } catch (shut: JournalShutException) {
            JournalDoor.Shut(shut.hold)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Either a restore has the journal now, and whoever asks next hears more. Or the core did not open it and has no words
            // for that: it is not there, or gives no answer.
            android.util.Log.w("BiohackStore", "nobody can say whether the dose journal opens", error)
            if ((error as? CoreBiohackException)?.notAdmitted != true) noAnswer()
            JournalDoor.Held
        }

    /** A journal-only replacement or a closed startup barrier temporarily blocks opening. */
    internal fun isHeld(context: Context): Boolean =
        replacingJournal || com.noop.NoopApplication.writerAdmissionOrNull(context.applicationContext)?.isStartupBarrierOpen == false

    /**
     * The store for a reader that goes on without the journal: null once [reader] has said in the log, once, that the
     * journal does not open. Null is the whole answer, so no reader can forget to ask.
     */
    fun openOrNull(context: Context, reader: String): BiohackStore? {
        val why = when (val door = door(context)) {
            is JournalDoor.Open -> return door.store
            is JournalDoor.Shut -> door.hold.title
            JournalDoor.Held -> "nobody can look at it"
        }
        if (toldAboutHold.add("$reader:$why")) {
            android.util.Log.i("BiohackStore", "$reader stopped: the dose journal does not open ($why)")
        }
        return null
    }

    /**
     * What [block] reads in the journal, or that this read failed, or that the journal does not open. [block] may run twice, so
     * it only reads.
     *
     * The answer is the door's at the moment of the read, and not the one from the start. A journal that opened once can stop
     * opening in the same run, after a backup let go of the file for one. So [block] runs once more after an error, on the store
     * that the door gives then.
     *
     * No error leaves here but a cancellation, and no error becomes a hold here. Only a file that does not open has one.
     */
    internal inline fun <T> read(context: Context, reader: String, block: (BiohackStore) -> T): JournalResult<T> {
        var failed: JournalResult<Nothing> = JournalResult.Shut
        for (time in 1..2) {
            val store = openOrNull(context, reader) ?: return JournalResult.Shut
            try {
                return JournalResult.Done(block(store))
            } catch (error: Exception) {
                failed = afterError(context, reader, error)
            }
        }
        return failed
    }

    /**
     * What [error] means for [user], a read or a write of the journal: it does not open now, and its card comes, or it is open and
     * this one thing failed. By then the file has been asked again ([askTheFileAgain]). A cancellation goes on.
     */
    internal fun afterError(context: Context, user: String, error: Exception): JournalResult<Nothing> {
        if (error is CancellationException) throw error
        android.util.Log.w("BiohackStore", "$user failed on the dose journal", error)
        return if (openOrNull(context, user) == null) JournalResult.Shut else JournalResult.Failed
    }

    /**
     * An op of the journal failed in the core. Whether the journal still opens is the file's answer and not the error's, so the
     * file is asked here, for every op whoever sent it ([CoreBiohack]). If it does not open, [journalHold] says why and the card
     * takes the app's place. If it opens, the failure belongs to that one read or write, and whoever sent it says so.
     */
    internal fun askTheFileAgain(op: String) {
        val app = com.noop.NoopApplication.instanceOrNull() ?: return
        if (com.noop.NoopApplication.writerAdmissionOrNull(app)?.isSampleMode == true) return
        synchronized(this) { schemaEnsuredKey = null }
        openOrNull(app, op)
    }

    /**
     * For the few callers that are already inside a `catch` and answer the wearer from its hold. On [JournalDoor.Held] there is no
     * hold to show, and no store either: one that could only read would read on, undecided, once the restore had let go of the file.
     */
    fun openOrShut(context: Context): BiohackStore = when (val door = door(context)) {
        is JournalDoor.Open -> door.store
        is JournalDoor.Shut -> throw JournalShutException(door.hold)
        JournalDoor.Held -> throw CoreBiohackException("A restore has the dose journal, or the core gives no answer.", notAdmitted = true)
    }

    /**
     * Why a backup is made without the doses, in the core's words, or null when it may copy the journal.
     *
     * The daily backup runs with no page open, so nobody may have opened the journal yet. It asks here before it touches the file. One
     * that is older than this version is not opened for a backup: its update is for the app, which makes and checks a copy first. Any
     * other one the door opens now, or says why it stays shut. Blocking, off the main thread.
     */
    internal fun leftOutOfBackup(context: Context): String? = when (val answer = doorWithoutUpgrade(context)) {
        null -> GooseFormatter.journalNotUpdatedYet
        is JournalDoor.Open -> null
        is JournalDoor.Shut -> GooseFormatter.journalDidNotOpen(answer.hold.title)
        JournalDoor.Held -> GooseFormatter.journalNotReadable
    }

    /**
     * A worker can start the application before any Activity. Both that startup and the
     * worker leave an older journal for the foreground gate (null, still Asking).
     * Use the provider's normal first-open lock so a swap cannot separate the age
     * check from opening the file. The archive itself runs outside this lock.
     */
    internal fun doorWithoutUpgrade(context: Context): JournalDoor? = synchronized(this) {
        if (isHeld(context)) return JournalDoor.Held
        // Preserve the specific hold after a failed upgrade.
        _journalHold.value?.let { if (!it.opensByItself) return JournalDoor.Shut(it) }
        val isOlder = try {
            CoreBiohack.journalIsOlder(CoreBiohack.defaultDbPath(context.applicationContext))
        } catch (failure: CoreBiohackException) {
            // Report a lock or damage to this caller without mounting the journal or
            // making a transient inspection failure stick to the foreground open.
            return failure.hold?.let { JournalDoor.Shut(it) } ?: JournalDoor.Held
        }
        if (isOlder) null else door(context)
    }

    /** The same once a copy of the open journal met a damaged place. The file is asked again, and it may still open. */
    internal fun leftOutAsDamaged(context: Context): String {
        synchronized(this) { schemaEnsuredKey = null }
        return leftOutOfBackup(context) ?: GooseFormatter.journalNotReadable
    }

    /**
     * Opens the journal if nothing has yet, so that [journalStart] and [journalHold] hold the answer before any page draws. It
     * never throws. Called at the start, off the main thread. False while a restore has the stores: ask again.
     *
     * Only [openJournal] says [JournalStart.Known], once the core has opened the file or said what stops it.
     */
    fun decide(context: Context): Boolean {
        door(context)
        return _journalStart.value != JournalStart.Asking
    }

    /** Nobody can find out, so there is no card to show and nothing to draw the app on. An opening that works later says so. */
    fun noAnswer() {
        _journalStart.value = JournalStart.NoAnswer
    }

    /** For a device test, which starts the app again in the same process: nothing is known about the journal any more. */
    @androidx.annotation.VisibleForTesting
    internal fun startOver() = synchronized(this) {
        instance?.close()
        instance = null
        schemaEnsuredKey = null
        _restoredWhileShut.value = null
        _journalHold.value = null
        _journalStart.value = JournalStart.Asking
    }

    private fun get(context: Context): BiohackStore {
        val owner = context.applicationContext
        val admission = com.noop.NoopApplication.writerAdmissionOrNull(owner)
        if (admission != null) com.noop.core.CoreBiohack.wireAdmission(admission)
        check(com.noop.core.CoreBiohack.available) {
            "CoreBiohackStore unavailable: native core not loaded (failing closed)."
        }
        // It closed since the door looked: a restore has the journal now.
        if (admission != null && !admission.isStartupBarrierOpen) {
            throw CoreBiohackException("A restore has the dose journal.", notAdmitted = true)
        }
        val currentGen = admission?.currentGeneration() ?: 1L
        val dbPath = CoreBiohack.defaultDbPath(owner)
        // The one place that reads the phone's zone. A store keeps the zone it was made with, and a dose it stamps after a
        // flight would stand on the day of the place that was left, so the zone is part of what makes a store the right one.
        val zone = GooseSessionClocks.current().zone
        val key = journalKey(dbPath, currentGen)
        fun kept(): CoreBiohackStore? = instance?.takeIf {
            it.storeHandle.ownerContext === owner &&
                it.storeHandle.dbPath == dbPath &&
                it.storeHandle.generation == currentGen &&
                it.storeHandle.zoneId == zone &&
                it.storeHandle.isLive
        }
        // Only a store whose journal is known to open. Before that it is not handed out at all: whoever got one while another
        // reader was still opening the journal read a file that had yet to be updated, or one that does not open.
        kept()?.takeIf { schemaEnsuredKey == key }?.let { return it }

        return synchronized(this) {
            if (replacingJournal || admission?.isGenerationCurrent(currentGen) == false) {
                throw CoreBiohackException("A restore has the dose journal.", notAdmitted = true)
            }
            kept()?.takeIf { schemaEnsuredKey == key }?.let { return@synchronized it }
            // Shut stays shut until the wearer tries again, but one that ends by itself is asked again here.
            _journalHold.value?.let { if (!it.opensByItself) throw JournalShutException(it) }
            // Also in the sample mode of the user's own process: a reminder or a widget asks for the user's journal then too. Opening
            // it writes no row: what is in it, the user put there.
            openJournal(dbPath, zone, currentGen)
            kept() ?: CoreBiohackStore(
                BiohackStoreHandle(
                    mode = BiohackStoreMode.LIVE,
                    dbPath = dbPath,
                    zoneId = zone,
                    generation = currentGen,
                    ownerContext = owner,
                ),
            ).also { store ->
                instance?.close()
                instance = store
            }
        }
    }

    /**
     * Has the core open the journal, and update it, before anything reads it. What stops it is kept in [journalHold], so every
     * later caller hears the same, and is thrown as a [JournalShutException]. Only the wearer has the file asked [again].
     */
    private fun openJournal(dbPath: String, zone: ZoneId, generation: Long, again: Boolean = false) {
        val key = journalKey(dbPath, generation)
        synchronized(this) {
            if (replacingJournal) throw CoreBiohackException("A restore has the dose journal.", notAdmitted = true)
            if (schemaEnsuredKey == key) return
            // One that ends by itself is asked again, and stands until the file has answered: cleared before that, the card
            // would go and come back with every try. Any other stays until the wearer asks. Another reader may have found out
            // while this one waited for the lock.
            if (!again) _journalHold.value?.let { if (!it.opensByItself) throw JournalShutException(it) }
            try {
                val reading = GooseSessionClocks.current().capture(zone)
                CoreBiohack.ensureSchemaSync(
                    dbPath = dbPath,
                    zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, reading.instant),
                    nowEpochSec = reading.epochSec,
                    zoneId = zone.id,
                    expectedGeneration = generation,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Nobody has looked at the file, so there is nothing to say of it.
                if ((error as? CoreBiohackException)?.notAdmitted == true) throw error
                instance?.close()
                instance = null
                val hold = holdFor(error)
                _restoredWhileShut.value = null
                _journalHold.value = hold
                _journalStart.value = JournalStart.Known
                throw JournalShutException(hold, error)
            }
            schemaEnsuredKey = key
            _restoredWhileShut.value = null
            _journalHold.value = null
            _journalStart.value = JournalStart.Known
        }
    }

    private fun journalKey(dbPath: String, generation: Long) = "$dbPath@$generation"

    /**
     * The core's hold for [error]. When the core cannot be asked either, there are no words to show, and [error] goes on.
     *
     * An error without a hold is not the core's word about the file: the open may have worked, and only its answer was lost. So the
     * file is asked again by itself, and the card goes when it opens.
     */
    private fun holdFor(error: Exception): CoreBiohack.JournalHoldWire =
        (error as? CoreBiohackException)?.hold ?: try {
            kotlinx.coroutines.runBlocking { CoreBiohack.journalHold(error.message ?: error.javaClass.simpleName) }.copy(opensByItself = true)
        } catch (_: CoreBiohackException) {
            throw error
        }

    /**
     * One step on a way out of a journal that does not open ([JournalStep]). The journal's own store is never needed for it, and
     * only trying again opens one.
     */
    internal suspend fun wayOut(context: Context, step: JournalStep): JournalOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dbPath = CoreBiohack.defaultDbPath(app)
        val zone = GooseSessionClocks.current().zone
        val reading = GooseSessionClocks.current().capture(zone)
        val nowMs = reading.epochMs
        val zoneNow = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, reading.instant)
        fun writer() = checkNotNull(com.noop.NoopApplication.writerAdmissionOrNull(app))
        try {
            when (step) {
                JournalStep.Open -> {
                    openJournal(dbPath, zone, com.noop.NoopApplication.writerAdmissionOrNull(app)?.currentGeneration() ?: 1L, again = true)
                    BiohackMutationSignal.noteCommitted() // the pages, the widget and the reminder read it again
                    JournalOutcome.Opened
                }
                JournalStep.AskWhatToSave -> JournalOutcome.ToSave(CoreBiohack.journalFile(dbPath))
                is JournalStep.AskAboutKept -> JournalOutcome.ToSave(CoreBiohack.journalFile(step.kept))
                is JournalStep.Save -> saveJournal(app, step.to, File(step.kept ?: dbPath), isInUse = step.kept == null)
                is JournalStep.Check -> journalRestores.prepare(writer(), fromHold = true) {
                    check(_restoredWhileShut.value == null)
                    val copy = File.createTempFile("journal-backup-", ".noopbak", app.cacheDir)
                    try {
                        // A copy that was cut short goes to the core as it is. The core finds out why, a full phone among them.
                        com.noop.core.runCatchingCancellable {
                            com.noop.core.CoreBackup.openChosen(app, step.backup)?.use { input -> copy.outputStream().use { input.copyTo(it) } }
                        }
                        CoreBiohack.journalBackupCheck(dbPath, copy.absolutePath, zoneNow, nowMs)
                    } finally {
                        copy.delete()
                    }
                }
                is JournalStep.CheckKept -> journalRestores.prepare(writer(), fromHold = false) {
                    CoreBiohack.journalCopyCheck(dbPath, step.kept, zoneNow, nowMs)
                }
                is JournalStep.Restore -> journalRestores.restore(
                    writer(), step.checked,
                    afterReplacement = { if (step.checked.hold == null) settleAfterGoingBack(app) },
                    replace = { replaceJournal(app, dbPath, zoneNow, nowMs, step.checked) },
                )
                is JournalStep.Cancel -> journalRestores.cancel(writer(), step.checked) {
                    CoreBiohack.journalRestoreCancel(dbPath)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (shut: JournalShutException) {
            JournalOutcome.StillShut
        } catch (error: Exception) {
            val answer = error as? CoreBiohackException
            val notRestored = answer?.notRestored
            val hold = answer?.hold
            when {
                notRestored != null -> JournalOutcome.Said(notRestored, isProblem = true)
                // The core opened the restored journal, or tried to, and this is why it stays shut.
                hold != null -> {
                    if (step !is JournalStep.Restore) _journalHold.value = hold
                    JournalOutcome.StillShut
                }
                // The step failed, which says nothing about the file. What the card says of the journal stands.
                else -> {
                    android.util.Log.w("BiohackStore", "a step on the way out of a shut journal failed", error)
                    JournalOutcome.Said(GooseFormatter.stepDidNotWork, isProblem = true)
                }
            }
        }
    }

    /**
     * Both routes hold RESTORE. Keep the native startup barrier open for journalRestore's ordinary
     * ticket, but prevent the door from mounting the old file under the newly admitted generation.
     * The native call takes the Swift file gate itself. Never suspend with the provider monitor held.
     */
    private suspend fun replaceJournal(
        app: Context, dbPath: String, zone: com.noop.core.CoreGooseWire.ZoneRecord, nowMs: Long,
        checked: JournalOutcome.Offer,
    ): CoreBiohack.JournalRestoreDone {
        synchronized(this) {
            check(_journalHold.value === checked.hold)
            replacingJournal = true
            instance?.close()
            instance = null
            schemaEnsuredKey = null
        }
        return try {
            com.noop.core.CoreRead.open(app) // meals live in the other store, even when the journal is shut
            CoreBiohack.journalRestore(dbPath, zone, nowMs).also { done ->
                if (checked.hold != null) _restoredWhileShut.value = done
            }
        } catch (error: CoreBiohackException) {
            // An undecided restore leaves the earlier hold alone. A decided one may have a new hold.
            error.hold?.let { _journalHold.value = it }
            throw error
        } finally {
            synchronized(this) {
                try { com.noop.core.CoreCompoundPlaces.forget() }
                finally { replacingJournal = false }
            }
        }
    }

    // The held route keeps its card until the explicit Open. The kept route settles under
    // the same lease, after both locks have been released. CoreFood asks the door again.
    private fun settleAfterGoingBack(app: Context) {
        com.noop.core.runCatchingCancellable { com.noop.core.CoreFood.settleMealDoses(app, null) }
            .onFailure { android.util.Log.w("BiohackStore", "the doses of meals are not worked out yet; the next start does it", it) }
        BiohackMutationSignal.noteCommitted()
        com.noop.core.CoreReaderState.noteDoseJournalChanged()
    }

    /**
     * The files of [journal], byte for byte, in the one file that the system's save sheet made at [to]. Null when it is there whole.
     * [paths] are the core's: that journal first, then what belongs to it ([CoreBiohack.journalFile]).
     *
     * What the phone cannot tell counts as not whole: a list that the core could not give, a file that nobody could look at, and
     * another journal that took this one's place while the core was asked. All of that is found out before the first byte goes out.
     * Whenever it fails, the user's document is as it was ([com.noop.data.export.ChosenDocument]).
     */
    private suspend fun saveJournal(context: Context, to: android.net.Uri, journal: File, isInUse: Boolean): JournalOutcome.Said {
        val asked = standingAt(journal)
        val isStillThere = { asked != null && standingAt(journal) == asked }
        val list = com.noop.core.runCatchingCancellable { CoreBiohack.journalFile(journal.path) }
        try {
            com.noop.data.export.ChosenDocument(context, to).write { document ->
                val files = list.getOrThrow()
                // No op of the core writes to the journal in use meanwhile. Nobody has a kept one open, so no op has to wait for one.
                if (isInUse) {
                    BiohackFileGate.journal.kotlinSide { writeWhole(journal, files, isStillThere, document) }
                } else {
                    writeWhole(journal, files, isStillThere, document)
                }
            }
            return JournalOutcome.Said(list.getOrThrow().saved, isProblem = false)
        } catch (failure: Exception) {
            android.util.Log.w("BiohackStoreProvider", "The journal file was not saved", failure)
            // The core says "It is still on this phone", so that has to be true of the one that was asked for. Without a journal in use
            // it says that there is none yet.
            val notSaved = list.getOrNull()?.takeIf { isStillThere() || (isInUse && it.paths.isEmpty()) }?.notSaved
            val why = notSaved ?: GooseFormatter.stepDidNotWork
            return JournalOutcome.Said(com.noop.data.export.exportFailed(why, failure), isProblem = true)
        }
    }

    /**
     * Every byte of [journal], and of what belongs to it, as one zip. [list] is the core's: that journal first, then the rest.
     *
     * Each file is opened once and read twice. The first time is before [document] is opened, and has to come to the end of it. The
     * second time the same bytes go out. A restore is not kept out by the gate, and the core deletes a kept journal without asking. So
     * [isStillThere] is asked once all of them are open: from then on neither can change what is read.
     *
     * One that is damaged goes out as it is. That is what this way out is for, and nobody here says that it can be opened.
     */
    private fun writeWhole(
        journal: File, list: CoreBiohack.JournalFilesToSave, isStillThere: () -> Boolean, document: java.io.OutputStream,
    ) {
        check(list.has(journal)) { "the journal itself is not there" }
        val files = list.paths.map(::File)
        val sources = mutableListOf<java.io.FileInputStream>()
        try {
            files.mapTo(sources) { it.inputStream() }
            check(isStillThere()) { "another journal stands there now, or none" }
            val sizes = sources.map { it.channel.size() }
            check(sizes.first() > 0L) { "the journal is empty" }
            fun writeTo(out: java.io.OutputStream): List<Long> = java.util.zip.ZipOutputStream(out).use { zip ->
                files.indices.map { index ->
                    zip.putNextEntry(java.util.zip.ZipEntry(files[index].name))
                    sources[index].channel.position(0L)
                    val source = java.util.zip.CheckedInputStream(sources[index], java.util.zip.CRC32())
                    check(source.copyTo(zip) == sizes[index]) { "${files[index].name} was not read to its end" }
                    zip.closeEntry()
                    source.checksum.value
                }
            }
            // Without a copy on the phone, which would need room that a full one has not.
            val sums = writeTo(object : java.io.OutputStream() {
                override fun write(byte: Int) = Unit
                override fun write(bytes: ByteArray, offset: Int, count: Int) = Unit
            })
            check(writeTo(document) == sums) { "a file changed while it was saved" }
        } finally {
            sources.forEach { runCatching { it.close() } }
        }
    }

    /**
     * Which file stands there, by its number on the disk: every restore puts a new file in the place of the old one. Null when there is
     * none, or when the phone cannot tell. It is not opened for this, because closing it again would drop the locks that SQLite has on it.
     */
    private fun standingAt(file: File): Any? = runCatching {
        java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
    }.getOrNull()

    internal suspend fun saveDose(context: Context, dose: DoseEvent, editing: Boolean) = withContext(Dispatchers.IO) {
        check(com.noop.NoopApplication.writerAdmissionOrNull(context)?.isSampleMode != true) {
            "Live BiohackStore write blocked while Sample Mode is active."
        }
        val store = get(context)
        if (editing) store.updateDose(dose) else store.logDose(dose)
    }

    internal suspend fun deleteDose(context: Context, id: String, ticket: String, journalOnly: Boolean) =
        withContext(Dispatchers.IO) {
            check(com.noop.NoopApplication.writerAdmissionOrNull(context)?.isSampleMode != true) {
                "Live BiohackStore delete blocked while Sample Mode is active."
            }
            sayUnless(get(context).deleteDoseForUndo(id, ticket, journalOnly)) { "The dose could not be deleted." }
        }

    internal suspend fun <T> changeJournal(context: Context, change: (BiohackStore) -> T): T =
        withContext(Dispatchers.IO) {
            check(com.noop.NoopApplication.writerAdmissionOrNull(context)?.isSampleMode != true) {
                "Live BiohackStore mutation blocked while Sample Mode is active."
            }
            change(get(context))
        }

    /** [pending] also finishes what it finds, and that may be done twice: it is done again at every start until it holds. */
    internal suspend fun <T> readPendingRecovery(
        context: Context,
        pending: (BiohackStore, CoroutineDispatcher) -> List<T>,
    ): JournalResult<List<T>> =
        withContext(Dispatchers.IO) {
            val file = context.getDatabasePath(DEFAULT_DB_NAME)
            if (!file.isFile) return@withContext JournalResult.Done(emptyList())
            if (!com.noop.core.CoreBiohack.available) return@withContext JournalResult.Shut
            // A shut journal shows its own card, and the list is read again when the page is back.
            read(context, "the undos") { store ->
                if (store.hasPendingRecovery()) pending(store, Dispatchers.IO) else emptyList()
            }
        }

    /**
     * Drains any mounted [CoreBiohackStore] handle before [action] replaces the backing SQLite file.
     *
     * This object's lock first and the file gate second, as [openJournal] takes them. The other way round, a reader that opens
     * the journal while a restore replaces it waits for the restore, and the restore waits for the reader.
     */
    internal fun <T> replaceMountedDatabase(action: () -> T): T = synchronized(this) {
        BiohackFileGate.journal.kotlinSide {
            val mounted = instance
            instance = null
            mounted?.close()
            try {
                action()
            } finally {
                forgetTheFile()
            }
        }
    }

    /**
     * Another file stands where the journal was, or may stand there. What was found out about the one before says nothing about
     * it: not that it opens and is updated, not why it did not open, and not the places of its compounds. The next [door] opens it.
     *
     * The generation does not tell the two apart. A restore raises it when it begins, and a reader that asks before the swap
     * has then opened the old file under the new number.
     */
    private fun forgetTheFile() {
        BiohackFileGate.journal.anotherFile()
        schemaEnsuredKey = null
        _restoredWhileShut.value = null
        _journalHold.value = null
        com.noop.core.CoreCompoundPlaces.forget()
    }

}

/** The made-up person's stack, for a store in memory. Never written to a user's journal. */
internal fun seedDemoStack(store: BiohackStore) = listOf(
    StackCompound("magnesium_l_threonate", "Mg L-Threonate", 144.0, 6.0, "45m pre-bed"),
    StackCompound("l_theanine", "L-Theanine", 200.0, 1.2, "AM / pre-bed"),
    StackCompound("creatine", "Creatine", 5000.0, 3.0, "Post-session"),
    StackCompound("omega_3", "Omega-3 EPA/DHA", 2000.0, 12.0, "With meal"),
    StackCompound("caffeine", "Caffeine", 100.0, Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS, "Before 2 PM"),
).forEach(store::upsertStackCompound)

internal fun seedSyntheticBiohackDemo(
    store: BiohackStore,
    today: LocalDate,
    skipClockFilter: Boolean = false,
) {
    seedDemoStack(store)
    val demoDoseHasHappened: (Long) -> Boolean = { plannedEpochSec ->
        skipClockFilter || plannedEpochSec <= GooseSessionClocks.current().nowSec() - 300L
    }
        val zone = GooseSessionClocks.current().zone
        val nowSec = today.atTime(15, 0).atZone(zone).toEpochSecond()

        if (store.listTrials().isEmpty()) {
            // Active synthetic trial T-104 in ACTIVE_STACK
            var active = Nof1ProtocolEngine.createFrozenTrial(
                trialId = "T-104",
                hypothesisId = "H-104",
                hypothesisStatement = "144 mg Mg L-Threonate 45m pre-bed increases nocturnal HRV by >= 3 ms",
                competingHypothesis = "H0: Seasonal HRV trend or training deload accounts for shift",
                compound = "Mg L-Threonate",
                doseMg = 144.0,
                timingRule = "45 min pre-bed",
                primaryMetric = PrimaryMetric.HRV_MS,
                expectedDirection = EffectDirection.INCREASE,
                baselineDaysRequired = 7,
                activeDaysRequired = 14,
                washoutDays = 7,
                frozenAtEpochSec = nowSec - 16L * 86400L,
            )
            active = Nof1ProtocolEngine.beginBaselineGate(active, nowSec - 15L * 86400L)
            for (d in 15 downTo 9) {
                val date = today.minusDays(d.toLong()).toString()
                active = Nof1ProtocolEngine.recordObservation(
                    active,
                    DailyTrialObservation(date, 66.0 + sin(d.toDouble()) * 2.5, doseTaken = false),
                )
            }
            active = Nof1ProtocolEngine.startActiveStack(active, nowSec - 8L * 86400L)
            for (d in 8 downTo 1) {
                val date = today.minusDays(d.toLong()).toString()
                active = Nof1ProtocolEngine.recordObservation(
                    active,
                    DailyTrialObservation(date, 72.0 + sin(d.toDouble()) * 2.0, doseTaken = true),
                )
            }
            store.saveTrial(active)

            // Synthetic Evidence Ledger entries (CONFIRMED, NEGATIVE preserved, CONFOUNDED)
            store.saveEvidence(
                EvidenceEntry(
                    evidenceId = "E-101",
                    trialId = "T-101",
                    hypothesisId = "H-101",
                    compound = "Late Caffeine Cutoff (12 PM)",
                    doseMg = 100.0,
                    primaryMetric = PrimaryMetric.DEEP_SLEEP_MIN,
                    expectedDirection = EffectDirection.INCREASE,
                    verdict = ProtocolState.CONFIRMED,
                    effect = BlockBootstrapResult(
                        metric = PrimaryMetric.DEEP_SLEEP_MIN,
                        pointEstimate = 16.4,
                        ciLower95 = 9.2,
                        ciUpper95 = 23.1,
                        baselineMeanResidual = -1.0,
                        activeMeanResidual = 15.4,
                        baselineCount = 14,
                        activeCount = 14,
                        blockLengthDays = 3,
                        bootstrapIterations = 2000,
                        practicalThreshold = 10.0,
                    ),
                    adherencePct = 92.9,
                    confounderOverlapPct = 7.1,
                    observedConfounders = emptySet(),
                    washoutCleanDays = 7,
                    auditedAtEpochSec = nowSec - 45L * 86400L,
                    rationale = "Detrended effect +16.4 min (95% CI [+9.2, +23.1]) exceeded practical threshold.",
                ),
            )
            store.saveEvidence(
                EvidenceEntry(
                    evidenceId = "E-102",
                    trialId = "T-102",
                    hypothesisId = "H-102",
                    compound = "Tart Cherry Extract",
                    doseMg = 480.0,
                    primaryMetric = PrimaryMetric.HRV_MS,
                    expectedDirection = EffectDirection.INCREASE,
                    verdict = ProtocolState.NEGATIVE,
                    effect = BlockBootstrapResult(
                        metric = PrimaryMetric.HRV_MS,
                        pointEstimate = -0.8,
                        ciLower95 = -3.4,
                        ciUpper95 = 1.4,
                        baselineMeanResidual = 0.2,
                        activeMeanResidual = -0.6,
                        baselineCount = 14,
                        activeCount = 14,
                        blockLengthDays = 3,
                        bootstrapIterations = 2000,
                        practicalThreshold = 3.0,
                    ),
                    adherencePct = 100.0,
                    confounderOverlapPct = 0.0,
                    observedConfounders = emptySet(),
                    washoutCleanDays = 7,
                    auditedAtEpochSec = nowSec - 30L * 86400L,
                    rationale = "Preserved negative result: CI ruled out >= 3 ms HRV benefit.",
                ),
            )
            store.saveEvidence(
                EvidenceEntry(
                    evidenceId = "E-103",
                    trialId = "T-103",
                    hypothesisId = "H-103",
                    compound = "Glycine 3g",
                    doseMg = 3000.0,
                    primaryMetric = PrimaryMetric.RHR_BPM,
                    expectedDirection = EffectDirection.DECREASE,
                    verdict = ProtocolState.CONFOUNDED,
                    effect = BlockBootstrapResult(
                        metric = PrimaryMetric.RHR_BPM,
                        pointEstimate = 2.1,
                        ciLower95 = -0.5,
                        ciUpper95 = 4.6,
                        baselineMeanResidual = 0.0,
                        activeMeanResidual = 2.1,
                        baselineCount = 14,
                        activeCount = 14,
                        blockLengthDays = 3,
                        bootstrapIterations = 2000,
                        practicalThreshold = 1.5,
                    ),
                    adherencePct = 85.7,
                    confounderOverlapPct = 35.7,
                    observedConfounders = setOf(ConfounderType.LATE_MEAL, ConfounderType.ALCOHOL),
                    washoutCleanDays = 7,
                    auditedAtEpochSec = nowSec - 20L * 86400L,
                    rationale = "Confounder overlap 35.7% exceeded 25% cap (Late Meal, Alcohol).",
                ),
            )
        }

        if (store.listSailingSessions().isEmpty()) {
            val start = nowSec - 2 * 86400L
            val samples = (0 until 10800 step 10).map { offset ->
                val drift = (offset / 10800.0) * 14.0
                val inBurst = (offset % 1800) in 900..940
                val bpm = if (inBurst) 166.0 + (offset % 9) else 118.0 + drift + sin(offset / 120.0) * 4.0
                HrRrSample(start + offset, bpm)
            }
            val report = SailingTelemetryEngine.analyze(
                sessionId = "sail_demo_01",
                title = "Harbor Regatta Leg · Sample",
                hrSamples = samples,
                maxHr = 190,
                ambientTempC = 26.0,
                priorDailyLoads = List(20) { 145.0 },
            )
            val burstThresholdBpm = 190.0 * 0.80
            val preview = samples.chunked(15).map { chunk ->
                val chunkPeak = chunk.maxOf { it.bpm }
                if (chunkPeak >= burstThresholdBpm) chunkPeak else chunk.map { it.bpm }.average()
            }
            store.saveSailingSession(StoredSailingSession(report, preview))
        }

        if (store.listBiomarkerPanels().isEmpty()) {
            val syntheticCsv = """
                date,marker,value,unit,lab
                2026-05-12,ApoB,104,mg/dL,Baseline panel
                2026-05-12,hs-CRP,1.4,mg/L,Baseline panel
                2026-05-12,Ferritin,82,ng/mL,Baseline panel
                2026-05-12,Vitamin D,38,ng/mL,Baseline panel
                2026-05-12,Free Testosterone,132,pg/mL,Baseline panel
                2026-05-12,HbA1c,5.3,%,Baseline panel
                2026-05-12,Omega-3 Index,6.2,%,Baseline panel
                2026-05-12,AM Cortisol,15.8,ug/dL,Baseline panel
                2026-10-20,ApoB,76,mg/dL,Follow-up panel
                2026-10-20,hs-CRP,0.4,mg/L,Follow-up panel
                2026-10-20,Ferritin,114,ng/mL,Follow-up panel
                2026-10-20,Vitamin D,64,ng/mL,Follow-up panel
                2026-10-20,Free Testosterone,156,pg/mL,Follow-up panel
                2026-10-20,HbA1c,5.0,%,Follow-up panel
                2026-10-20,Omega-3 Index,9.4,%,Follow-up panel
                2026-10-20,AM Cortisol,13.2,ug/dL,Follow-up panel
            """.trimIndent()
            BiomarkerVault.parseCsv(syntheticCsv).forEach(store::saveBiomarkerPanel)
        }

        if (store.recentDoses(1).isEmpty() && store.listSchedules().isEmpty()) {
            // Strictly synthetic demo PK fixtures: 6-week Tirzepatide SC titration + today caffeine + yesterday ethanol.
            val scheduleStartSec = today.minusDays(42).atTime(8, 0).atZone(zone).toEpochSecond()
            val demoScheduleId = "sched_demo_tirzepatide_01"
            store.upsertSchedule(
                DoseSchedule(
                    id = demoScheduleId,
                    compoundId = "tirzepatide_sc",
                    startEpochSec = scheduleStartSec,
                    active = true,
                    steps = listOf(
                        TitrationStep(0, DoseQuantity(2.5, DoseUnit.MG), 168.0, 28, "2.5 mg weekly"),
                        TitrationStep(1, DoseQuantity(5.0, DoseUnit.MG), 168.0, 28, "5.0 mg weekly"),
                    ),
                    route = Route.SUBCUTANEOUS,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                ),
            )
            // 4 weekly doses at 2.5 mg (weeks 1-4) + 2 weekly doses at 5.0 mg (weeks 5-6)
            for (week in 0 until 6) {
                val doseMg = if (week < 4) 2.5 else 5.0
                val ts = today.minusDays((42 - week * 7).toLong()).atTime(8, 0).atZone(zone).toEpochSecond()
                store.logDose(
                    DoseEvent(
                        id = "demo_tirz_w${week + 1}",
                        compoundId = "tirzepatide_sc",
                        compoundName = "Tirzepatide (SC Weekly)",
                        doseMg = doseMg,
                        takenAtEpochSec = ts,
                        halfLifeHours = 120.0,
                        doseAmount = doseMg,
                        doseUnit = DoseUnit.MG,
                        route = Route.SUBCUTANEOUS,
                        formulation = Formulation.IMMEDIATE_RELEASE,
                        fedState = FedState.FASTED,
                        scheduleId = demoScheduleId,
                    ),
                )
            }
            // Today synthetic caffeine (08:30 120 mg + 13:30 80 mg)
            val caffeineAmAt = today.atTime(8, 30).atZone(zone).toEpochSecond()
            if (demoDoseHasHappened(caffeineAmAt)) store.logDose(
                DoseEvent(
                    id = "demo_caffeine_am",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 120.0,
                    takenAtEpochSec = caffeineAmAt,
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                    doseAmount = 120.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                ),
            )
            val caffeinePmAt = today.atTime(13, 30).atZone(zone).toEpochSecond()
            if (demoDoseHasHappened(caffeinePmAt)) store.logDose(
                DoseEvent(
                    id = "demo_caffeine_pm",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 80.0,
                    takenAtEpochSec = caffeinePmAt,
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                    doseAmount = 80.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                ),
            )
            // Yesterday evening synthetic ethanol (1 US standard drink = 14 g)
            store.logDose(
                DoseEvent(
                    id = "demo_ethanol_prev",
                    compoundId = "ethanol",
                    compoundName = "Ethanol (Alcohol)",
                    doseMg = 14_000.0,
                    takenAtEpochSec = today.minusDays(1).atTime(19, 30).atZone(zone).toEpochSecond(),
                    halfLifeHours = 0.0,
                    doseAmount = 14.0,
                    doseUnit = DoseUnit.G,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.FED,
                ),
            )
        }
    }
