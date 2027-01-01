package com.noop.notif

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.AtomicFile
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.noop.R
import com.noop.biohack.format.GooseFormatter
import com.noop.core.CoreBiohack
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.WidgetsAdapter
import com.noop.domain.GooseSessionClocks
import com.noop.sample.inSample
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.widget.ColdActionAdmission
import com.noop.widget.DoseActionDeadline
import com.noop.widget.DoseClock
import com.noop.widget.DoseDueLoop
import com.noop.widget.DoseDueState
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.DoseOffer
import com.noop.widget.DoseReceiverTakeOutcome
import com.noop.widget.DoseReceiverUndoOutcome
import com.noop.widget.DoseSnoozeResult
import com.noop.widget.DoseTakeResult
import com.noop.widget.DoseWidgetCommand
import com.noop.widget.DueDose
import com.noop.widget.GooseWidgetDeepLinks
import com.noop.widget.LowSupply
import com.noop.widget.UndoToken
import com.noop.widget.lowSupplyCrossings
import com.noop.widget.whyNot
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One notice's words: the shade's [title] and [text] (names shown), and the name-free, amount-free [public] line the
 * secure lock screen shows instead of "Contents hidden".
 */
internal data class DoseNoticeCopy(val title: String, val text: String?, val public: String) {
    /** Names hidden: the shade says only what the lock screen says, because an amount can name a compound too. */
    fun hidden() = DoseNoticeCopy(public, null, public)
}

internal fun doseDueCopy(res: Resources, dueNow: List<DueDose>, hideNames: Boolean, clock: DoseClock): DoseNoticeCopy {
    val single = dueNow.singleOrNull()
    val copy = if (single == null) {
        val n = dueNow.size
        DoseNoticeCopy(
            res.getQuantityString(R.plurals.doses_w_n_doses_due, n, n),
            dueNow.joinToString(", ") { it.name },
            res.getQuantityString(R.plurals.doses_n_public_multi, n, n, clock.time(dueNow.minOf { it.dueAtSec })),
        )
    } else {
        val at = clock.time(single.dueAtSec)
        val overdue = single.isOverdue
        DoseNoticeCopy(
            res.getString(R.string.doses_n_name_amount, single.name, GooseFormatter.amount(single.suggestion.quantity.amount, single.suggestion.quantity.unit).text),
            res.getString(if (overdue) R.string.doses_n_overdue_since else R.string.doses_n_due, at),
            res.getString(if (overdue) R.string.doses_n_public_overdue else R.string.doses_n_public_due, at),
        )
    }
    return if (hideNames) copy.hidden() else copy
}

/** The Undo notice names nothing either way; its deadline is a clock time, not "within 15 minutes". */
internal fun doseLoggedCopy(res: Resources, untilSec: Long, clock: DoseClock): DoseNoticeCopy = DoseNoticeCopy(
    res.getString(R.string.doses_n_dose_logged),
    res.getString(R.string.doses_n_undo_until, clock.time(untilSec)),
    res.getString(R.string.doses_n_public_logged, clock.time(untilSec)),
)

internal fun lowSupplyCopy(res: Resources, low: List<LowSupply>, hideNames: Boolean): DoseNoticeCopy {
    val copy = DoseNoticeCopy(
        res.getString(R.string.doses_w_running_low),
        low.joinToString(", ") { it.name },
        res.getQuantityString(R.plurals.doses_n_public_low, low.size, low.size),
    )
    return if (hideNames) copy.hidden() else copy
}

/** Whether a dose notice reaches the user, as the phone stands now. See [DoseDueNotifier.reach]. */
internal enum class DoseNoticeReach {
    Reaches,

    /** All notices of Goose are off on this phone. */
    AppIsOff,

    /** Only the notices about doses are off. */
    KindIsOff,

    NotInSample,
}

/**
 * The dose-due reminder and low-supply alert (AAPS / Loopr pattern): a due dose posts once per slot with
 * Taken and Snooze, Taken writes through the same idempotent slot write as the widget, and a supply alerts
 * once each time it crosses its low mark. Every notice is `VISIBILITY_PRIVATE` with a name-free public version.
 * Driven by [DoseDueLoop.reconcile], whose next wake is an alarm this file's receiver takes.
 *
 * Snooze is for the one dose that the notice named. The notice leaves that dose out until its snooze ends, and announces
 * any other at its own time. The version before gave every notice the same two buttons, and its Snooze says no dose. They are
 * called back at the first pass ([callBackSharedButtons]), and nobody guesses which dose such a tap meant ([handle]).
 *
 * The sample stops in each function that posts or clears, before any [PendingIntent] is made: one with the same request
 * code would put the sample's dose into the Taken button of the user's own reminder.
 */
object DoseDueNotifier {
    private const val CHANNEL = "noop_doses"
    private const val ID = 4260
    private const val TAG_DUE = "dose-due"
    private const val TAG_LOGGED = "dose-logged"
    private const val TAG_LOW = "dose-supply"
    internal const val ACTION_TAKEN = "com.noop.notif.DOSE_TAKEN"
    internal const val ACTION_SNOOZE = "com.noop.notif.DOSE_SNOOZE"
    private const val ACTION_DISMISS = "com.noop.notif.DOSE_DISMISS_UNDO"
    internal const val ACTION_DISMISS_DUE = "com.noop.notif.DOSE_DISMISS_DUE"
    private const val EXTRA_UNDO = "com.noop.notif.undoFingerprint"
    internal const val ACTION_UNDO = "com.noop.notif.DOSE_UNDO"
    /** [DoseDueLoop]'s Doze-permitted wake (`AlarmManager.setAndAllowWhileIdle`). */
    internal const val ACTION_WAKE = "com.noop.notif.DOSE_WAKE"
    private const val EXTRA_DRAWN = "drawn"
    private const val EXTRA_SLOT = "slotKey"
    private const val EXTRA_OVERDUE = "com.noop.notif.overdue"
    /** Stands where the due slots do, so the notice that the journal does not open is posted once. */
    private const val JOURNAL_SHUT = "journal-shut"
    private const val NOT_LOGGED_MS = 5L * 60_000L

    /**
     * What a page that offers reminders asks, and what a notice asks before it goes up ([notify]). The phone can turn off every
     * notice of Goose, or this one kind, by its channel. A channel that is not there yet is not off: the first notice makes it. The
     * sample posts nothing and asks the phone nothing.
     */
    internal fun reach(context: Context): DoseNoticeReach {
        if (inSample()) return DoseNoticeReach.NotInSample
        val app = context.applicationContext
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return DoseNoticeReach.AppIsOff
        val channel = app.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)
        return if (channel?.importance == NotificationManager.IMPORTANCE_NONE) DoseNoticeReach.KindIsOff else DoseNoticeReach.Reaches
    }

    @Synchronized internal fun publish(context: Context, state: DoseDueState, generation: Long = DoseDueLoop.currentGeneration(context)) {
        if (DoseDueLoop.isSourceUnavailable(context) || generation != DoseDueLoop.currentGeneration(context)) return
        val app = context.applicationContext
        // The names setting changed: what is showing is re-posted over itself in the new words, without a second alert.
        val reword = DoseLoopPrefs.takeReword(app)
        val hadSharedButtons = callBackSharedButtons(app)
        val dueNow = state.remindersDue
        val dismissal = DueNoticeDismissal(app.noBackupFilesDir)
        val shown = showing(app, TAG_DUE)
        var prior = DoseLoopPrefs.notifiedSlots(app)
        val slots = dueNow.joinToString("|") { it.slotKey }
        val key = if (dueNow.isEmpty()) null else DoseOffer.key(dueNow, generation)
        val slotDigest = key?.substringBefore(':')
        val userDismissed = slotDigest != null && dismissal.isDismissed(app, generation, slotDigest)
        // Reboot, restore, or cold-worker mask removed the active notification without a user swipe-dismiss.
        if (shown == null && prior != null && !userDismissed) {
            DoseLoopPrefs.clearNotifiedSlotsOnly(app)
            prior = null
        }
        if (key == null) {
            cancel(app, TAG_DUE)
            DoseLoopPrefs.setNotifiedSlots(app, null)
        } else if (userDismissed) {
            if (shown != null) cancel(app, TAG_DUE)
            if (prior != null) DoseLoopPrefs.clearNotifiedSlotsOnly(app)
        } else if (prior?.substringBeforeLast(":") != key || reword || hadSharedButtons) {
            val sameSlots = shown != null && (prior == slots || prior?.substringBefore(":") == slotDigest)
            dismissal.clear()
            val publication = key + ":" + UUID.randomUUID()
            if (postDue(app, state, dueNow, publication, slotDigest!!, generation, silent = sameSlots)) {
                DoseLoopPrefs.setNotifiedSlots(app, publication)
            }
        } else if (prior != null && dueNow.size == 1) {
            // The core woke us for a phase change. Keep the same buttons while visible.
            if (shown != null && shown.extras.getBoolean(EXTRA_OVERDUE) != dueNow.single().isOverdue) {
                postDue(app, state, dueNow, prior, slotDigest!!, generation, silent = true)
            }
        }
        publishLow(app, state.lowSupply, reword)
    }

    /** The dose journal does not open: one notice in the core's words, with nothing to take, until [publish] runs again. */
    internal fun publishShut(context: Context, hold: CoreBiohack.JournalHoldWire) {
        if (DoseDueLoop.isSourceUnavailable(context)) return
        val app = context.applicationContext
        cancel(app, TAG_LOGGED) // its Undo needs the journal
        if (DoseLoopPrefs.notifiedSlots(app) == JOURNAL_SHUT) return
        val copy = DoseNoticeCopy(hold.outsideTitle, hold.outsideMessage, hold.outsideTitle)
        if (notify(app, TAG_DUE, notice(app, copy, GooseWidgetDeepLinks.substances, emptyList()))) {
            DoseLoopPrefs.setNotifiedSlots(app, JOURNAL_SHUT)
        }
    }

    /**
     * Low supply alerts once per crossing. When some recover and some stay low, a notice still showing is re-posted
     * silently with what remains (and in its new words after a names change); when none remain it goes.
     */
    private fun publishLow(app: Context, low: List<LowSupply>, reword: Boolean = false) {
        val lowNow = low.mapTo(HashSet()) { it.compoundId }
        val alerted = DoseLoopPrefs.lowAlerted(app)
        val (fresh, remember) = lowSupplyCrossings(lowNow, alerted)
        when {
            lowNow.isEmpty() -> {
                cancel(app, TAG_LOW)
                if (alerted.isNotEmpty()) DoseLoopPrefs.setLowAlerted(app, remember)
            }
            // Not remembered when the post fails, so a supply still low alerts once notifications are allowed.
            fresh.isNotEmpty() -> if (postLow(app, low, silent = false)) DoseLoopPrefs.setLowAlerted(app, remember)
            lowNow != alerted || reword -> {
                if (showing(app, TAG_LOW) != null) postLow(app, low, silent = true)
                DoseLoopPrefs.setLowAlerted(app, remember)
            }
        }
    }

    /** Hide retained notices without reading or changing the live journal or its delivery pointers. */
    internal fun mask(context: Context) {
        if (DoseDueLoop.isSampleContext(context)) return
        val app = context.applicationContext
        for (tag in listOf(TAG_DUE, TAG_LOGGED, TAG_LOW)) cancel(app, tag)
        if (!DoseDueLoop.isSourceUnavailable(app)) {
            val prior = DoseLoopPrefs.notifiedSlots(app)
            val slotDigest = prior?.takeIf { it != JOURNAL_SHUT }?.substringBefore(':')
            val dismissed = slotDigest != null && slotDigest.length == 64 &&
                DueNoticeDismissal(app.noBackupFilesDir).isDismissed(app, DoseDueLoop.currentGeneration(app), slotDigest)
            if (prior != null && !dismissed) {
                DoseLoopPrefs.clearNotifiedSlotsOnly(app)
            }
        }
    }

    internal fun cancelDueNotice(context: Context) {
        if (DoseDueLoop.isSampleContext(context)) return
        cancel(context.applicationContext, TAG_DUE)
    }

    internal fun cancelLoggedNotice(context: Context) {
        if (DoseDueLoop.isSampleContext(context)) return
        cancel(context.applicationContext, TAG_LOGGED)
    }

    internal fun clearDueDismissal(context: Context) {
        if (inSample()) return
        runCatching { DueNoticeDismissal(context.applicationContext.noBackupFilesDir).clear() }
    }

    /** Reminders off: nothing this loop posted stays in the shade, the low-supply notice included. */
    internal fun clear(context: Context) {
        if (DoseDueLoop.isSourceUnavailable(context)) return
        mask(context)
        DoseLoopPrefs.setNotifiedSlots(context, null)
        DoseLoopPrefs.clearLastSnoozed(context)
        DoseLoopPrefs.setLowAlerted(context, emptySet())
    }

    /** Puts the lock screen's version, which names nothing, in the place of each notice that can name a compound. It does not alert. */
    @SuppressLint("MissingPermission") // it only changes what is up already
    @Synchronized internal fun hideNamesShown(app: Context) {
        if (inSample()) return
        runCatching {
            val shade = app.getSystemService(NotificationManager::class.java)
            for (shown in shade.activeNotifications.filter { it.id == ID && (it.tag == TAG_DUE || it.tag == TAG_LOW) }) {
                val nameless = shown.notification.publicVersion
                if (nameless == null) {
                    shade.cancel(shown.tag, ID)
                } else {
                    // A previous version copied the named PendingIntents to the public version.
                    // Keep only the name-free line until fresh, private buttons can be issued.
                    val title = nameless.extras.getCharSequence(Notification.EXTRA_TITLE)
                    shade.notify(shown.tag, ID, base(app, GooseWidgetDeepLinks.LOG_DOSE)
                        .setContentTitle(title).setDeleteIntent(shown.notification.deleteIntent)
                        .setOnlyAlertOnce(true).setSilent(true).build())
                }
            }
        }
    }

    private fun cancel(context: Context, tag: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(tag, ID) }
    }

    private fun showing(app: Context, tag: String): Notification? = runCatching {
        app.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.tag == tag && it.id == ID }?.notification
    }.getOrNull()

    /** [tappedAtSec] is when the button was tapped, also when the journal could only be asked later. */
    internal suspend fun handle(
        context: Context,
        intent: Intent,
        tappedAtSec: Long = GooseSessionClocks.current().nowSec(),
        admissionTimeoutMs: Long = DoseDueLoop.RECEIVER_ACTION_BUDGET_MS,
        deadline: DoseActionDeadline = DoseActionDeadline.fromBudgetMs(admissionTimeoutMs),
    ) {
        val app = context.applicationContext
        if (dismissed(app, intent)) return
        if (DoseWidgetCommand.handles(intent)) {
            DoseWidgetCommand.handle(app, intent, admissionTimeoutMs, deadline)
            return
        }
        // Wake alarms hand off immediately to durable background WorkManager reconciliation so the receiver
        // never blocks on cold startup, writer locks, SQLite reads, or Glance widget IPC.
        // Arm a bounded fallback alarm BEFORE awaiting WorkManager enqueue so neither async enqueue failure
        // nor abrupt process exit can ever consume Android's only wake without a durable successor.
        if (intent.action == ACTION_WAKE) {
            if (!DoseDueLoop.isSampleContext(app)) {
                DoseDueLoop.handoffWakeFromReceiver(app, deadline)
            }
            return
        }
        when (val admission = DoseDueLoop.awaitActionAdmission(app, deadline)) {
            ColdActionAdmission.Sample -> return
            ColdActionAdmission.Refused,
            ColdActionAdmission.TimedOut -> {
                if (admission == ColdActionAdmission.Refused) mask(app)
                when (intent.action) {
                    ACTION_TAKEN -> postActionFeedback(app, R.string.doses_n_not_logged, R.string.doses_n_not_saved)
                    ACTION_SNOOZE -> postActionFeedback(app, R.string.doses_n_not_snoozed, R.string.doses_n_not_snoozed_text)
                    ACTION_UNDO -> postActionFeedback(app, R.string.doses_n_not_undone, R.string.doses_n_not_undone_text)
                }
                return
            }
            ColdActionAdmission.Admitted -> Unit
        }
        val generation = intent.getLongExtra("generation", -1L)
        val publication = intent.getStringExtra("publication")
        val malformedPublication = publication != null && intent.data?.schemeSpecificPart != publication
        val offer = if (malformedPublication) null else publication?.let { DoseOffer(generation, it, true) }
        fun hasUnrelatedActiveUndo(excludeOperation: String? = null, excludeToken: UndoToken? = null): Boolean {
            val active = DoseLoopPrefs.issued(app, GooseSessionClocks.current().nowMs())?.token ?: return false
            if (excludeToken != null && active == excludeToken) return false
            if (excludeOperation != null && active.operation == excludeOperation && active.generation == generation) return false
            return showing(app, TAG_LOGGED)?.extras?.getString(EXTRA_UNDO) == active.fingerprint
        }

        when (intent.action) {
            ACTION_TAKEN -> {
                if (offer == null) {
                    DoseDueLoop.requestReconcileOrFallbackAlarm(app, deadline)
                    postActionFeedback(
                        app,
                        R.string.doses_n_not_logged,
                        R.string.doses_n_out_of_date,
                        preserveActiveUndo = hasUnrelatedActiveUndo(),
                    )
                    return
                }
                val op = offer.publication.substringAfterLast(':')
                suspend fun deliverNotificationTake(outcome: DoseReceiverTakeOutcome) {
                    when (outcome) {
                        DoseReceiverTakeOutcome.Sample,
                        DoseReceiverTakeOutcome.CommitInProgress,
                        DoseReceiverTakeOutcome.AlreadyCommittedByOffer -> Unit
                        DoseReceiverTakeOutcome.VerificationNeeded -> postActionFeedback(
                            app,
                            R.string.doses_n_check_logged,
                            R.string.doses_n_check_logged_text,
                            preserveActiveUndo = hasUnrelatedActiveUndo(excludeOperation = op),
                        )
                        DoseReceiverTakeOutcome.TimedOut,
                        DoseReceiverTakeOutcome.Refused -> postActionFeedback(
                            app,
                            R.string.doses_n_not_logged,
                            R.string.doses_n_not_saved,
                            preserveActiveUndo = hasUnrelatedActiveUndo(excludeOperation = op),
                        )
                        is DoseReceiverTakeOutcome.Finished -> when (val result = outcome.result) {
                            is DoseTakeResult.Logged -> Unit
                            DoseTakeResult.JournalShut -> postActionFeedback(
                                app,
                                R.string.doses_n_not_logged,
                                R.string.doses_n_not_saved,
                                preserveActiveUndo = hasUnrelatedActiveUndo(excludeOperation = op),
                            )
                            else -> result.whyNot?.let { why ->
                                postActionFeedback(
                                    app,
                                    R.string.doses_n_not_logged,
                                    why,
                                    preserveActiveUndo = hasUnrelatedActiveUndo(excludeOperation = op),
                                )
                            }
                        }
                    }
                }
                val outcome = DoseDueLoop.takeFromReceiver(app, offer, deadline) { detachedFailure ->
                    deliverNotificationTake(detachedFailure)
                }
                deliverNotificationTake(outcome)
            }
            ACTION_SNOOZE -> {
                if (offer == null) {
                    DoseDueLoop.requestReconcileOrFallbackAlarm(app, deadline)
                    postActionFeedback(
                        app,
                        R.string.doses_n_not_snoozed,
                        R.string.doses_n_out_of_date,
                        preserveActiveUndo = hasUnrelatedActiveUndo(),
                    )
                    return
                }
                val outcome = DoseDueLoop.snoozeFromReceiver(app, offer, tappedAtSec, deadline) { detachedFailure ->
                    detachedFailure.whyNot?.let { (what, why) ->
                        postActionFeedback(app, what, why, preserveActiveUndo = hasUnrelatedActiveUndo())
                    }
                }
                outcome.whyNot?.let { (what, why) ->
                    postActionFeedback(app, what, why, preserveActiveUndo = hasUnrelatedActiveUndo())
                }
            }
            ACTION_UNDO -> {
                val token = UndoToken.parse(intent.getStringExtra("receipt"))?.takeIf {
                    it.generation == generation && intent.data?.schemeSpecificPart == it.wire
                }
                if (token == null) {
                    DoseDueLoop.requestReconcileOrFallbackAlarm(app, deadline)
                    postActionFeedback(
                        app,
                        R.string.doses_n_not_undone,
                        R.string.doses_n_out_of_date,
                        preserveActiveUndo = hasUnrelatedActiveUndo(),
                    )
                    return
                }
                suspend fun deliverUndoOutcome(outcome: DoseReceiverUndoOutcome) {
                    val now = GooseSessionClocks.current().nowMs()
                    when (outcome) {
                        DoseReceiverUndoOutcome.Sample,
                        DoseReceiverUndoOutcome.CommitInProgress -> Unit
                        is DoseReceiverUndoOutcome.TimedOut,
                        is DoseReceiverUndoOutcome.Refused -> {
                            val active = (outcome as? DoseReceiverUndoOutcome.TimedOut)?.activeToken
                                ?: (outcome as? DoseReceiverUndoOutcome.Refused)?.activeToken
                            if (active == token) postNotUndone(app, token, now)
                            else postActionFeedback(
                                app,
                                R.string.doses_n_not_undone,
                                R.string.doses_n_not_undone_text,
                                preserveActiveUndo = active != null,
                            )
                        }
                        is DoseReceiverUndoOutcome.Completed -> when (val answer = outcome.result) {
                            is IntakeUndoResult.Undone,
                            is IntakeUndoResult.Recovered,
                            IntakeUndoResult.AlreadyUndone -> cancel(app, TAG_LOGGED)
                            is IntakeUndoResult.Failed -> if (answer.isChangedSince) {
                                postActionFeedback(
                                    app,
                                    R.string.doses_n_kept,
                                    R.string.doses_n_changed_since,
                                    preserveActiveUndo = outcome.activeToken != null && outcome.activeToken != token,
                                )
                            } else if (outcome.activeToken == token) {
                                postNotUndone(app, token, now)
                            } else {
                                postActionFeedback(
                                    app,
                                    R.string.doses_n_not_undone,
                                    R.string.doses_n_not_undone_text,
                                    preserveActiveUndo = outcome.activeToken != null,
                                )
                            }
                            IntakeUndoResult.NoRollbackBound -> if (outcome.activeToken == token) {
                                postNotUndone(app, token, now)
                            } else {
                                postActionFeedback(
                                    app,
                                    R.string.doses_n_not_undone,
                                    R.string.doses_n_not_undone_text,
                                    preserveActiveUndo = outcome.activeToken != null,
                                )
                            }
                            IntakeUndoResult.WindowExpired -> {
                                if (outcome.activeToken == null) cancel(app, TAG_LOGGED)
                                postActionFeedback(
                                    app,
                                    R.string.doses_n_not_undone,
                                    R.string.doses_n_out_of_date,
                                    preserveActiveUndo = outcome.activeToken != null && outcome.activeToken != token,
                                )
                            }
                        }
                    }
                }
                val outcome = DoseDueLoop.undoFromReceiver(app, token, deadline) { detachedFailure ->
                    deliverUndoOutcome(detachedFailure)
                }
                deliverUndoOutcome(outcome)
            }
        }
    }

    /**
     * Takes back the two buttons that every notice of the version before had in common, wherever one still stands: a watch, or a
     * shade that is slow. True when there were any, and then the notice that shows them is posted once more. [broadcast] gives
     * each dose buttons of its own, and those are never found here.
     */
    private fun callBackSharedButtons(app: Context): Boolean = listOf(ACTION_TAKEN to 1, ACTION_SNOOZE to 2).mapNotNull { (action, code) ->
        PendingIntent.getBroadcast(
            app, code, Intent(app, DoseDueActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        )
    }.onEach { it.cancel() }.isNotEmpty()

    private fun postDue(
        app: Context,
        state: DoseDueState,
        dueNow: List<DueDose>,
        publication: String,
        slotDigest: String,
        generation: Long,
        silent: Boolean = false,
    ): Boolean {
        val single = dueNow.singleOrNull()
        val isHidden = DoseLoopPrefs.hideCompoundNames(app)
        val copy = doseDueCopy(app.resources, dueNow, isHidden, DoseClock.of())
        val uri = GooseWidgetDeepLinks.LOG_DOSE
        val openIt = NotificationCompat.Action.Builder(0, app.getString(R.string.doses_w_open),
            open(app, uri, requestCode = publication.hashCode(), scheduleId = single?.suggestion?.scheduleId.takeUnless { isHidden })).build()
        val actions = if (single == null) {
            // Several due is a choice: the shade opens the logger, and nothing is logged from here.
            listOf(openIt)
        } else {
            // Taken only for the one dose a tap may log, and only when the notice names it; anything else opens the logger instead.
            listOf(
                state.takeable?.takeIf { it == single && !isHidden }?.let { takenAction(app, it, publication = publication) } ?: openIt,
                unlockedAction(app.getString(R.string.doses_n_snooze), broadcast(app, ACTION_SNOOZE, 2, single.slotKey.takeUnless { isHidden }, publication = publication)),
            )
        }
        // A lock screen must never carry the named action extras, even when the private shade shows them.
        val publicActions = if (single == null || isHidden) actions else listOf(
            if (state.takeable == single && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                NotificationCompat.Action.Builder(0, app.getString(R.string.doses_w_taken),
                    broadcast(app, ACTION_TAKEN, 11, publication = publication)).setAuthenticationRequired(true).build()
            else NotificationCompat.Action.Builder(0, actions.first().title, open(app, uri)).build(),
            unlockedAction(app.getString(R.string.doses_n_snooze), broadcast(app, ACTION_SNOOZE, 12, publication = publication)),
        )
        val builder = notice(app, copy, uri, actions, publicActions)
            .setDeleteIntent(dueDeleteIntent(app, slotDigest, generation))
            .setOnlyAlertOnce(silent)
            .setSilent(silent)
        builder.extras.putBoolean(EXTRA_OVERDUE, single?.isOverdue == true)
        return notify(app, TAG_DUE, builder)
    }

    /**
     * Taken writes a health record, so a secure lock screen asks for unlock first. API 31+ says so on the action;
     * below that the action opens the logger on the dose instead, which the keyguard holds until unlock.
     */
    internal fun takenAction(app: Context, dose: DueDose, sdk: Int = Build.VERSION.SDK_INT, publication: String? = null): NotificationCompat.Action {
        val title = app.getString(R.string.doses_w_taken)
        if (sdk < Build.VERSION_CODES.S) {
            return NotificationCompat.Action.Builder(0, title, open(app, GooseWidgetDeepLinks.LOG_DOSE, 5)).build()
        }
        return NotificationCompat.Action.Builder(0, title, broadcast(app, ACTION_TAKEN, 1, dose.slotKey, dose.drawn, publication, dose.suggestion.scheduleId))
            .setAuthenticationRequired(true).build()
    }

    /** Snooze and Undo write no dose (Undo only reverses the wearer's own write), so neither needs unlock. */
    private fun unlockedAction(title: String, intent: PendingIntent) =
        NotificationCompat.Action.Builder(0, title, intent).setAuthenticationRequired(false).build()

    private fun dueDeleteIntent(app: Context, slotDigest: String, generation: Long): PendingIntent {
        val intent = Intent(app, DoseDueActionReceiver::class.java).setAction(ACTION_DISMISS_DUE)
            .setData(Uri.fromParts("dose-due-dismiss", "$generation:$slotDigest", null))
            .putExtra("generation", generation)
            .putExtra("slotDigest", slotDigest)
        return PendingIntent.getBroadcast(app, 6, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun deleteIntent(app: Context, token: UndoToken): PendingIntent {
        val intent = Intent(app, DoseDueActionReceiver::class.java).setAction(ACTION_DISMISS)
            .setData(Uri.fromParts("dose-dismiss", token.fingerprint, null))
            .putExtra("generation", token.generation)
        return PendingIntent.getBroadcast(app, 4, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    internal fun dismissed(app: Context, intent: Intent): Boolean {
        if (intent.action == ACTION_DISMISS_DUE) {
            if (DoseDueLoop.isSampleContext(app)) return true
            val generation = intent.getLongExtra("generation", -1L)
            val slotDigest = intent.getStringExtra("slotDigest")
                ?.takeIf { intent.data?.scheme == "dose-due-dismiss" && intent.data?.schemeSpecificPart == "$generation:$it" }
                ?: return true
            if (generation < 0L || slotDigest.length != 64 || slotDigest.any { it !in "0123456789abcdef" }) return true
            runCatching { DueNoticeDismissal(app.noBackupFilesDir).dismiss(app, generation, slotDigest) }
            return true
        }
        if (intent.action != ACTION_DISMISS) return false
        if (DoseDueLoop.isSampleContext(app)) return true
        val generation = intent.getLongExtra("generation", -1L)
        val data = intent.data ?: return true
        val legacy = data.scheme == "dose"
        val fingerprint = when {
            legacy -> UndoToken.parse(intent.getStringExtra("receipt"))?.takeIf {
                it.generation == generation && it.wire == data.schemeSpecificPart
            }?.fingerprint
            data.scheme == "dose-dismiss" -> data.schemeSpecificPart
            else -> null
        } ?: return true
        if (generation < 0L || fingerprint.length != 64 || fingerprint.any { it !in "0123456789abcdef" }) return true

        // Finish the installation-local write before returning from onReceive, even on a barred cold start.
        val id = UndoNoticeDelivery.Identity(generation, fingerprint)
        synchronized(this) {
            val recorded = runCatching { UndoNoticeDelivery(app.noBackupFilesDir).dismiss(id, legacy) }
            if (recorded.getOrNull() == false) return true
            // If the file system refused the write, an admitted receiver can still clear the exact live debt.
            if (DoseDueLoop.isSourceUnavailable(app) || DoseDueLoop.currentGeneration(app) != generation) return true
            val current = UndoToken.parse(DoseLoopPrefs.delivery(app)) ?: return true
            if (current.generation == generation && current.fingerprint == fingerprint) {
                DoseLoopPrefs.finishDelivery(app, current.wire)
            }
        }
        return true
    }

    @Synchronized internal fun showRecoveredUndo(app: Context, token: UndoToken, nowMs: Long): Boolean {
        if (DoseLoopPrefs.issued(app, nowMs)?.token != token || DoseLoopPrefs.delivery(app) != token.wire ||
            !DoseLoopPrefs.reminders(app)) return false
        val id = UndoNoticeDelivery.Identity(token.generation, token.fingerprint)
        if (!UndoNoticeDelivery(app.noBackupFilesDir).prepare(id)) return true
        if (reach(app) != DoseNoticeReach.Reaches) return false
        // A kill between notify and acknowledgment leaves the same notice in the shade. Do not reset its timeout.
        if (app.getSystemService(NotificationManager::class.java).activeNotifications.any {
                it.id == ID && it.tag == TAG_LOGGED && it.notification.extras.getString(EXTRA_UNDO) == token.fingerprint
            }) return true
        val copy = doseLoggedCopy(app.resources, (token.atMs + DoseLoopPrefs.UNDO_WINDOW_MS) / 1_000L, DoseClock.of())
        val undo = unlockedAction(app.getString(R.string.doses_w_undo), broadcast(app, ACTION_UNDO, 3, undo = token))
        val builder = notice(app, copy, GooseWidgetDeepLinks.substances, listOf(undo))
            .setExtras(android.os.Bundle().apply { putString(EXTRA_UNDO, token.fingerprint) })
            .setDeleteIntent(deleteIntent(app, token))
            .setSilent(true).setOnlyAlertOnce(true)
        val now = GooseSessionClocks.current().nowMs()
        if (DoseLoopPrefs.issued(app, now)?.token != token || DoseLoopPrefs.delivery(app) != token.wire) return false
        return notify(app, TAG_LOGGED, builder.setTimeoutAfter(DoseLoopPrefs.UNDO_WINDOW_MS - (now - token.atMs)))
    }

    /**
     * Safe, name-free confirmation posted when a Take has definitively committed to the journal
     * but post-commit verification/Undo delivery failed transiently. Does not set [EXTRA_UNDO] or
     * clear [DoseLoopPrefs.delivery], so the next reconcile cleanly upgrades it with the verified Undo action.
     */
    @Synchronized internal fun postSavedConfirmationFallback(app: Context, atMs: Long): Boolean {
        if (DoseDueLoop.isSourceUnavailable(app) || !DoseLoopPrefs.reminders(app)) return false
        val title = app.getString(R.string.doses_n_dose_logged)
        val copy = DoseNoticeCopy(title, null, title)
        val now = GooseSessionClocks.current().nowMs()
        val remainingMs = (DoseLoopPrefs.UNDO_WINDOW_MS - (now - atMs)).coerceIn(NOT_LOGGED_MS, DoseLoopPrefs.UNDO_WINDOW_MS)
        val builder = notice(app, copy, GooseWidgetDeepLinks.substances, emptyList())
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(remainingMs)
        return notify(app, TAG_LOGGED, builder)
    }

    /**
     * Explicit name-free wearer feedback whenever a notification action tap is refused, times out, fails to save,
     * or targets a stale publication. Preserves any unrelated active Undo button in [TAG_LOGGED] by falling back to
     * a main-thread Toast whenever the shade cannot be used.
     */
    @SuppressLint("MissingPermission")
    internal suspend fun postActionFeedback(
        app: Context,
        @StringRes what: Int,
        @StringRes why: Int,
        preserveActiveUndo: Boolean = false,
    ) {
        if (DoseDueLoop.isSampleContext(app)) return
        val title = app.getString(what)
        val text = app.getString(why)
        val copy = DoseNoticeCopy(title, text, title)
        val posted = if (preserveActiveUndo) false else runCatching {
            if (reach(app) != DoseNoticeReach.Reaches) return@runCatching false
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, app.getString(R.string.doses_n_channel), NotificationManager.IMPORTANCE_DEFAULT),
            )
            val notification = notice(app, copy, GooseWidgetDeepLinks.substances, emptyList())
                .setTimeoutAfter(NOT_LOGGED_MS)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .build()
            if (reach(app) != DoseNoticeReach.Reaches) return@runCatching false
            NotificationManagerCompat.from(app).notify(TAG_LOGGED, ID, notification)
            true
        }.getOrDefault(false)
        if (!posted) {
            val said = "$title. $text"
            withContext(Dispatchers.Main.immediate) { Toast.makeText(app, said, Toast.LENGTH_LONG).show() }
        }
    }

    /** In the place of "Dose logged", which is still so. The Undo can be tapped again while its window is open. */
    @SuppressLint("MissingPermission")
    private suspend fun postNotUndone(app: Context, token: UndoToken, nowMs: Long) {
        if (DoseDueLoop.isSampleContext(app)) return
        val remainingMs = (DoseLoopPrefs.UNDO_WINDOW_MS - (nowMs - token.atMs)).coerceAtLeast(NOT_LOGGED_MS)
        val title = app.getString(R.string.doses_n_not_undone)
        val text = app.getString(R.string.doses_n_not_undone_text)
        val again = unlockedAction(app.getString(R.string.doses_w_undo), broadcast(app, ACTION_UNDO, 3, undo = token))
        val copy = DoseNoticeCopy(title, text, title)
        val posted = notify(app, TAG_LOGGED, notice(app, copy, GooseWidgetDeepLinks.substances, listOf(again)).setTimeoutAfter(remainingMs).setSilent(true))
        if (!posted) {
            val said = "$title. $text"
            withContext(Dispatchers.Main.immediate) { Toast.makeText(app, said, Toast.LENGTH_LONG).show() }
        }
    }

    internal suspend fun postUnexpectedFailureFeedback(app: Context, intent: Intent) {
        if (DoseDueLoop.isSampleContext(app)) return
        val nowMs = GooseSessionClocks.current().nowMs()
        when (intent.action) {
            ACTION_WAKE -> {
                runCatchingCancellable { DoseDueLoop.armFallbackWakeAfterFailure(app, nowMs) }
            }
            ACTION_TAKEN -> {
                val generation = intent.getLongExtra("generation", -1L)
                val publication = intent.getStringExtra("publication")
                val offer = publication?.takeIf { intent.data?.schemeSpecificPart == it }?.let { DoseOffer(generation, it, true) }
                if (offer != null && DoseLoopPrefs.wasTakenByOffer(app, offer, nowMs)) {
                    runCatchingCancellable { DoseDueLoop.requestReconcileOrFallbackAlarm(app) }
                    return
                }
                if (offer != null && DoseLoopPrefs.hasPendingOffer(app, offer)) {
                    runCatchingCancellable { DoseDueLoop.requestReconcileOrFallbackAlarm(app) }
                    postActionFeedback(app, R.string.doses_n_check_logged, R.string.doses_n_check_logged_text, preserveActiveUndo = true)
                    return
                }
                postActionFeedback(app, R.string.doses_n_not_logged, R.string.doses_n_not_saved, preserveActiveUndo = true)
            }
            ACTION_SNOOZE -> {
                val generation = intent.getLongExtra("generation", -1L)
                val publication = intent.getStringExtra("publication")
                val offer = publication?.takeIf { intent.data?.schemeSpecificPart == it }?.let { DoseOffer(generation, it, true) }
                if (offer != null && DoseLoopPrefs.wasSnoozed(app, offer)) {
                    val successorArmed = runCatchingCancellable { DoseDueLoop.requestReconcileOrFallbackAlarm(app) }.getOrDefault(false)
                    if (!successorArmed) {
                        postActionFeedback(
                            app,
                            R.string.doses_n_snoozed_no_wake,
                            R.string.doses_n_snoozed_no_wake_text,
                            preserveActiveUndo = true,
                        )
                    }
                    return
                }
                postActionFeedback(app, R.string.doses_n_not_snoozed, R.string.doses_n_not_snoozed_text, preserveActiveUndo = true)
            }
            ACTION_UNDO -> postActionFeedback(app, R.string.doses_n_not_undone, R.string.doses_n_not_undone_text, preserveActiveUndo = true)
            "com.noop.widget.TAKE" -> {
                val generation = intent.getLongExtra("generation", -1L)
                val identity = intent.getStringExtra("operation")
                val offer = identity?.takeIf { intent.hasCategory("com.noop.widget.$it") }?.let { DoseOffer(generation, it, false) }
                if (offer != null && DoseLoopPrefs.wasTakenByOffer(app, offer, nowMs)) {
                    runCatchingCancellable { DoseDueLoop.requestReconcileOrFallbackAlarm(app) }
                    return
                }
                if (offer != null && DoseLoopPrefs.hasPendingOffer(app, offer)) {
                    runCatchingCancellable { DoseDueLoop.requestReconcileOrFallbackAlarm(app) }
                    com.noop.widget.sayNothingDone(app, R.string.doses_n_check_logged, R.string.doses_n_check_logged_text)
                    return
                }
                com.noop.widget.sayNothingDone(app, R.string.doses_n_not_logged, R.string.doses_n_not_saved)
            }
            "com.noop.widget.UNDO" -> com.noop.widget.sayNothingDone(app, R.string.doses_n_not_undone, R.string.doses_n_not_undone_text)
        }
    }

    private fun postLow(app: Context, low: List<LowSupply>, silent: Boolean): Boolean {
        val copy = lowSupplyCopy(app.resources, low, DoseLoopPrefs.hideCompoundNames(app))
        return notify(app, TAG_LOW, notice(app, copy, GooseWidgetDeepLinks.substances, emptyList()).setOnlyAlertOnce(silent))
    }

    /** The public version carries only opaque action identities. */
    private fun notice(
        app: Context, copy: DoseNoticeCopy, uri: String, actions: List<NotificationCompat.Action>,
        publicActions: List<NotificationCompat.Action> = actions,
    ): NotificationCompat.Builder {
        val public = base(app, uri).setContentTitle(copy.public)
        val builder = base(app, uri)
            .setContentTitle(copy.title)
            .setContentText(copy.text)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        publicActions.forEach { public.addAction(it) }
        actions.forEach { builder.addAction(it) }
        return builder.setPublicVersion(public.build())
    }

    private fun base(app: Context, uri: String): NotificationCompat.Builder = NotificationCompat.Builder(app, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_goose)
        .setColor(gooseNotifAccentColor(app))
        .setContentIntent(open(app, uri))

    private fun open(app: Context, uri: String, requestCode: Int = 0, scheduleId: String? = null): PendingIntent = PendingIntent.getActivity(
        app, 31 * requestCode + DoseDueLoop.currentGeneration(app).hashCode(), GooseWidgetDeepLinks.intent(app, uri, DoseDueLoop.currentGeneration(app)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (scheduleId != null) putExtra("scheduleId", scheduleId) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** False when the phone would drop the notice, or it did not go up. Then nobody was told, and no caller writes down that they were. */
    @SuppressLint("MissingPermission") // [reach] asks for it
    private fun notify(app: Context, tag: String, builder: NotificationCompat.Builder): Boolean = runCatching {
        if (DoseDueLoop.isSourceUnavailable(app) || reach(app) != DoseNoticeReach.Reaches) return false
        val notifications = NotificationManagerCompat.from(app)
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.doses_n_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val notification = builder.build()
        if (DoseDueLoop.isSourceUnavailable(app) || reach(app) != DoseNoticeReach.Reaches || !DoseLoopPrefs.reminders(app)) return false
        notifications.notify(tag, ID, notification)
        reach(app) == DoseNoticeReach.Reaches
    }.getOrDefault(false)

    /**
     * The button of a notice. Android keeps one `PendingIntent` for all intents that differ in nothing but their extras, and an
     * update changes it in the notices that already hold it. So what the notice drew, or the slot, is in the data as well: each dose
     * has a button of its own, and that of an older notice never acts on a later dose or takes another amount.
     */
    private fun broadcast(
        app: Context, action: String, requestCode: Int, slotKey: String? = null, drawn: String? = null,
        publication: String? = null, scheduleId: String? = null, undo: UndoToken? = null,
    ): PendingIntent {
        val receipt = undo?.wire
        val identity = publication ?: receipt
        val intent = Intent(app, DoseDueActionReceiver::class.java).setAction(action)
            .setData(identity?.let { Uri.fromParts("dose", it, null) })
            .apply {
                if (drawn != null) putExtra(EXTRA_DRAWN, drawn)
                if (slotKey != null) putExtra(EXTRA_SLOT, slotKey)
                if (scheduleId != null) putExtra("scheduleId", scheduleId)
            }
            .putExtra("generation", undo?.generation ?: DoseDueLoop.currentGeneration(app)).putExtra("publication", publication).putExtra("receipt", receipt)
        return PendingIntent.getBroadcast(app, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** Installation-local opaque marker recording only explicit user swipe-dismissal of the active due-dose notice. */
internal class DueNoticeDismissal(noBackupFilesDir: File) {
    private val file = AtomicFile(File(noBackupFilesDir, "goose.due-dismissed"))

    private fun bootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    }.getOrDefault(0)

    private fun token(context: Context, generation: Long, slotDigest: String): String =
        WidgetsAdapter.digest("due-dismiss|${bootCount(context)}|$generation|$slotDigest")

    fun dismiss(context: Context, generation: Long, slotDigest: String) = synchronized(lock) {
        val digest = token(context, generation, slotDigest)
        if (read() == digest) return@synchronized
        val stream = file.startWrite()
        try {
            stream.write(digest.encodeToByteArray())
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Throwable) {
            file.failWrite(stream)
            throw failure
        }
    }

    fun isDismissed(context: Context, generation: Long, slotDigest: String): Boolean = synchronized(lock) {
        read() == token(context, generation, slotDigest)
    }

    fun clear() = synchronized(lock) { file.delete() }

    private fun read(): String? = try {
        file.readFully().decodeToString()
    } catch (missing: FileNotFoundException) {
        if (file.baseFile.exists()) throw missing
        null
    }

    private companion object {
        val lock = Any()
    }
}

/** Taken / Snooze / Undo from a dose notification, and the loop's wake alarm. Registered in the manifest by the R5 spine. */
class DoseDueActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (DoseDueNotifier.dismissed(app, intent)) return
        val deadline = DoseActionDeadline.fromBudgetMs(DoseDueLoop.RECEIVER_ACTION_BUDGET_MS)
        val tappedAtSec = GooseSessionClocks.current().nowSec()
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                DoseDueNotifier.handle(app, intent, tappedAtSec, deadline = deadline)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w("DoseDue", "action failed: ${e.javaClass.simpleName}")
                runCatching { DoseDueNotifier.postUnexpectedFailureFeedback(app, intent) }
            } finally {
                pending.finish()
            }
        }
    }
}
