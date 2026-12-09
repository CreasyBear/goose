package com.noop.widget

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
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkCatalogRegistry
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.runCatchingCancellable
import com.noop.notif.DoseDueActionReceiver
import com.noop.notif.DoseDueNotifier
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.biohack.formatPkChipLabel
import com.noop.ui.biohack.resolveNextScheduledDose
import com.noop.ui.logicalDay
import com.noop.ui.today.CaptureReversal
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A scheduled dose that is due today, under the slot key the in-app logger confirms it with. */
internal data class DueDose(
    val suggestion: PkScheduledDoseSuggestion,
    val spec: PkCompoundSpec?,
    val slotKey: String,
    /** Today's scheduled time; the reminder waits for it even when the interval has already elapsed. */
    val dueAtSec: Long,
    /** The slot already holds a dose, so another tap could only be deduplicated away. */
    val alreadyLogged: Boolean,
) {
    val name: String get() = formatConsumerCompoundName(suggestion.compoundId, suggestion.compoundName)

    /** Amber and "Overdue" only once the dose has waited [OVERDUE_AFTER_SEC], so a reminder that lands on time says "Due". */
    fun isOverdue(nowSec: Long): Boolean = nowSec >= dueAtSec + OVERDUE_AFTER_SEC

    companion object {
        const val OVERDUE_AFTER_SEC = 30L * 60L
    }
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
     * slot is already confirmed: the honest floor opens the logger instead of guessing.
     */
    val takeable: DueDose? get() = due.singleOrNull()?.takeIf { it.spec != null && !it.alreadyLogged }
}

internal sealed interface DoseTakeResult {
    data class Logged(val receipt: UndoableCommitReceipt, val name: String? = null) : DoseTakeResult
    data object NotTakeable : DoseTakeResult
}

/**
 * The dose-due loop's pure core: which scheduled dose is due, and the one write a widget or notification tap
 * makes. Both go through the in-app path — [resolveNextScheduledDose] for "due" and the same staged item the
 * Substances screen's scheduled row commits through [IntakeCommitExecutor] — so a tap from the home screen
 * stores exactly what the app would (offset, provenance, slot), and the store's slot key makes it idempotent.
 */
internal object DoseDueSlots {
    /** The window the in-app logger resolves schedules against (`loadDoseLoggerSnapshotOffMain`). */
    private const val LOOKBACK_SEC = 45L * 86_400L

    /** Process-wide: a tap's write and every reconcile run one at a time, so two passes never both read `notifiedSlots`. */
    val lock = Mutex()

    fun slotKey(scheduleId: String, day: LocalDate): String = "sched:$scheduleId:$day"

    fun resolve(store: BiohackStore, specs: List<PkCompoundSpec>, nowSec: Long, zone: ZoneId): DoseDueState {
        val day = logicalDay(Instant.ofEpochSecond(nowSec).atZone(zone))
        val lookback = store.dosesForWindow(nowSec - LOOKBACK_SEC, nowSec + 86_400L)
        fun spec(id: String) = specs.firstOrNull { it.id.equals(id, ignoreCase = true) }
        val resolved = store.activeSchedules().mapNotNull { s ->
            resolveNextScheduledDose(s, spec(s.compoundId)?.name ?: s.compoundId, lookback, nowSec, zone)?.let { s to it }
        }
        val due = resolved.filter { it.second.isDue }.map { (s, sug) ->
            val slot = slotKey(sug.scheduleId, day)
            DueDose(sug, spec(sug.compoundId), slot, scheduledAtSec(s, day, zone), store.findDoseByExternalRef(slot) != null)
        }
        val upcoming = resolved.filterNot { it.second.isDue }.map { (s, sug) -> sug to dueFlipSec(s, sug, lookback.lastLoggedSec(s)) }
        val low = store.listInventory().filter { it.isLowSupply }.map { item ->
            LowSupply(item.compoundId, formatConsumerCompoundName(item.compoundId, spec(item.compoundId)?.name ?: item.compoundId))
        }
        val soonest = upcoming.minByOrNull { it.second }
        return DoseDueState(
            dayKey = day.toString(),
            due = due,
            next = soonest?.first,
            nextAtSec = soonest?.second,
            lowSupply = low,
            // A due dose wakes at its time and again when it turns overdue, so the widget's word follows it.
            wakeAtSec = (upcoming.map { it.second } + due.flatMap { listOf(it.dueAtSec, it.dueAtSec + DueDose.OVERDUE_AFTER_SEC) })
                .filter { it > nowSec }.minOrNull(),
        )
    }

    // Mirrors resolveNextScheduledDose: today's time is the schedule's start time-of-day on the logical day.
    private fun scheduledAtSec(s: DoseSchedule, day: LocalDate, zone: ZoneId): Long =
        maxOf(s.startEpochSec, day.atTime(Instant.ofEpochSecond(s.startEpochSec).atZone(zone).toLocalTime()).atZone(zone).toEpochSecond())

    private fun List<com.noop.biohack.DoseEvent>.lastLoggedSec(s: DoseSchedule): Long? =
        filter { it.scheduleId == s.id || it.compoundId.equals(s.compoundId, ignoreCase = true) }.maxOfOrNull { it.takenAtEpochSec }

    // A not-due suggestion always has a last dose: it is what the interval is counted from.
    private fun dueFlipSec(s: DoseSchedule, sug: PkScheduledDoseSuggestion, lastLogged: Long?): Long =
        (lastLogged ?: s.startEpochSec) + (sug.intervalHours * 3_600.0).roundToLong().coerceAtLeast(3_600L)

    /**
     * Logs [scheduleId]'s due dose for [dayKey], or nothing. Re-resolved under a lock at tap time rather than
     * trusting what was rendered, so a double tap or a redelivered broadcast finds the slot no longer due.
     */
    suspend fun take(
        store: BiohackStore,
        food: IntakeFoodBackend,
        specs: List<PkCompoundSpec>,
        scheduleId: String,
        dayKey: String,
        nowSec: Long,
        zone: ZoneId,
        nowMs: Long = nowSec * 1_000L,
    ): DoseTakeResult = lock.withLock {
        val state = resolve(store, specs, nowSec, zone)
        val dose = state.takeable?.takeIf { it.suggestion.scheduleId == scheduleId && state.dayKey == dayKey }
            ?: return@withLock DoseTakeResult.NotTakeable
        val spec = checkNotNull(dose.spec)
        val sug = dose.suggestion
        // Field for field what SubstancesScreen.commitScheduled stages for the same row.
        val staged = StagedIntakeItem.Dose(
            key = "dose:${dose.slotKey}",
            compoundSpec = spec,
            label = formatPkChipLabel(spec),
            quantity = sug.quantity,
            route = sug.route,
            formulation = sug.formulation,
            note = sug.stepLabel,
            scheduleId = sug.scheduleId,
            scheduleSlotKey = dose.slotKey,
            sourceKind = DoseSourceKind.SCHEDULE,
        )
        val takenAt = resolveDefaultCaptureEpochSec(LocalDate.parse(dayKey), Instant.ofEpochSecond(nowSec), zone)
        val receipt = IntakeCommitExecutor.commit(listOf(staged), takenAt, dayKey, null, store, food, zone, nowEpochMs = nowMs)
        if (receipt.insertedDoseIds.isEmpty()) DoseTakeResult.NotTakeable else DoseTakeResult.Logged(receipt, dose.name)
    }

    fun encodeReceipt(receipt: UndoableCommitReceipt): String =
        JSONObject().put("id", receipt.receiptId).put("row", CaptureReversal.encode(receipt)).toString()

    /** The in-app Undo, rebuilt from a stored receipt: the window is the caller's, so it is not enforced here. */
    suspend fun undo(store: BiohackStore, food: IntakeFoodBackend, encoded: String, zone: ZoneId): IntakeUndoResult {
        val o = JSONObject(encoded)
        return CaptureReversal.receipt(o.getString("id"), o.getJSONObject("row"), store, food, zone, Dispatchers.IO)
            .undo(enforceWindow = false)
    }
}

internal data class DoseLoopPlan(val refreshWidget: Boolean, val wakeAtSec: Long?)

/**
 * Whether a reconcile pass redraws the widget and when it wakes next. Nothing placed and reminders off means
 * nothing at all, and the loop only ever schedules one-time wakes, never periodic work. A placed widget showing
 * Undo also wakes when that window closes, so the button cannot outlive it.
 */
internal fun planDoseLoop(
    placedWidgets: Int,
    remindersOn: Boolean,
    nextDueAtSec: Long?,
    snoozeUntilSec: Long,
    nowSec: Long,
    undoClosesAtSec: Long? = null,
): DoseLoopPlan {
    if (placedWidgets <= 0 && !remindersOn) return DoseLoopPlan(refreshWidget = false, wakeAtSec = null)
    val snoozeEnds = snoozeUntilSec.takeIf { remindersOn }
    val undoCloses = undoClosesAtSec.takeIf { placedWidgets > 0 }
    return DoseLoopPlan(placedWidgets > 0, listOfNotNull(nextDueAtSec, snoozeEnds, undoCloses).filter { it > nowSec }.minOrNull())
}

/** Low supplies not yet alerted, and the set to remember: one that recovers drops out, so its next crossing alerts again. */
internal fun lowSupplyCrossings(lowNow: Set<String>, alerted: Set<String>): Pair<Set<String>, Set<String>> = (lowNow - alerted) to lowNow

internal object DoseLoopPrefs {
    private const val FILE = "noop_dose_loop"
    /** Stored name kept from R5-04: it hides names on the widget and in the shade as well as on the lock screen. */
    private const val HIDE_NAMES = "hideNamesOnLockScreen"
    private const val REMINDERS = "reminders"
    private const val RECEIPT = "receipt"
    private const val RECEIPT_AT = "receiptAt"
    private const val RECEIPT_NAME = "receiptName"
    private const val NOTIFIED = "notifiedSlots"
    private const val SNOOZE_UNTIL = "snoozeUntil"
    private const val LOW_ALERTED = "lowAlerted"
    private const val REWORD = "rewordShowing"

    /** How long a home-screen or notification Taken can be undone; the app's own snackbar keeps its 5 s. */
    const val UNDO_WINDOW_MS = 15L * 60_000L

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** On by default: no compound name or amount on the widget, in the shade or on the lock screen. */
    fun hideCompoundNames(c: Context): Boolean = prefs(c).getBoolean(HIDE_NAMES, true)
    /** A change also marks the shade for re-wording, so a notice already showing loses (or gains) its names (D24). */
    fun setHideCompoundNames(c: Context, on: Boolean) {
        if (hideCompoundNames(c) != on) prefs(c).edit().putBoolean(HIDE_NAMES, on).putBoolean(REWORD, true).apply()
    }

    /** True once after the names setting changed: the next publish re-posts what is showing in its new words. */
    fun takeReword(c: Context): Boolean = prefs(c).getBoolean(REWORD, false).also { if (it) prefs(c).edit().remove(REWORD).apply() }

    /** The wearer's answer, or null before the first schedule asked it. Unset is off: nothing posts unasked. */
    fun remindersAnswer(c: Context): Boolean? = prefs(c).takeIf { it.contains(REMINDERS) }?.getBoolean(REMINDERS, false)
    fun reminders(c: Context): Boolean = remindersAnswer(c) ?: false
    fun setReminders(c: Context, on: Boolean) = prefs(c).edit().putBoolean(REMINDERS, on).apply()

    fun saveReceipt(c: Context, encoded: String, atMs: Long, name: String? = null) =
        prefs(c).edit().putString(RECEIPT, encoded).putLong(RECEIPT_AT, atMs).putString(RECEIPT_NAME, name).apply()
    fun clearReceipt(c: Context) = prefs(c).edit().remove(RECEIPT).remove(RECEIPT_AT).remove(RECEIPT_NAME).apply()
    /** What the last surface Taken logged, for the 4×2's line B with names shown. */
    fun receiptName(c: Context): String? = prefs(c).getString(RECEIPT_NAME, null)
    /** The last surface Taken while it can still be undone, as (encoded receipt, logged at ms). */
    fun receipt(c: Context, nowMs: Long): Pair<String, Long>? {
        val at = prefs(c).getLong(RECEIPT_AT, 0L)
        if (nowMs - at !in 0 until UNDO_WINDOW_MS) return null
        return prefs(c).getString(RECEIPT, null)?.let { it to at }
    }

    fun notifiedSlots(c: Context): String? = prefs(c).getString(NOTIFIED, null)
    fun setNotifiedSlots(c: Context, key: String?) = prefs(c).edit().putString(NOTIFIED, key).apply()
    fun snoozeUntilSec(c: Context): Long = prefs(c).getLong(SNOOZE_UNTIL, 0L)
    fun setSnoozeUntilSec(c: Context, sec: Long) = prefs(c).edit().putLong(SNOOZE_UNTIL, sec).apply()
    fun lowAlerted(c: Context): Set<String> = prefs(c).getStringSet(LOW_ALERTED, null).orEmpty().toSet()
    fun setLowAlerted(c: Context, ids: Set<String>) = prefs(c).edit().putStringSet(LOW_ALERTED, ids).apply()
}

/**
 * The loop's Android edge: reads the store, redraws the doses widget when one is placed, hands the state to
 * [DoseDueNotifier], and arms one wake for the next change. Call [requestReconcile] whenever doses or schedules
 * change; it is cheap and coalesces.
 */
internal object DoseDueLoop {
    private const val WORK = "noop.doseDue"
    private const val WAKE_REQUEST = 4
    const val SNOOZE_SEC = 15L * 60L

    fun specs(context: Context, store: BiohackStore): List<PkCompoundSpec> =
        (PkCatalogRegistry.loadAll(context) + store.listCustomCompounds()).distinctBy { it.id.lowercase(Locale.US) }

    /** The doses widget's model for [nowMs], from the store and this loop's prefs. */
    suspend fun widgetModel(context: Context, nowMs: Long): DosesWidgetModel = widgetModel(context, state(context, nowMs / 1_000L), nowMs)

    private fun widgetModel(context: Context, state: DoseDueState, nowMs: Long) = dosesWidgetModel(
        context.resources, state, DoseLoopPrefs.hideCompoundNames(context),
        DoseLoopPrefs.receipt(context, nowMs)?.let { (_, at) -> DoseLoggedReceipt(at, DoseLoopPrefs.receiptName(context)) },
        nowMs, DoseClock.of(context),
    )

    suspend fun state(context: Context, nowSec: Long = System.currentTimeMillis() / 1_000L): DoseDueState =
        withContext(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            DoseDueSlots.resolve(store, specs(context, store), nowSec, ZoneId.systemDefault())
        }

    suspend fun take(context: Context, scheduleId: String, dayKey: String): DoseTakeResult {
        val app = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val result = withContext(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(app)
            DoseDueSlots.take(store, CoreFoodIntakeBackend(app), specs(app, store), scheduleId, dayKey, nowMs / 1_000L, ZoneId.systemDefault(), nowMs)
        }
        if (result is DoseTakeResult.Logged) DoseLoopPrefs.saveReceipt(app, DoseDueSlots.encodeReceipt(result.receipt), nowMs, result.name)
        reconcile(app)
        return result
    }

    /** Undoes the last surface Taken while its window is open; null when there is nothing to undo. */
    suspend fun undoLast(context: Context): IntakeUndoResult? {
        val app = context.applicationContext
        val (encoded, _) = DoseLoopPrefs.receipt(app, System.currentTimeMillis()) ?: run {
            // The window closed: redraw, so the tap at least leaves the widget showing what is true now.
            reconcile(app)
            return null
        }
        val result = withContext(Dispatchers.IO) {
            DoseDueSlots.undo(BiohackStoreProvider.get(app), CoreFoodIntakeBackend(app), encoded, ZoneId.systemDefault())
        }
        if (result is IntakeUndoResult.Undone || result == IntakeUndoResult.AlreadyUndone) DoseLoopPrefs.clearReceipt(app)
        reconcile(app)
        return result
    }

    suspend fun snooze(context: Context) {
        val app = context.applicationContext
        DoseLoopPrefs.setSnoozeUntilSec(app, System.currentTimeMillis() / 1_000L + SNOOZE_SEC)
        DoseLoopPrefs.setNotifiedSlots(app, null)
        reconcile(app)
    }

    fun placedWidgets(context: Context): Int = runCatching {
        val app = context.applicationContext
        AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, DosesWidgetReceiver::class.java)).size
    }.getOrDefault(0)

    /** A one-time reconcile off the caller's thread (widget enable/disable, app start, a dose written in the app). */
    fun requestReconcile(context: Context) = enqueue(context)

    /** One pass, under [DoseDueSlots.lock] so two passes (a wake and a tap's redraw) never interleave. */
    suspend fun reconcile(context: Context, nowMs: Long = System.currentTimeMillis()) = DoseDueSlots.lock.withLock {
        reconcileLocked(context.applicationContext, nowMs)
    }

    private suspend fun reconcileLocked(app: Context, nowMs: Long) {
        val nowSec = nowMs / 1_000L
        val placed = placedWidgets(app)
        val reminders = DoseLoopPrefs.reminders(app)
        if (placed == 0 && !reminders) {
            DoseDueNotifier.clear(app)
            cancel(app)
            return
        }
        val state = runCatchingCancellable { state(app, nowSec) }.getOrNull() ?: return
        val undoCloses = DoseLoopPrefs.receipt(app, nowMs)?.let { (_, at) -> (at + DoseLoopPrefs.UNDO_WINDOW_MS + 999L) / 1_000L }
        val plan = planDoseLoop(placed, reminders, state.wakeAtSec, DoseLoopPrefs.snoozeUntilSec(app), nowSec, undoCloses)
        if (plan.refreshWidget) {
            // Published before the update: a session still running recomposes from this rather than re-reading.
            DosesWidgetLive.publish(widgetModel(app, state, nowMs))
            runCatchingCancellable { DosesGlanceWidget().updateAll(app) }
        }
        if (reminders) DoseDueNotifier.publish(app, state, nowSec) else DoseDueNotifier.clear(app)
        val wake = plan.wakeAtSec
        if (wake == null) cancelWake(app) else armWake(app, wake * 1_000L)
    }

    private fun enqueue(context: Context) {
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<DoseDueWorker>().build())
        }
    }

    /** Nothing placed and reminders off: no work, no alarm. */
    private fun cancel(context: Context) {
        runCatching { WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK) }
        cancelWake(context)
    }

    /**
     * The next wake, as an inexact alarm Doze lets through (no exact-alarm permission): a WorkManager delay could sit
     * until the phone is picked up. One PendingIntent, so arming again replaces it. The receiver reconciles directly.
     */
    private fun armWake(context: Context, atMs: Long) {
        runCatching {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            AlarmManagerCompat.setAndAllowWhileIdle(alarms, AlarmManager.RTC_WAKEUP, atMs, wakeIntent(context))
        }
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

/** One reconcile pass; always succeeds, because the next dose change or wake reconciles again. */
class DoseDueWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        DoseDueLoop.reconcile(applicationContext)
        return Result.success()
    }
}
