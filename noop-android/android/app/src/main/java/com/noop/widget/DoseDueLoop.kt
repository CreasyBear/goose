package com.noop.widget

import com.noop.core.CoreBiohack
import com.noop.core.isInjected
import com.noop.domain.GooseSessionClocks
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.AlarmManagerCompat
import androidx.glance.appwidget.updateAll
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkerParameters
import androidx.work.await
import com.noop.LiveStartup
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.R
import com.noop.canAwaitLiveStartup
import com.noop.prefs.NoopPrefs
import com.noop.ui.device.Terms
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackJsonCodec
import com.noop.corebridge.WidgetsAdapter
import java.util.UUID
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.JournalShutException
import com.noop.biohack.journalNotWrittenWords
import com.noop.core.CorePk
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.runCatchingCancellable
import com.noop.data.DueReads
import com.noop.data.DueSource
import com.noop.notif.DoseDueActionReceiver
import com.noop.notif.DoseDueNotifier
import com.noop.notif.DoseNoticeReach
import com.noop.notif.UndoNoticeDelivery
import com.noop.sample.inSample
import com.noop.stability.WorkManagerAccess
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.biohack.DueTakeReceipt
import com.noop.biohack.ScheduledDoseCommitReceipt
import com.noop.biohack.ScheduledDoseConfirmation
import com.noop.biohack.WidgetTakeKey
import com.noop.biohack.WidgetTakeLookup
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.domain.LogicalDay
import com.noop.ui.today.DueRows
import com.noop.ui.today.nextInWords
import com.noop.ui.capture.resolveDefaultCaptureEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** A scheduled dose that is due today, under the slot key the in-app logger confirms it with. */
internal data class DueDose(
    val suggestion: PkScheduledDoseSuggestion,
    val spec: PkCompoundSpec?,
    val slotKey: String,
    /** Today's scheduled time; the reminder waits for it even when the interval has already elapsed. */
    val dueAtSec: Long,
    /** The core's phase when this was read; the loop reads again when it next changes. */
    val phase: CoreBiohack.DueSlotPhase,
    /** The slot already holds a dose, so another tap could only be deduplicated away. */
    val alreadyLogged: Boolean,
    /** When its reminder comes again, while it is put off. The dose is as due as any other, and only the reminder is quiet. */
    val snoozedUntilSec: Long? = null,
) {
    val name: String get() = formatConsumerCompoundName(suggestion.compoundId, suggestion.compoundName)

    /**
     * The dose as a card draws it, for its Taken to bring back: the slot, the compound, the amount in its unit, the route, the form and the
     * time it was due. The tap stores this dose, or nothing when the plan has another by then.
     */
    val drawn: String get() = with(suggestion) {
        listOf(slotKey, compoundId, quantity.amount, quantity.unit.name, route.name, formulation.name, dueAtSec).joinToString("|")
    }

    /** Amber and "Overdue" only once the core says so, so a reminder that lands on time says "Due". */
    val isOverdue: Boolean get() = phase == CoreBiohack.DueSlotPhase.OVERDUE
}

internal data class LowSupply(val compoundId: String, val name: String)

internal data class DoseDueState(
    val dayKey: String,
    val due: List<DueDose> = emptyList(),
    /** The soonest schedule that is not yet due, for the quiet state. */
    val next: PkScheduledDoseSuggestion? = null,
    /** When [next] comes due, for an absolute "Next 09:00" rather than a countdown that cannot refresh. */
    val nextAtSec: Long? = null,
    val lowSupply: List<LowSupply> = emptyList(),
    /** When the due set next changes on its own (an interval elapsing or today's time arriving). */
    val wakeAtSec: Long? = null,
) {
    /**
     * The one dose a single tap may log. Null when none or several are due, its compound is unknown, or its
     * slot is already confirmed: the honest floor opens the logger instead of guessing. Null for an injection, whose vial is
     * chosen in the app.
     */
    val takeable: DueDose? get() = due.singleOrNull()?.takeIf { it.spec != null && !it.alreadyLogged && !it.suggestion.route.isInjected }

    val remindersDue: List<DueDose> get() = due.filter {
        it.phase != CoreBiohack.DueSlotPhase.COMING_UP && !it.alreadyLogged && it.snoozedUntilSec == null
    }
}

internal sealed interface DoseTakeResult {
    data class Logged(val receipt: DueTakeReceipt, val atMs: Long, val name: String, val undo: UndoToken? = null) : DoseTakeResult
    /** Not the one dose that is due now: the plan was changed, another is due as well, or the card was old. */
    data object NotTakeable : DoseTakeResult
    data object AlreadyLogged : DoseTakeResult
    data object WriteFailed : DoseTakeResult
    /** The journal does not open. The widget and the reminder say so by themselves. */
    data object JournalShut : DoseTakeResult

    /** What the user is told when the tap stored nothing, on the widget and in the notice. It names no dose. */
    val whyNot: Int? get() = when (this) {
        is Logged, JournalShut -> null
        NotTakeable -> R.string.doses_n_out_of_date
        WriteFailed -> R.string.doses_n_not_saved
        AlreadyLogged -> R.string.doses_n_already_logged
    }
}

/** What the user is told when an Undo of a Taken from outside the app took nothing back: what, and why. It names no dose. */
internal val IntakeUndoResult?.whyNot: Pair<Int, Int>? get() = when (this) {
    null,
    is IntakeUndoResult.Undone,
    is IntakeUndoResult.Recovered,
    IntakeUndoResult.AlreadyUndone -> null
    IntakeUndoResult.WindowExpired -> R.string.doses_n_not_undone to R.string.doses_n_out_of_date
    IntakeUndoResult.NoRollbackBound -> R.string.doses_n_not_undone to R.string.doses_n_not_undone_text
    is IntakeUndoResult.Failed ->
        if (isChangedSince) R.string.doses_n_kept to R.string.doses_n_changed_since
        else R.string.doses_n_not_undone to R.string.doses_n_not_undone_text
}

/**
 * The dose-due loop's pure core: which scheduled dose is due, and the one write a widget or notification tap makes. Both
 * go through the in-app path, [DueReads] for "due" and the native Take for the write. The request receipt identifies
 * the exact operation even after a restart. The widget and the reminder name no vial, so a tap draws
 * from none.
 */
internal object DoseDueSlots {
    /** Process-wide: a tap's write and every reconcile run one at a time, so two passes never both read `notifiedSlots`. */
    val lock = Mutex()

    /** What is due now and what is next, from the core ([DueReads]). Throws when the core cannot answer. */
    suspend fun resolve(source: DueSource, store: BiohackStore, specs: List<PkCompoundSpec>, nowSec: Long, zone: ZoneId): DoseDueState {
        fun spec(id: String) = specs.firstOrNull { it.id.equals(id, ignoreCase = true) }
        val low = store.listInventory().filter { it.isLowSupply }.map { item ->
            LowSupply(item.compoundId, formatConsumerCompoundName(item.compoundId, spec(item.compoundId)?.name ?: item.compoundId))
        }
        val schedules = store.activeSchedules()
        val today = LogicalDay.of(Instant.ofEpochSecond(nowSec), zone)
        if (schedules.isEmpty()) return DoseDueState(today.toString(), lowSupply = low)
        fun suggestion(item: PkPendingScheduleItem) = DueRows.suggestion(item, schedules.firstOrNull { it.id == item.scheduleId }, zone)

        val day = DueReads.day(source, specs, nowSec)
        val due = day.items.map { item ->
            DueDose(
                suggestion = suggestion(item),
                spec = spec(item.compoundId),
                slotKey = item.slotKey,
                dueAtSec = item.scheduledEpochSec,
                phase = item.phase,
                alreadyLogged = false,
                snoozedUntilSec = day.snoozedUntil[item.slotKey],
            )
        }
        val next = DueReads.next(source, specs, nowSec, zone)
        // Nothing in the days asked: look again on the last of them.
        val wakeForNext = next?.scheduledEpochSec ?: DueReads.noon(today.plusDays(DueReads.NEXT_DAYS), zone)
        return DoseDueState(
            dayKey = day.dayIso,
            due = due,
            next = next?.let { suggestion(it).copy(dueLabel = nextInWords(it.scheduledEpochSec, nowSec), isDue = false) },
            nextAtSec = next?.scheduledEpochSec,
            lowSupply = low,
            // The core says when a phase next changes or a snooze ends, so the widget's word and the reminder follow it.
            wakeAtSec = listOfNotNull(day.counts.wakeAtEpochSec, wakeForNext).filter { it > nowSec }.minOrNull(),
        )
    }

    /**
     * Logs the one due dose when it is still the one of the card that was tapped ([DueDose.drawn]), or nothing. Read again under a
     * lock at the tap, so a double tap or a redelivered broadcast finds the slot no longer due, and a card from before a change of
     * the plan stores no other amount than it showed.
     * Routes through [writerAdmission] when supplied so Sample/Restore strictly exclude live widget writes (`2D`).
     */
    suspend fun take(
        source: DueSource,
        store: BiohackStore,
        specs: List<PkCompoundSpec>,
        drawn: String,
        nowSec: Long,
        zone: ZoneId,
        nowMs: Long = nowSec * 1_000L,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): DoseTakeResult = takeWithProvider(
        source = source,
        storeProvider = { store },
        specsProvider = { specs },
        drawn = drawn,
        nowSec = nowSec,
        zone = zone,
        nowMs = nowMs,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
    )

    /**
     * Admitted variant that resolves the [BiohackStore] handle INSIDE [writerAdmission] (`2D`) after
     * verifying submission-time generation, preventing writes against a pre-restore handle.
     */
    suspend fun takeWithProvider(
        source: DueSource,
        storeProvider: suspend () -> BiohackStore,
        specsProvider: (BiohackStore) -> List<PkCompoundSpec>,
        drawn: String,
        nowSec: Long,
        zone: ZoneId,
        nowMs: Long = nowSec * 1_000L,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
        commitMs: () -> Long = { nowMs },
    ): DoseTakeResult {
        // 2D: capture admission generation at submission BEFORE awaiting admissionMutex.
        val capturedGeneration = expectedGeneration ?: writerAdmission?.currentGeneration()
        val performTake: suspend () -> DoseTakeResult = {
            lock.withLock {
                val store = storeProvider()
                takeLocked(source, store, specsProvider(store), drawn, nowSec, zone, commitMs)
            }
        }
        if (writerAdmission == null) return performTake()
        return when (val admitted = writerAdmission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, capturedGeneration, block = performTake)) {
            is ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
            else -> DoseTakeResult.NotTakeable
        }
    }

    /** Caller holds the surface lock inside writer admission. The core checks the shown slot again at commit. */
    suspend fun takeLocked(
        source: DueSource, store: BiohackStore, specs: List<PkCompoundSpec>, drawn: String?,
        nowSec: Long, zone: ZoneId, commitMs: () -> Long,
        commit: (ScheduledDoseConfirmation, Long) -> DueTakeReceipt = { item, at -> store.takeDue(listOf(item), at) },
        accepts: (DueDose) -> Boolean = { it.drawn == drawn },
    ): DoseTakeResult {
        val state = resolve(source, store, specs, nowSec, zone)
        fun nothingStored(): DoseTakeResult =
            if (drawn != null && store.findDoseByExternalRef(drawn.substringBefore('|')) != null) DoseTakeResult.AlreadyLogged else DoseTakeResult.NotTakeable
        val dose = state.takeable?.takeIf(accepts) ?: return nothingStored()
        // No vial: neither surface names one, so nothing is drawn.
        val slot = checkNotNull(dose.suggestion.slot).drawnFrom(null)
        val takenAt = resolveDefaultCaptureEpochSec(LocalDate.parse(state.dayKey), Instant.ofEpochSecond(nowSec), zone)
        // Admission and slot validation may have waited. Storage and Undo share the commit instant.
        val committedAt = commitMs()
        val take = commit(slot.toConfirmation(takenAt, zone), committedAt)
        if (take.isEmpty) return nothingStored()
        return DoseTakeResult.Logged(take, committedAt, dose.name)
    }
}

/** Public buttons carry an opaque identity. A new publication after Undo must never revive an old Take. */
internal data class DoseOffer(val generation: Long, val publication: String, val fromNotice: Boolean) {
    fun matches(dose: DueDose): Boolean = publication.substringBeforeLast(':') == key(listOf(dose), generation)

    companion object {
        fun key(doses: List<DueDose>, generation: Long): String =
            WidgetsAdapter.digest(doses.joinToString("|") { it.slotKey }) + ":" +
                WidgetsAdapter.digest(doses.joinToString { "${it.drawn}|${it.suggestion.scheduleId}|${it.suggestion.stepIndex}|${it.name}" }) + ":" + generation
    }
}

internal data class UndoToken(val generation: Long, val operation: String, val atMs: Long, val fingerprint: String) {
    val wire: String get() = "$generation:$operation:$atMs:$fingerprint"

    companion object {
        fun issue(generation: Long, operation: String, atMs: Long, encoded: String) =
            UndoToken(generation, operation, atMs, WidgetsAdapter.digest("$generation:$operation:$atMs:$encoded"))

        fun parse(wire: String?): UndoToken? {
            val fields = wire?.split(':', limit = 4) ?: return null
            if (fields.size != 4 || fields[1].isBlank() || fields[3].length != 64) return null
            return UndoToken(fields[0].toLongOrNull() ?: return null, fields[1], fields[2].toLongOrNull() ?: return null, fields[3])
        }
    }
}

internal data class IssuedUndo(val token: UndoToken, val encoded: String, val name: String?)

/** A lookup pointer only. Neither the card nor this preference can establish that a dose was written. */
internal data class PendingTake(
    val offer: DoseOffer, val revision: Long, val atMs: Long, val previous: String,
) {
    val operation = offer.publication.substringAfterLast(':')
    val wire = listOf(offer.publication, offer.fromNotice, revision, atMs, previous).joinToString("|")
    val key = WidgetTakeKey("android-take:$operation", WidgetsAdapter.digest("live|$wire"), offer.generation, revision, atMs)

    companion object {
        fun parse(wire: String): PendingTake? {
            val parts = wire.split('|')
            val card = parts.first().split(':')
            if (parts.size != 5 || card.size != 4 || card[0].length != 64 || card[1].length != 64 ||
                card[3].length != 36 || parts[4].length != 64) return null
            val offer = DoseOffer(card[2].toLongOrNull() ?: return null, parts[0], parts[1].toBooleanStrictOrNull() ?: return null)
            return PendingTake(offer, parts[2].toLongOrNull() ?: return null, parts[3].toLongOrNull() ?: return null, parts[4])
                .takeIf { it.wire == wire && it.revision >= 0L }
        }
    }
}

internal data class DoseLoopPlan(val refreshWidget: Boolean, val wakeAtSec: Long?)

internal enum class ColdActionAdmission {
    Admitted,
    Sample,
    Refused,
    TimedOut,
}

/**
 * Single monotonic budget carried from broadcast receipt through cold-startup admission,
 * [ProcessWriterAdmission.admitWithin], and [DoseDueSlots.lock] acquisition so a contended writer
 * can never hold [android.content.BroadcastReceiver.PendingResult] past Android's 10 s deadline.
 */
internal class DoseActionDeadline(
    private val deadlineNanos: Long,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    fun remainingNanos(): Long = (deadlineNanos - clockNanos()).coerceAtLeast(0L)
    fun remainingMs(): Long = TimeUnit.NANOSECONDS.toMillis(remainingNanos())
    val isExpired: Boolean get() = remainingNanos() <= 0L

    companion object {
        fun fromBudgetMs(
            budgetMs: Long = DoseDueLoop.RECEIVER_ACTION_BUDGET_MS,
            clockNanos: () -> Long = System::nanoTime,
        ): DoseActionDeadline {
            val clampedMs = budgetMs.coerceIn(1L, DoseDueLoop.MAX_RECEIVER_ACTION_BUDGET_MS)
            return DoseActionDeadline(
                deadlineNanos = clockNanos() + TimeUnit.MILLISECONDS.toNanos(clampedMs),
                clockNanos = clockNanos,
            )
        }
    }
}

internal sealed interface DoseReceiverTakeOutcome {
    data class Finished(val result: DoseTakeResult) : DoseReceiverTakeOutcome
    /** Duplicate delivery of the exact offer whose Undo receipt is currently active. */
    data object AlreadyCommittedByOffer : DoseReceiverTakeOutcome
    /** Keyed commit is armed and completing durably after receiver budget expiry (no false failure, no replay). */
    data object CommitInProgress : DoseReceiverTakeOutcome
    /** Keyed commit outcome could not be confirmed due to a transient journal read error; pending pointer stays for keyed recovery. */
    data object VerificationNeeded : DoseReceiverTakeOutcome
    data object TimedOut : DoseReceiverTakeOutcome
    data object Refused : DoseReceiverTakeOutcome
    data object Sample : DoseReceiverTakeOutcome

    val whyNot: Int? get() = when (this) {
        is Finished -> result.whyNot
        AlreadyCommittedByOffer, CommitInProgress, VerificationNeeded, Sample -> null
        TimedOut, Refused -> R.string.doses_n_not_saved
    }
}

internal sealed interface DoseSnoozeResult {
    data class Snoozed(
        val slotKey: String,
        val untilEpochSec: Long,
        val wakeScheduled: Boolean = true,
        val fallbackScheduled: Boolean = false,
    ) : DoseSnoozeResult
    /** Duplicate delivery of the exact publication that already snoozed its slot. */
    data object AlreadySnoozed : DoseSnoozeResult
    /** Keyed snooze commit is armed and completing durably after receiver budget expiry. */
    data object CommitInProgress : DoseSnoozeResult
    data object OutOfDate : DoseSnoozeResult
    data object TimedOut : DoseSnoozeResult
    data object Refused : DoseSnoozeResult
    data object WriteFailed : DoseSnoozeResult
    data object Sample : DoseSnoozeResult

    val whyNot: Pair<Int, Int>? get() = when (this) {
        is Snoozed ->
            if (!wakeScheduled && !fallbackScheduled) {
                R.string.doses_n_snoozed_no_wake to R.string.doses_n_snoozed_no_wake_text
            } else {
                null
            }
        AlreadySnoozed, CommitInProgress, Sample -> null
        OutOfDate -> R.string.doses_n_not_snoozed to R.string.doses_n_out_of_date
        TimedOut, Refused, WriteFailed -> R.string.doses_n_not_snoozed to R.string.doses_n_not_snoozed_text
    }
}

internal sealed interface DoseReceiverUndoOutcome {
    data class Completed(val result: IntakeUndoResult, val activeToken: UndoToken?) : DoseReceiverUndoOutcome
    data object CommitInProgress : DoseReceiverUndoOutcome
    data class TimedOut(val activeToken: UndoToken?) : DoseReceiverUndoOutcome
    data class Refused(val activeToken: UndoToken?) : DoseReceiverUndoOutcome
    data object Sample : DoseReceiverUndoOutcome
}

/**
 * Whether a reconcile pass redraws the widget and when it wakes next. Nothing placed and reminders off means
 * nothing at all, and the loop only ever schedules one-time wakes, never periodic work. [nextDueAtSec] is the core's,
 * and the end of a snooze is in it. A placed widget showing Undo also wakes when that window closes, so the button
 * cannot outlive it.
 */
internal fun planDoseLoop(
    placedWidgets: Int,
    remindersOn: Boolean,
    nextDueAtSec: Long?,
    nowSec: Long,
    undoClosesAtSec: Long? = null,
): DoseLoopPlan {
    if (placedWidgets <= 0 && !remindersOn) return DoseLoopPlan(refreshWidget = false, wakeAtSec = null)
    val undoCloses = undoClosesAtSec.takeIf { placedWidgets > 0 }
    return DoseLoopPlan(placedWidgets > 0, listOfNotNull(nextDueAtSec, undoCloses).filter { it > nowSec }.minOrNull())
}

/** Low supplies not yet alerted, and the set to remember: one that recovers drops out, so its next crossing alerts again. */
internal fun lowSupplyCrossings(lowNow: Set<String>, alerted: Set<String>): Pair<Set<String>, Set<String>> = (lowNow - alerted) to lowNow

internal object DoseLoopPrefs {
    private const val FILE = "noop_dose_loop"
    /** Stored name kept from R5-04: it hides names on the widget and in the shade as well as on the lock screen. */
    private const val HIDE_NAMES = "hideNamesOnLockScreen"
    private const val REMINDERS = "reminders"
    private const val OFFER = "widgetOffer"
    private const val PENDING = "pendingTake"
    private const val DELIVERY = "undoNoticeOwed"
    private const val TOKEN = "receiptToken"
    private const val RECEIPT = "receipt"
    private const val RECEIPT_AT = "receiptAt"
    private const val RECEIPT_NAME = "receiptName"
    private const val NOTIFIED = "notifiedSlots"
    private const val LAST_SNOOZED = "lastSnoozedPublication"
    private const val LOW_ALERTED = "lowAlerted"
    private const val REWORD = "rewordShowing"
    private const val STALE_REASON = "staleReason"
    private const val STALE_AT_MS = "staleAtMs"
    /** Where the builds before kept the snoozes: by slot key, and before that one for every dose. The core has them now. */
    private const val OLD_SNOOZES = "snoozes"
    private const val OLDER_SNOOZE = "snoozeUntil"

    /** How long a home-screen or notification Taken can be undone; the app's own snackbar keeps its 5 s. */
    const val UNDO_WINDOW_MS = 15L * 60_000L

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** On by default: no compound name or amount on the widget, in the shade or on the lock screen. */
    fun hideCompoundNames(c: Context): Boolean = prefs(c).getBoolean(HIDE_NAMES, true)
    /** A change also marks the shade for re-wording, so a notice already showing loses (or gains) its names (D24). */
    @Synchronized fun setHideCompoundNames(c: Context, on: Boolean) {
        if (hideCompoundNames(c) != on) {
            val edit = prefs(c).edit().putBoolean(HIDE_NAMES, on).putBoolean(REWORD, true).remove(OFFER)
            if (on) edit.remove(RECEIPT_NAME)
            edit.apply()
        }
    }

    /** True once after the names setting changed: the next publish re-posts what is showing in its new words. */
    fun takeReword(c: Context): Boolean = prefs(c).getBoolean(REWORD, false).also { if (it) prefs(c).edit().remove(REWORD).apply() }

    /** The wearer's answer, or null before the first schedule asked it. Unset is off: nothing posts unasked. */
    fun remindersAnswer(c: Context): Boolean? = prefs(c).takeIf { it.contains(REMINDERS) }?.getBoolean(REMINDERS, false)
    fun reminders(c: Context): Boolean = remindersAnswer(c) ?: false
    @Synchronized fun setReminders(c: Context, on: Boolean) {
        val edit = prefs(c).edit().putBoolean(REMINDERS, on)
        if (!on && delivery(c) != null) {
            if (edit.remove(DELIVERY).commit()) retireNotice(c)
        } else edit.apply()
    }

    fun delivery(c: Context): String? = prefs(c).getString(DELIVERY, null)

    private fun retireNotice(c: Context) {
        runCatching { UndoNoticeDelivery(c.noBackupFilesDir).retire() }
    }

    /** A late acknowledgment or dismissal cannot retire a replacement. */
    @Synchronized fun finishDelivery(c: Context, wire: String) {
        if (delivery(c) == wire && prefs(c).edit().remove(DELIVERY).commit()) retireNotice(c)
    }

    /** Reopening the same card reuses its durable operation. A changed card retires it. */
    @Synchronized fun widgetOffer(c: Context, dose: DueDose?, generation: Long): DoseOffer? {
        if (DoseDueLoop.isSourceUnavailable(c) || generation != DoseDueLoop.currentGeneration(c)) return null
        val p = prefs(c)
        val previous = p.getString(OFFER, null)
        if (dose == null || hideCompoundNames(c)) {
            if (previous != null) p.edit().remove(OFFER).commit()
            return null
        }
        val key = DoseOffer.key(listOf(dose), generation)
        val id = previous?.takeIf { it.substringBeforeLast(':') == key && it.substringAfterLast(':').isNotBlank() } ?: "$key:${UUID.randomUUID()}"
        if (id != previous && !p.edit().putString(OFFER, id).commit()) {
            p.edit().remove(OFFER).apply()
            return null
        }
        return DoseOffer(generation, id, false)
    }

    fun current(c: Context, offer: DoseOffer): Boolean =
        !DoseDueLoop.isSourceUnavailable(c) && offer.generation == DoseDueLoop.currentGeneration(c) &&
            if (offer.fromNotice) reminders(c) && notifiedSlots(c) == offer.publication && DoseDueNotifier.reach(c) == DoseNoticeReach.Reaches
            else prefs(c).getString(OFFER, null) == offer.publication

    fun pending(c: Context): String? = prefs(c).getString(PENDING, null)

    fun hasPendingOffer(c: Context, offer: DoseOffer): Boolean =
        pending(c)?.let(PendingTake::parse)?.offer == offer

    internal fun previous(c: Context) = WidgetsAdapter.digest(prefs(c).getString(TOKEN, null).orEmpty())

    @Synchronized fun begin(c: Context, offer: DoseOffer, revision: Long, atMs: Long): PendingTake {
        check(pending(c) == null && current(c, offer) && !hideCompoundNames(c) && !DoseDueLoop.isSourceUnavailable(c))
        val pending = PendingTake(offer, revision, atMs, previous(c))
        check(PendingTake.parse(pending.wire) == pending && atMs >= 0L)
        check(prefs(c).edit().putString(PENDING, pending.wire).commit())
        return pending
    }

    @Synchronized fun discard(c: Context, wire: String, retire: Boolean) {
        if (pending(c) != wire) return
        val edit = prefs(c).edit().remove(PENDING)
        if (retire) edit.remove(OFFER).remove(NOTIFIED)
        edit.commit()
    }

    /** Publish and retire the pointer and both surfaces together, before another writer can run. */
    @Synchronized fun saveReceipt(
        c: Context, encoded: String, atMs: Long, name: String? = null,
        operation: String = UUID.randomUUID().toString(), generation: Long = DoseDueLoop.currentGeneration(c),
        expected: PendingTake? = null,
        commit: (android.content.SharedPreferences.Editor) -> Boolean = { it.commit() },
    ): UndoToken? {
        if (expected != null && (pending(c) != expected.wire || previous(c) != expected.previous ||
            expected.operation != operation || expected.atMs != atMs || expected.offer.generation != generation ||
            DoseDueLoop.currentGeneration(c) != generation || DoseDueLoop.isSourceUnavailable(c))) return null
        val p = prefs(c)
        val before = p.all
        val token = UndoToken.issue(generation, operation, atMs, encoded)
        val edit = p.edit().putString(RECEIPT, encoded).putLong(RECEIPT_AT, atMs)
            .putString(RECEIPT_NAME, name.takeUnless { hideCompoundNames(c) }).putString(TOKEN, token.wire)
            .putString(DELIVERY, token.wire.takeIf { expected?.offer?.fromNotice == true && reminders(c) })
            .remove(OFFER).remove(NOTIFIED).remove(PENDING).remove(LAST_SNOOZED)
        val saved = runCatchingCancellable { commit(edit) }.getOrDefault(false)
        // SharedPreferences updates its in-process view even on a failed disk commit.
        if (!saved && p.getString(TOKEN, null) == token.wire) {
            val restore = p.edit().remove(RECEIPT_AT)
            (before[RECEIPT_AT] as? Long)?.let { restore.putLong(RECEIPT_AT, it) }
            for (key in listOf(RECEIPT, RECEIPT_NAME, TOKEN, DELIVERY, OFFER, NOTIFIED, PENDING, LAST_SNOOZED)) {
                restore.putString(key, before[key] as? String)
            }
            restore.commit()
        }
        if (saved && before[DELIVERY] != null && before[DELIVERY] != delivery(c)) retireNotice(c)
        if (saved) DoseDueNotifier.clearDueDismissal(c)
        return token.takeIf { saved }
    }

    @Synchronized fun clearReceipt(c: Context, expected: UndoToken? = null) {
        val p = prefs(c)
        if (expected != null && p.getString(TOKEN, null) != expected.wire) return
        val owed = delivery(c) != null
        val cleared = p.edit().remove(RECEIPT).remove(RECEIPT_AT).remove(RECEIPT_NAME).remove(TOKEN).remove(DELIVERY).commit()
        if (cleared && owed) retireNotice(c)
    }

    @Synchronized fun issued(c: Context, nowMs: Long): IssuedUndo? {
        if (DoseDueLoop.isSourceUnavailable(c)) return null
        val p = prefs(c).all
        val token = UndoToken.parse(p[TOKEN] as? String) ?: return null
        val at = p[RECEIPT_AT] as? Long ?: return null
        if (token.generation != DoseDueLoop.currentGeneration(c) || token.atMs != at || at < 0L ||
            nowMs < at || nowMs - at >= UNDO_WINDOW_MS) return null
        val encoded = p[RECEIPT] as? String ?: return null
        if (token != UndoToken.issue(token.generation, token.operation, at, encoded)) return null
        return IssuedUndo(token, encoded, (p[RECEIPT_NAME] as? String).takeUnless { hideCompoundNames(c) })
    }

    /** True when [offer] already committed the currently active [IssuedUndo] receipt (idempotent duplicate delivery). */
    @Synchronized fun wasTakenByOffer(c: Context, offer: DoseOffer, nowMs: Long): Boolean {
        val active = issued(c, nowMs) ?: return false
        val op = offer.publication.substringAfterLast(':')
        return op.isNotBlank() && active.token.generation == offer.generation && active.token.operation == op
    }

    /** When each snooze of a build before was to end, by slot key. Null when there is nothing left of one. */
    fun oldSnoozes(c: Context): Map<String, Long>? {
        if (!prefs(c).contains(OLD_SNOOZES) && !prefs(c).contains(OLDER_SNOOZE)) return null
        return runCatching {
            val kept = JSONObject(prefs(c).getString(OLD_SNOOZES, null) ?: "{}")
            kept.keys().asSequence().associateWith { kept.getLong(it) }
        }.getOrDefault(emptyMap())
    }
    fun forgetOldSnoozes(c: Context) = prefs(c).edit().remove(OLD_SNOOZES).remove(OLDER_SNOOZE).apply()

    fun notifiedSlots(c: Context): String? = prefs(c).getString(NOTIFIED, null)
    @Synchronized fun setNotifiedSlots(c: Context, key: String?) {
        prefs(c).edit().putString(NOTIFIED, key).commit()
        if (key == null) DoseDueNotifier.clearDueDismissal(c)
    }

    /** Clears `notifiedSlots` without erasing an explicit user swipe-dismissal marker for the active slot set. */
    @Synchronized fun clearNotifiedSlotsOnly(c: Context) {
        if (prefs(c).contains(NOTIFIED)) {
            prefs(c).edit().remove(NOTIFIED).commit()
        }
    }

    /** Only the current publication owns the two buttons. Consumption survives a receiver restart. */
    @Synchronized fun consumeNotice(c: Context, revision: String): Boolean {
        if (revision != notifiedSlots(c)) return false
        return prefs(c).edit().remove(NOTIFIED).commit().also { removed ->
            if (removed) DoseDueNotifier.clearDueDismissal(c)
        }
    }

    @Synchronized fun wasSnoozed(c: Context, offer: DoseOffer): Boolean =
        !DoseDueLoop.isSourceUnavailable(c) && offer.generation == DoseDueLoop.currentGeneration(c) &&
            offer.publication.isNotBlank() && prefs(c).getString(LAST_SNOOZED, null) == offer.publication

    @Synchronized fun recordSnoozed(c: Context, publication: String): Boolean {
        if (publication != notifiedSlots(c)) return false
        return prefs(c).edit().remove(NOTIFIED).putString(LAST_SNOOZED, publication).commit().also { saved ->
            if (saved) DoseDueNotifier.clearDueDismissal(c)
        }
    }

    @Synchronized fun clearLastSnoozed(c: Context) {
        if (prefs(c).contains(LAST_SNOOZED)) prefs(c).edit().remove(LAST_SNOOZED).commit()
    }

    fun lowAlerted(c: Context): Set<String> = prefs(c).getStringSet(LOW_ALERTED, null).orEmpty().toSet()
    fun setLowAlerted(c: Context, ids: Set<String>) = prefs(c).edit().putStringSet(LOW_ALERTED, ids).apply()

    fun staleReason(c: Context): String? = prefs(c).getString(STALE_REASON, null)?.takeIf { it.isNotBlank() }
    fun staleAtMs(c: Context): Long = prefs(c).getLong(STALE_AT_MS, 0L)
    fun recordStale(c: Context, reason: String, atMs: Long) {
        prefs(c).edit().putString(STALE_REASON, reason).putLong(STALE_AT_MS, atMs).commit()
    }
    fun clearStale(c: Context) {
        if (prefs(c).contains(STALE_REASON) || prefs(c).contains(STALE_AT_MS)) {
            prefs(c).edit().remove(STALE_REASON).remove(STALE_AT_MS).apply()
        }
    }
}

internal sealed interface DoseReconcileOutcome {
    val isSuccess: Boolean get() = this is Succeeded || this is NoOp || this is JournalShut
    data object Succeeded : DoseReconcileOutcome
    data object NoOp : DoseReconcileOutcome
    /** The dose journal does not open, and the widget and the reminder say so. Only the wearer can go on, in the app. */
    data object JournalShut : DoseReconcileOutcome
    /** Cutover/restore lock or closed startup barrier is active: defer with masked unavailable state and retry after release. */
    data class DeferredStoreLocked(val reason: String) : DoseReconcileOutcome
    data class FailedWidgetEnumeration(val reason: String) : DoseReconcileOutcome
    data class FailedStateLoad(val reason: String) : DoseReconcileOutcome
    data class FailedWidgetUpdate(val reason: String) : DoseReconcileOutcome
    data class FailedAlarmSchedule(val reason: String) : DoseReconcileOutcome
}

/**
 * The loop's Android edge: reads the store, redraws the doses widget when one is placed, hands the state to
 * [DoseDueNotifier], and arms one wake for the next change. Call [requestReconcile] whenever doses or schedules
 * change; it is cheap and coalesces.
 */
internal object DoseDueLoop {
    private const val WORK = "noop.doseDue"
    internal const val WORK_WAKE_FALLBACK = "noop.doseDue.wakeFallback"

    /** How long before the journal is asked again with the app closed, when it was in use for a moment or could not be read. */
    internal const val JOURNAL_IN_USE_RETRY_MS = 15L * 60L * 1_000L
    /** Legacy cold-startup timeout constant retained for compatibility; receiver actions use [RECEIVER_ACTION_BUDGET_MS]. */
    internal const val COLD_ACTION_TIMEOUT_MS = 5_500L
    /** Total end-to-end monotonic receiver budget (startup + both locks + pre-arm checks), safely inside Android's 10 s ANR ceiling. */
    internal const val RECEIVER_ACTION_BUDGET_MS = 7_500L
    internal const val MAX_RECEIVER_ACTION_BUDGET_MS = 8_500L
    internal const val ENQUEUE_CONFIRM_TIMEOUT_MS = 2_000L
    private const val DETACH_ENQUEUE_CONFIRM_TIMEOUT_MS = 250L
    private const val DETACH_HANDOFF_GRACE_NS = 15_000_000L
    private const val WAKE_REQUEST = 4

    internal data class WakeHandoffResult(
        val fallbackAlarmArmed: Boolean,
        val workEnqueued: Boolean,
    ) {
        val hasDurableSuccessor: Boolean get() = fallbackAlarmArmed || workEnqueued
    }

    internal data class ColdStartupProbe(
        val startup: LiveStartup,
        val canWait: () -> Boolean = { true },
    )

    /** Test seam for cold-process admission timing in plain-Application Robolectric suites. */
    @Volatile internal var coldStartupProbeOverride: ((Context) -> ColdStartupProbe?)? = null
    /** Test seam for [ProcessWriterAdmission] contention in plain-Application Robolectric suites. */
    @Volatile internal var writerAdmissionOverride: ((Context) -> ProcessWriterAdmission?)? = null
    /** Test seam for deterministic [AlarmManager] rejection coverage in Robolectric suites. */
    @Volatile internal var wakeAlarmSchedulerOverride: ((Context, Long) -> Unit)? = null

    private val commitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightCommits = ConcurrentHashMap<String, InFlightCommit<*>>()

    private const val PHASE_WAITING_LOCKS = 0
    private const val PHASE_ARMED_ATTACHED = 1
    private const val PHASE_ARMED_DETACHED = 2
    private const val PHASE_COMPLETED_ATTACHED = 3
    private const val PHASE_CANCELLED_BEFORE_ARM = 4

    private class InFlightCommit<T>(
        val phase: AtomicInteger = AtomicInteger(PHASE_WAITING_LOCKS),
        @Volatile var job: Deferred<T>? = null,
    )

    internal fun writerAdmissionFor(context: Context): ProcessWriterAdmission? =
        writerAdmissionOverride?.invoke(context.applicationContext) ?: NoopApplication.writerAdmissionOrNull(context)

    internal fun isSampleContext(context: Context): Boolean {
        val app = context.applicationContext
        return inSample() || GooseSessionClocks.current().capture().isSample ||
            (app as? NoopApplication)?.isSampleProcess == true ||
            writerAdmissionFor(app)?.isSampleMode == true
    }

    internal fun currentGeneration(context: Context): Long =
        writerAdmissionFor(context)?.currentGeneration() ?: widgetGeneration(context)

    internal fun isSourceUnavailable(context: Context): Boolean {
        val admission = writerAdmissionFor(context)
        return widgetSourceUnavailable(context) || isSampleContext(context) ||
            admission?.isQuarantined == true || admission?.currentScopedRestoreToken() != null ||
            admission?.isStartupBarrierOpen == false
    }

    private fun resolveColdStartupProbe(app: Context): ColdStartupProbe? {
        coldStartupProbeOverride?.invoke(app)?.let { return it }
        val liveApp = app as? NoopApplication ?: return null
        val prefs = NoopPrefs.of(liveApp)
        val eligible = liveApp.canAwaitLiveStartup() &&
            NoopPrefs.consentAccepted(prefs, Terms.CURRENT_VERSION) &&
            NoopPrefs.onboardingCompleted(prefs)
        return if (!eligible) null else ColdStartupProbe(liveApp.liveStartup) { liveApp.canAwaitLiveStartup() }
    }

    internal suspend fun awaitActionAdmission(
        context: Context,
        timeoutMs: Long = COLD_ACTION_TIMEOUT_MS,
    ): ColdActionAdmission = awaitActionAdmission(context, DoseActionDeadline.fromBudgetMs(timeoutMs))

    internal suspend fun awaitActionAdmission(
        context: Context,
        deadline: DoseActionDeadline,
    ): ColdActionAdmission {
        val app = context.applicationContext
        if (isSampleContext(app)) return ColdActionAdmission.Sample
        if (!isSourceUnavailable(app)) return ColdActionAdmission.Admitted
        val probe = resolveColdStartupProbe(app) ?: return ColdActionAdmission.Refused
        if (!probe.canWait()) return ColdActionAdmission.Refused
        val remainingNs = deadline.remainingNanos()
        if (remainingNs <= 0L) return ColdActionAdmission.TimedOut
        val ready = withTimeoutOrNull(remainingNs.nanoseconds) {
            probe.startup.awaitAdmission()
        } ?: return ColdActionAdmission.TimedOut
        if (isSampleContext(app)) return ColdActionAdmission.Sample
        return if (ready && !isSourceUnavailable(app)) ColdActionAdmission.Admitted else ColdActionAdmission.Refused
    }

    fun specs(context: Context, store: BiohackStore): List<PkCompoundSpec> =
        (CorePk.catalog(context) + store.listCustomCompounds()).distinctBy { it.id.lowercase(Locale.US) }

    /** Resolve and publish under the same lock as a tap, including cold Glance sessions. */
    suspend fun widgetModel(context: Context, nowMs: Long, zone: ZoneId = GooseSessionClocks.current().zone): DosesWidgetModel =
        withContext(Dispatchers.IO + GooseSessionClocks.element()) {
            val placeholder = dosesPlaceholder(context.resources)
            if (isSourceUnavailable(context)) return@withContext placeholder
            val generation = currentGeneration(context)
            if (!recoverPending(context) && DoseLoopPrefs.pending(context) != null) return@withContext placeholder
            externalAction(context, generation, placeholder) {
                val state = state(context, nowMs / 1_000L, zone)
                widgetModel(context, state, nowMs, zone, generation)
            }
        }

    private fun widgetModel(context: Context, state: DoseDueState, nowMs: Long, zone: ZoneId, generation: Long): DosesWidgetModel {
        if (isSourceUnavailable(context) || generation != currentGeneration(context)) return dosesPlaceholder(context.resources)
        val hidden = DoseLoopPrefs.hideCompoundNames(context)
        val undo = DoseLoopPrefs.issued(context, nowMs)
        val offer = DoseLoopPrefs.widgetOffer(context, state.takeable.takeUnless { hidden }, generation)
        val model = dosesWidgetModel(
            context.resources, state, hidden, undo?.let { DoseLoggedReceipt(it.token.atMs, it.name) }, nowMs, DoseClock.of(zone),
        ).copy(generation = generation, offer = offer, undo = undo?.token, hidden = hidden)
        if (offer != null || model.wideAction !is DosesWidgetAction.Take) return model
        val open = DosesWidgetAction.Open(GooseWidgetDeepLinks.LOG_DOSE)
        return model.copy(smallAction = open, wideAction = open)
    }

    suspend fun state(
        context: Context,
        nowSec: Long = GooseSessionClocks.current().capture().epochSec,
        zone: ZoneId = GooseSessionClocks.current().zone,
    ): DoseDueState = withContext(Dispatchers.IO) {
        val generation = currentGeneration(context)
        fun empty() = DoseDueState(LogicalDay.of(Instant.ofEpochSecond(nowSec), zone).toString())
        if (isSourceUnavailable(context)) return@withContext empty()
        val store = BiohackStoreProvider.openOrShut(context)
        val result = DoseDueSlots.resolve(DueReads.source(context, zone), store, specs(context, store), nowSec, zone)
        if (isSourceUnavailable(context) || generation != currentGeneration(context)) empty() else result
    }

    /** Always acquire admission first. Never wait for a redraw while holding either lock. */
    internal suspend fun <T> admitted(
        app: Context, generation: Long, rejected: T,
        admission: ProcessWriterAdmission? = writerAdmissionFor(app),
        action: suspend () -> T,
    ): T = withContext(Dispatchers.IO + GooseSessionClocks.element()) {
        val run: suspend () -> T = {
            DoseDueSlots.lock.withLock {
                if (inSample() || GooseSessionClocks.current().capture().isSample ||
                    admission?.isSampleMode == true ||
                    generation != (admission?.currentGeneration() ?: 0L)) rejected else action()
            }
        }
        if (admission == null) run() else when (val result =
            admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, generation, block = run)) {
            is ProcessWriterAdmission.AdmissionResult.Executed -> result.value
            else -> rejected
        }
    }

    /** The launch decision can change while the action waits for a writer or the surface lock. */
    internal suspend fun <T> externalAction(
        app: Context, generation: Long, rejected: T,
        admission: ProcessWriterAdmission? = writerAdmissionFor(app),
        action: suspend () -> T,
    ): T {
        if (isSourceUnavailable(app)) return rejected
        return admitted(app, generation, rejected, admission) {
            if (isSourceUnavailable(app)) rejected else action()
        }
    }

    private sealed interface BoundedActionAccess<out T> {
        data class Executed<T>(val value: T) : BoundedActionAccess<T>
        data object Sample : BoundedActionAccess<Nothing>
        data object StaleGeneration : BoundedActionAccess<Nothing>
        data object Refused : BoundedActionAccess<Nothing>
        data object TimedOut : BoundedActionAccess<Nothing>
    }

    private suspend fun <T> withSurfaceLockWithin(
        boundNanos: Long,
        block: suspend () -> T,
    ): BoundedActionAccess<T> {
        if (boundNanos <= 0L) return BoundedActionAccess.TimedOut
        var locked = false
        return try {
            withTimeoutOrNull(boundNanos.nanoseconds) {
                DoseDueSlots.lock.lock()
                locked = true
            }
            if (!locked) BoundedActionAccess.TimedOut else BoundedActionAccess.Executed(block())
        } finally {
            if (locked) DoseDueSlots.lock.unlock()
        }
    }

    /**
     * Acquires BOTH [ProcessWriterAdmission.admitWithin] and [DoseDueSlots.lock] within the remaining
     * monotonic [deadline], rechecking Sample mode, live availability, and [generation] inside both locks.
     */
    private suspend fun <T> externalActionWithin(
        app: Context,
        generation: Long,
        deadline: DoseActionDeadline,
        admission: ProcessWriterAdmission? = writerAdmissionFor(app),
        action: suspend () -> T,
    ): BoundedActionAccess<T> {
        if (isSampleContext(app)) return BoundedActionAccess.Sample
        if (isSourceUnavailable(app)) return BoundedActionAccess.Refused
        if (generation != currentGeneration(app)) return BoundedActionAccess.StaleGeneration
        if (deadline.isExpired) return BoundedActionAccess.TimedOut

        val runSurfaceLocked: suspend () -> BoundedActionAccess<T> = {
            withSurfaceLockWithin(deadline.remainingNanos()) {
                when {
                    isSampleContext(app) -> return@withSurfaceLockWithin BoundedActionAccess.Sample
                    isSourceUnavailable(app) -> return@withSurfaceLockWithin BoundedActionAccess.Refused
                    generation != (admission?.currentGeneration() ?: currentGeneration(app)) ||
                        generation != currentGeneration(app) -> return@withSurfaceLockWithin BoundedActionAccess.StaleGeneration
                    else -> BoundedActionAccess.Executed(action())
                }
            }.let { outer ->
                when (outer) {
                    is BoundedActionAccess.Executed -> outer.value
                    BoundedActionAccess.TimedOut -> BoundedActionAccess.TimedOut
                    BoundedActionAccess.Sample -> BoundedActionAccess.Sample
                    BoundedActionAccess.StaleGeneration -> BoundedActionAccess.StaleGeneration
                    BoundedActionAccess.Refused -> BoundedActionAccess.Refused
                }
            }
        }

        if (admission == null) return runSurfaceLocked()
        return when (val admittedResult = admission.admitWithin(
            kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
            lease = null,
            boundNanos = deadline.remainingNanos(),
            expectedGeneration = generation,
        ) { runSurfaceLocked() }) {
            null -> BoundedActionAccess.TimedOut
            is ProcessWriterAdmission.AdmissionResult.Executed -> admittedResult.value
            is ProcessWriterAdmission.AdmissionResult.RejectedSampleMode -> BoundedActionAccess.Sample
            is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration ->
                if (admission.isQuarantined || !admission.isStartupBarrierOpen) BoundedActionAccess.Refused
                else BoundedActionAccess.StaleGeneration
            is ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry -> BoundedActionAccess.Refused
        }
    }

    /**
     * Keyed receiver commit coordinator: deduplicates concurrent/redelivered broadcasts by [operationKey],
     * bounds startup + dual-lock acquisition to [deadline], and uses a 5-state atomic CAS handoff so a commit
     * that has already armed under the locks finishes durably without reporting a false failure or replaying.
     */
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> runKeyedReceiverCommit(
        app: Context,
        operationKey: String,
        generation: Long,
        deadline: DoseActionDeadline,
        onInProgress: () -> T,
        onTimedOut: () -> T,
        onSample: () -> T,
        onStaleGeneration: suspend () -> T,
        onRefused: () -> T,
        onDetachedCompletion: suspend (T) -> Unit,
        precheckLocked: suspend () -> T?,
        commitLocked: suspend () -> T,
    ): T {
        val existing = inFlightCommits[operationKey] as? InFlightCommit<T>
        if (existing != null) {
            val activeJob = existing.job
            if (activeJob != null) {
                val remainingNs = deadline.remainingNanos()
                if (remainingNs <= 0L) return onInProgress()
                return withTimeoutOrNull(remainingNs.nanoseconds) { activeJob.await() } ?: onInProgress()
            }
        }

        val entry = InFlightCommit<T>()
        val raced = inFlightCommits.putIfAbsent(operationKey, entry) as? InFlightCommit<T>
        if (raced != null) {
            val racedJob = raced.job
            if (racedJob != null) {
                val remainingNs = deadline.remainingNanos()
                if (remainingNs <= 0L) return onInProgress()
                return withTimeoutOrNull(remainingNs.nanoseconds) { racedJob.await() } ?: onInProgress()
            }
            return onInProgress()
        }

        val clockContext: CoroutineContext = GooseSessionClocks.element()
        val launched = commitScope.async(clockContext) {
            try {
                when (val access = externalActionWithin(app, generation, deadline) {
                    if (entry.phase.get() == PHASE_CANCELLED_BEFORE_ARM) return@externalActionWithin onTimedOut()
                    val fastOutcome = precheckLocked()
                    if (fastOutcome != null) {
                        return@externalActionWithin if (entry.phase.compareAndSet(PHASE_WAITING_LOCKS, PHASE_COMPLETED_ATTACHED)) {
                            fastOutcome
                        } else {
                            onTimedOut()
                        }
                    }
                    if (!entry.phase.compareAndSet(PHASE_WAITING_LOCKS, PHASE_ARMED_ATTACHED)) {
                        return@externalActionWithin onTimedOut()
                    }
                    withContext(NonCancellable) {
                        val outcome = commitLocked()
                        val detached = !entry.phase.compareAndSet(PHASE_ARMED_ATTACHED, PHASE_COMPLETED_ATTACHED)
                        if (detached) {
                            runCatchingCancellable { onDetachedCompletion(outcome) }
                        }
                        outcome
                    }
                }) {
                    is BoundedActionAccess.Executed -> access.value
                    BoundedActionAccess.Sample -> onSample()
                    BoundedActionAccess.StaleGeneration -> onStaleGeneration()
                    BoundedActionAccess.Refused -> onRefused()
                    BoundedActionAccess.TimedOut -> onTimedOut()
                }
            } finally {
                inFlightCommits.remove(operationKey, entry)
            }
        }
        entry.job = launched

        val waitNs = (deadline.remainingNanos() + DETACH_HANDOFF_GRACE_NS).coerceAtLeast(1L)
        val completedWithinBudget = withTimeoutOrNull(waitNs.nanoseconds) { launched.await() }
        if (completedWithinBudget != null) return completedWithinBudget

        return when {
            entry.phase.compareAndSet(PHASE_WAITING_LOCKS, PHASE_CANCELLED_BEFORE_ARM) -> {
                launched.cancel()
                inFlightCommits.remove(operationKey, entry)
                onTimedOut()
            }
            entry.phase.compareAndSet(PHASE_ARMED_ATTACHED, PHASE_ARMED_DETACHED) -> {
                runCatchingCancellable {
                    requestReconcileOrFallbackAlarm(
                        app,
                        DoseActionDeadline.fromBudgetMs(DETACH_ENQUEUE_CONFIRM_TIMEOUT_MS),
                    )
                }
                onInProgress()
            }
            else -> launched.await()
        }
    }

    /** Safe on cold start, including when no widget remains placed. This path never calls Take. */
    suspend fun recoverPending(context: Context): Boolean = recoverPending(context, DoseDueNotifier::showRecoveredUndo)

    internal suspend fun recoverPending(
        context: Context, post: (Context, UndoToken, Long) -> Boolean,
    ): Boolean {
        val app = context.applicationContext
        if (isSourceUnavailable(app) || !hasPendingWork(app)) return true
        return runCatchingCancellable {
            externalAction(app, currentGeneration(app), false) {
                recoverLocked(app)
                if (!isSourceUnavailable(app) && DoseLoopPrefs.pending(app) == null) deliverLocked(app, post)
                !hasPendingWork(app)
            }
        }.getOrDefault(false)
    }

    private fun hasPendingWork(app: Context) = DoseLoopPrefs.pending(app) != null || DoseLoopPrefs.delivery(app) != null

    /** Called under writer admission and the surface lock. Transient read or publication failures leave the pointer. */
    private fun recoverLocked(app: Context): DoseTakeResult.Logged? {
        val wire = DoseLoopPrefs.pending(app) ?: return null
        val pending = PendingTake.parse(wire)
        val clock = GooseSessionClocks.current()
        val now = clock.nowMs()
        if (isSourceUnavailable(app)) return null
        if (pending == null || pending.offer.generation != currentGeneration(app) ||
            pending.previous != DoseLoopPrefs.previous(app) || pending.atMs < 0 || now < pending.atMs ||
            now - pending.atMs >= DoseLoopPrefs.UNDO_WINDOW_MS) {
            DoseLoopPrefs.discard(app, wire, retire = true)
            return null
        }
        val store = BiohackStoreProvider.openOrShut(app)
        val lookup = store.lookupWidgetTake(pending.key, now)
        if (isSourceUnavailable(app) || pending.offer.generation != currentGeneration(app)) return null
        if (lookup !is WidgetTakeLookup.Matched) {
            DoseLoopPrefs.discard(app, wire, retire = lookup == WidgetTakeLookup.Stale)
            return null
        }
        val receipt = lookup.receipt
        val saved = receipt.doses.single()
        val dose = store.getDoseById(saved.doseId)
        if (dose == null || dose.externalRefId != saved.slotKey || dose.scheduleId != saved.scheduleId ||
            WidgetsAdapter.digest(saved.slotKey) != pending.offer.publication.substringBefore(':') ||
            receipt.widget != pending.key || receipt.takeId.isNullOrBlank() || dose.userModified || dose.unreadable != null ||
            store.getDoseNotes(saved.doseId).isNotEmpty()) {
            DoseLoopPrefs.discard(app, wire, retire = true)
            return null
        }
        val encoded = JSONObject().put("capture", receipt.takeId).put("schedule", saved.scheduleId)
            .put("slot", saved.slotKey).put("id", saved.doseId).put("request", wire)
            .put("doseFingerprint", WidgetsAdapter.digest(BiohackJsonCodec.encodeDose(dose))).toString()
        val issuedAt = clock.nowMs()
        if (issuedAt < pending.atMs || issuedAt - pending.atMs >= DoseLoopPrefs.UNDO_WINDOW_MS) {
            DoseLoopPrefs.discard(app, wire, retire = true)
            return null
        }
        val name = formatConsumerCompoundName(dose.compoundId, dose.compoundName)
        val token = DoseLoopPrefs.saveReceipt(app, encoded, pending.atMs, name, pending.operation, pending.offer.generation, pending)
        return DoseTakeResult.Logged(receipt, pending.atMs, name, token)
    }

    private suspend fun executeTakeCommitLocked(app: Context, offer: DoseOffer): DoseTakeResult {
        val read = GooseSessionClocks.current().capture()
        val store = BiohackStoreProvider.openOrShut(app)
        val revision = store.widgetRevision()
        val attempt = runCatchingCancellable {
            DoseDueSlots.takeLocked(
                DueReads.source(app, read.zone), store, specs(app, store), null,
                read.epochSec, read.zone, { GooseSessionClocks.current().nowMs() },
                commit = { item, at ->
                    val pending = DoseLoopPrefs.begin(app, offer, revision, at)
                    check(DoseLoopPrefs.current(app, offer) && !DoseLoopPrefs.hideCompoundNames(app))
                    store.takeWidget(item, pending.key)
                },
            ) { dose ->
                offer.matches(dose) && DoseLoopPrefs.current(app, offer) && !DoseLoopPrefs.hideCompoundNames(app) &&
                    (!offer.fromNotice || (dose.snoozedUntilSec == null && dose.phase != CoreBiohack.DueSlotPhase.COMING_UP))
            }
        }
        // A lost JNI reply can follow a successful commit. Only the keyed journal read can resolve it.
        return runCatchingCancellable { recoverLocked(app) }.getOrNull() ?: attempt.getOrThrow()
    }

    suspend fun take(context: Context, offer: DoseOffer): DoseTakeResult {
        val app = context.applicationContext
        val result = runCatchingCancellable {
            externalAction<DoseTakeResult>(app, offer.generation, DoseTakeResult.NotTakeable) {
                val interrupted = DoseLoopPrefs.pending(app)
                if (interrupted != null) {
                    val recovered = recoverLocked(app)
                    return@externalAction recovered?.takeIf { PendingTake.parse(interrupted)?.offer == offer } ?: DoseTakeResult.NotTakeable
                }
                if (!DoseLoopPrefs.current(app, offer) || DoseLoopPrefs.hideCompoundNames(app)) return@externalAction DoseTakeResult.NotTakeable
                executeTakeCommitLocked(app, offer)
            }
        }.getOrElse { if (it is JournalShutException) DoseTakeResult.JournalShut else DoseTakeResult.WriteFailed }
        if (!reconcile(app).isSuccess && !isSourceUnavailable(app) && hasPendingWork(app)) requestReconcile(app)
        return result
    }

    /**
     * Receiver-bounded Take: shares [deadline] across startup and both locks, updates local notice/Undo state
     * under the same held lock, and moves Glance redraws and full wake reconciliation to WorkManager.
     *
     * Post-commit reads/posts ([deliverLocked]) and reconciliation are strictly isolated after a definitive
     * [DoseTakeResult.Logged] so transient read or notification errors never report "Nothing was logged",
     * never discard Undo/delivery debt, and never skip detached completion callbacks.
     */
    internal suspend fun takeFromReceiver(
        context: Context,
        offer: DoseOffer,
        deadline: DoseActionDeadline,
        onDetachedOutcome: suspend (DoseReceiverTakeOutcome) -> Unit = {},
        onDetachedFailure: suspend (DoseReceiverTakeOutcome) -> Unit = {},
    ): DoseReceiverTakeOutcome {
        val app = context.applicationContext
        val opKey = "take:${offer.generation}:${offer.publication}"
        return runKeyedReceiverCommit(
            app = app,
            operationKey = opKey,
            generation = offer.generation,
            deadline = deadline,
            onInProgress = { DoseReceiverTakeOutcome.CommitInProgress },
            onTimedOut = { DoseReceiverTakeOutcome.TimedOut },
            onSample = { DoseReceiverTakeOutcome.Sample },
            onStaleGeneration = {
                runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                DoseReceiverTakeOutcome.Finished(DoseTakeResult.NotTakeable)
            },
            onRefused = { DoseReceiverTakeOutcome.Refused },
            onDetachedCompletion = { outcome ->
                runCatchingCancellable { onDetachedOutcome(outcome) }
                if (outcome.whyNot != null ||
                    outcome == DoseReceiverTakeOutcome.VerificationNeeded ||
                    (outcome is DoseReceiverTakeOutcome.Finished && outcome.result == DoseTakeResult.JournalShut)
                ) {
                    onDetachedFailure(outcome)
                }
            },
            precheckLocked = {
                val nowMs = GooseSessionClocks.current().nowMs()
                if (DoseLoopPrefs.wasTakenByOffer(app, offer, nowMs)) {
                    if (offer.fromNotice && DoseLoopPrefs.delivery(app) != null) {
                        deliverLoggedNoticeIsolated(app)
                        runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                    }
                    return@runKeyedReceiverCommit DoseReceiverTakeOutcome.AlreadyCommittedByOffer
                }
                // Only reject fast when there is no pending keyed take to recover; otherwise arm and recover
                // under NonCancellable in commitLocked so deadline expiry cannot turn a recovered take into TimedOut.
                if (DoseLoopPrefs.pending(app) == null && (!DoseLoopPrefs.current(app, offer) || DoseLoopPrefs.hideCompoundNames(app))) {
                    runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                    return@runKeyedReceiverCommit DoseReceiverTakeOutcome.Finished(DoseTakeResult.NotTakeable)
                }
                null
            },
            commitLocked = {
                executeOrRecoverTakeFromReceiverLocked(app, offer, deadline)
            },
        )
    }

    private suspend fun executeOrRecoverTakeFromReceiverLocked(
        app: Context,
        offer: DoseOffer,
        deadline: DoseActionDeadline,
    ): DoseReceiverTakeOutcome {
        val nowMs = GooseSessionClocks.current().nowMs()
        if (DoseLoopPrefs.wasTakenByOffer(app, offer, nowMs)) {
            if (offer.fromNotice && DoseLoopPrefs.delivery(app) != null) {
                deliverLoggedNoticeIsolated(app)
                runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
            }
            return DoseReceiverTakeOutcome.AlreadyCommittedByOffer
        }
        val interrupted = DoseLoopPrefs.pending(app)
        if (interrupted != null) {
            val interruptedOffer = PendingTake.parse(interrupted)?.offer
            val recovered = runCatchingCancellable { recoverLocked(app) }.getOrNull()
            if (recovered != null && interruptedOffer == offer) {
                finishCommittedTakeIsolated(app, offer, recovered, deadline)
                return DoseReceiverTakeOutcome.Finished(recovered)
            }
            if (DoseLoopPrefs.pending(app) != null) {
                runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                return if (interruptedOffer == offer) {
                    DoseReceiverTakeOutcome.VerificationNeeded
                } else {
                    DoseReceiverTakeOutcome.Finished(DoseTakeResult.WriteFailed)
                }
            }
            if (DoseLoopPrefs.wasTakenByOffer(app, offer, GooseSessionClocks.current().nowMs())) {
                return DoseReceiverTakeOutcome.AlreadyCommittedByOffer
            }
        }
        if (!DoseLoopPrefs.current(app, offer) || DoseLoopPrefs.hideCompoundNames(app)) {
            runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
            return DoseReceiverTakeOutcome.Finished(DoseTakeResult.NotTakeable)
        }
        val committed = runCatchingCancellable {
            executeTakeCommitLocked(app, offer)
        }.getOrElse { failure ->
            if (failure is JournalShutException) DoseTakeResult.JournalShut else DoseTakeResult.WriteFailed
        }
        if (committed is DoseTakeResult.Logged) {
            finishCommittedTakeIsolated(app, offer, committed, deadline)
            return DoseReceiverTakeOutcome.Finished(committed)
        }
        val unresolvedPending = DoseLoopPrefs.hasPendingOffer(app, offer)
        runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
        return if (unresolvedPending) {
            DoseReceiverTakeOutcome.VerificationNeeded
        } else {
            DoseReceiverTakeOutcome.Finished(committed)
        }
    }

    /**
     * Post-commit boundary for a definitive [DoseTakeResult.Logged]: isolates notification cancellation,
     * post-commit journal verification ([deliverLocked]), safe fallback confirmation, and background
     * reconciliation so a post-commit fault can never turn [DoseTakeResult.Logged] into "Nothing was logged".
     */
    private suspend fun finishCommittedTakeIsolated(
        app: Context,
        offer: DoseOffer,
        committed: DoseTakeResult.Logged,
        deadline: DoseActionDeadline,
    ) {
        if (offer.fromNotice) {
            runCatchingCancellable { DoseDueNotifier.cancelDueNotice(app) }
            val delivered = if (!isSourceUnavailable(app) && DoseLoopPrefs.pending(app) == null) {
                deliverLoggedNoticeIsolated(app)
            } else {
                false
            }
            if (!delivered) {
                // Keep existing delivery debt and Undo token intact for retry, and post a safe name-free
                // "Dose logged" notice (without EXTRA_UNDO) so the wearer never sees a false negative.
                runCatchingCancellable { DoseDueNotifier.postSavedConfirmationFallback(app, committed.atMs) }
            }
        }
        runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
    }

    private fun deliverLoggedNoticeIsolated(
        app: Context,
        post: (Context, UndoToken, Long) -> Boolean = DoseDueNotifier::showRecoveredUndo,
    ): Boolean = runCatchingCancellable {
        deliverLocked(app, post)
        DoseLoopPrefs.delivery(app) == null
    }.getOrDefault(false)

    private sealed interface CheckedReceipt {
        data class Active(val store: BiohackStore, val receipt: DueTakeReceipt, val nowMs: Long) : CheckedReceipt
        data class Rejected(val reason: IntakeUndoResult) : CheckedReceipt
    }

    /** Notification delivery and Undo require the same unedited dose and original live journal operation. */
    private fun verifyReceipt(app: Context, issued: IssuedUndo, noticeOnly: Boolean): CheckedReceipt {
        val token = issued.token
        val expired = CheckedReceipt.Rejected(IntakeUndoResult.WindowExpired)
        val json = JSONObject(issued.encoded)
        val request = PendingTake.parse(json.optString("request")) ?: return expired
        if (request.operation != token.operation || request.atMs != token.atMs || request.offer.generation != token.generation ||
            (noticeOnly && !request.offer.fromNotice) || isSourceUnavailable(app) || token.generation != currentGeneration(app)) return expired
        val saved = ScheduledDoseCommitReceipt(json.getString("schedule"), json.getString("slot"), json.getString("id"))
        val receipt = DueTakeReceipt(json.getString("capture"), listOf(saved), request.key)
        val store = BiohackStoreProvider.openOrShut(app)
        val dose = store.getDoseById(saved.doseId) ?: return CheckedReceipt.Rejected(IntakeUndoResult.AlreadyUndone)
        if (dose.externalRefId != saved.slotKey || dose.scheduleId != saved.scheduleId ||
            dose.userModified || dose.unreadable != null || store.getDoseNotes(saved.doseId).isNotEmpty() ||
            json.getString("doseFingerprint") != WidgetsAdapter.digest(BiohackJsonCodec.encodeDose(dose))
        ) return CheckedReceipt.Rejected(IntakeUndoResult.Failed("The dose has changed.", isChangedSince = true))
        val clock = GooseSessionClocks.current()
        if (store.lookupWidgetTake(request.key, clock.nowMs()) != WidgetTakeLookup.Matched(receipt)) return expired
        val now = clock.nowMs()
        if (DoseLoopPrefs.issued(app, now)?.token != token) return expired
        return CheckedReceipt.Active(store, receipt, now)
    }

    /** The debt survives a failed post. A stale or dismissed debt never follows the next receipt. */
    private fun deliverLocked(app: Context, post: (Context, UndoToken, Long) -> Boolean) {
        val wire = DoseLoopPrefs.delivery(app) ?: return
        val issued = DoseLoopPrefs.issued(app, GooseSessionClocks.current().nowMs())
        if (issued == null || issued.token.wire != wire || !DoseLoopPrefs.reminders(app)) {
            if (!isSourceUnavailable(app)) DoseLoopPrefs.finishDelivery(app, wire)
            return
        }
        val checked = verifyReceipt(app, issued, noticeOnly = true)
        if (isSourceUnavailable(app) || DoseLoopPrefs.delivery(app) != wire) return
        when (checked) {
            is CheckedReceipt.Rejected -> DoseLoopPrefs.clearReceipt(app, issued.token)
            is CheckedReceipt.Active -> if (post(app, issued.token, checked.nowMs)) DoseLoopPrefs.finishDelivery(app, wire)
        }
    }

    /** Only this exact receipt can reverse its one unchanged dose. Failed writes keep the same retry. */
    suspend fun undo(context: Context, token: UndoToken): IntakeUndoResult {
        val app = context.applicationContext
        val result = runCatchingCancellable {
            externalAction<IntakeUndoResult>(app, token.generation, IntakeUndoResult.WindowExpired) {
                undoIssued(app, token, { GooseSessionClocks.current().nowMs() }) { issued ->
                    when (val checked = verifyReceipt(app, issued, noticeOnly = false)) {
                        is CheckedReceipt.Rejected -> checked.reason
                        is CheckedReceipt.Active -> if (checked.store.undoTake(checked.receipt, checked.nowMs))
                            IntakeUndoResult.Undone(1, 0, 0) else IntakeUndoResult.Failed("Undo did not finish.")
                    }
                }
            }
        }.getOrElse { IntakeUndoResult.Failed(journalNotWrittenWords(it)) }
        if (result is IntakeUndoResult.Undone || result is IntakeUndoResult.Recovered || result == IntakeUndoResult.AlreadyUndone) {
            DoseDueNotifier.cancelLoggedNotice(app)
        }
        reconcile(app)
        return result
    }

    internal suspend fun undoFromReceiver(
        context: Context,
        token: UndoToken,
        deadline: DoseActionDeadline,
        onDetachedFailure: suspend (DoseReceiverUndoOutcome) -> Unit = {},
    ): DoseReceiverUndoOutcome {
        val app = context.applicationContext
        val opKey = "undo:${token.wire}"
        fun activeIssuedToken() = DoseLoopPrefs.issued(app, GooseSessionClocks.current().nowMs())?.token
        return runKeyedReceiverCommit(
            app = app,
            operationKey = opKey,
            generation = token.generation,
            deadline = deadline,
            onInProgress = { DoseReceiverUndoOutcome.CommitInProgress },
            onTimedOut = { DoseReceiverUndoOutcome.TimedOut(activeIssuedToken()) },
            onSample = { DoseReceiverUndoOutcome.Sample },
            onStaleGeneration = {
                runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                DoseReceiverUndoOutcome.Completed(IntakeUndoResult.WindowExpired, activeIssuedToken())
            },
            onRefused = { DoseReceiverUndoOutcome.Refused(activeIssuedToken()) },
            onDetachedCompletion = { outcome ->
                val failed = when (outcome) {
                    is DoseReceiverUndoOutcome.Completed -> outcome.result.whyNot != null
                    is DoseReceiverUndoOutcome.TimedOut, is DoseReceiverUndoOutcome.Refused -> true
                    DoseReceiverUndoOutcome.CommitInProgress, DoseReceiverUndoOutcome.Sample -> false
                }
                if (failed) onDetachedFailure(outcome)
            },
            precheckLocked = {
                val now = GooseSessionClocks.current().nowMs()
                val active = DoseLoopPrefs.issued(app, now)
                if (active == null || active.token != token) {
                    runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                    return@runKeyedReceiverCommit DoseReceiverUndoOutcome.Completed(IntakeUndoResult.WindowExpired, active?.token)
                }
                null
            },
            commitLocked = {
                val result = runCatchingCancellable {
                    undoIssued(app, token, { GooseSessionClocks.current().nowMs() }) { issued ->
                        when (val checked = verifyReceipt(app, issued, noticeOnly = false)) {
                            is CheckedReceipt.Rejected -> checked.reason
                            is CheckedReceipt.Active -> if (checked.store.undoTake(checked.receipt, checked.nowMs))
                                IntakeUndoResult.Undone(1, 0, 0) else IntakeUndoResult.Failed("Undo did not finish.")
                        }
                    }
                }.getOrElse { IntakeUndoResult.Failed(journalNotWrittenWords(it)) }
                if (result is IntakeUndoResult.Undone || result is IntakeUndoResult.Recovered || result == IntakeUndoResult.AlreadyUndone) {
                    DoseDueNotifier.cancelLoggedNotice(app)
                }
                val remainingActive = DoseLoopPrefs.issued(app, GooseSessionClocks.current().nowMs())?.token
                runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                DoseReceiverUndoOutcome.Completed(result, remainingActive)
            },
        )
    }

    internal suspend fun undoIssued(
        app: Context, token: UndoToken, nowMs: () -> Long, reverse: suspend (IssuedUndo) -> IntakeUndoResult,
    ): IntakeUndoResult {
        val issued = DoseLoopPrefs.issued(app, nowMs())?.takeIf { it.token == token } ?: return IntakeUndoResult.WindowExpired
        val result = reverse(issued)
        if (result is IntakeUndoResult.Undone || result is IntakeUndoResult.Recovered || result == IntakeUndoResult.AlreadyUndone ||
            (result is IntakeUndoResult.Failed && result.isChangedSince)) DoseLoopPrefs.clearReceipt(app, token)
        return result
    }

    private suspend fun executeSnoozeLocked(
        app: Context,
        offer: DoseOffer,
        tappedAtSec: Long,
        deadline: DoseActionDeadline? = null,
    ): DoseSnoozeResult {
        if (DoseLoopPrefs.wasSnoozed(app, offer)) return DoseSnoozeResult.AlreadySnoozed
        if (!offer.fromNotice || !DoseLoopPrefs.current(app, offer)) return DoseSnoozeResult.OutOfDate
        val read = GooseSessionClocks.current().capture()
        val due = state(app, read.epochSec, read.zone).remindersDue.singleOrNull() ?: return DoseSnoozeResult.OutOfDate
        if (!offer.matches(due) || !DoseLoopPrefs.current(app, offer)) return DoseSnoozeResult.OutOfDate
        val untilSec = CoreBiohack.snooze(CoreBiohack.defaultDbPath(app), due.slotKey, tappedAtSec)
            ?: return DoseSnoozeResult.WriteFailed
        // The snooze is now durably persisted in SQLite. Preserve it unconditionally and establish
        // a durable wake successor (AlarmManager primary, confirmed delayed WorkManager fallback, or explicit warning).
        runCatchingCancellable { DoseLoopPrefs.recordSnoozed(app, offer.publication) }
        runCatchingCancellable { DoseDueNotifier.cancelDueNotice(app) }
        val wakeAtMs = untilSec * 1_000L
        val alarmResult = runCatchingCancellable { armWakeOrThrow(app, wakeAtMs) }
        if (alarmResult.isSuccess) {
            return DoseSnoozeResult.Snoozed(due.slotKey, untilSec, wakeScheduled = true, fallbackScheduled = false)
        }
        val nowMs = GooseSessionClocks.current().nowMs()
        val alarmError = alarmResult.exceptionOrNull()?.javaClass?.simpleName ?: "alarm_schedule_failed"
        runCatchingCancellable { DoseLoopPrefs.recordStale(app, "snooze_alarm_schedule_failed:$alarmError", nowMs) }
        val delayMs = (wakeAtMs - nowMs).coerceAtLeast(0L)
        val fallbackRequest = OneTimeWorkRequestBuilder<DoseDueWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        val fallbackEnqueued = enqueueUniqueAndAwait(app, WORK_WAKE_FALLBACK, fallbackRequest, enqueueTimeoutMs(deadline))
        return DoseSnoozeResult.Snoozed(
            slotKey = due.slotKey,
            untilEpochSec = untilSec,
            wakeScheduled = false,
            fallbackScheduled = fallbackEnqueued,
        )
    }

    suspend fun snooze(context: Context, offer: DoseOffer, tappedAtSec: Long): DoseSnoozeResult {
        val app = context.applicationContext
        if (isSampleContext(app)) return DoseSnoozeResult.Sample
        val outcome = runCatchingCancellable {
            externalAction<DoseSnoozeResult>(app, offer.generation, DoseSnoozeResult.Refused) {
                executeSnoozeLocked(app, offer, tappedAtSec)
            }
        }.getOrElse { if (it is JournalShutException) DoseSnoozeResult.Refused else DoseSnoozeResult.WriteFailed }
        reconcile(app)
        return outcome
    }

    internal suspend fun snoozeFromReceiver(
        context: Context,
        offer: DoseOffer,
        tappedAtSec: Long,
        deadline: DoseActionDeadline,
        onDetachedFailure: suspend (DoseSnoozeResult) -> Unit = {},
    ): DoseSnoozeResult {
        val app = context.applicationContext
        val opKey = "snooze:${offer.generation}:${offer.publication}"
        return runKeyedReceiverCommit(
            app = app,
            operationKey = opKey,
            generation = offer.generation,
            deadline = deadline,
            onInProgress = { DoseSnoozeResult.CommitInProgress },
            onTimedOut = { DoseSnoozeResult.TimedOut },
            onSample = { DoseSnoozeResult.Sample },
            onStaleGeneration = {
                runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                DoseSnoozeResult.OutOfDate
            },
            onRefused = { DoseSnoozeResult.Refused },
            onDetachedCompletion = { outcome ->
                if (outcome.whyNot != null) onDetachedFailure(outcome)
            },
            precheckLocked = {
                if (DoseLoopPrefs.wasSnoozed(app, offer)) {
                    return@runKeyedReceiverCommit DoseSnoozeResult.AlreadySnoozed
                }
                if (!offer.fromNotice || !DoseLoopPrefs.current(app, offer)) {
                    runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                    return@runKeyedReceiverCommit DoseSnoozeResult.OutOfDate
                }
                null
            },
            commitLocked = {
                val result = runCatchingCancellable {
                    executeSnoozeLocked(app, offer, tappedAtSec, deadline)
                }.getOrElse { failure ->
                    if (failure is JournalShutException) DoseSnoozeResult.Refused else DoseSnoozeResult.WriteFailed
                }
                when (result) {
                    is DoseSnoozeResult.Snoozed -> {
                        // Trigger immediate widget/state reconcile without clobbering the snooze wake alarm.
                        if (result.wakeScheduled || result.fallbackScheduled) {
                            runCatchingCancellable {
                                enqueueUniqueAndAwait(
                                    app = app,
                                    name = WORK,
                                    request = OneTimeWorkRequestBuilder<DoseDueWorker>().build(),
                                    timeoutMs = enqueueTimeoutMs(deadline),
                                )
                            }
                        }
                    }
                    else -> runCatchingCancellable { requestReconcileOrFallbackAlarm(app, deadline) }
                }
                result
            },
        )
    }

    fun placedWidgets(context: Context): Int = runCatching {
        enumeratePlacedWidgetsOrThrow(context)
    }.getOrDefault(0)

    private fun enumeratePlacedWidgetsOrThrow(context: Context): Int {
        val app = context.applicationContext
        return AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, DosesWidgetReceiver::class.java)).size
    }

    /** A one-time reconcile off the caller's thread (widget enable/disable, app start, a dose written in the app). */
    fun requestReconcile(context: Context) {
        val app = context.applicationContext
        if (isSampleContext(app)) return
        val operation = enqueueWork(app, WORK, OneTimeWorkRequestBuilder<DoseDueWorker>().build())
        if (operation == null) {
            if (DoseLoopPrefs.reminders(app) || placedWidgets(app) > 0) {
                armFallbackWakeAfterFailure(app, GooseSessionClocks.current().nowMs())
            }
            return
        }
        commitScope.launch(GooseSessionClocks.element()) {
            val confirmed = awaitOperation(operation, ENQUEUE_CONFIRM_TIMEOUT_MS)
            if (!confirmed && !isSampleContext(app) && (DoseLoopPrefs.reminders(app) || placedWidgets(app) > 0)) {
                armFallbackWakeAfterFailure(app, GooseSessionClocks.current().nowMs())
            }
        }
    }

    /**
     * Crash-safe handoff for [DoseDueNotifier.ACTION_WAKE]: Android just consumed the one-shot wake alarm,
     * so we arm a bounded fallback [AlarmManager] wake FIRST (surviving abrupt process exit mid-handoff),
     * then enqueue [DoseDueWorker] and confirm [Operation.result] within the remaining [deadline].
     * Reconciliation cleanly replaces or cancels the fallback alarm once it computes the real next wake.
     */
    internal suspend fun handoffWakeFromReceiver(
        context: Context,
        deadline: DoseActionDeadline = DoseActionDeadline.fromBudgetMs(),
    ): WakeHandoffResult {
        val app = context.applicationContext
        if (isSampleContext(app)) return WakeHandoffResult(fallbackAlarmArmed = false, workEnqueued = false)
        val nowMs = GooseSessionClocks.current().nowMs()
        val retryAtMs = nowMs + JOURNAL_IN_USE_RETRY_MS
        var fallbackArmed = runCatchingCancellable {
            armWakeOrThrow(app, retryAtMs)
            true
        }.getOrDefault(false)
        val enqueued = enqueueUniqueAndAwait(
            app = app,
            name = WORK,
            request = OneTimeWorkRequestBuilder<DoseDueWorker>().build(),
            timeoutMs = enqueueTimeoutMs(deadline),
        )
        if (!enqueued && !fallbackArmed) {
            fallbackArmed = runCatchingCancellable {
                armWakeOrThrow(app, retryAtMs)
                true
            }.getOrDefault(false)
        }
        if (!enqueued) {
            runCatchingCancellable {
                DoseLoopPrefs.recordStale(
                    app,
                    if (fallbackArmed) "wake_enqueue_failed_fallback_armed" else "wake_handoff_failed",
                    nowMs,
                )
            }
        }
        return WakeHandoffResult(fallbackAlarmArmed = fallbackArmed, workEnqueued = enqueued)
    }

    /**
     * Enqueues durable background [DoseDueWorker] work and confirms [Operation.result] within the bounded
     * budget, arming a fallback Doze alarm on any synchronous error, asynchronous enqueue failure, or timeout.
     */
    internal suspend fun requestReconcileOrFallbackAlarm(
        context: Context,
        deadline: DoseActionDeadline? = null,
        fallbackAtMs: Long? = null,
    ): Boolean {
        val app = context.applicationContext
        if (isSampleContext(app)) return false
        val enqueued = enqueueUniqueAndAwait(
            app = app,
            name = WORK,
            request = OneTimeWorkRequestBuilder<DoseDueWorker>().build(),
            timeoutMs = enqueueTimeoutMs(deadline),
        )
        if (enqueued) return true
        val retryAtMs = fallbackAtMs ?: (GooseSessionClocks.current().nowMs() + JOURNAL_IN_USE_RETRY_MS)
        return runCatchingCancellable {
            armWakeOrThrow(app, retryAtMs)
            true
        }.getOrDefault(false)
    }

    internal fun armFallbackWakeAfterFailure(context: Context, nowMs: Long = GooseSessionClocks.current().nowMs()): Boolean {
        val app = context.applicationContext
        if (isSampleContext(app)) return false
        return runCatching {
            armWakeOrThrow(app, nowMs + JOURNAL_IN_USE_RETRY_MS)
            true
        }.getOrDefault(false)
    }

    /**
     * Hides or shows compound names, and redraws at once. Every switch for it calls this: a name already on the home screen
     * or in the shade stays there until something redraws it.
     */
    fun setHideNames(context: Context, on: Boolean) {
        if (isSourceUnavailable(context)) return
        DoseLoopPrefs.setHideCompoundNames(context, on)
        // The pass below needs the due list, and it stops when that cannot be read. A name goes before that, from what already shows.
        if (on) {
            val app = context.applicationContext
            DoseDueNotifier.hideNamesShown(app)
            DosesWidgetLive.publish(dosesPlaceholder(app.resources).copy(atMs = GooseSessionClocks.current().capture().epochMs,
                generation = currentGeneration(app)))
            CoroutineScope(Dispatchers.Default).launch { runCatchingCancellable { DosesGlanceWidget().updateAll(app) } }
        }
        requestReconcile(context)
    }

    /** One pass, under [DoseDueSlots.lock] so two passes (a wake and a tap's redraw) never interleave. */
    suspend fun reconcile(
        context: Context,
        nowMs: Long = GooseSessionClocks.current().capture().epochMs,
        zone: ZoneId = GooseSessionClocks.current().zone,
    ): DoseReconcileOutcome = reconcileWith(
        context, nowMs, stateLoader = { ctx, nowSec -> state(ctx, nowSec, zone) }, zone = zone,
    )

    /** Injectable seam for deterministic unit testing of enumeration, state-load, Glance-update, and alarm failures (`3D`). */
    internal suspend fun reconcileWith(
        context: Context,
        nowMs: Long = GooseSessionClocks.current().capture().epochMs,
        placedProvider: (Context) -> Int = { enumeratePlacedWidgetsOrThrow(it) },
        stateLoader: suspend (Context, Long) -> DoseDueState = { ctx, nowSec -> state(ctx, nowSec) },
        widgetUpdater: suspend (Context) -> Unit = { ctx -> DosesGlanceWidget().updateAll(ctx) },
        alarmScheduler: (Context, Long?) -> Unit = { ctx, atMs -> if (atMs == null) cancelWake(ctx) else armWakeOrThrow(ctx, atMs) },
        zone: ZoneId = GooseSessionClocks.current().zone,
    ): DoseReconcileOutcome {
        val app = context.applicationContext
        if (isSampleContext(app)) return DoseReconcileOutcome.NoOp
        if (isSourceUnavailable(app)) {
            DoseDueNotifier.mask(app)
            DosesWidgetLive.publish(dosesPlaceholder(app.resources).copy(generation = currentGeneration(app), atMs = nowMs))
            WidgetRevision.bump()
            val admission = writerAdmissionFor(app)
            return when {
                admission?.isQuarantined == true -> DoseReconcileOutcome.DeferredStoreLocked("store_quarantined")
                admission?.currentScopedRestoreToken() != null -> DoseReconcileOutcome.DeferredStoreLocked("scoped_restore_active")
                admission?.isStartupBarrierOpen == false -> DoseReconcileOutcome.DeferredStoreLocked("startup_barrier_closed")
                com.noop.core.CoreStoreLatch.process.refusesWrites -> DoseReconcileOutcome.DeferredStoreLocked("store_latch_active")
                else -> DoseReconcileOutcome.NoOp
            }
        }
        val generation = currentGeneration(app)
        if (!recoverPending(app) && DoseLoopPrefs.pending(app) != null) return DoseReconcileOutcome.FailedStateLoad("pending_take")
        handOverOldSnoozes(app)
        var redraw = false
        val outcome = externalAction<DoseReconcileOutcome>(app, generation, DoseReconcileOutcome.NoOp) {
            reconcileLocked(app, zone, nowMs, placedProvider, stateLoader, { redraw = true }, alarmScheduler)
        }
        // Glance may start a cold session that needs both locks. Never wait for it under either one.
        if (redraw && !isSourceUnavailable(app) && generation == currentGeneration(app)) {
            runCatchingCancellable { widgetUpdater(app) }.onFailure {
                val reason = it.javaClass.simpleName
                if (!isSourceUnavailable(app) && generation == currentGeneration(app)) {
                    DoseLoopPrefs.recordStale(app, "widget_update_failed:$reason", nowMs)
                }
                return DoseReconcileOutcome.FailedWidgetUpdate(reason)
            }
        }
        return outcome
    }

    internal fun workerResultFor(outcome: DoseReconcileOutcome): androidx.work.ListenableWorker.Result =
        if (outcome.isSuccess) androidx.work.ListenableWorker.Result.success()
        else androidx.work.ListenableWorker.Result.retry()

    /** The snoozes that the build before kept here go to the core, once. When they cannot, they stay for the next pass. */
    private suspend fun handOverOldSnoozes(app: Context) {
        if (isSourceUnavailable(app) || DoseLoopPrefs.oldSnoozes(app) == null) return
        val generation = currentGeneration(app)
        runCatchingCancellable {
            externalAction(app, generation, Unit) {
                val kept = DoseLoopPrefs.oldSnoozes(app) ?: return@externalAction
                if (isSourceUnavailable(app) || generation != currentGeneration(app)) return@externalAction
                if (kept.isNotEmpty()) CoreBiohack.takeOverSnoozes(CoreBiohack.defaultDbPath(app), kept)
                DoseLoopPrefs.forgetOldSnoozes(app)
            }
        }
    }

    private suspend fun reconcileLocked(
        app: Context,
        zone: ZoneId,
        nowMs: Long,
        placedProvider: (Context) -> Int,
        stateLoader: suspend (Context, Long) -> DoseDueState,
        requestRedraw: () -> Unit,
        alarmScheduler: (Context, Long?) -> Unit,
    ): DoseReconcileOutcome {
        val nowSec = nowMs / 1_000L
        // The alarm that woke this pass is used up. A pass that ends before it knows the next wake sets one, or no reminder comes any more.
        fun askAgainLater() { runCatchingCancellable { alarmScheduler(app, nowMs + JOURNAL_IN_USE_RETRY_MS) } }
        val admission = writerAdmissionFor(app)
        // 3D: distinguish failed widget enumeration from a legitimately empty widget list!
        val placedResult = runCatchingCancellable { placedProvider(app) }
        if (isSourceUnavailable(app)) return DoseReconcileOutcome.NoOp
        val placed = placedResult.getOrNull()
        if (placed == null) {
            val reason = placedResult.exceptionOrNull()?.javaClass?.simpleName ?: "widget_enumeration_failed"
            DoseLoopPrefs.recordStale(app, "widget_enum_failed:$reason", nowMs)
            askAgainLater()
            return DoseReconcileOutcome.FailedWidgetEnumeration(reason)
        }
        val reminders = DoseLoopPrefs.reminders(app)
        if (placed == 0 && !reminders) {
            DoseDueNotifier.clear(app)
            DoseLoopPrefs.clearStale(app)
            cancel(app)
            return DoseReconcileOutcome.NoOp
        }
        val generation = admission?.currentGeneration()
        val revision = admission?.currentJournalRevision()
        fun superseded() = isSourceUnavailable(app) || generation != admission?.currentGeneration() || revision != admission?.currentJournalRevision() ||
            com.noop.core.CoreStoreLatch.process.refusesWrites || reminders != DoseLoopPrefs.reminders(app)
        val stateResult = runCatchingCancellable { stateLoader(app, nowSec) }
        if (superseded()) return DoseReconcileOutcome.NoOp
        val state = stateResult.getOrNull()
        (stateResult.exceptionOrNull() as? JournalShutException)?.let { shut ->
            DosesWidgetLive.publish(dosesShut(shut.hold, nowMs).copy(generation = generation ?: 0L))
            if (reminders) DoseDueNotifier.publishShut(app, shut.hold) else DoseDueNotifier.clear(app)
            // A hold that ends by itself (the file was in use for a moment) is asked again without the wearer, so one wake
            // is kept for it and the reminder and the widget come back on their own. Any other hold needs the wearer, and
            // nothing is known to come due until then.
            val askAgainAtMs = if (shut.hold.opensByItself) nowMs + JOURNAL_IN_USE_RETRY_MS else null
            runCatchingCancellable { alarmScheduler(app, askAgainAtMs) }
            DoseLoopPrefs.recordStale(app, "journal_shut", nowMs)
            if (placed > 0) requestRedraw()
            return DoseReconcileOutcome.JournalShut
        }
        if (state == null) {
            val reason = stateResult.exceptionOrNull()?.javaClass?.simpleName ?: "state_load_failed"
            DoseLoopPrefs.recordStale(app, "state_read_failed:$reason", nowMs)
            askAgainLater()
            return DoseReconcileOutcome.FailedStateLoad(reason)
        }
        val undoCloses = DoseLoopPrefs.issued(app, nowMs)?.let { (it.token.atMs + DoseLoopPrefs.UNDO_WINDOW_MS + 999L) / 1_000L }
        val plan = planDoseLoop(placed, reminders, state.wakeAtSec, nowSec, undoCloses)
        if (plan.refreshWidget) {
            // Published before the update: a session still running recomposes from this rather than re-reading.
            DosesWidgetLive.publish(widgetModel(app, state, nowMs, zone, generation ?: 0L))
            requestRedraw()
        }
        if (superseded()) return DoseReconcileOutcome.NoOp
        if (reminders) DoseDueNotifier.publish(app, state, generation ?: 0L) else DoseDueNotifier.clear(app)
        if (superseded()) return DoseReconcileOutcome.NoOp
        val wake = plan.wakeAtSec
        // 3D: never swallow a failed required wake alarm — persist stale state and retry!
        var alarmFailureReason: String? = null
        val alarmResult = runCatchingCancellable {
            alarmScheduler(app, wake?.times(1_000L))
        }
        if (alarmResult.isFailure && wake != null) {
            alarmFailureReason = alarmResult.exceptionOrNull()?.javaClass?.simpleName ?: "alarm_schedule_failed"
        }
        if (alarmFailureReason != null) {
            DoseLoopPrefs.recordStale(app, "alarm_schedule_failed:$alarmFailureReason", nowMs)
            return DoseReconcileOutcome.FailedAlarmSchedule(alarmFailureReason)
        }
        cancelWakeFallbackWork(app)
        DoseLoopPrefs.clearStale(app)
        if (DoseLoopPrefs.delivery(app) != null) return DoseReconcileOutcome.FailedStateLoad("undo_delivery")
        return DoseReconcileOutcome.Succeeded
    }

    private fun enqueueTimeoutMs(deadline: DoseActionDeadline?): Long {
        if (deadline == null) return ENQUEUE_CONFIRM_TIMEOUT_MS
        val remaining = deadline.remainingMs()
        return if (remaining > 0L) minOf(remaining, ENQUEUE_CONFIRM_TIMEOUT_MS) else DETACH_ENQUEUE_CONFIRM_TIMEOUT_MS
    }

    private fun enqueueWork(context: Context, name: String, request: OneTimeWorkRequest): Operation? = runCatching {
        val wm = WorkManagerAccess.orNull(context, "dose-due loop") ?: return@runCatching null
        wm.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
    }.getOrNull()

    private suspend fun awaitOperation(operation: Operation, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L) return false
        return runCatchingCancellable {
            withTimeoutOrNull(timeoutMs) {
                operation.await()
                true
            } ?: false
        }.getOrDefault(false)
    }

    private suspend fun enqueueUniqueAndAwait(
        app: Context,
        name: String,
        request: OneTimeWorkRequest,
        timeoutMs: Long,
    ): Boolean {
        val operation = enqueueWork(app, name, request) ?: return false
        return awaitOperation(operation, timeoutMs)
    }

    private fun cancelWakeFallbackWork(context: Context) {
        runCatching { WorkManagerAccess.orNull(context, "dose-due wake fallback cancel")?.cancelUniqueWork(WORK_WAKE_FALLBACK) }
    }

    /** Nothing placed and reminders off: no work, no alarm. */
    private fun cancel(context: Context) {
        runCatching {
            val wm = WorkManagerAccess.orNull(context, "dose-due cancel")
            wm?.cancelUniqueWork(WORK)
            wm?.cancelUniqueWork(WORK_WAKE_FALLBACK)
        }
        cancelWake(context)
    }

    /**
     * The next wake, as an inexact alarm Doze lets through (no exact-alarm permission): a WorkManager delay could sit
     * until the phone is picked up. One PendingIntent, so arming again replaces it. The receiver reconciles directly.
     */
    private fun armWakeOrThrow(context: Context, atMs: Long) {
        val custom = wakeAlarmSchedulerOverride
        if (custom != null) {
            custom(context, atMs)
            return
        }
        val alarms = context.getSystemService(AlarmManager::class.java)
            ?: throw IllegalStateException("AlarmManager unavailable")
        AlarmManagerCompat.setAndAllowWhileIdle(alarms, AlarmManager.RTC_WAKEUP, atMs, wakeIntent(context))
    }

    private fun cancelWake(context: Context) {
        runCatching { context.getSystemService(AlarmManager::class.java)?.cancel(wakeIntent(context)) }
    }

    private fun wakeIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext, WAKE_REQUEST,
        Intent(context.applicationContext, DoseDueActionReceiver::class.java).setAction(DoseDueNotifier.ACTION_WAKE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/** One reconcile pass; retries when cold startup, state loading, or Glance rendering fails so failures are never swallowed (`R1-02`). */
class DoseDueWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (DoseDueLoop.isSourceUnavailable(applicationContext) &&
            DoseDueLoop.awaitActionAdmission(applicationContext) == ColdActionAdmission.TimedOut) {
            return Result.retry()
        }
        val outcome = DoseDueLoop.reconcile(applicationContext)
        return DoseDueLoop.workerResultFor(outcome)
    }
}
