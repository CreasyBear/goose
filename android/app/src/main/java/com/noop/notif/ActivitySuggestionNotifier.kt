package com.noop.notif

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.noop.R
import com.noop.core.CoreActivity
import com.noop.prefs.NoopPrefs
import com.noop.domain.appLaunchIntent
import com.noop.core.CoreRuntime
import com.noop.core.activityReaderScopes
import com.noop.core.activityScope
import com.noop.core.ActivitySuggestions
import com.noop.sample.inSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.noop.core.fill
import com.noop.core.whenLine
import org.json.JSONObject

/**
 * The lock-screen side of activity detection on Android, with the same rules as iOS (`ActivitySuggestionNotifier`):
 * one notification per suggestion, at most [MAX_PER_DAY] a day, held overnight, paused for a week after
 * [PAUSE_AFTER] went unanswered. Its buttons answer through the shared core, as the Today prompt does.
 */
object ActivitySuggestionNotifier {
    private const val CHANNEL_ID = "noop_activity_detection"
    private const val STATE_KEY = "noop.activityDetection.notifyState"
    private const val MAX_PER_DAY = 3
    private const val QUIET_FROM = 22
    private const val QUIET_UNTIL = 7
    private const val PAUSE_AFTER = 5
    private const val PAUSE_DAYS = 7
    internal const val ACTION_SAVE = "com.noop.activity.SAVE"
    internal const val ACTION_NOT_TRAINING = "com.noop.activity.NOT_TRAINING"
    internal const val EXTRA_ID = "suggestionId"

    private fun on(context: Context) = CoreActivity.enabled(context) &&
        NoopPrefs.of(context).getBoolean(CoreActivity.KEY_NOTIFY, true)

    private const val EXTRA_OWNER = "owner"
    private const val EXTRA_GENERATION = "generation"
    private fun scopedId(scope: ActivitySuggestions.Scope, id: String) =
        Uri.Builder().scheme("noop").authority("activity").appendPath(scope.owner)
            .appendPath(scope.generation.toString()).appendPath(id).build()

    private fun historyKey(owner: String, id: String) =
        Uri.Builder().scheme("noop").authority("activity").appendPath(owner).appendPath(id).build().toString()

    private fun deliveryHistory(state: JSONObject): JSONObject {
        val history = state.optJSONObject("notified") ?: JSONObject()
        // Older scoped entries used the OS tag. Fold every generation into its latest delivery.
        for (key in history.keys().asSequence().toList()) {
            val uri = Uri.parse(key)
            if (uri.scheme != "noop" || uri.authority != "activity") continue
            val path = uri.pathSegments
            if (path.size != 3) continue
            val stable = historyKey(path[0], path[2])
            history.put(stable, maxOf(history.optLong(stable), history.getLong(key)))
            history.remove(key)
        }
        return history
    }

    internal fun Intent.forSuggestion(scope: ActivitySuggestions.Scope, id: String): Intent =
        setData(scopedId(scope, id)).putExtra(EXTRA_ID, id).putExtra(EXTRA_OWNER, scope.owner)
            .putExtra(EXTRA_GENERATION, scope.generation)

    private fun notificationId(id: String) = 7400 + (id.hashCode() and 0x7FFF)

    // ActivitySuggestions starts this once with its process-wide controller. Also retire notifications
    // that were still posted when a previous process exited.
    internal fun observeScope(context: Context) = CoroutineScope(Dispatchers.IO).launch {
        activityReaderScopes.collect { cancelRetired(context) }
    }

    /** The notices in the shade are the user's own. To the sample they all look retired, so it clears none. */
    @Synchronized
    private fun cancelRetired(context: Context) {
        if (inSample()) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val posted = manager.activeNotifications
        val active = CoreRuntime.readerScopeSnapshot().activityScope()
        for (notification in posted) {
            val tag = notification.tag
            if (tag == null) {
                if (notification.notification.channelId == CHANNEL_ID) manager.cancel(notification.id)
                continue
            }
            val uri = Uri.parse(tag)
            if (uri.scheme != "noop" || uri.authority != "activity") continue
            val path = uri.pathSegments
            if (path.size == 3 && (path[0] != active.owner || path[1] != active.generation.toString())) {
                manager.cancel(tag, notification.id)
            }
        }
    }

    internal fun postIfCurrent(scope: ActivitySuggestions.Scope, post: () -> Unit, cancel: () -> Unit): Boolean {
        if (CoreRuntime.readerScopeSnapshot().activityScope() != scope) return false
        post()
        val current = CoreRuntime.withReaderScope { it.activityScope() == scope }
        if (!current) cancel()
        return current
    }

    @Synchronized
    internal fun update(context: Context, scope: ActivitySuggestions.Scope, result: CoreActivity.Result) {
        val next = result.toAsk.firstOrNull() ?: return
        if (CoreRuntime.readerScopeSnapshot().activityScope() != scope || !on(context)) return
        val reading = com.noop.domain.GooseSessionClocks.current().capture()
        val now = reading.epochSec
        val local = reading.instant.atZone(reading.zone)
        val prefs = NoopPrefs.of(context)
        val state = runCatching { JSONObject(prefs.getString(STATE_KEY, "{}")!!) }.getOrDefault(JSONObject())
        val today = "${local.year}-${local.dayOfYear}"
        if (state.optString("day") != today) { state.put("day", today); state.put("sent", 0) }
        val notified = deliveryHistory(state)
        notified.keys().asSequence().toList().forEach { if (notified.getLong(it) < now - 30 * 86_400) notified.remove(it) }
        // Untagged builds persisted only the suggestion ID. Honor those entries until expiry or answer.
        fun delivered(id: String) = notified.has(historyKey(scope.owner, id)) || notified.has(id)
        if (delivered(next.id) || now < state.optLong("pausedUntil") || state.optInt("sent") >= MAX_PER_DAY) return
        val hour = local.hour
        if (hour >= QUIET_FROM || hour < QUIET_UNTIL) return   // asked again by the next morning's update
        val open = result.toAsk.map { it.id }.toSet()
        if (open.count(::delivered) >= PAUSE_AFTER) {
            state.put("pausedUntil", now + PAUSE_DAYS * 86_400)
            prefs.edit().putString(STATE_KEY, state.put("notified", notified).toString()).apply()
            return
        }
        if (!post(context, scope, result, next)) return
        notified.put(historyKey(scope.owner, next.id), now)
        state.put("sent", state.optInt("sent") + 1)
        prefs.edit().putString(STATE_KEY, state.put("notified", notified).toString()).apply()
    }

    @Synchronized
    internal fun answered(context: Context, scope: ActivitySuggestions.Scope, id: String) {
        val prefs = NoopPrefs.of(context)
        val state = runCatching { JSONObject(prefs.getString(STATE_KEY, "{}")!!) }.getOrDefault(JSONObject())
        val history = deliveryHistory(state)
        history.remove(historyKey(scope.owner, id))
        history.remove(id)
        state.put("notified", history)
        prefs.edit().putString(STATE_KEY, state.toString()).apply()
        if (inSample()) return
        NotificationManagerCompat.from(context).cancel(scopedId(scope, id).toString(), notificationId(id))
        cancelRetired(context)
    }

    /** The notification that says why a tapped action did nothing: the restart surface's own words, opening the app. */
    internal const val RESTART_NOTICE_ID = 7399

    /**
     * A tapped action while the core's store is latched (a restore replaced it, or is replacing it: `CoreStoreLatch`) is
     * not run, and the user is told so in the restart surface's words; tapping the notice opens the app on the surface.
     * True when the notice went up.
     */
    @SuppressLint("MissingPermission") // guarded by mayNotify() + runCatching
    internal fun tellRestartRequired(context: Context): Boolean = runCatching {
        if (!mayNotify(context)) return false
        val (title, body) = noticeWords(com.noop.core.CoreStoreLatch.process.state.value) ?: return false
        // The suggestion's own channel already exists (it posted the notification whose action was tapped).
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_goose)
            .setColor(com.noop.notif.gooseNotifAccentColor(context))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(PendingIntent.getActivity(context, RESTART_NOTICE_ID, appLaunchIntent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(RESTART_NOTICE_ID, n)
        true
    }.getOrDefault(false)

    /**
     * The notice's title and body for a latch state: while a restore runs, that it runs and to try again after; once the
     * store was replaced, the restart surface's own words. Null while the latch is open (no notice).
     */
    internal fun noticeWords(state: com.noop.core.CoreStoreLatch.State): Pair<String, String>? = when (state) {
        com.noop.core.CoreStoreLatch.State.Open -> null
        com.noop.core.CoreStoreLatch.State.Restoring ->
            com.noop.ui.device.GooseArchiveCopy.RESTORING_NOTICE_TITLE to com.noop.ui.device.GooseArchiveCopy.RESTORING_NOTICE_BODY
        is com.noop.core.CoreStoreLatch.State.Replaced -> com.noop.ui.device.coreStoreRestartCopy(state)?.let { it.title to it.body }
    }

    /**
     * The latch reopened (a restore stopped before it touched anything): a notice from that restore would be stale. The one in
     * the shade is the user's own, about the store of the user, so the sample leaves it.
     */
    internal fun cancelRestartNotice(context: Context) {
        if (inSample()) return
        runCatching { NotificationManagerCompat.from(context).cancel(RESTART_NOTICE_ID) }
    }

    /**
     * Runs a tapped action off the main thread. The latch is checked again here, where the write runs (a restore may have
     * closed it since the tap), and once more after an action that did not go through: a write the latch refused posts the
     * notice instead of failing without a word.
     */
    internal suspend fun runAction(context: Context, action: suspend () -> ActivitySuggestions.Outcome?) {
        val latch = com.noop.core.CoreStoreLatch.process
        if (latch.refusesWrites) {
            tellRestartRequired(context)
            return
        }
        val outcome = try {
            action()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("ActivitySuggestion", "action failed: ${e.javaClass.simpleName}")
            null
        }
        if (outcome?.accepted != true && latch.refusesWrites) tellRestartRequired(context)
    }

    @SuppressLint("MissingPermission") // guarded by mayNotify() + runCatching
    private fun post(context: Context, scope: ActivitySuggestions.Scope, r: CoreActivity.Result, item: CoreActivity.Item): Boolean =
        runCatching {
            if (!mayNotify(context)) return false
            val title = com.noop.core.titleOf(r, item)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, r.label("section"), NotificationManager.IMPORTANCE_DEFAULT))
            }
            val id = notificationId(item.id)
            fun action(action: String, code: Int) = PendingIntent.getBroadcast(
                context, id * 4 + code,
                Intent(context, ActivitySuggestionActionReceiver::class.java).setAction(action).forSuggestion(scope, item.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val save = if (item.track == "walk") r.label("saveWalk")
                else fill(r.label("saveAs"), listOf(r.label("kind.${item.likelyKind}")), 0)
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_goose)
                .setColor(com.noop.notif.gooseNotifAccentColor(context))
                .setContentTitle(title)
                .setContentText(whenLine(r, item, withMinutes = true))
                .setContentIntent(PendingIntent.getActivity(context, id, appLaunchIntent(context),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .addAction(0, save, action(ACTION_SAVE, 1))
                .addAction(0, r.label("notTraining"), action(ACTION_NOT_TRAINING, 2))
                .setAutoCancel(true)
                .build()
            val manager = NotificationManagerCompat.from(context)
            val tag = scopedId(scope, item.id).toString()
            postIfCurrent(scope, { manager.notify(tag, id, n) }, { manager.cancel(tag, id) })
        }.getOrDefault(false)

    internal suspend fun handle(intent: Intent, controller: ActivitySuggestions): ActivitySuggestions.Outcome? {
        val id = intent.getStringExtra(EXTRA_ID) ?: return null
        val owner = intent.getStringExtra(EXTRA_OWNER) ?: return null
        if (!intent.hasExtra(EXTRA_GENERATION)) return null
        val expected = ActivitySuggestions.Scope(owner, intent.getLongExtra(EXTRA_GENERATION, -1))
        if (controller.reload() != ActivitySuggestions.Reload.Loaded) return null
        val snapshot = controller.result.value ?: return null
        if (snapshot.scope != expected) return ActivitySuggestions.Outcome.StaleScope
        val item = snapshot.rows.toAsk.firstOrNull { it.id == id } ?: return null
        return when (intent.action) {
            ACTION_SAVE -> {
                val kind = item.likelyKind
                controller.answer(expected, item, if (kind == "walk") "walk" else "sport", "notification",
                    sport = CoreActivity.sportToken(kind))
            }
            ACTION_NOT_TRAINING -> controller.answer(expected, item, "everyday", "notification")
            else -> null
        }
    }
}

class ActivitySuggestionActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Answering writes to the core: while its store is latched the answer would be refused without a word. The
        // suggestion stays where it was, and the user is told why in the restart surface's words.
        if (com.noop.core.CoreStoreLatch.process.refusesWrites) {
            ActivitySuggestionNotifier.tellRestartRequired(context.applicationContext)
            return
        }
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try { ActivitySuggestionNotifier.runAction(app) { ActivitySuggestionNotifier.handle(intent, ActivitySuggestions.from(context)) } }
            finally { pending.finish() }
        }
    }
}
