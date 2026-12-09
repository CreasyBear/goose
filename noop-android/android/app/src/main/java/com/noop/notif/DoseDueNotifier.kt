package com.noop.notif

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.noop.R
import com.noop.widget.DoseClock
import com.noop.widget.DoseDueLoop
import com.noop.widget.DoseDueState
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.DoseTakeResult
import com.noop.widget.DueDose
import com.noop.widget.GooseWidgetDeepLinks
import com.noop.widget.LowSupply
import com.noop.widget.lowSupplyCrossings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * One notice's words: the shade's [title] and [text] (names shown), and the name-free, amount-free [public] line the
 * secure lock screen shows instead of "Contents hidden".
 */
internal data class DoseNoticeCopy(val title: String, val text: String?, val public: String) {
    /** Names hidden: the shade says only what the lock screen says, because an amount can name a compound too. */
    fun hidden() = DoseNoticeCopy(public, null, public)
}

internal fun doseDueCopy(res: Resources, dueNow: List<DueDose>, hideNames: Boolean, nowSec: Long, clock: DoseClock): DoseNoticeCopy {
    val single = dueNow.singleOrNull()
    val copy = if (single == null) {
        val n = dueNow.size
        DoseNoticeCopy(
            res.getQuantityString(R.plurals.doses_w_n_doses_due, n, n),
            dueNow.joinToString(", ") { it.name },
            res.getQuantityString(R.plurals.doses_n_public_multi, n, n, clock.full(dueNow.minOf { it.dueAtSec })),
        )
    } else {
        val at = clock.full(single.dueAtSec)
        val overdue = single.isOverdue(nowSec)
        DoseNoticeCopy(
            res.getString(R.string.doses_n_name_amount, single.name, single.suggestion.quantity.formatCompact()),
            res.getString(if (overdue) R.string.doses_n_overdue_since else R.string.doses_n_due, at),
            res.getString(if (overdue) R.string.doses_n_public_overdue else R.string.doses_n_public_due, at),
        )
    }
    return if (hideNames) copy.hidden() else copy
}

/** The Undo notice names nothing either way; its deadline is a clock time, not "within 15 minutes". */
internal fun doseLoggedCopy(res: Resources, untilSec: Long, clock: DoseClock): DoseNoticeCopy = DoseNoticeCopy(
    res.getString(R.string.doses_n_dose_logged),
    res.getString(R.string.doses_n_undo_until, clock.full(untilSec)),
    res.getString(R.string.doses_n_public_logged, clock.full(untilSec)),
)

internal fun lowSupplyCopy(res: Resources, low: List<LowSupply>, hideNames: Boolean): DoseNoticeCopy {
    val copy = DoseNoticeCopy(
        res.getString(R.string.doses_w_running_low),
        low.joinToString(", ") { it.name },
        res.getQuantityString(R.plurals.doses_n_public_low, low.size, low.size),
    )
    return if (hideNames) copy.hidden() else copy
}

/**
 * The dose-due reminder and low-supply alert (AAPS / Loopr pattern): a due dose posts once per slot with
 * Taken and Snooze, Taken writes through the same idempotent slot write as the widget, and a supply alerts
 * once each time it crosses its low mark. Every notice is `VISIBILITY_PRIVATE` with a name-free public version.
 * Driven by [DoseDueLoop.reconcile], whose next wake is an alarm this file's receiver takes.
 */
object DoseDueNotifier {
    private const val CHANNEL = "noop_doses"
    private const val ID = 4260
    private const val TAG_DUE = "dose-due"
    private const val TAG_LOGGED = "dose-logged"
    private const val TAG_LOW = "dose-supply"
    internal const val ACTION_TAKEN = "com.noop.notif.DOSE_TAKEN"
    internal const val ACTION_SNOOZE = "com.noop.notif.DOSE_SNOOZE"
    internal const val ACTION_UNDO = "com.noop.notif.DOSE_UNDO"
    /** [DoseDueLoop]'s Doze-permitted wake (`AlarmManager.setAndAllowWhileIdle`). */
    internal const val ACTION_WAKE = "com.noop.notif.DOSE_WAKE"
    private const val EXTRA_SCHEDULE = "scheduleId"
    private const val EXTRA_DAY = "dayKey"

    internal fun publish(context: Context, state: DoseDueState, nowSec: Long) {
        val app = context.applicationContext
        // The names setting changed: what is showing is re-posted over itself in the new words, without a second alert.
        val reword = DoseLoopPrefs.takeReword(app)
        val dueNow = state.due.filter { it.dueAtSec <= nowSec && !it.alreadyLogged }
        val key = dueNow.joinToString("|") { it.slotKey }.ifEmpty { null }
        if (key == null || nowSec < DoseLoopPrefs.snoozeUntilSec(app)) {
            cancel(app, TAG_DUE)
            DoseLoopPrefs.setNotifiedSlots(app, null)
        } else if (key != DoseLoopPrefs.notifiedSlots(app)) {
            if (postDue(app, state, dueNow, nowSec)) DoseLoopPrefs.setNotifiedSlots(app, key)
        } else if (reword && isShowing(app, TAG_DUE)) {
            postDue(app, state, dueNow, nowSec, silent = true)
        }
        publishLow(app, state.lowSupply, reword)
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
                if (isShowing(app, TAG_LOW)) postLow(app, low, silent = true)
                DoseLoopPrefs.setLowAlerted(app, remember)
            }
        }
    }

    /** Reminders off: nothing this loop posted stays in the shade, the low-supply notice included. */
    internal fun clear(context: Context) {
        for (tag in listOf(TAG_DUE, TAG_LOGGED, TAG_LOW)) cancel(context, tag)
        DoseLoopPrefs.setNotifiedSlots(context, null)
        DoseLoopPrefs.setLowAlerted(context, emptySet())
    }

    private fun cancel(context: Context, tag: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(tag, ID) }
    }

    private fun isShowing(app: Context, tag: String): Boolean = runCatching {
        app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.tag == tag && it.id == ID }
    }.getOrDefault(false)

    internal suspend fun handle(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            ACTION_TAKEN -> {
                val scheduleId = intent.getStringExtra(EXTRA_SCHEDULE) ?: return
                val day = intent.getStringExtra(EXTRA_DAY) ?: return
                if (DoseDueLoop.take(app, scheduleId, day) is DoseTakeResult.Logged) {
                    postLogged(app, System.currentTimeMillis())
                } else {
                    // Nothing was written: redraw the reminder from what is due now, which drops Taken when ambiguous.
                    DoseLoopPrefs.setNotifiedSlots(app, null)
                    DoseDueLoop.reconcile(app)
                }
            }
            ACTION_SNOOZE -> DoseDueLoop.snooze(app)
            ACTION_UNDO -> {
                DoseDueLoop.undoLast(app)
                cancel(app, TAG_LOGGED)
            }
            // Reconciled here, inside the alarm's own window: a job enqueued now could wait out Doze.
            ACTION_WAKE -> DoseDueLoop.reconcile(app)
        }
    }

    private fun postDue(app: Context, state: DoseDueState, dueNow: List<DueDose>, nowSec: Long, silent: Boolean = false): Boolean {
        val single = dueNow.singleOrNull()
        val copy = doseDueCopy(app.resources, dueNow, DoseLoopPrefs.hideCompoundNames(app), nowSec, DoseClock.of(app))
        val uri = single?.let { GooseWidgetDeepLinks.doseDue(it.suggestion.compoundId) } ?: GooseWidgetDeepLinks.substances
        val actions = if (single == null) {
            // Several due is a choice: the shade opens the logger, and nothing is logged from here.
            listOf(NotificationCompat.Action.Builder(0, app.getString(R.string.doses_w_open), open(app, uri)).build())
        } else {
            // Taken only for the one dose a tap may log; anything ambiguous opens the logger instead.
            listOfNotNull(
                state.takeable?.takeIf { it == single }?.let { takenAction(app, it, state.dayKey) },
                unlockedAction(app.getString(R.string.doses_n_snooze), broadcast(app, ACTION_SNOOZE, 2)),
            )
        }
        return notify(app, TAG_DUE, notice(app, copy, uri, actions).setOnlyAlertOnce(silent))
    }

    /**
     * Taken writes a health record, so a secure lock screen asks for unlock first. API 31+ says so on the action;
     * below that the action opens the logger on the dose instead, which the keyguard holds until unlock.
     */
    internal fun takenAction(app: Context, dose: DueDose, dayKey: String, sdk: Int = Build.VERSION.SDK_INT): NotificationCompat.Action {
        val title = app.getString(R.string.doses_w_taken)
        if (sdk < Build.VERSION_CODES.S) {
            return NotificationCompat.Action.Builder(0, title, open(app, GooseWidgetDeepLinks.doseDue(dose.suggestion.compoundId), 5)).build()
        }
        return NotificationCompat.Action.Builder(0, title, broadcast(app, ACTION_TAKEN, 1, dose.suggestion.scheduleId, dayKey))
            .setAuthenticationRequired(true).build()
    }

    /** Snooze and Undo write no dose (Undo only reverses the wearer's own write), so neither needs unlock. */
    private fun unlockedAction(title: String, intent: PendingIntent) =
        NotificationCompat.Action.Builder(0, title, intent).setAuthenticationRequired(false).build()

    private fun postLogged(app: Context, nowMs: Long) {
        val copy = doseLoggedCopy(app.resources, (nowMs + DoseLoopPrefs.UNDO_WINDOW_MS) / 1_000L, DoseClock.of(app))
        val undo = unlockedAction(app.getString(R.string.doses_w_undo), broadcast(app, ACTION_UNDO, 3))
        val builder = notice(app, copy, GooseWidgetDeepLinks.substances, listOf(undo))
            .setTimeoutAfter(DoseLoopPrefs.UNDO_WINDOW_MS)
            .setSilent(true)
        notify(app, TAG_LOGGED, builder)
    }

    private fun postLow(app: Context, low: List<LowSupply>, silent: Boolean): Boolean {
        val copy = lowSupplyCopy(app.resources, low, DoseLoopPrefs.hideCompoundNames(app))
        return notify(app, TAG_LOW, notice(app, copy, GooseWidgetDeepLinks.substances, emptyList()).setOnlyAlertOnce(silent))
    }

    /** The shade notice, with its name-free public version carrying the same actions for the lock screen. */
    private fun notice(app: Context, copy: DoseNoticeCopy, uri: String, actions: List<NotificationCompat.Action>): NotificationCompat.Builder {
        val public = base(app, uri).setContentTitle(copy.public)
        val builder = base(app, uri)
            .setContentTitle(copy.title)
            .setContentText(copy.text)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        actions.forEach { public.addAction(it); builder.addAction(it) }
        return builder.setPublicVersion(public.build())
    }

    private fun base(app: Context, uri: String): NotificationCompat.Builder = NotificationCompat.Builder(app, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_goose)
        .setColor(gooseNotifAccentColor(app))
        .setContentIntent(open(app, uri))

    private fun open(app: Context, uri: String, requestCode: Int = 0): PendingIntent = PendingIntent.getActivity(
        app, requestCode, GooseWidgetDeepLinks.intent(app, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @SuppressLint("MissingPermission") // permission revocation and disabled channels are checked at delivery
    private fun notify(app: Context, tag: String, builder: NotificationCompat.Builder): Boolean = runCatching {
        val notifications = NotificationManagerCompat.from(app)
        if (!notifications.areNotificationsEnabled()) return false
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.doses_n_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        notifications.notify(tag, ID, builder.build())
        true
    }.getOrDefault(false)

    private fun broadcast(app: Context, action: String, requestCode: Int, scheduleId: String? = null, day: String? = null): PendingIntent =
        PendingIntent.getBroadcast(
            app, requestCode,
            Intent(app, DoseDueActionReceiver::class.java).setAction(action)
                .putExtra(EXTRA_SCHEDULE, scheduleId).putExtra(EXTRA_DAY, day),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/** Taken / Snooze / Undo from a dose notification, and the loop's wake alarm. Registered in the manifest by the R5 spine. */
class DoseDueActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                DoseDueNotifier.handle(context.applicationContext, intent)
            } catch (e: Exception) {
                Log.w("DoseDue", "action failed: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}
